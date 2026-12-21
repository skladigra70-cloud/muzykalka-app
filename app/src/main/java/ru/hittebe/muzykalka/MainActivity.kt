package ru.hittebe.muzykalka

import android.Manifest
import android.annotation.SuppressLint
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.provider.Settings
import android.webkit.JavascriptInterface
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.Player
import androidx.media3.session.MediaController
import androidx.media3.session.SessionToken
import com.google.common.util.concurrent.ListenableFuture
import com.google.common.util.concurrent.MoreExecutors
import org.json.JSONArray
import org.json.JSONObject

class MainActivity : AppCompatActivity() {

    private lateinit var webView: WebView
    private var fileUploadCallback: ValueCallback<Array<Uri>>? = null
    private var controllerFuture: ListenableFuture<MediaController>? = null
    private val player: MediaController?
        get() = if (controllerFuture?.isDone == true) try { controllerFuture?.get() } catch (_: Exception) { null } else null

    private val handler = Handler(Looper.getMainLooper())
    private var lastQueueHash: String = ""

    private val fileChooserLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        val uris = WebChromeClient.FileChooserParams.parseResult(result.resultCode, result.data)
        fileUploadCallback?.onReceiveValue(uris)
        fileUploadCallback = null
    }

    private val notifPermLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) {
        requestBatteryUnrestricted()
    }

    private val stateTicker = object : Runnable {
        override fun run() {
            pushStateToWeb()
            handler.postDelayed(this, 800)
        }
    }

    @SuppressLint("SetJavaScriptEnabled", "BatteryLife")
    private fun requestBatteryUnrestricted() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
            if (!pm.isIgnoringBatteryOptimizations(packageName)) {
                try {
                    val intent = Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS).apply {
                        data = Uri.parse("package:$packageName")
                    }
                    startActivity(intent)
                } catch (_: Exception) {
                    try {
                        startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
                    } catch (_: Exception) {}
                }
            }
        }
    }

    private fun safePlay(p: Player) {
        if (p.playbackState == Player.STATE_IDLE || p.playbackState == Player.STATE_ENDED) {
            p.prepare()
        }
        p.play()
    }

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
                notifPermLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
            } else {
                requestBatteryUnrestricted()
            }
        } else {
            requestBatteryUnrestricted()
        }

        webView = WebView(this)
        setContentView(webView)

        webView.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            databaseEnabled = true
            allowFileAccess = true
            mediaPlaybackRequiresUserGesture = false
            mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
            userAgentString = "$userAgentString MuzykalkaAPK/1.0"
        }

        webView.addJavascriptInterface(NativeAudioBridge(), "MuzNative")

        webView.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean {
                val url = request?.url?.toString() ?: return false
                if (url.contains("xn--90ahbj4cas.xn--p1ai")) return false
                try { startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url))) } catch (_: Exception) {}
                return true
            }
        }

        webView.webChromeClient = object : WebChromeClient() {
            override fun onShowFileChooser(
                webView: WebView?,
                filePathCallback: ValueCallback<Array<Uri>>?,
                fileChooserParams: FileChooserParams?
            ): Boolean {
                fileUploadCallback?.onReceiveValue(null)
                fileUploadCallback = filePathCallback
                return try {
                    val intent = fileChooserParams?.createIntent() ?: Intent(Intent.ACTION_GET_CONTENT).apply {
                        type = "audio/*"
                        addCategory(Intent.CATEGORY_OPENABLE)
                    }
                    fileChooserLauncher.launch(intent)
                    true
                } catch (_: Exception) {
                    fileUploadCallback = null
                    false
                }
            }
        }

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (webView.canGoBack()) webView.goBack() else moveTaskToBack(true)
            }
        })
        WebView.setWebContentsDebuggingEnabled(true)
        webView.loadUrl("https://xn--90ahbj4cas.xn--p1ai")
    }

    override fun onStart() {
        super.onStart()
        val sessionToken = SessionToken(this, ComponentName(this, PlaybackService::class.java))
        controllerFuture = MediaController.Builder(this, sessionToken).buildAsync()
        controllerFuture?.addListener({
            player?.addListener(object : Player.Listener {
                override fun onIsPlayingChanged(isPlaying: Boolean) { pushStateToWeb() }
                override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) { pushStateToWeb() }
                override fun onPlaybackStateChanged(playbackState: Int) { pushStateToWeb() }
            })
            pushStateToWeb()
        }, MoreExecutors.directExecutor())
        handler.post(stateTicker)
    }

    override fun onStop() {
        handler.removeCallbacks(stateTicker)
        controllerFuture?.let { MediaController.releaseFuture(it) }
        controllerFuture = null
        super.onStop()
    }

    private fun pushStateToWeb() {
        val p = player ?: return
        val curId = p.currentMediaItem?.mediaId ?: ""
        val playing = p.isPlaying
        val pos = p.currentPosition.coerceAtLeast(0L)
        val dur = if (p.duration > 0) p.duration else 0L
        val obj = JSONObject().apply {
            put("id", curId)
            put("playing", playing)
            put("pos", pos)
            put("dur", dur)
        }
        webView.evaluateJavascript("if(window.onNativeState)window.onNativeState($obj);", null)
    }

    inner class NativeAudioBridge {
        @JavascriptInterface
        fun setQueue(jsonQueue: String, startId: String, autoPlay: Boolean) {
            runOnUiThread {
                val p = player ?: return@runOnUiThread
                try {
                    val arr = JSONArray(jsonQueue)
                    val items = ArrayList<MediaItem>(arr.length())
                    var targetIdx = 0
                    for (i in 0 until arr.length()) {
                        val o = arr.getJSONObject(i)
                        val id = o.optString("id")
                        val title = o.optString("title", "Трек")
                        val artist = o.optString("artist", "Музыкалка")
                        val url = o.optString("url")
                        if (url.isBlank()) continue
                        if (id == startId) targetIdx = items.size
                        val meta = MediaMetadata.Builder()
                            .setTitle(title)
                            .setArtist(artist)
                            .setAlbumTitle("Музыкалка")
                            .build()
                        items.add(MediaItem.Builder().setMediaId(id).setUri(url).setMediaMetadata(meta).build())
                    }
                    val newHash = jsonQueue.hashCode().toString()
                    if (newHash != lastQueueHash || p.mediaItemCount != items.size) {
                        lastQueueHash = newHash
                        p.setMediaItems(items, targetIdx, 0L)
                        p.prepare()
                    } else if (startId.isNotEmpty() && p.currentMediaItem?.mediaId != startId) {
                        p.seekToDefaultPosition(targetIdx)
                    }
                    if (autoPlay) safePlay(p)
                    pushStateToWeb()
                } catch (_: Exception) {}
            }
        }

        @JavascriptInterface
        fun play() {
            runOnUiThread {
                player?.let { safePlay(it) }
                pushStateToWeb()
            }
        }

        @JavascriptInterface
        fun pause() { runOnUiThread { player?.pause(); pushStateToWeb() } }

        @JavascriptInterface
fun stop() { runOnUiThread { player?.pause(); player?.seekTo(0); pushStateToWeb() } }
@JavascriptInterface
fun next() {
runOnUiThread {
val p = player ?: return@runOnUiThread
if (p.hasNextMediaItem()) p.seekToNextMediaItem()
safePlay(p)
pushStateToWeb()
}
}
@JavascriptInterface
fun prev() {
runOnUiThread {
val p = player ?: return@runOnUiThread
if (p.currentPosition > 3000) p.seekTo(0)
else if (p.hasPreviousMediaItem()) p.seekToPreviousMediaItem()
safePlay(p)
pushStateToWeb()
}
}
@JavascriptInterface
fun seekTo(ms: Long) { runOnUiThread { player?.seekTo(ms.coerceAtLeast(0L)); pushStateToWeb() } }
}
}
