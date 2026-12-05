package com.example

import android.content.ContentValues
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.AudioFormat
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMuxer
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.StatFs
import android.provider.MediaStore
import android.util.Base64
import android.widget.Toast
import androidx.activity.ComponentActivity
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.Semaphore
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

class VideoExportEngine(private val activity: ComponentActivity) {

  private val uploadedAudioTracks = ConcurrentHashMap<String, File>()
  private val audioUploadErrors = ConcurrentHashMap<String, String>()
  private val sessions = ConcurrentHashMap<String, ExportSession>()

  init {
    sweepOrphanedTempFiles()
  }

  private fun formatStorageError(err: Throwable?): String {
    val raw = err?.message.orEmpty()
    if (raw.contains("ENOSPC", ignoreCase = true) || raw.contains("No space left", ignoreCase = true)) {
      val availMb = try {
        val st = StatFs(activity.filesDir.absolutePath)
        st.availableBytes / (1024L * 1024L)
      } catch (_: Exception) { -1L }
      return if (availMb >= 0) {
        "Memori penyimpanan perangkat penuh (tersisa ${availMb} MB). Hapus beberapa video lama di Galeri/Download atau kurangi jumlah file sementara lalu coba lagi."
      } else {
        "Memori penyimpanan perangkat penuh. Hapus beberapa video lama di Galeri/Download lalu coba lagi."
      }
    }
    return raw.ifBlank { "Gagal memproses ekspor video" }
  }

  private fun sweepOrphanedTempFiles() {
    try {
      val activeAudioOut = sessions.values.map { it.tempAudioFile.canonicalPath }.toSet()
      val activeOutFiles = sessions.values.map { it.outFile.canonicalPath }.toSet()
      val activeTrackFiles = uploadedAudioTracks.values.map { it.canonicalPath }.toSet()

      activity.cacheDir.listFiles()?.forEach { f ->
        val name = f.name
        if ((name.startsWith("audio_") && name.endsWith(".m4a")) || (name.startsWith("dl_") && name.endsWith(".tmp"))) {
          if (!activeAudioOut.contains(f.canonicalPath)) f.delete()
        }
      }

      val trackDir = File(activity.cacheDir, "export_audio_tracks")
      if (trackDir.exists()) {
        trackDir.listFiles()?.forEach { f ->
          if (!activeTrackFiles.contains(f.canonicalPath)) f.delete()
        }
      }

      val galleryDir = File(activity.filesDir, "gallery")
      if (galleryDir.exists()) {
        galleryDir.listFiles()?.forEach { f ->
          if (f.name.startsWith("export_") && f.name.endsWith(".mp4") && !activeOutFiles.contains(f.canonicalPath)) {
            f.delete()
          }
        }
      }
    } catch (_: Exception) {}
  }

  private class YuvFrame(
    val width: Int,
    val height: Int,
    val yBytes: ByteArray,
    val uBytes: ByteArray,
    val vBytes: ByteArray,
  )

  private class ExportSession(
    val id: String,
    val width: Int,
    val height: Int,
    val fps: Int,
    val volume: Float,
    val trackFiles: List<File>,
    val outFile: File,
    val tempAudioFile: File,
  ) {
    val cancelled = AtomicBoolean(false)
    val phase = AtomicReference("init") // init | audio | ready | encoding | muxing | done | error | cancelled
    @Volatile var audioProgressPct: Int = 0
    @Volatile var exactDurationSec: Double = 0.0
    @Volatile var hasAudio: Boolean = false
    @Volatile var errorMessage: String = ""
    @Volatile var finalResultJson: String = ""

    val prepExecutor = Executors.newFixedThreadPool(
      minOf(3, Runtime.getRuntime().availableProcessors().coerceAtLeast(2))
    )
    val encodeExecutor = Executors.newSingleThreadExecutor()
    val framePermits = Semaphore(6)
    val pendingFrames = ConcurrentHashMap<Int, Future<YuvFrame?>>()
    val nextEncodeIdx = AtomicInteger(0)

    var videoEncoder: MediaCodec? = null
    var videoColorFormat: Int = MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Flexible
    var finalMuxer: MediaMuxer? = null
    var audioExtractor: MediaExtractor? = null
    var muxerStarted: Boolean = false
    var videoTrackIndex: Int = -1
    var audioTrackIndex: Int = -1
    var hasMoreAudio: Boolean = false
    val audioReadBuf: ByteBuffer = ByteBuffer.allocateDirect(256 * 1024)
    val audioCopyInfo = MediaCodec.BufferInfo()
    var lastFramePtsUs: Long = 0L
  }

  private fun sanitizeId(raw: String): String =
    raw.replace(Regex("[^a-zA-Z0-9_-]"), "_").take(64).ifBlank { "id" }

  fun beginAudioTrack(trackId: String) {
    audioUploadErrors.remove(trackId)
    try {
      val dir = File(activity.cacheDir, "export_audio_tracks")
      if (!dir.exists()) dir.mkdirs()
      val file = File(dir, "trk_${sanitizeId(trackId)}.bin")
      if (file.exists()) file.delete()
      uploadedAudioTracks[trackId] = file
    } catch (e: Exception) {
      audioUploadErrors[trackId] = formatStorageError(e)
    }
  }

  fun appendAudioTrack(trackId: String, base64Chunk: String) {
    if (audioUploadErrors.containsKey(trackId)) return
    try {
      val file = uploadedAudioTracks[trackId] ?: return
      if (base64Chunk.isEmpty()) return
      val bytes = Base64.decode(base64Chunk, Base64.DEFAULT)
      FileOutputStream(file, true).use { it.write(bytes) }
    } catch (e: Exception) {
      audioUploadErrors[trackId] = formatStorageError(e)
      try { uploadedAudioTracks.remove(trackId)?.delete() } catch (_: Exception) {}
    }
  }

  fun finishAudioTrack(trackId: String): Boolean {
    if (audioUploadErrors.containsKey(trackId)) return false
    val file = uploadedAudioTracks[trackId] ?: return false
    return file.exists() && file.length() > 0
  }

  fun hasAudioTrack(trackId: String): Boolean {
    if (audioUploadErrors.containsKey(trackId)) return false
    val file = uploadedAudioTracks[trackId] ?: return false
    return file.exists() && file.length() > 0
  }

  fun removeAudioTrack(trackId: String) {
    audioUploadErrors.remove(trackId)
    uploadedAudioTracks.remove(trackId)?.delete()
  }

  fun prepareExport(
    exportId: String,
    reqWidth: Int,
    reqHeight: Int,
    fps: Int,
    fallbackDurationSec: Double,
    trackIdsJson: String,
    volume: Float,
  ): String {
    sweepOrphanedTempFiles()
    val width = (reqWidth.coerceAtLeast(16) and 1.inv())
    val height = (reqHeight.coerceAtLeast(16) and 1.inv())
    val cleanFps = fps.coerceIn(15, 60)

    val trackFiles = mutableListOf<File>()
    try {
      val arr = JSONArray(trackIdsJson)
      for (i in 0 until arr.length()) {
        val tid = arr.optString(i, "")
        val f = uploadedAudioTracks[tid]
        if (f != null && f.exists() && f.length() > 0) {
          trackFiles.add(f)
        }
      }
    } catch (_: Exception) {}

    val galleryDir = File(activity.filesDir, "gallery")
    if (!galleryDir.exists()) galleryDir.mkdirs()
    val outFile = File(galleryDir, "export_${sanitizeId(exportId)}.mp4")
    if (outFile.exists()) outFile.delete()
    val tempAudioFile = File(activity.cacheDir, "audio_${sanitizeId(exportId)}.m4a")
    if (tempAudioFile.exists()) tempAudioFile.delete()

    val session = ExportSession(
      id = exportId,
      width = width,
      height = height,
      fps = cleanFps,
      volume = volume.coerceIn(0f, 2f),
      trackFiles = trackFiles,
      outFile = outFile,
      tempAudioFile = tempAudioFile,
    )
    sessions[exportId] = session
    BackgroundGenerationCoordinator.registerCancelCallback(exportId) {
      cancelExport(exportId)
    }

    session.encodeExecutor.execute {
      try {
        val availBytes = try {
          StatFs(activity.filesDir.absolutePath).availableBytes
        } catch (_: Exception) { Long.MAX_VALUE }
        if (availBytes < 45L * 1024L * 1024L) {
          throw java.io.IOException("ENOSPC (tersisa ${availBytes / (1024L * 1024L)} MB)")
        }

        if (session.trackFiles.isNotEmpty()) {
          session.phase.set("audio")
          val encodedDur = stitchAndEncodeAudioToM4a(session)
          if (session.cancelled.get()) {
            cleanupSessionFiles(session, deleteOut = true)
            session.phase.set("cancelled")
            return@execute
          }
          if (encodedDur > 0.05) {
            session.hasAudio = true
            session.exactDurationSec = encodedDur
          } else {
            session.hasAudio = false
            session.exactDurationSec = fallbackDurationSec.coerceAtLeast(1.0)
          }
        } else {
          session.hasAudio = false
          session.exactDurationSec = fallbackDurationSec.coerceAtLeast(1.0)
        }

        initVideoEncoderAndMuxer(session)
        session.phase.set("ready")
      } catch (e: Exception) {
        session.errorMessage = formatStorageError(e)
        session.phase.set("error")
        cleanupSession(session, deleteOut = true)
      }
    }

    return JSONObject().apply {
      put("ok", true)
      put("width", width)
      put("height", height)
      put("fps", cleanFps)
    }.toString()
  }

  fun getStatus(exportId: String): String {
    val s = sessions[exportId]
      ?: return JSONObject().apply {
        put("phase", "error")
        put("error", "Sesi ekspor tidak ditemukan")
      }.toString()
    return JSONObject().apply {
      put("phase", s.phase.get())
      put("audioProgressPct", s.audioProgressPct)
      put("durationSec", s.exactDurationSec)
      put("hasAudio", s.hasAudio)
      put("width", s.width)
      put("height", s.height)
      put("error", s.errorMessage)
    }.toString()
  }

  fun pushFrameBase64(exportId: String, frameIdx: Int, base64Jpeg: String): Boolean {
    val s = sessions[exportId] ?: return false
    if (s.cancelled.get() || BackgroundGenerationCoordinator.isVideoCancelled(exportId) || s.phase.get() == "error") return false
    s.phase.set("encoding")

    val jpegBytes = try {
      Base64.decode(base64Jpeg, Base64.DEFAULT)
    } catch (_: Exception) {
      return false
    }

    s.framePermits.acquire()
    if (s.cancelled.get()) {
      s.framePermits.release()
      return false
    }

    val future = s.prepExecutor.submit<YuvFrame?> {
      if (s.cancelled.get() || s.phase.get() == "error") return@submit null
      decodeJpegToYuvFrame(s.width, s.height, jpegBytes)
    }
    s.pendingFrames[frameIdx] = future

    s.encodeExecutor.execute {
      drainOrderedPendingFrames(s)
    }
    return true
  }

  private fun drainOrderedPendingFrames(s: ExportSession) {
    while (!s.cancelled.get() && s.phase.get() != "error") {
      val idx = s.nextEncodeIdx.get()
      val fut = s.pendingFrames[idx] ?: break
      try {
        val yuv = fut.get()
        s.pendingFrames.remove(idx)
        s.nextEncodeIdx.incrementAndGet()
        if (yuv != null && !s.cancelled.get() && s.phase.get() != "error") {
          encodeYuvFrame(s, idx, yuv)
        }
      } catch (e: Exception) {
        s.pendingFrames.remove(idx)
        s.nextEncodeIdx.incrementAndGet()
        s.errorMessage = formatStorageError(e)
        s.phase.set("error")
        break
      } finally {
        s.framePermits.release()
      }
    }
  }

  fun finishExport(exportId: String, targetFilename: String): String {
    val s = sessions[exportId]
      ?: return JSONObject().apply {
        put("ok", false)
        put("error", "Sesi ekspor tidak ditemukan")
      }.toString()

    if (s.cancelled.get()) {
      cleanupSession(s, deleteOut = true)
      sessions.remove(exportId)
      return JSONObject().apply {
        put("ok", false)
        put("cancelled", true)
      }.toString()
    }

    val doneLatch = java.util.concurrent.CountDownLatch(1)
    s.phase.set("muxing")
    s.encodeExecutor.execute {
      try {
        drainOrderedPendingFrames(s)
        finalizeVideoAndAudioMux(s)
        if (s.cancelled.get()) {
          cleanupSession(s, deleteOut = true)
          s.finalResultJson = JSONObject().apply {
            put("ok", false)
            put("cancelled", true)
          }.toString()
        } else {
          val safeName = targetFilename.ifBlank { "animasi_foto_${System.currentTimeMillis()}.mp4" }
          val finalFile = File(s.outFile.parentFile, safeName)
          if (finalFile.exists()) finalFile.delete()
          if (!s.outFile.renameTo(finalFile)) {
            s.outFile.copyTo(finalFile, overwrite = true)
            s.outFile.delete()
          }

          // Free codecs + temp encoded audio BEFORE copying to Downloads to minimize peak storage
          cleanupSessionCodecsOnly(s)
          s.tempAudioFile.delete()
          val vidSizeBytes = finalFile.length()

          val savedUri = try {
            persistFileToDownloads(finalFile, safeName, "video/mp4")
          } catch (_: Exception) {
            null
          }

          val finalNativePath = if (savedUri != null) {
            // Avoid keeping a 2nd full MP4 copy inside filesDir/gallery on Android 10+
            finalFile.delete()
            savedUri.toString()
          } else {
            finalFile.absolutePath
          }

          val vidKind = if (exportId.startsWith("ngaji_")) "ngaji" else "animasi"
          val vidTitle = BackgroundGenerationCoordinator.activeVideoTasks[exportId]?.title
            ?.ifBlank { safeName.substringBeforeLast('.') }
            ?: safeName.substringBeforeLast('.')
          BackgroundGenerationCoordinator.recordCompletedVideo(
            context = activity.applicationContext,
            id = "item_${System.currentTimeMillis()}",
            type = vidKind,
            title = vidTitle,
            filename = safeName,
            nativePath = finalNativePath,
            durationSec = s.exactDurationSec,
            sizeBytes = vidSizeBytes,
          )
          activity.runOnUiThread {
            Toast.makeText(activity, "Tersimpan ke Download/KangbasStudio/$safeName", Toast.LENGTH_LONG).show()
          }
          s.finalResultJson = JSONObject().apply {
            put("ok", true)
            put("nativePath", finalNativePath)
            put("filename", safeName)
            put("sizeBytes", vidSizeBytes)
            put("durationSec", s.exactDurationSec)
            put("hasAudio", s.hasAudio)
          }.toString()
          s.phase.set("done")
        }
      } catch (e: Exception) {
        s.errorMessage = formatStorageError(e)
        s.phase.set("error")
        cleanupSession(s, deleteOut = true)
        s.finalResultJson = JSONObject().apply {
          put("ok", false)
          put("error", s.errorMessage)
        }.toString()
      } finally {
        cleanupSessionCodecsOnly(s)
        s.tempAudioFile.delete()
        BackgroundGenerationCoordinator.unregisterCancelCallback(exportId)
        doneLatch.countDown()
      }
    }

    doneLatch.await()
    val res = s.finalResultJson
    sessions.remove(exportId)
    return res
  }

  fun cancelExport(exportId: String) {
    BackgroundGenerationCoordinator.unregisterCancelCallback(exportId)
    val s = sessions[exportId] ?: return
    s.cancelled.set(true)
    s.phase.set("cancelled")
    s.encodeExecutor.execute {
      cleanupSession(s, deleteOut = true)
      sessions.remove(exportId)
    }
  }

  fun saveNativeFileToDownloads(nativePath: String, filename: String, mimeType: String): Boolean {
    return try {
      if (nativePath.startsWith("content://")) {
        val uri = Uri.parse(nativePath)
        val exists = try {
          activity.contentResolver.openAssetFileDescriptor(uri, "r")?.use { true } ?: false
        } catch (_: Exception) { false }
        if (!exists) return false
        val cleanName = filename.ifBlank { "kangbas_video.mp4" }
        activity.runOnUiThread {
          Toast.makeText(activity, "Sudah tersimpan di Download/KangbasStudio/$cleanName", Toast.LENGTH_LONG).show()
        }
        return true
      }
      val f = File(nativePath)
      if (!f.exists()) return false
      val cleanName = filename.ifBlank { f.name }
      persistFileToDownloads(f, cleanName, mimeType.ifBlank { "video/mp4" })
      activity.runOnUiThread {
        Toast.makeText(activity, "Tersimpan ke Download/KangbasStudio/$cleanName", Toast.LENGTH_LONG).show()
      }
      true
    } catch (_: Exception) {
      false
    }
  }

  fun deleteNativeFile(nativePath: String) {
    try {
      if (nativePath.isBlank()) return
      if (nativePath.startsWith("content://")) {
        activity.contentResolver.delete(Uri.parse(nativePath), null, null)
        return
      }
      val f = File(nativePath)
      if (f.exists() && f.canonicalPath.startsWith(activity.filesDir.canonicalPath)) {
        f.delete()
      }
    } catch (_: Exception) {}
  }

  private fun persistFileToDownloads(srcFile: File, filename: String, mimeType: String): Uri? {
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
      val values = ContentValues().apply {
        put(MediaStore.Downloads.DISPLAY_NAME, filename)
        put(MediaStore.Downloads.MIME_TYPE, mimeType)
        put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS + "/KangbasStudio")
      }
      val resolver = activity.contentResolver
      val uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values) ?: return null
      return try {
        resolver.openOutputStream(uri)?.use { out ->
          srcFile.inputStream().use { input -> input.copyTo(out) }
        } ?: throw java.io.IOException("Gagal membuka output MediaStore")
        uri
      } catch (e: Exception) {
        try { resolver.delete(uri, null, null) } catch (_: Exception) {}
        throw e
      }
    } else {
      val dir = File(activity.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS), "KangbasStudio")
      if (!dir.exists()) dir.mkdirs()
      val dst = File(dir, filename)
      srcFile.copyTo(dst, overwrite = true)
      return null
    }
  }

  private fun stitchAndEncodeAudioToM4a(session: ExportSession): Double {
    val targetSampleRate = 44100
    val targetChannels = 2
    val aacFormat = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, targetSampleRate, targetChannels).apply {
      setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
      setInteger(MediaFormat.KEY_BIT_RATE, 192_000)
      setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 65536)
    }

    val aacEncoder = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC)
    aacEncoder.configure(aacFormat, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
    aacEncoder.start()

    val tempMuxer = MediaMuxer(session.tempAudioFile.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
    var tempMuxerStarted = false
    var tempAudioTrackIdx = -1
    val encInfo = MediaCodec.BufferInfo()
    var totalPcmFramesWritten = 0L

    fun drainAacEncoder(endOfStream: Boolean) {
      val timeoutUs = if (endOfStream) 10_000L else 0L
      var emptyEosLoops = 0
      while (true) {
        val outIdx = aacEncoder.dequeueOutputBuffer(encInfo, timeoutUs)
        when {
          outIdx == MediaCodec.INFO_TRY_AGAIN_LATER -> {
            if (!endOfStream || ++emptyEosLoops > 300) break
          }
          outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
            emptyEosLoops = 0
            if (!tempMuxerStarted) {
              tempAudioTrackIdx = tempMuxer.addTrack(aacEncoder.outputFormat)
              tempMuxer.start()
              tempMuxerStarted = true
            }
          }
          outIdx >= 0 -> {
            emptyEosLoops = 0
            val outBuf = aacEncoder.getOutputBuffer(outIdx)
            if ((encInfo.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0) {
              encInfo.size = 0
            }
            if (encInfo.size > 0 && outBuf != null && tempMuxerStarted) {
              outBuf.position(encInfo.offset)
              outBuf.limit(encInfo.offset + encInfo.size)
              tempMuxer.writeSampleData(tempAudioTrackIdx, outBuf, encInfo)
            }
            val isEos = (encInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0
            aacEncoder.releaseOutputBuffer(outIdx, false)
            if (isEos) break
          }
        }
      }
    }

    val pcmStaging = ByteArray(4096) // 1024 stereo 16-bit frames
    var stagingBytes = 0

    fun queuePcmBytesToEncoder(bytes: ByteArray, length: Int) {
      var offset = 0
      while (offset < length && !session.cancelled.get()) {
        val inIdx = aacEncoder.dequeueInputBuffer(10_000L)
        if (inIdx >= 0) {
          val inBuf = aacEncoder.getInputBuffer(inIdx) ?: continue
          inBuf.clear()
          val chunk = minOf(inBuf.remaining(), length - offset)
          inBuf.put(bytes, offset, chunk)
          val framesInChunk = chunk / (targetChannels * 2)
          val ptsUs = (totalPcmFramesWritten * 1_000_000L) / targetSampleRate
          totalPcmFramesWritten += framesInChunk
          aacEncoder.queueInputBuffer(inIdx, 0, chunk, ptsUs, 0)
          offset += chunk
        }
        drainAacEncoder(false)
      }
    }

    fun pushOutputStereoSample(l: Short, r: Short) {
      pcmStaging[stagingBytes++] = (l.toInt() and 0xFF).toByte()
      pcmStaging[stagingBytes++] = ((l.toInt() shr 8) and 0xFF).toByte()
      pcmStaging[stagingBytes++] = (r.toInt() and 0xFF).toByte()
      pcmStaging[stagingBytes++] = ((r.toInt() shr 8) and 0xFF).toByte()
      if (stagingBytes >= pcmStaging.size) {
        queuePcmBytesToEncoder(pcmStaging, stagingBytes)
        stagingBytes = 0
      }
    }

    fun isRiffWave(file: File): Boolean {
      if (file.length() < 44) return false
      return try {
        FileInputStream(file).use { fis ->
          val hdr = ByteArray(12)
          if (fis.read(hdr) < 12) return false
          hdr[0] == 'R'.code.toByte() && hdr[1] == 'I'.code.toByte() && hdr[2] == 'F'.code.toByte() && hdr[3] == 'F'.code.toByte() &&
            hdr[8] == 'W'.code.toByte() && hdr[9] == 'A'.code.toByte() && hdr[10] == 'V'.code.toByte() && hdr[11] == 'E'.code.toByte()
        }
      } catch (_: Exception) { false }
    }

    fun feedRawWavTrack(file: File) {
      BufferedInputStream(FileInputStream(file), 65536).use { bis ->
        val riff = ByteArray(12)
        if (bis.read(riff) < 12) return
        var audioFormat = 1
        var inChannels = 2
        var inSampleRate = 44100
        var bitsPerSample = 16
        var dataSize = -1L

        val chHdr = ByteArray(8)
        while (true) {
          var readHdr = 0
          while (readHdr < 8) {
            val r = bis.read(chHdr, readHdr, 8 - readHdr)
            if (r <= 0) return
            readHdr += r
          }
          val chunkId = String(chHdr, 0, 4, Charsets.US_ASCII)
          val chunkSize = ((chHdr[4].toInt() and 0xFF) or
            ((chHdr[5].toInt() and 0xFF) shl 8) or
            ((chHdr[6].toInt() and 0xFF) shl 16) or
            ((chHdr[7].toInt() and 0xFF) shl 24)).toLong() and 0xFFFFFFFFL

          if (chunkId == "fmt ") {
            val fmtBuf = ByteArray(chunkSize.toInt().coerceAtLeast(16))
            var got = 0
            while (got < chunkSize.toInt()) {
              val r = bis.read(fmtBuf, got, chunkSize.toInt() - got)
              if (r <= 0) break
              got += r
            }
            val bb = ByteBuffer.wrap(fmtBuf).order(ByteOrder.LITTLE_ENDIAN)
            audioFormat = bb.short.toInt() and 0xFFFF
            inChannels = (bb.short.toInt() and 0xFFFF).coerceAtLeast(1)
            inSampleRate = bb.int.coerceAtLeast(8000)
            bb.int // byteRate
            bb.short // blockAlign
            bitsPerSample = bb.short.toInt() and 0xFFFF
            if ((chunkSize and 1L) == 1L) bis.read()
          } else if (chunkId == "data") {
            dataSize = chunkSize
            break
          } else {
            var toSkip = chunkSize + (chunkSize and 1L)
            while (toSkip > 0) {
              val sk = bis.skip(toSkip)
              if (sk <= 0) {
                if (bis.read() < 0) return
                toSkip--
              } else toSkip -= sk
            }
          }
        }
        if (dataSize <= 0) return

        val vol = session.volume
        val isFloat = (audioFormat == 3 && bitsPerSample == 32)
        val bytesPerSample = if (isFloat) 4 else (bitsPerSample / 8).coerceAtLeast(2)
        val frameAlign = bytesPerSample * inChannels
        val ioBuf = ByteArray(frameAlign * 2048)
        var remaining = dataSize

        while (remaining > 0 && !session.cancelled.get()) {
          val maxRead = minOf(ioBuf.size.toLong(), remaining).toInt()
          val alignedMax = (maxRead / frameAlign) * frameAlign
          if (alignedMax <= 0) break
          var got = 0
          while (got < alignedMax) {
            val r = bis.read(ioBuf, got, alignedMax - got)
            if (r <= 0) break
            got += r
          }
          if (got < frameAlign) break
          remaining -= got

          if (!isFloat && bitsPerSample == 16 && inChannels == 2 && inSampleRate == targetSampleRate && vol == 1.0f) {
            if (stagingBytes > 0) {
              queuePcmBytesToEncoder(pcmStaging, stagingBytes)
              stagingBytes = 0
            }
            val alignedGot = (got / 4) * 4
            queuePcmBytesToEncoder(ioBuf, alignedGot)
          } else {
            val inFrames = got / frameAlign
            val bb = ByteBuffer.wrap(ioBuf, 0, inFrames * frameAlign).order(ByteOrder.LITTLE_ENDIAN)
            val leftArr = FloatArray(inFrames)
            val rightArr = FloatArray(inFrames)
            for (f in 0 until inFrames) {
              val lS = if (isFloat) bb.float * 32767f else bb.short.toFloat()
              var rS = lS
              if (inChannels >= 2) {
                rS = if (isFloat) bb.float * 32767f else bb.short.toFloat()
                for (ex in 2 until inChannels) if (isFloat) bb.float else bb.short
              }
              leftArr[f] = lS
              rightArr[f] = rS
            }
            if (inSampleRate == targetSampleRate) {
              for (f in 0 until inFrames) {
                pushOutputStereoSample(
                  (leftArr[f] * vol).toInt().coerceIn(-32768, 32767).toShort(),
                  (rightArr[f] * vol).toInt().coerceIn(-32768, 32767).toShort()
                )
              }
            } else {
              val outFrames = ((inFrames.toDouble() * targetSampleRate) / inSampleRate).toInt().coerceAtLeast(1)
              val step = inSampleRate.toDouble() / targetSampleRate
              for (of in 0 until outFrames) {
                val pos = of * step
                val i0 = pos.toInt().coerceIn(0, inFrames - 1)
                val i1 = (i0 + 1).coerceIn(0, inFrames - 1)
                val frac = (pos - i0).toFloat()
                pushOutputStereoSample(
                  ((leftArr[i0] + (leftArr[i1] - leftArr[i0]) * frac) * vol).toInt().coerceIn(-32768, 32767).toShort(),
                  ((rightArr[i0] + (rightArr[i1] - rightArr[i0]) * frac) * vol).toInt().coerceIn(-32768, 32767).toShort()
                )
              }
            }
          }
        }
      }
    }

    try {
      val totalTracks = session.trackFiles.size
      for ((trackIdx, trackFile) in session.trackFiles.withIndex()) {
        if (session.cancelled.get()) break
        session.audioProgressPct = ((trackIdx * 100) / totalTracks).coerceIn(0, 99)

        if (isRiffWave(trackFile)) {
          feedRawWavTrack(trackFile)
          continue
        }

        val extractor = MediaExtractor()
        var decoder: MediaCodec? = null
        try {
          extractor.setDataSource(trackFile.absolutePath)
          var audioTrack = -1
          var trackFormat: MediaFormat? = null
          for (i in 0 until extractor.trackCount) {
            val fmt = extractor.getTrackFormat(i)
            val mime = fmt.getString(MediaFormat.KEY_MIME) ?: ""
            if (mime.startsWith("audio/")) {
              audioTrack = i
              trackFormat = fmt
              break
            }
          }
          if (audioTrack < 0 || trackFormat == null) continue

          extractor.selectTrack(audioTrack)
          val mime = trackFormat.getString(MediaFormat.KEY_MIME) ?: continue
          var inSampleRate = if (trackFormat.containsKey(MediaFormat.KEY_SAMPLE_RATE)) trackFormat.getInteger(MediaFormat.KEY_SAMPLE_RATE) else 44100
          var inChannels = if (trackFormat.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) trackFormat.getInteger(MediaFormat.KEY_CHANNEL_COUNT) else 2
          var isFloatPcm = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N && trackFormat.containsKey(MediaFormat.KEY_PCM_ENCODING)) {
            trackFormat.getInteger(MediaFormat.KEY_PCM_ENCODING) == AudioFormat.ENCODING_PCM_FLOAT
          } else false

          decoder = MediaCodec.createDecoderByType(mime)
          decoder.configure(trackFormat, null, null, 0)
          decoder.start()

          val decInfo = MediaCodec.BufferInfo()
          var inputDone = false
          var outputDone = false

          while (!outputDone && !session.cancelled.get()) {
            if (!inputDone) {
              val inIdx = decoder.dequeueInputBuffer(10_000L)
              if (inIdx >= 0) {
                val inBuf = decoder.getInputBuffer(inIdx)
                if (inBuf != null) {
                  val sampleSize = extractor.readSampleData(inBuf, 0)
                  if (sampleSize < 0) {
                    decoder.queueInputBuffer(inIdx, 0, 0, 0L, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                    inputDone = true
                  } else {
                    val sampleTime = extractor.sampleTime.coerceAtLeast(0L)
                    decoder.queueInputBuffer(inIdx, 0, sampleSize, sampleTime, 0)
                    extractor.advance()
                  }
                }
              }
            }

            val outIdx = decoder.dequeueOutputBuffer(decInfo, 10_000L)
            when {
              outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                val newFmt = decoder.outputFormat
                if (newFmt.containsKey(MediaFormat.KEY_SAMPLE_RATE)) {
                  inSampleRate = newFmt.getInteger(MediaFormat.KEY_SAMPLE_RATE)
                }
                if (newFmt.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) {
                  inChannels = newFmt.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
                }
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N && newFmt.containsKey(MediaFormat.KEY_PCM_ENCODING)) {
                  isFloatPcm = newFmt.getInteger(MediaFormat.KEY_PCM_ENCODING) == AudioFormat.ENCODING_PCM_FLOAT
                }
              }
              outIdx >= 0 -> {
                val outBuf = decoder.getOutputBuffer(outIdx)
                if (outBuf != null && decInfo.size > 0) {
                  outBuf.position(decInfo.offset)
                  outBuf.limit(decInfo.offset + decInfo.size)
                  outBuf.order(ByteOrder.LITTLE_ENDIAN)

                  val bytesPerSample = if (isFloatPcm) 4 else 2
                  val safeCh = inChannels.coerceAtLeast(1)
                  val inFrames = decInfo.size / (bytesPerSample * safeCh)
                  if (inFrames > 0) {
                    val leftArr = FloatArray(inFrames)
                    val rightArr = FloatArray(inFrames)
                    for (f in 0 until inFrames) {
                      val lSample = if (isFloatPcm) {
                        outBuf.float * 32767f
                      } else {
                        outBuf.short.toFloat()
                      }
                      var rSample = lSample
                      if (safeCh >= 2) {
                        rSample = if (isFloatPcm) outBuf.float * 32767f else outBuf.short.toFloat()
                        for (extra in 2 until safeCh) {
                          if (isFloatPcm) outBuf.float else outBuf.short
                        }
                      }
                      leftArr[f] = lSample
                      rightArr[f] = rSample
                    }

                    val vol = session.volume
                    if (inSampleRate == targetSampleRate) {
                      for (f in 0 until inFrames) {
                        val l = (leftArr[f] * vol).toInt().coerceIn(-32768, 32767).toShort()
                        val r = (rightArr[f] * vol).toInt().coerceIn(-32768, 32767).toShort()
                        pushOutputStereoSample(l, r)
                      }
                    } else {
                      val outFrames = ((inFrames.toDouble() * targetSampleRate) / inSampleRate).toInt().coerceAtLeast(1)
                      val step = inSampleRate.toDouble() / targetSampleRate
                      for (of in 0 until outFrames) {
                        val pos = of * step
                        val i0 = pos.toInt().coerceIn(0, inFrames - 1)
                        val i1 = (i0 + 1).coerceIn(0, inFrames - 1)
                        val frac = (pos - i0).toFloat()
                        val lVal = (leftArr[i0] + (leftArr[i1] - leftArr[i0]) * frac) * vol
                        val rVal = (rightArr[i0] + (rightArr[i1] - rightArr[i0]) * frac) * vol
                        pushOutputStereoSample(
                          lVal.toInt().coerceIn(-32768, 32767).toShort(),
                          rVal.toInt().coerceIn(-32768, 32767).toShort()
                        )
                      }
                    }
                  }
                }
                val eos = (decInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0
                decoder.releaseOutputBuffer(outIdx, false)
                if (eos) outputDone = true
              }
            }
          }
        } finally {
          try { decoder?.stop() } catch (_: Exception) {}
          try { decoder?.release() } catch (_: Exception) {}
          try { extractor.release() } catch (_: Exception) {}
        }
      }

      if (!session.cancelled.get()) {
        if (stagingBytes > 0) {
          queuePcmBytesToEncoder(pcmStaging, stagingBytes)
          stagingBytes = 0
        }
        // Signal EOS to AAC encoder
        while (true) {
          val inIdx = aacEncoder.dequeueInputBuffer(10_000L)
          if (inIdx >= 0) {
            val ptsUs = (totalPcmFramesWritten * 1_000_000L) / targetSampleRate
            aacEncoder.queueInputBuffer(inIdx, 0, 0, ptsUs, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
            break
          }
          drainAacEncoder(false)
        }
        drainAacEncoder(true)
        session.audioProgressPct = 100
      }
    } finally {
      try { aacEncoder.stop() } catch (_: Exception) {}
      try { aacEncoder.release() } catch (_: Exception) {}
      try { if (tempMuxerStarted) tempMuxer.stop() } catch (_: Exception) {}
      try { tempMuxer.release() } catch (_: Exception) {}
    }

    return totalPcmFramesWritten.toDouble() / targetSampleRate.toDouble()
  }

  private fun chooseAvcEncoderAndColorFormat(): Pair<MediaCodec, Int> {
    val codecList = MediaCodecList(MediaCodecList.REGULAR_CODECS)
    var chosenName: String? = null
    var chosenColor = MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Flexible

    for (info in codecList.codecInfos) {
      if (!info.isEncoder) continue
      if (!info.supportedTypes.any { it.equals(MediaFormat.MIMETYPE_VIDEO_AVC, ignoreCase = true) }) continue
      val caps = try { info.getCapabilitiesForType(MediaFormat.MIMETYPE_VIDEO_AVC) } catch (_: Exception) { continue }
      val formats = caps.colorFormats.toSet()
      val candidateColor = when {
        formats.contains(MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Flexible) ->
          MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Flexible
        formats.contains(MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420SemiPlanar) ->
          MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420SemiPlanar
        formats.contains(MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Planar) ->
          MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Planar
        else -> null
      }
      if (candidateColor != null) {
        chosenName = info.name
        chosenColor = candidateColor
        // Prefer hardware encoders over c2.android / OMX.google if available
        if (!info.name.startsWith("OMX.google", ignoreCase = true) && !info.name.startsWith("c2.android", ignoreCase = true)) {
          break
        }
      }
    }

    val codec = if (chosenName != null) {
      MediaCodec.createByCodecName(chosenName)
    } else {
      MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
    }
    return codec to chosenColor
  }

  private fun initVideoEncoderAndMuxer(session: ExportSession) {
    val (encoder, colorFmt) = chooseAvcEncoderAndColorFormat()
    val dur = session.exactDurationSec
    val adaptiveBitrate = when {
      dur <= 180.0 -> 2_600_000
      dur <= 480.0 -> 1_800_000
      dur <= 900.0 -> 1_300_000
      else -> 1_000_000
    }
    val iFrameInterval = if (dur > 480.0) 2 else 1
    val fmt = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, session.width, session.height).apply {
      setInteger(MediaFormat.KEY_COLOR_FORMAT, colorFmt)
      setInteger(MediaFormat.KEY_BIT_RATE, adaptiveBitrate)
      setInteger(MediaFormat.KEY_FRAME_RATE, session.fps)
      setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, iFrameInterval)
    }
    encoder.configure(fmt, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
    encoder.start()

    session.videoEncoder = encoder
    session.videoColorFormat = colorFmt
    session.finalMuxer = MediaMuxer(session.outFile.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)

    if (session.hasAudio && session.tempAudioFile.exists()) {
      val extractor = MediaExtractor()
      extractor.setDataSource(session.tempAudioFile.absolutePath)
      if (extractor.trackCount > 0) {
        extractor.selectTrack(0)
        session.audioExtractor = extractor
        session.hasMoreAudio = true
      } else {
        extractor.release()
        session.hasAudio = false
      }
    }
  }

  private fun decodeJpegToYuvFrame(w: Int, h: Int, jpegBytes: ByteArray): YuvFrame? {
    val bmp = BitmapFactory.decodeByteArray(jpegBytes, 0, jpegBytes.size) ?: return null
    val scaledBmp = if (bmp.width != w || bmp.height != h) {
      Bitmap.createScaledBitmap(bmp, w, h, true).also { bmp.recycle() }
    } else {
      bmp
    }
    val argb = IntArray(w * h)
    scaledBmp.getPixels(argb, 0, w, 0, 0, w, h)
    scaledBmp.recycle()

    val yBytes = ByteArray(w * h)
    val uvW = w shr 1
    val uvH = h shr 1
    val uBytes = ByteArray(uvW * uvH)
    val vBytes = ByteArray(uvW * uvH)

    var yIdx = 0
    var uvIdx = 0
    var pIdx = 0
    for (j in 0 until h) {
      val evenRow = (j and 1) == 0
      for (i in 0 until w) {
        val c = argb[pIdx++]
        val r = (c shr 16) and 0xFF
        val g = (c shr 8) and 0xFF
        val b = c and 0xFF
        yBytes[yIdx++] = (((66 * r + 129 * g + 25 * b + 128) shr 8) + 16).coerceIn(0, 255).toByte()
        if (evenRow && (i and 1) == 0) {
          uBytes[uvIdx] = (((-38 * r - 74 * g + 112 * b + 128) shr 8) + 128).coerceIn(0, 255).toByte()
          vBytes[uvIdx] = (((112 * r - 94 * g - 18 * b + 128) shr 8) + 128).coerceIn(0, 255).toByte()
          uvIdx++
        }
      }
    }
    return YuvFrame(w, h, yBytes, uBytes, vBytes)
  }

  private fun encodeYuvFrame(session: ExportSession, frameIdx: Int, yuv: YuvFrame) {
    val encoder = session.videoEncoder ?: return
    val w = yuv.width
    val h = yuv.height
    val ptsUs = (frameIdx.toLong() * 1_000_000L) / session.fps.toLong()
    session.lastFramePtsUs = ptsUs

    var queued = false
    while (!queued && !session.cancelled.get()) {
      val inIdx = encoder.dequeueInputBuffer(10_000L)
      if (inIdx >= 0) {
        val img = try { encoder.getInputImage(inIdx) } catch (_: Exception) { null }
        if (img != null) {
          fillImageFromYuv(img, yuv)
          img.close()
          encoder.queueInputBuffer(inIdx, 0, (w * h * 3) / 2, ptsUs, 0)
        } else {
          val inBuf = encoder.getInputBuffer(inIdx)
          if (inBuf != null) {
            val size = fillBufferFromYuv(inBuf, yuv, session.videoColorFormat)
            encoder.queueInputBuffer(inIdx, 0, size, ptsUs, 0)
          }
        }
        queued = true
      }
      drainVideoEncoder(session, false)
    }
  }

  private fun fillImageFromYuv(image: android.media.Image, yuv: YuvFrame) {
    val w = yuv.width
    val h = yuv.height
    val planes = image.planes

    // Y plane bulk copy
    val yPlane = planes[0]
    val yBuf = yPlane.buffer
    val yRowStride = yPlane.rowStride
    val yPixStride = yPlane.pixelStride
    if (yPixStride == 1) {
      if (yRowStride == w) {
        yBuf.position(0)
        yBuf.put(yuv.yBytes, 0, w * h)
      } else {
        var srcOff = 0
        for (j in 0 until h) {
          yBuf.position(j * yRowStride)
          yBuf.put(yuv.yBytes, srcOff, w)
          srcOff += w
        }
      }
    } else {
      var srcOff = 0
      for (j in 0 until h) {
        val rowBase = j * yRowStride
        for (i in 0 until w) {
          yBuf.put(rowBase + i * yPixStride, yuv.yBytes[srcOff++])
        }
      }
    }

    // U & V planes bulk copy
    val uvW = w shr 1
    val uvH = h shr 1
    val uPlane = planes[1]
    val vPlane = planes[2]
    val uBuf = uPlane.buffer
    val vBuf = vPlane.buffer
    val uRowStride = uPlane.rowStride
    val uPixStride = uPlane.pixelStride
    val vRowStride = vPlane.rowStride
    val vPixStride = vPlane.pixelStride

    if (uPixStride == 1 && vPixStride == 1) {
      if (uRowStride == uvW && vRowStride == uvW) {
        uBuf.position(0)
        uBuf.put(yuv.uBytes, 0, uvW * uvH)
        vBuf.position(0)
        vBuf.put(yuv.vBytes, 0, uvW * uvH)
      } else {
        var uvOff = 0
        for (j in 0 until uvH) {
          uBuf.position(j * uRowStride)
          uBuf.put(yuv.uBytes, uvOff, uvW)
          vBuf.position(j * vRowStride)
          vBuf.put(yuv.vBytes, uvOff, uvW)
          uvOff += uvW
        }
      }
    } else {
      var uvOff = 0
      for (j in 0 until uvH) {
        val uRowBase = j * uRowStride
        val vRowBase = j * vRowStride
        for (i in 0 until uvW) {
          uBuf.put(uRowBase + i * uPixStride, yuv.uBytes[uvOff])
          vBuf.put(vRowBase + i * vPixStride, yuv.vBytes[uvOff])
          uvOff++
        }
      }
    }
  }

  private fun fillBufferFromYuv(buf: ByteBuffer, yuv: YuvFrame, colorFormat: Int): Int {
    buf.clear()
    val ySize = yuv.yBytes.size
    val uvSize = yuv.uBytes.size
    buf.put(yuv.yBytes, 0, ySize)
    if (colorFormat == MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420SemiPlanar) {
      val interleaved = ByteArray(uvSize * 2)
      var out = 0
      for (i in 0 until uvSize) {
        interleaved[out++] = yuv.uBytes[i]
        interleaved[out++] = yuv.vBytes[i]
      }
      buf.put(interleaved)
    } else {
      buf.put(yuv.uBytes, 0, uvSize)
      buf.put(yuv.vBytes, 0, uvSize)
    }
    return ySize + uvSize * 2
  }

  private fun drainVideoEncoder(session: ExportSession, endOfStream: Boolean) {
    val encoder = session.videoEncoder ?: return
    val muxer = session.finalMuxer ?: return
    val info = MediaCodec.BufferInfo()
    val timeoutUs = if (endOfStream) 10_000L else 0L

    var emptyEosLoops = 0
    while (true) {
      val outIdx = encoder.dequeueOutputBuffer(info, timeoutUs)
      when {
        outIdx == MediaCodec.INFO_TRY_AGAIN_LATER -> {
          if (!endOfStream || ++emptyEosLoops > 300) break
        }
        outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
          emptyEosLoops = 0
          if (!session.muxerStarted) {
            session.videoTrackIndex = muxer.addTrack(encoder.outputFormat)
            val ext = session.audioExtractor
            if (session.hasAudio && ext != null && ext.trackCount > 0) {
              session.audioTrackIndex = muxer.addTrack(ext.getTrackFormat(0))
            }
            muxer.start()
            session.muxerStarted = true
          }
        }
        outIdx >= 0 -> {
          emptyEosLoops = 0
          val outBuf = encoder.getOutputBuffer(outIdx)
          if ((info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0) {
            info.size = 0
          }
          if (info.size > 0 && outBuf != null && session.muxerStarted && session.videoTrackIndex >= 0) {
            outBuf.position(info.offset)
            outBuf.limit(info.offset + info.size)
            muxer.writeSampleData(session.videoTrackIndex, outBuf, info)
            interleaveAudioUpTo(session, info.presentationTimeUs)
          }
          val isEos = (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0
          encoder.releaseOutputBuffer(outIdx, false)
          if (isEos) break
        }
      }
    }
  }

  private fun interleaveAudioUpTo(session: ExportSession, targetPtsUs: Long) {
    if (!session.hasAudio || !session.hasMoreAudio || session.audioTrackIndex < 0) return
    val ext = session.audioExtractor ?: return
    val muxer = session.finalMuxer ?: return
    while (session.hasMoreAudio) {
      val sampleTime = ext.sampleTime
      if (sampleTime < 0 || sampleTime > targetPtsUs) break
      session.audioReadBuf.clear()
      val sz = ext.readSampleData(session.audioReadBuf, 0)
      if (sz < 0) {
        session.hasMoreAudio = false
        break
      }
      session.audioReadBuf.limit(sz)
      session.audioCopyInfo.set(0, sz, sampleTime, ext.sampleFlags)
      muxer.writeSampleData(session.audioTrackIndex, session.audioReadBuf, session.audioCopyInfo)
      if (!ext.advance()) {
        session.hasMoreAudio = false
      }
    }
  }

  private fun finalizeVideoAndAudioMux(session: ExportSession) {
    val encoder = session.videoEncoder ?: return
    val endPtsUs = session.lastFramePtsUs + (1_000_000L / session.fps.toLong())
    while (!session.cancelled.get()) {
      val inIdx = encoder.dequeueInputBuffer(10_000L)
      if (inIdx >= 0) {
        encoder.queueInputBuffer(inIdx, 0, 0, endPtsUs, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
        break
      }
      drainVideoEncoder(session, false)
    }
    drainVideoEncoder(session, true)
    interleaveAudioUpTo(session, Long.MAX_VALUE)
  }

  private fun cleanupSessionCodecsOnly(session: ExportSession) {
    session.pendingFrames.clear()
    try { session.prepExecutor.shutdownNow() } catch (_: Exception) {}
    try { session.videoEncoder?.stop() } catch (_: Exception) {}
    try { session.videoEncoder?.release() } catch (_: Exception) {}
    session.videoEncoder = null
    try { if (session.muxerStarted) session.finalMuxer?.stop() } catch (_: Exception) {}
    try { session.finalMuxer?.release() } catch (_: Exception) {}
    session.finalMuxer = null
    session.muxerStarted = false
    try { session.audioExtractor?.release() } catch (_: Exception) {}
    session.audioExtractor = null
  }

  private fun cleanupSessionFiles(session: ExportSession, deleteOut: Boolean) {
    session.tempAudioFile.delete()
    if (deleteOut) session.outFile.delete()
  }

  private fun cleanupSession(session: ExportSession, deleteOut: Boolean) {
    cleanupSessionCodecsOnly(session)
    cleanupSessionFiles(session, deleteOut)
  }
}
