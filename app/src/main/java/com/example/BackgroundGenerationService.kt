package com.example

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.Uri
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

object BackgroundGenerationCoordinator {
  const val ACTION_START_VIDEO = "com.example.action.START_VIDEO"
  const val ACTION_UPDATE_VIDEO = "com.example.action.UPDATE_VIDEO"
  const val ACTION_FINISH_VIDEO = "com.example.action.FINISH_VIDEO"
  const val ACTION_CANCEL_VIDEO = "com.example.action.CANCEL_VIDEO"
  const val ACTION_START_MUSIC = "com.example.action.START_MUSIC"
  const val ACTION_CANCEL_MUSIC = "com.example.action.CANCEL_MUSIC"

  const val EXTRA_EXPORT_ID = "export_id"
  const val EXTRA_TITLE = "title"
  const val EXTRA_KIND = "kind"
  const val EXTRA_PCT = "pct"
  const val EXTRA_STATUS = "status"
  const val EXTRA_SUCCESS = "success"
  const val EXTRA_FILENAME = "filename"
  const val EXTRA_TASK_ID = "task_id"

  data class VideoTaskState(
    val id: String,
    val title: String,
    val kind: String,
    @Volatile var pct: Int = 0,
    @Volatile var statusText: String = "Menyiapkan render MP4...",
    val cancelled: AtomicBoolean = AtomicBoolean(false),
    val startedAtMs: Long = System.currentTimeMillis(),
  )

  data class MusicTaskState(
    val taskId: String,
    val pollBase: String,
    val apiKey: String,
    val provider: String,
    val title: String,
    val style: String,
    val lyrics: String,
    val trackType: String,
    val model: String,
    val workspace: String,
    @Volatile var status: String = "PENDING", // PENDING | RUNNING | SUCCESS | ERROR | CANCELLED
    @Volatile var pct: Int = 22,
    @Volatile var logText: String = "Memantau render audio di latar belakang...",
    @Volatile var readyClipsJson: String = "[]",
    @Volatile var errorMsg: String = "",
    @Volatile var isCreditError: Boolean = false,
    val cancelled: AtomicBoolean = AtomicBoolean(false),
    val startedAtMs: Long = System.currentTimeMillis(),
  )

  val stateFileLock = Any()
  val completedQueueLock = Any()

  val activeVideoTasks = ConcurrentHashMap<String, VideoTaskState>()
  val cancelledVideoIds = ConcurrentHashMap<String, Boolean>()
  val activeMusicTasks = ConcurrentHashMap<String, MusicTaskState>()
  val finishedMusicTasks = ConcurrentHashMap<String, MusicTaskState>()
  private val cancelCallbacks = ConcurrentHashMap<String, () -> Unit>()

  fun registerCancelCallback(exportId: String, onCancel: () -> Unit) {
    cancelCallbacks[exportId] = onCancel
  }

  fun unregisterCancelCallback(exportId: String) {
    cancelCallbacks.remove(exportId)
  }

  fun isVideoCancelled(exportId: String): Boolean {
    if (cancelledVideoIds[exportId] == true) return true
    return activeVideoTasks[exportId]?.cancelled?.get() == true
  }

  fun requestVideoCancel(exportId: String) {
    cancelledVideoIds[exportId] = true
    activeVideoTasks[exportId]?.cancelled?.set(true)
    cancelCallbacks[exportId]?.invoke()
  }

  fun requestAllVideoCancel() {
    activeVideoTasks.keys.forEach { requestVideoCancel(it) }
  }

  fun getMusicTaskStatusJson(taskId: String): String {
    val task = activeMusicTasks[taskId] ?: finishedMusicTasks[taskId]
      ?: return JSONObject().apply {
        put("found", false)
      }.toString()
    return JSONObject().apply {
      put("found", true)
      put("taskId", task.taskId)
      put("title", task.title)
      put("style", task.style)
      put("lyrics", task.lyrics)
      put("trackType", task.trackType)
      put("model", task.model)
      put("workspace", task.workspace)
      put("apiBase", task.pollBase)
      put("provider", task.provider)
      put("status", task.status)
      put("pct", task.pct)
      put("logText", task.logText)
      put("readyClips", JSONArray(task.readyClipsJson))
      put("errorMsg", task.errorMsg)
      put("isCreditError", task.isCreditError)
    }.toString()
  }

  fun getActiveMusicTasksJson(): String {
    val arr = JSONArray()
    for (task in activeMusicTasks.values) {
      arr.put(JSONObject(getMusicTaskStatusJson(task.taskId)))
    }
    return arr.toString()
  }

  fun saveStateBackupSafely(context: Context, json: String) {
    synchronized(stateFileLock) {
      try {
        val tmp = File(context.filesDir, "kangbas_state_backup.tmp")
        val dst = File(context.filesDir, "kangbas_state_backup.json")
        tmp.writeText(json, Charsets.UTF_8)
        if (!tmp.renameTo(dst)) {
          dst.writeText(json, Charsets.UTF_8)
          tmp.delete()
        }
      } catch (_: Exception) {}
    }
  }

  fun loadStateBackupSafely(context: Context): String {
    synchronized(stateFileLock) {
      return try {
        val dst = File(context.filesDir, "kangbas_state_backup.json")
        if (dst.exists()) dst.readText(Charsets.UTF_8) else ""
      } catch (_: Exception) {
        ""
      }
    }
  }

  fun upsertMusicClipsIntoStateBackup(context: Context, state: MusicTaskState, clips: JSONArray) {
    if (clips.length() == 0) return
    synchronized(stateFileLock) {
      try {
        val dst = File(context.filesDir, "kangbas_state_backup.json")
        val root = if (dst.exists()) {
          val txt = dst.readText(Charsets.UTF_8)
          if (txt.isNotBlank()) JSONObject(txt) else JSONObject()
        } else {
          JSONObject()
        }
        val libTracks = root.optJSONArray("libTracks") ?: JSONArray()
        val now = System.currentTimeMillis()
        for (i in 0 until clips.length()) {
          val clip = clips.optJSONObject(i) ?: continue
          val audioUrl = clip.optString("audioUrl").ifBlank { clip.optString("streamAudioUrl") }
          if (audioUrl.isBlank()) continue
          val clipId = clip.optString("id").ifBlank { "${now}_$i" }
          val cleanTitle = clip.optString("title").ifBlank { state.title }.ifBlank { "Karya Kangbas" }
          val finalStyle = clip.optString("tags").ifBlank { state.style }
          val finalLyrics = clip.optString("prompt").ifBlank { state.lyrics }

          var existingIdx = -1
          for (j in 0 until libTracks.length()) {
            if (libTracks.optJSONObject(j)?.optString("clipId") == clipId) {
              existingIdx = j
              break
            }
          }
          val rec = if (existingIdx >= 0) libTracks.getJSONObject(existingIdx) else JSONObject()
          rec.put("id", rec.optString("id").ifBlank { "lib_$clipId" })
          rec.put("clipId", clipId)
          rec.put("workspace", rec.optString("workspace").ifBlank { state.workspace.ifBlank { "My Workspace" } })
          rec.put("title", cleanTitle)
          if (finalStyle.isNotBlank()) rec.put("style", finalStyle)
          if (finalLyrics.isNotBlank()) rec.put("lyrics", finalLyrics)
          rec.put("type", state.trackType.ifBlank { "VOKAL" })
          rec.put("sourceTag", "LOKAL")
          rec.put("status", "SUCCESS")
          rec.put("audioUrl", audioUrl)
          val img = clip.optString("imageUrl")
          if (img.isNotBlank()) rec.put("imageUrl", img)
          rec.put("duration", clip.optDouble("duration", rec.optDouble("duration", 0.0)))
          if (!rec.has("createdAt")) rec.put("createdAt", now - i)
          if (!rec.has("liked")) rec.put("liked", false)
          if (!rec.has("mastered")) rec.put("mastered", false)
          if (!rec.has("isLocalBlob")) rec.put("isLocalBlob", false)
          if (!rec.has("hasCachedAudio")) rec.put("hasCachedAudio", false)
          rec.put("taskId", state.taskId)
          rec.put("apiBase", state.pollBase)
          rec.put("provider", state.provider)

          if (existingIdx < 0) {
            val updated = JSONArray()
            updated.put(rec)
            for (j in 0 until libTracks.length()) updated.put(libTracks.get(j))
            while (libTracks.length() > 0) libTracks.remove(0)
            for (j in 0 until updated.length()) libTracks.put(updated.get(j))
          }
        }
        root.put("version", 2)
        root.put("savedAt", System.currentTimeMillis())
        root.put("libTracks", libTracks)
        val tmp = File(context.filesDir, "kangbas_state_backup.tmp")
        tmp.writeText(root.toString(), Charsets.UTF_8)
        if (!tmp.renameTo(dst)) {
          dst.writeText(root.toString(), Charsets.UTF_8)
          tmp.delete()
        }
      } catch (_: Exception) {}
    }
  }

  fun enqueueCompletedMusicResult(context: Context, state: MusicTaskState, clips: JSONArray) {
    synchronized(completedQueueLock) {
      try {
        val f = File(context.filesDir, "bg_completed_music.json")
        val arr = if (f.exists()) {
          val txt = f.readText(Charsets.UTF_8)
          if (txt.isNotBlank()) JSONArray(txt) else JSONArray()
        } else {
          JSONArray()
        }
        val batch = JSONObject().apply {
          put("taskId", state.taskId)
          put("clips", clips)
          put("meta", JSONObject().apply {
            put("title", state.title)
            put("style", state.style)
            put("lyrics", state.lyrics)
            put("type", state.trackType)
            put("model", state.model)
            put("taskId", state.taskId)
            put("apiBase", state.pollBase)
            put("provider", state.provider)
            put("workspace", state.workspace)
          })
          put("completedAt", System.currentTimeMillis())
        }
        // Replace if same taskId already queued
        val next = JSONArray()
        for (i in 0 until arr.length()) {
          val item = arr.optJSONObject(i) ?: continue
          if (item.optString("taskId") != state.taskId) next.put(item)
        }
        next.put(batch)
        f.writeText(next.toString(), Charsets.UTF_8)
      } catch (_: Exception) {}
    }
  }

  fun consumeCompletedMusicResults(context: Context): String {
    synchronized(completedQueueLock) {
      return try {
        val f = File(context.filesDir, "bg_completed_music.json")
        if (!f.exists()) return "[]"
        val txt = f.readText(Charsets.UTF_8)
        f.delete()
        txt.ifBlank { "[]" }
      } catch (_: Exception) {
        "[]"
      }
    }
  }

  fun recordCompletedVideo(
    context: Context,
    id: String,
    type: String,
    title: String,
    filename: String,
    nativePath: String,
    durationSec: Double,
    sizeBytes: Long,
  ) {
    val rec = JSONObject().apply {
      put("id", id)
      put("type", type)
      put("title", title)
      put("mimeType", "video/mp4")
      put("filename", filename)
      put("duration", durationSec)
      put("createdAt", System.currentTimeMillis())
      put("nativePath", nativePath)
      put("fileSize", sizeBytes)
    }
    synchronized(completedQueueLock) {
      try {
        val f = File(context.filesDir, "bg_completed_videos.json")
        val arr = if (f.exists()) {
          val txt = f.readText(Charsets.UTF_8)
          if (txt.isNotBlank()) JSONArray(txt) else JSONArray()
        } else {
          JSONArray()
        }
        arr.put(rec)
        f.writeText(arr.toString(), Charsets.UTF_8)
      } catch (_: Exception) {}
    }
    synchronized(stateFileLock) {
      try {
        val dst = File(context.filesDir, "kangbas_state_backup.json")
        val root = if (dst.exists()) {
          val txt = dst.readText(Charsets.UTF_8)
          if (txt.isNotBlank()) JSONObject(txt) else JSONObject()
        } else {
          JSONObject()
        }
        val hist = root.optJSONArray("genVideoHistory") ?: JSONArray()
        val updated = JSONArray()
        updated.put(rec)
        for (i in 0 until hist.length()) {
          val item = hist.optJSONObject(i) ?: continue
          if (item.optString("filename") != filename) updated.put(item)
        }
        root.put("version", 2)
        root.put("savedAt", System.currentTimeMillis())
        root.put("genVideoHistory", updated)
        val tmp = File(context.filesDir, "kangbas_state_backup.tmp")
        tmp.writeText(root.toString(), Charsets.UTF_8)
        if (!tmp.renameTo(dst)) {
          dst.writeText(root.toString(), Charsets.UTF_8)
          tmp.delete()
        }
      } catch (_: Exception) {}
    }
  }

  fun consumeCompletedVideos(context: Context): String {
    synchronized(completedQueueLock) {
      return try {
        val f = File(context.filesDir, "bg_completed_videos.json")
        if (!f.exists()) return "[]"
        val txt = f.readText(Charsets.UTF_8)
        f.delete()
        txt.ifBlank { "[]" }
      } catch (_: Exception) {
        "[]"
      }
    }
  }
}

class BackgroundGenerationService : Service() {

  companion object {
    private const val CHANNEL_PROGRESS = "kangbas_bg_progress"
    private const val CHANNEL_DONE = "kangbas_bg_done"
    private const val NOTIF_ID_PROGRESS = 2001
    private val doneNotifSeq = AtomicInteger(2100)

    fun startVideoTask(context: Context, exportId: String, title: String, kind: String) {
      BackgroundGenerationCoordinator.cancelledVideoIds.remove(exportId)
      BackgroundGenerationCoordinator.activeVideoTasks[exportId] =
        BackgroundGenerationCoordinator.VideoTaskState(
          id = exportId,
          title = title.ifBlank { if (kind == "ngaji") "Video Ngaji" else "Video Animasi" },
          kind = kind,
          pct = 1,
          statusText = "Menyiapkan render MP4 di latar belakang...",
        )
      val intent = Intent(context, BackgroundGenerationService::class.java).apply {
        action = BackgroundGenerationCoordinator.ACTION_START_VIDEO
        putExtra(BackgroundGenerationCoordinator.EXTRA_EXPORT_ID, exportId)
        putExtra(BackgroundGenerationCoordinator.EXTRA_TITLE, title)
        putExtra(BackgroundGenerationCoordinator.EXTRA_KIND, kind)
      }
      startServiceCompat(context, intent)
    }

    fun updateVideoTask(context: Context, exportId: String, pct: Int, statusText: String) {
      val task = BackgroundGenerationCoordinator.activeVideoTasks[exportId] ?: return
      task.pct = pct.coerceIn(0, 100)
      if (statusText.isNotBlank()) task.statusText = statusText
      val intent = Intent(context, BackgroundGenerationService::class.java).apply {
        action = BackgroundGenerationCoordinator.ACTION_UPDATE_VIDEO
        putExtra(BackgroundGenerationCoordinator.EXTRA_EXPORT_ID, exportId)
      }
      try {
        context.startService(intent)
      } catch (_: Exception) {
        startServiceCompat(context, intent)
      }
    }

    fun finishVideoTask(
      context: Context,
      exportId: String,
      success: Boolean,
      title: String,
      filename: String,
      message: String,
    ) {
      BackgroundGenerationCoordinator.activeVideoTasks.remove(exportId)
      BackgroundGenerationCoordinator.cancelledVideoIds.remove(exportId)
      val intent = Intent(context, BackgroundGenerationService::class.java).apply {
        action = BackgroundGenerationCoordinator.ACTION_FINISH_VIDEO
        putExtra(BackgroundGenerationCoordinator.EXTRA_EXPORT_ID, exportId)
        putExtra(BackgroundGenerationCoordinator.EXTRA_SUCCESS, success)
        putExtra(BackgroundGenerationCoordinator.EXTRA_TITLE, title)
        putExtra(BackgroundGenerationCoordinator.EXTRA_FILENAME, filename)
        putExtra(BackgroundGenerationCoordinator.EXTRA_STATUS, message)
      }
      try {
        context.startService(intent)
      } catch (_: Exception) {}
    }

    fun startMusicTask(context: Context, payloadJson: String): Boolean {
      return try {
        val obj = JSONObject(payloadJson)
        val taskId = obj.optString("taskId").trim()
        val pollBase = obj.optString("pollBase").trim()
        val apiKey = obj.optString("apiKey").trim()
        if (taskId.isBlank() || pollBase.isBlank() || apiKey.isBlank()) return false

        val state = BackgroundGenerationCoordinator.MusicTaskState(
          taskId = taskId,
          pollBase = pollBase,
          apiKey = apiKey,
          provider = obj.optString("provider", "kie"),
          title = obj.optString("title", "Karya Kangbas"),
          style = obj.optString("style", ""),
          lyrics = obj.optString("lyrics", ""),
          trackType = obj.optString("trackType", "VOKAL"),
          model = obj.optString("model", "V5"),
          workspace = obj.optString("workspace", "My Workspace"),
          status = "RUNNING",
          pct = 22,
          logText = "Memantau render audio berkecepatan tinggi di latar belakang...",
        )
        BackgroundGenerationCoordinator.finishedMusicTasks.remove(taskId)
        BackgroundGenerationCoordinator.activeMusicTasks[taskId] = state

        val intent = Intent(context, BackgroundGenerationService::class.java).apply {
          action = BackgroundGenerationCoordinator.ACTION_START_MUSIC
          putExtra(BackgroundGenerationCoordinator.EXTRA_TASK_ID, taskId)
        }
        startServiceCompat(context, intent)
        true
      } catch (_: Exception) {
        false
      }
    }

    fun cancelMusicTask(context: Context, taskId: String) {
      BackgroundGenerationCoordinator.activeMusicTasks[taskId]?.let {
        it.cancelled.set(true)
        it.status = "CANCELLED"
      }
      val intent = Intent(context, BackgroundGenerationService::class.java).apply {
        action = BackgroundGenerationCoordinator.ACTION_CANCEL_MUSIC
        putExtra(BackgroundGenerationCoordinator.EXTRA_TASK_ID, taskId)
      }
      try {
        context.startService(intent)
      } catch (_: Exception) {}
    }

    private fun startServiceCompat(context: Context, intent: Intent) {
      try {
        ContextCompat.startForegroundService(context, intent)
      } catch (_: Exception) {
        try {
          context.startService(intent)
        } catch (_: Exception) {}
      }
    }
  }

  private val musicExecutor = Executors.newCachedThreadPool()
  private var wakeLock: PowerManager.WakeLock? = null
  private var isForegroundStarted = false
  private var lastNotifUpdateMs = 0L
  private var lastNotifPct = -1

  override fun onCreate() {
    super.onCreate()
    ensureNotificationChannels()
    acquireWakeLock()
  }

  override fun onBind(intent: Intent?): IBinder? = null

  override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
    val action = intent?.action.orEmpty()
    when (action) {
      BackgroundGenerationCoordinator.ACTION_CANCEL_VIDEO -> {
        val expId = intent?.getStringExtra(BackgroundGenerationCoordinator.EXTRA_EXPORT_ID).orEmpty()
        if (expId.isNotBlank()) {
          BackgroundGenerationCoordinator.requestVideoCancel(expId)
        } else {
          BackgroundGenerationCoordinator.requestAllVideoCancel()
        }
        BackgroundGenerationCoordinator.activeVideoTasks.clear()
        refreshForegroundOrStop()
        return START_NOT_STICKY
      }
      BackgroundGenerationCoordinator.ACTION_CANCEL_MUSIC -> {
        val taskId = intent?.getStringExtra(BackgroundGenerationCoordinator.EXTRA_TASK_ID).orEmpty()
        if (taskId.isNotBlank()) {
          BackgroundGenerationCoordinator.activeMusicTasks.remove(taskId)?.let {
            it.cancelled.set(true)
            it.status = "CANCELLED"
            BackgroundGenerationCoordinator.finishedMusicTasks[taskId] = it
          }
        }
        refreshForegroundOrStop()
        return START_NOT_STICKY
      }
      BackgroundGenerationCoordinator.ACTION_FINISH_VIDEO -> {
        val success = intent?.getBooleanExtra(BackgroundGenerationCoordinator.EXTRA_SUCCESS, false) == true
        val title = intent?.getStringExtra(BackgroundGenerationCoordinator.EXTRA_TITLE).orEmpty()
        val filename = intent?.getStringExtra(BackgroundGenerationCoordinator.EXTRA_FILENAME).orEmpty()
        val msg = intent?.getStringExtra(BackgroundGenerationCoordinator.EXTRA_STATUS).orEmpty()
        if (success) {
          postDoneNotification(
            "Video MP4 Selesai!",
            "${filename.ifBlank { title.ifBlank { "Video Kangbas" } }} tersimpan di Galeri & Download/KangbasStudio",
          )
        } else if (msg.isNotBlank() && !msg.contains("batal", ignoreCase = true)) {
          postDoneNotification("Ekspor Video Gagal", msg)
        }
        refreshForegroundOrStop()
        return START_NOT_STICKY
      }
      BackgroundGenerationCoordinator.ACTION_START_VIDEO -> {
        promoteToForeground(force = true)
        return START_STICKY
      }
      BackgroundGenerationCoordinator.ACTION_UPDATE_VIDEO -> {
        promoteToForeground(force = false)
        return START_STICKY
      }
      BackgroundGenerationCoordinator.ACTION_START_MUSIC -> {
        val taskId = intent?.getStringExtra(BackgroundGenerationCoordinator.EXTRA_TASK_ID).orEmpty()
        promoteToForeground(force = true)
        val state = BackgroundGenerationCoordinator.activeMusicTasks[taskId]
        if (state != null) {
          musicExecutor.execute { pollMusicTaskLoop(state) }
        } else {
          refreshForegroundOrStop()
        }
        return START_STICKY
      }
      else -> {
        if (hasAnyActiveTasks()) {
          promoteToForeground(force = true)
          return START_STICKY
        }
        stopForegroundAndSelf()
        return START_NOT_STICKY
      }
    }
  }

  override fun onDestroy() {
    releaseWakeLock()
    try {
      musicExecutor.shutdownNow()
    } catch (_: Exception) {}
    super.onDestroy()
  }

  private fun hasAnyActiveTasks(): Boolean {
    return BackgroundGenerationCoordinator.activeVideoTasks.isNotEmpty() ||
      BackgroundGenerationCoordinator.activeMusicTasks.isNotEmpty()
  }

  private fun acquireWakeLock() {
    try {
      if (wakeLock == null) {
        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "kangbas:bg_generation").apply {
          setReferenceCounted(false)
        }
      }
      if (wakeLock?.isHeld == false) {
        wakeLock?.acquire(60 * 60 * 1000L) // up to 60 minutes per generation session
      }
    } catch (_: Exception) {}
  }

  private fun releaseWakeLock() {
    try {
      if (wakeLock?.isHeld == true) {
        wakeLock?.release()
      }
    } catch (_: Exception) {}
  }

  private fun ensureNotificationChannels() {
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
      val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
      val progressCh = NotificationChannel(
        CHANNEL_PROGRESS,
        "Proses Render Lagu & Video",
        NotificationManager.IMPORTANCE_LOW,
      ).apply {
        description = "Menampilkan progres pembuatan lagu dan ekspor video di latar belakang"
        setShowBadge(false)
      }
      val doneCh = NotificationChannel(
        CHANNEL_DONE,
        "Lagu & Video Selesai",
        NotificationManager.IMPORTANCE_HIGH,
      ).apply {
        description = "Pemberitahuan saat lagu atau video MP4 selesai diproses"
      }
      nm.createNotificationChannel(progressCh)
      nm.createNotificationChannel(doneCh)
    }
  }

  private fun createOpenAppIntent(): PendingIntent {
    val openIntent = Intent(this, MainActivity::class.java).apply {
      flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
    }
    return PendingIntent.getActivity(
      this,
      100,
      openIntent,
      PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
    )
  }

  private fun buildProgressNotification(): Pair<Notification, Int> {
    val activeVideo = BackgroundGenerationCoordinator.activeVideoTasks.values.firstOrNull()
    val activeMusic = BackgroundGenerationCoordinator.activeMusicTasks.values.firstOrNull()

    val title: String
    val text: String
    val pct: Int

    when {
      activeVideo != null && activeMusic != null -> {
        pct = ((activeVideo.pct + activeMusic.pct) / 2).coerceIn(0, 100)
        title = "Memproses Video & Lagu ($pct%)"
        text = "${activeVideo.title} · ${activeMusic.title}"
      }
      activeVideo != null -> {
        pct = activeVideo.pct.coerceIn(0, 100)
        title = "Merender ${if (activeVideo.kind == "ngaji") "Video Ngaji" else "Video Animasi"} ($pct%)"
        text = activeVideo.statusText.ifBlank { activeVideo.title }
      }
      activeMusic != null -> {
        pct = activeMusic.pct.coerceIn(0, 100)
        title = "Membuat 2 Lagu: ${activeMusic.title} ($pct%)"
        text = activeMusic.logText
      }
      else -> {
        pct = 0
        title = "Mesin YT Kangbas Aktif"
        text = "Menjaga proses render tetap berjalan di latar belakang..."
      }
    }

    val builder = NotificationCompat.Builder(this, CHANNEL_PROGRESS)
      .setSmallIcon(R.mipmap.ic_launcher)
      .setContentTitle(title)
      .setContentText(text)
      .setStyle(NotificationCompat.BigTextStyle().bigText(text))
      .setOngoing(true)
      .setOnlyAlertOnce(true)
      .setProgress(100, pct, pct <= 0)
      .setContentIntent(createOpenAppIntent())
      .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)

    if (activeVideo != null) {
      val cancelIntent = Intent(this, BackgroundGenerationService::class.java).apply {
        action = BackgroundGenerationCoordinator.ACTION_CANCEL_VIDEO
        putExtra(BackgroundGenerationCoordinator.EXTRA_EXPORT_ID, activeVideo.id)
      }
      val cancelPending = PendingIntent.getService(
        this,
        201,
        cancelIntent,
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
      )
      builder.addAction(0, "Batalkan Video", cancelPending)
    }

    return builder.build() to pct
  }

  private fun promoteToForeground(force: Boolean) {
    acquireWakeLock()
    val now = System.currentTimeMillis()
    val (notif, pct) = buildProgressNotification()
    if (!isForegroundStarted) {
      if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
        ServiceCompat.startForeground(
          this,
          NOTIF_ID_PROGRESS,
          notif,
          ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC,
        )
      } else {
        startForeground(NOTIF_ID_PROGRESS, notif)
      }
      isForegroundStarted = true
      lastNotifUpdateMs = now
      lastNotifPct = pct
      return
    }
    if (force || now - lastNotifUpdateMs >= 450L || kotlin.math.abs(pct - lastNotifPct) >= 3) {
      val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
      nm.notify(NOTIF_ID_PROGRESS, notif)
      lastNotifUpdateMs = now
      lastNotifPct = pct
    }
  }

  private fun refreshForegroundOrStop() {
    if (hasAnyActiveTasks()) {
      promoteToForeground(force = true)
    } else {
      stopForegroundAndSelf()
    }
  }

  private fun stopForegroundAndSelf() {
    releaseWakeLock()
    isForegroundStarted = false
    try {
      ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
    } catch (_: Exception) {}
    stopSelf()
  }

  private fun postDoneNotification(title: String, body: String) {
    try {
      val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
      val notif = NotificationCompat.Builder(this, CHANNEL_DONE)
        .setSmallIcon(R.mipmap.ic_launcher)
        .setContentTitle(title)
        .setContentText(body)
        .setStyle(NotificationCompat.BigTextStyle().bigText(body))
        .setAutoCancel(true)
        .setPriority(NotificationCompat.PRIORITY_HIGH)
        .setContentIntent(createOpenAppIntent())
        .build()
      nm.notify(doneNotifSeq.incrementAndGet(), notif)
    } catch (_: Exception) {}
  }

  private fun isAllowedMusicHost(urlStr: String): Boolean {
    return try {
      val parsed = Uri.parse(urlStr.trim())
      val host = parsed.host?.lowercase() ?: return false
      val allowedApiHosts = setOf("api.kie.ai", "api.sunoapi.org", "kieai.redpandaai.co")
      parsed.scheme == "https" && allowedApiHosts.any { host == it || host.endsWith(".$it") }
    } catch (_: Exception) {
      false
    }
  }

  private fun pollMusicTaskLoop(state: BackgroundGenerationCoordinator.MusicTaskState) {
    val maxAttempts = 85
    var firstSuccessCount = 0
    var latestPartial: JSONArray? = null
    var finalClips: JSONArray? = null
    var failedMsg = ""
    var creditError = false

    val provLabel = if (state.provider == "suno") "Suno API" else "Kie.ai"

    try {
      for (attempt in 1..maxAttempts) {
        if (state.cancelled.get()) break
        val waitMs = when {
          attempt <= 4 -> 1500L
          attempt <= 14 -> 2000L
          else -> 2800L
        }
        try {
          Thread.sleep(waitMs)
        } catch (_: InterruptedException) {
          break
        }
        if (state.cancelled.get()) break

        val urlStr = "${state.pollBase}/api/v1/generate/record-info?taskId=${URLEncoder.encode(state.taskId, "UTF-8")}"
        if (!isAllowedMusicHost(urlStr)) {
          failedMsg = "Host API tidak valid"
          break
        }

        val infoJson = try {
          val conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
            connectTimeout = 15000
            readTimeout = 25000
            requestMethod = "GET"
            setRequestProperty("Accept", "application/json")
            setRequestProperty("Authorization", "Bearer ${state.apiKey}")
            setRequestProperty(
              "User-Agent",
              "Mozilla/5.0 (Linux; Android 13) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0.0.0 Mobile Safari/537.36",
            )
          }
          try {
            val code = conn.responseCode
            val stream = if (code in 200..399) conn.inputStream else conn.errorStream
            val body = stream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }.orEmpty()
            if (body.isNotBlank()) JSONObject(body) else JSONObject()
          } finally {
            conn.disconnect()
          }
        } catch (_: Exception) {
          state.logText = "Menjaga koneksi $provLabel ($attempt/$maxAttempts)..."
          promoteToForeground(force = false)
          continue
        }

        val dataObj = infoJson.optJSONObject("data")
        val status = dataObj?.optString("status").orEmpty().uppercase()
        val sunoData = dataObj?.optJSONObject("response")?.optJSONArray("sunoData")
        val readyClips = JSONArray()
        if (sunoData != null) {
          for (i in 0 until sunoData.length()) {
            val clip = sunoData.optJSONObject(i) ?: continue
            val audioUrl = clip.optString("audioUrl").ifBlank { clip.optString("streamAudioUrl") }
            if (audioUrl.isNotBlank() && readyClips.length() < 2) {
              readyClips.put(clip)
            }
          }
        }

        if (readyClips.length() > 0) {
          latestPartial = readyClips
          state.readyClipsJson = readyClips.toString()
          BackgroundGenerationCoordinator.upsertMusicClipsIntoStateBackup(applicationContext, state, readyClips)
        }

        if (status == "SUCCESS" && readyClips.length() > 0) {
          finalClips = readyClips
          break
        }
        if (status == "FIRST_SUCCESS" || status == "TEXT_SUCCESS") {
          if (status == "FIRST_SUCCESS") firstSuccessCount++
          var allHaveFullUrl = readyClips.length() >= 2
          if (allHaveFullUrl) {
            for (i in 0 until readyClips.length()) {
              if (readyClips.optJSONObject(i)?.optString("audioUrl").isNullOrBlank()) {
                allHaveFullUrl = false
                break
              }
            }
          }
          if (allHaveFullUrl) {
            finalClips = readyClips
            break
          }
          if (firstSuccessCount >= 8 && readyClips.length() > 0) {
            finalClips = readyClips
            break
          }
        }
        if (status == "GENERATE_AUDIO_FAILED" || status == "CREATE_TASK_FAILED" || status == "CALLBACK_EXCEPTION" || status == "SENSITIVE_WORD_ERROR") {
          val msg = dataObj?.optString("errorMessage").orEmpty()
            .ifBlank { infoJson.optString("msg").ifBlank { "Generasi gagal di server $provLabel" } }
          failedMsg = msg
          val lower = msg.lowercase()
          creditError = lower.contains("credit") || lower.contains("kredit") || lower.contains("insufficient") || lower.contains("balance")
          break
        }

        val pct = if (readyClips.length() >= 1) {
          minOf(95, 58 + attempt * 2)
        } else {
          minOf(54, 22 + attempt * 2)
        }
        state.pct = pct
        state.logText = if (readyClips.length() >= 1) {
          "Lagu 1 siap! Menyelesaikan Lagu 2 di latar belakang ($pct%)..."
        } else {
          "Merender 2 lagu berkecepatan tinggi ($pct%)..."
        }
        promoteToForeground(force = false)
      }

      if (!state.cancelled.get()) {
        if (finalClips == null && latestPartial != null && latestPartial.length() > 0) {
          finalClips = latestPartial
        }
        if (finalClips != null && finalClips.length() > 0 && failedMsg.isBlank()) {
          state.readyClipsJson = finalClips.toString()
          state.pct = 100
          state.status = "SUCCESS"
          state.logText = "✓ Selesai sempurna (${finalClips.length()} lagu)! Tersimpan di Library & siap dijadikan Video MP4."
          BackgroundGenerationCoordinator.upsertMusicClipsIntoStateBackup(applicationContext, state, finalClips)
          BackgroundGenerationCoordinator.enqueueCompletedMusicResult(applicationContext, state, finalClips)
          postDoneNotification(
            "${finalClips.length()} Lagu Selesai!",
            "\"${state.title}\" sudah masuk Library & siap dijadikan Video MP4.",
          )
        } else if (failedMsg.isBlank()) {
          state.status = "ERROR"
          state.errorMsg = "Waktu tunggu habis. Cek riwayat akun $provLabel atau coba lagi."
          postDoneNotification("Pembuatan Lagu Tertunda", state.errorMsg)
        } else {
          state.status = "ERROR"
          state.errorMsg = failedMsg
          state.isCreditError = creditError
          postDoneNotification("Pembuatan Lagu Gagal", failedMsg)
        }
      }
    } finally {
      BackgroundGenerationCoordinator.activeMusicTasks.remove(state.taskId)
      BackgroundGenerationCoordinator.finishedMusicTasks[state.taskId] = state
      refreshForegroundOrStop()
    }
  }
}
