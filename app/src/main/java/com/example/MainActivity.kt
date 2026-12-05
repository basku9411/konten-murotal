package com.example

import android.Manifest
import android.annotation.SuppressLint
import android.app.DownloadManager
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color as AndroidColor
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.provider.MediaStore
import android.util.Base64
import android.webkit.JavascriptInterface
import android.webkit.PermissionRequest
import android.webkit.URLUtil
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.material3.Scaffold
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import com.example.ui.theme.MyApplicationTheme
import java.io.File
import java.io.FileOutputStream
import java.util.concurrent.ConcurrentHashMap

class MainActivity : ComponentActivity() {
  internal var activeWebView: WebView? = null

  override fun onCreate(savedInstanceState: Bundle?) {
    super.onCreate(savedInstanceState)
    enableEdgeToEdge(
      statusBarStyle = SystemBarStyle.dark(AndroidColor.TRANSPARENT),
      navigationBarStyle = SystemBarStyle.dark(AndroidColor.TRANSPARENT),
    )
    setContent {
      MyApplicationTheme {
        Scaffold(
          modifier = Modifier.fillMaxSize(),
          containerColor = Color(0xFF0D0D10),
          contentWindowInsets = WindowInsets.safeDrawing,
        ) { innerPadding ->
          Box(modifier = Modifier.fillMaxSize().padding(innerPadding)) {
            KangbasStudioWebView(onWebViewReady = { wv -> activeWebView = wv })
          }
        }
      }
    }
  }

  override fun onResume() {
    super.onResume()
    activeWebView?.let { wv ->
      wv.onResume()
      wv.resumeTimers()
    }
  }
}

class AndroidDownloadBridge(
  private val activity: ComponentActivity,
  private val onRequestNotificationPermission: (() -> Unit)? = null,
) {
  private val chunkBuffers = ConcurrentHashMap<String, File>()
  private val videoExportEngine = VideoExportEngine(activity)

  private fun persistBytesToDownloads(filename: String, mimeType: String, bytes: ByteArray) {
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
      val values =
        ContentValues().apply {
          put(MediaStore.Downloads.DISPLAY_NAME, filename)
          put(MediaStore.Downloads.MIME_TYPE, mimeType)
          put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS + "/KangbasStudio")
        }
      val resolver = activity.contentResolver
      val uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
      if (uri != null) {
        resolver.openOutputStream(uri)?.use { it.write(bytes) }
      }
    } else {
      val dir = File(activity.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS), "KangbasStudio")
      if (!dir.exists()) dir.mkdirs()
      FileOutputStream(File(dir, filename)).use { it.write(bytes) }
    }
  }

  private fun persistTempFileToDownloads(tempFile: File, filename: String, mimeType: String) {
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
      val values =
        ContentValues().apply {
          put(MediaStore.Downloads.DISPLAY_NAME, filename)
          put(MediaStore.Downloads.MIME_TYPE, mimeType)
          put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS + "/KangbasStudio")
        }
      val resolver = activity.contentResolver
      val uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
      if (uri != null) {
        resolver.openOutputStream(uri)?.use { out ->
          tempFile.inputStream().use { input -> input.copyTo(out) }
        }
      }
    } else {
      val dir = File(activity.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS), "KangbasStudio")
      if (!dir.exists()) dir.mkdirs()
      tempFile.copyTo(File(dir, filename), overwrite = true)
    }
  }

  @JavascriptInterface
  fun saveBase64File(filename: String, mimeType: String, base64Data: String) {
    try {
      val bytes = Base64.decode(base64Data, Base64.DEFAULT)
      persistBytesToDownloads(filename, mimeType, bytes)
      activity.runOnUiThread {
        Toast.makeText(activity, "Tersimpan ke Download/KangbasStudio/$filename", Toast.LENGTH_LONG).show()
      }
    } catch (e: Exception) {
      activity.runOnUiThread {
        Toast.makeText(activity, "Gagal menyimpan file: ${e.message}", Toast.LENGTH_SHORT).show()
      }
    }
  }

  @JavascriptInterface
  fun beginChunkedFile(transferId: String) {
    try {
      val tmp = File(activity.cacheDir, "dl_${transferId.replace(Regex("[^a-zA-Z0-9_-]"), "_")}.tmp")
      if (tmp.exists()) tmp.delete()
      chunkBuffers[transferId] = tmp
    } catch (_: Exception) {}
  }

  @JavascriptInterface
  fun appendChunkedFile(transferId: String, base64Chunk: String) {
    try {
      val tmp = chunkBuffers[transferId] ?: return
      val bytes = Base64.decode(base64Chunk, Base64.DEFAULT)
      FileOutputStream(tmp, true).use { it.write(bytes) }
    } catch (_: Exception) {}
  }

  @JavascriptInterface
  fun finishChunkedFile(transferId: String, filename: String, mimeType: String) {
    val tmp = chunkBuffers.remove(transferId) ?: return
    try {
      persistTempFileToDownloads(tmp, filename, mimeType)
      activity.runOnUiThread {
        Toast.makeText(activity, "Tersimpan ke Download/KangbasStudio/$filename", Toast.LENGTH_LONG).show()
      }
    } catch (e: Exception) {
      activity.runOnUiThread {
        Toast.makeText(activity, "Gagal menyimpan file: ${e.message}", Toast.LENGTH_SHORT).show()
      }
    } finally {
      tmp.delete()
    }
  }

  @JavascriptInterface
  fun downloadRemoteUrl(url: String, filename: String, mimeType: String) {
    try {
      val dm = activity.getSystemService(Context.DOWNLOAD_SERVICE) as DownloadManager
      val safeName = filename.ifBlank { URLUtil.guessFileName(url, null, mimeType) }
      val request =
        DownloadManager.Request(Uri.parse(url))
          .setTitle(safeName)
          .setDescription("Mengunduh dari Mesin YT Kangbas")
          .setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED)
          .setDestinationInExternalPublicDir(Environment.DIRECTORY_DOWNLOADS, "KangbasStudio/$safeName")
      if (mimeType.isNotBlank()) request.setMimeType(mimeType)
      dm.enqueue(request)
      activity.runOnUiThread {
        Toast.makeText(activity, "Mengunduh $safeName ke Download/KangbasStudio...", Toast.LENGTH_LONG).show()
      }
    } catch (e: Exception) {
      activity.runOnUiThread {
        Toast.makeText(activity, "Gagal mengunduh: ${e.message}", Toast.LENGTH_SHORT).show()
      }
    }
  }

  @JavascriptInterface
  fun openExternalUrl(url: String) {
    try {
      val trimmed = url.trim()
      if (!trimmed.startsWith("https://") && !trimmed.startsWith("http://")) return
      val intent = Intent(Intent.ACTION_VIEW, Uri.parse(trimmed)).apply {
        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
      }
      activity.startActivity(intent)
    } catch (e: Exception) {
      activity.runOnUiThread {
        Toast.makeText(activity, "Tidak dapat membuka tautan: ${e.message}", Toast.LENGTH_SHORT).show()
      }
    }
  }

  @JavascriptInterface
  fun fetchQuranAudioBase64(url: String): String {
    return try {
      val allowedHosts = setOf(
        "everyayah.com",
        "cdn.islamic.network",
        "verses.quran.com",
        "audio.qurancdn.com",
        "mirrors.quranicaudio.com",
        "download.quranicaudio.com",
        "mp3quran.net",
        "archive.org",
        "qurancentral.com",
        "muslimcentral.com",
        "suno.ai",
        "sunoapi.org",
        "kie.ai",
        "kieai.redpandaai.co",
        "erweima.ai",
        "ttapi.io",
        "api.box",
      )
      var currentUrl = url.trim()
      var hops = 0
      while (hops < 6) {
        val parsed = Uri.parse(currentUrl)
        val host = parsed.host?.lowercase() ?: return ""
        if ((parsed.scheme != "https" && parsed.scheme != "http") || !allowedHosts.any { host == it || host.endsWith(".$it") }) {
          return ""
        }
        val conn = java.net.URL(currentUrl).openConnection() as java.net.HttpURLConnection
        conn.connectTimeout = 10000
        conn.readTimeout = 20000
        conn.instanceFollowRedirects = false
        conn.requestMethod = "GET"
        conn.setRequestProperty(
          "User-Agent",
          "Mozilla/5.0 (Linux; Android 13) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0.0.0 Mobile Safari/537.36",
        )
        try {
          val code = conn.responseCode
          if (code in 300..399) {
            val loc = conn.getHeaderField("Location") ?: return ""
            currentUrl = java.net.URL(java.net.URL(currentUrl), loc).toString()
            hops++
            continue
          }
          if (code !in 200..299) return ""
          val bytes = conn.inputStream.use { input ->
            val out = java.io.ByteArrayOutputStream()
            val buf = ByteArray(16384)
            var total = 0
            while (true) {
              val n = input.read(buf)
              if (n <= 0) break
              total += n
              if (total > 32 * 1024 * 1024) break
              out.write(buf, 0, n)
            }
            out.toByteArray()
          }
          return android.util.Base64.encodeToString(bytes, android.util.Base64.NO_WRAP)
        } finally {
          conn.disconnect()
        }
      }
      ""
    } catch (_: Exception) {
      ""
    }
  }

  @JavascriptInterface
  fun fetchRemoteText(url: String): String {
    return try {
      val allowedHosts = setOf(
        "everyayah.com",
        "mp3quran.net",
        "archive.org",
        "qurancentral.com",
        "muslimcentral.com",
        "api.alquran.cloud",
        "api.quran.com",
      )
      var currentUrl = url.trim()
      var hops = 0
      while (hops < 6) {
        val parsed = Uri.parse(currentUrl)
        val host = parsed.host?.lowercase() ?: return ""
        if ((parsed.scheme != "https" && parsed.scheme != "http") || !allowedHosts.any { host == it || host.endsWith(".$it") }) {
          return ""
        }
        val conn = java.net.URL(currentUrl).openConnection() as java.net.HttpURLConnection
        conn.connectTimeout = 10000
        conn.readTimeout = 15000
        conn.instanceFollowRedirects = false
        conn.requestMethod = "GET"
        conn.setRequestProperty(
          "User-Agent",
          "Mozilla/5.0 (Linux; Android 13) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0.0.0 Mobile Safari/537.36",
        )
        try {
          val code = conn.responseCode
          if (code in 300..399) {
            val loc = conn.getHeaderField("Location") ?: return ""
            currentUrl = java.net.URL(java.net.URL(currentUrl), loc).toString()
            hops++
            continue
          }
          if (code !in 200..299) return ""
          val bytes = conn.inputStream.use { input ->
            val out = java.io.ByteArrayOutputStream()
            val buf = ByteArray(16384)
            var total = 0
            while (true) {
              val n = input.read(buf)
              if (n <= 0) break
              total += n
              if (total > 4 * 1024 * 1024) break
              out.write(buf, 0, n)
            }
            out.toByteArray()
          }
          return String(bytes, Charsets.UTF_8)
        } finally {
          conn.disconnect()
        }
      }
      ""
    } catch (_: Exception) {
      ""
    }
  }

  @JavascriptInterface
  fun apiRequest(url: String, method: String, authHeader: String, bodyJson: String): String {
    return try {
      val allowedApiHosts = setOf("api.kie.ai", "api.sunoapi.org", "kieai.redpandaai.co")
      val parsed = Uri.parse(url.trim())
      val host = parsed.host?.lowercase() ?: return ""
      if (parsed.scheme != "https" || !allowedApiHosts.any { host == it || host.endsWith(".$it") }) {
        return ""
      }
      val conn = java.net.URL(url.trim()).openConnection() as java.net.HttpURLConnection
      conn.connectTimeout = 15000
      conn.readTimeout = 30000
      conn.requestMethod = if (method.equals("POST", ignoreCase = true)) "POST" else "GET"
      conn.setRequestProperty(
        "User-Agent",
        "Mozilla/5.0 (Linux; Android 13) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0.0.0 Mobile Safari/537.36",
      )
      conn.setRequestProperty("Accept", "application/json")
      if (authHeader.isNotBlank()) conn.setRequestProperty("Authorization", authHeader)
      if (conn.requestMethod == "POST") {
        conn.doOutput = true
        conn.setRequestProperty("Content-Type", "application/json; charset=UTF-8")
        conn.outputStream.use { it.write(bodyJson.toByteArray(Charsets.UTF_8)) }
      }
      try {
        val code = conn.responseCode
        val stream = if (code in 200..399) conn.inputStream else conn.errorStream
        val text = stream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() } ?: ""
        org.json.JSONObject().apply {
          put("status", code)
          put("body", text)
        }.toString()
      } finally {
        conn.disconnect()
      }
    } catch (e: Exception) {
      org.json.JSONObject().apply {
        put("status", 0)
        put("error", e.message ?: "network")
      }.toString()
    }
  }

  @JavascriptInterface
  fun fetchRemoteAudioBase64(url: String): String {
    return try {
      var currentUrl = url.trim()
      var hops = 0
      while (hops < 5) {
        val parsed = Uri.parse(currentUrl)
        val host = parsed.host?.lowercase() ?: return ""
        if (parsed.scheme != "https" || host == "localhost" || host.startsWith("127.") || host.startsWith("10.") || host.startsWith("192.168.")) {
          return ""
        }
        val conn = java.net.URL(currentUrl).openConnection() as java.net.HttpURLConnection
        conn.connectTimeout = 12000
        conn.readTimeout = 25000
        conn.instanceFollowRedirects = false
        conn.requestMethod = "GET"
        conn.setRequestProperty(
          "User-Agent",
          "Mozilla/5.0 (Linux; Android 13) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0.0.0 Mobile Safari/537.36",
        )
        try {
          val code = conn.responseCode
          if (code in 300..399) {
            val loc = conn.getHeaderField("Location") ?: return ""
            currentUrl = java.net.URL(java.net.URL(currentUrl), loc).toString()
            hops++
            continue
          }
          if (code !in 200..299) return ""
          val bytes = conn.inputStream.use { input ->
            val out = java.io.ByteArrayOutputStream()
            val buf = ByteArray(8192)
            var total = 0
            while (true) {
              val n = input.read(buf)
              if (n <= 0) break
              total += n
              if (total > 24 * 1024 * 1024) break
              out.write(buf, 0, n)
            }
            out.toByteArray()
          }
          return android.util.Base64.encodeToString(bytes, android.util.Base64.NO_WRAP)
        } finally {
          conn.disconnect()
        }
      }
      ""
    } catch (_: Exception) {
      ""
    }
  }

  @JavascriptInterface
  fun saveAppStateBackup(json: String) {
    BackgroundGenerationCoordinator.saveStateBackupSafely(activity.applicationContext, json)
  }

  @JavascriptInterface
  fun loadAppStateBackup(): String {
    return BackgroundGenerationCoordinator.loadStateBackupSafely(activity.applicationContext)
  }

  @JavascriptInterface
  fun requestBackgroundNotificationPermission() {
    activity.runOnUiThread {
      onRequestNotificationPermission?.invoke()
    }
  }

  @JavascriptInterface
  fun startBackgroundVideoTask(exportId: String, title: String, kind: String) {
    activity.runOnUiThread { onRequestNotificationPermission?.invoke() }
    BackgroundGenerationService.startVideoTask(activity.applicationContext, exportId, title, kind)
  }

  @JavascriptInterface
  fun updateBackgroundVideoTask(exportId: String, pct: Int, statusText: String) {
    BackgroundGenerationService.updateVideoTask(activity.applicationContext, exportId, pct, statusText)
  }

  @JavascriptInterface
  fun finishBackgroundVideoTask(
    exportId: String,
    success: Boolean,
    title: String,
    filename: String,
    message: String,
  ) {
    BackgroundGenerationService.finishVideoTask(
      activity.applicationContext,
      exportId,
      success,
      title,
      filename,
      message,
    )
  }

  @JavascriptInterface
  fun isBackgroundVideoCancelled(exportId: String): Boolean {
    return BackgroundGenerationCoordinator.isVideoCancelled(exportId)
  }

  @JavascriptInterface
  fun startBackgroundMusicTask(payloadJson: String): Boolean {
    activity.runOnUiThread { onRequestNotificationPermission?.invoke() }
    return BackgroundGenerationService.startMusicTask(activity.applicationContext, payloadJson)
  }

  @JavascriptInterface
  fun getBackgroundMusicTaskStatus(taskId: String): String {
    return BackgroundGenerationCoordinator.getMusicTaskStatusJson(taskId)
  }

  @JavascriptInterface
  fun getActiveBackgroundMusicTasks(): String {
    return BackgroundGenerationCoordinator.getActiveMusicTasksJson()
  }

  @JavascriptInterface
  fun consumeCompletedBackgroundMusicTasks(): String {
    return BackgroundGenerationCoordinator.consumeCompletedMusicResults(activity.applicationContext)
  }

  @JavascriptInterface
  fun consumeCompletedBackgroundVideos(): String {
    return BackgroundGenerationCoordinator.consumeCompletedVideos(activity.applicationContext)
  }

  @JavascriptInterface
  fun cancelBackgroundMusicTask(taskId: String) {
    BackgroundGenerationService.cancelMusicTask(activity.applicationContext, taskId)
  }

  @JavascriptInterface
  fun beginExportAudioTrack(trackId: String) {
    videoExportEngine.beginAudioTrack(trackId)
  }

  @JavascriptInterface
  fun appendExportAudioTrack(trackId: String, base64Chunk: String) {
    videoExportEngine.appendAudioTrack(trackId, base64Chunk)
  }

  @JavascriptInterface
  fun finishExportAudioTrack(trackId: String): Boolean {
    return videoExportEngine.finishAudioTrack(trackId)
  }

  @JavascriptInterface
  fun hasExportAudioTrack(trackId: String): Boolean {
    return videoExportEngine.hasAudioTrack(trackId)
  }

  @JavascriptInterface
  fun removeExportAudioTrack(trackId: String) {
    videoExportEngine.removeAudioTrack(trackId)
  }

  @JavascriptInterface
  fun prepareNativeVideoExport(
    exportId: String,
    width: Int,
    height: Int,
    fps: Int,
    fallbackDurationSec: Double,
    trackIdsJson: String,
    volume: Float,
  ): String {
    return videoExportEngine.prepareExport(exportId, width, height, fps, fallbackDurationSec, trackIdsJson, volume)
  }

  @JavascriptInterface
  fun getNativeExportStatus(exportId: String): String {
    return videoExportEngine.getStatus(exportId)
  }

  @JavascriptInterface
  fun pushNativeVideoFrame(exportId: String, frameIdx: Int, base64Jpeg: String): Boolean {
    return videoExportEngine.pushFrameBase64(exportId, frameIdx, base64Jpeg)
  }

  @JavascriptInterface
  fun finishNativeVideoExport(exportId: String, targetFilename: String): String {
    return videoExportEngine.finishExport(exportId, targetFilename)
  }

  @JavascriptInterface
  fun cancelNativeVideoExport(exportId: String) {
    videoExportEngine.cancelExport(exportId)
  }

  @JavascriptInterface
  fun saveNativeGalleryFileToDownloads(nativePath: String, filename: String, mimeType: String): Boolean {
    return videoExportEngine.saveNativeFileToDownloads(nativePath, filename, mimeType)
  }

  @JavascriptInterface
  fun deleteNativeGalleryFile(nativePath: String) {
    videoExportEngine.deleteNativeFile(nativePath)
  }
}

@SuppressLint("SetJavaScriptEnabled")
@Composable
fun KangbasStudioWebView(onWebViewReady: (WebView) -> Unit = {}) {
  val context = LocalContext.current
  val activity = context as? ComponentActivity
  var webViewRef by remember { mutableStateOf<WebView?>(null) }
  var canGoBack by remember { mutableStateOf(false) }
  var pendingFileCallback by remember { mutableStateOf<ValueCallback<Array<Uri>>?>(null) }
  var notificationPromptedThisSession by remember { mutableStateOf(false) }

  val notificationPermissionLauncher =
    rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { _ -> }

  val requestNotifIfNeeded = remember(context) {
    {
      if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU && !notificationPromptedThisSession) {
        val granted =
          ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) ==
            PackageManager.PERMISSION_GRANTED
        if (!granted) {
          notificationPromptedThisSession = true
          notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
      }
    }
  }

  LaunchedEffect(Unit) {
    requestNotifIfNeeded()
  }

  val filePickerLauncher =
    rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
      pendingFileCallback?.onReceiveValue(if (uris.isNotEmpty()) uris.toTypedArray() else null)
      pendingFileCallback = null
    }

  BackHandler(enabled = canGoBack) {
    webViewRef?.goBack()
  }

  AndroidView(
    modifier = Modifier.fillMaxSize(),
    factory = { ctx ->
      WebView(ctx).apply {
        setBackgroundColor(AndroidColor.parseColor("#0D0D10"))
        settings.apply {
          javaScriptEnabled = true
          domStorageEnabled = true
          databaseEnabled = true
          allowFileAccess = true
          allowContentAccess = true
          mediaPlaybackRequiresUserGesture = false
          mixedContentMode = WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE
          useWideViewPort = true
          loadWithOverviewMode = true
        }
        val bridge = activity?.let { AndroidDownloadBridge(it, requestNotifIfNeeded) }
        if (bridge != null) {
          addJavascriptInterface(bridge, "AndroidBridge")
        }
        setDownloadListener { url, _, contentDisposition, mimeType, _ ->
          if (url.startsWith("http://") || url.startsWith("https://")) {
            val guessed = URLUtil.guessFileName(url, contentDisposition, mimeType)
            bridge?.downloadRemoteUrl(url, guessed, mimeType ?: "application/octet-stream")
          }
        }
        webViewClient =
          object : WebViewClient() {
            override fun onPageFinished(view: WebView?, url: String?) {
              canGoBack = view?.canGoBack() == true
            }

            override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean {
              return false
            }
          }
        webChromeClient =
          object : WebChromeClient() {
            override fun onPermissionRequest(request: PermissionRequest?) {
              request?.grant(request.resources)
            }

            override fun onShowFileChooser(
              webView: WebView?,
              filePathCallback: ValueCallback<Array<Uri>>?,
              fileChooserParams: FileChooserParams?,
            ): Boolean {
              pendingFileCallback?.onReceiveValue(null)
              pendingFileCallback = filePathCallback
              val acceptTypes =
                fileChooserParams?.acceptTypes
                  ?.filter { it.isNotBlank() }
                  ?.map {
                    when {
                      it.startsWith(".") -> "*/*"
                      it.contains("/") -> it
                      else -> "*/*"
                    }
                  }
                  ?.distinct()
                  ?.toTypedArray()
                  ?.takeIf { it.isNotEmpty() } ?: arrayOf("*/*")
              filePickerLauncher.launch(acceptTypes)
              return true
            }
          }
        loadUrl("file:///android_asset/index.html")
        webViewRef = this
        onWebViewReady(this)
      }
    },
  )
}
