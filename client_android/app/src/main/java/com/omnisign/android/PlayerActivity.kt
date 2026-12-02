package com.omnisign.android

import android.annotation.SuppressLint
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ActivityInfo
import android.graphics.Bitmap
import android.graphics.Canvas
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.Base64
import android.view.KeyEvent
import android.view.View
import android.view.WindowManager
import android.webkit.WebChromeClient
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import java.io.ByteArrayOutputStream

/**
 * Écran principal en mode Kiosque plein écran.
 * Héberge la WebView pointant sur http://127.0.0.1:8080/player.
 *
 * Accès aux paramètres :
 * - Tablette : 5 taps rapides dans le coin supérieur gauche
 * - Android TV : touche MENU, INFO ou SETTINGS de la télécommande
 */
class PlayerActivity : AppCompatActivity() {

    private lateinit var config: ConfigManager
    private lateinit var webView: WebView
    private lateinit var standbyOverlay: View

    private var tapCount = 0
    private var lastTapTime = 0L
    private val handler = Handler(Looper.getMainLooper())

    private val commandReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            when (intent?.action) {
                SyncService.ACTION_SCREEN_COMMAND -> {
                    when (intent.getStringExtra(SyncService.EXTRA_SCREEN_COMMAND)) {
                        "off", "sleep" -> setSoftwareStandby(true)
                        "on", "wake" -> setSoftwareStandby(false)
                        "reload" -> webView.reload()
                    }
                }
                SyncService.ACTION_TAKE_SCREENSHOT -> captureWebViewScreenshot()
                SyncService.ACTION_RELOAD_PLAYER -> webView.reload()
            }
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        config = ConfigManager(this)

        if (!config.isConfigured()) {
            startActivity(Intent(this, ConfigActivity::class.java))
            finish()
            return
        }

        applyOrientation()
        setContentView(R.layout.activity_player)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        enableImmersiveMode()

        webView = findViewById(R.id.playerWebView)
        standbyOverlay = findViewById(R.id.standbyOverlay)

        // Geste secret 5 taps en haut à gauche pour tablettes
        findViewById<View>(R.id.configHotspot).setOnClickListener {
            val now = System.currentTimeMillis()
            tapCount = if (now - lastTapTime < 1200) tapCount + 1 else 1
            lastTapTime = now
            if (tapCount >= 5) {
                tapCount = 0
                openConfig()
            }
        }

        webView.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            mediaPlaybackRequiresUserGesture = false
            mixedContentMode = WebSettings.MIXED_CONTENT_ALWAYS_ALLOW
            useWideViewPort = true
            loadWithOverviewMode = true
            cacheMode = WebSettings.LOAD_NO_CACHE
        }
        webView.webChromeClient = WebChromeClient()
        webView.webViewClient = WebViewClient()

        // Démarrer le service de synchronisation + serveur HTTP local
        val serviceIntent = Intent(this, SyncService::class.java)
        ContextCompat.startForegroundService(this, serviceIntent)

        // Laisser un court instant au serveur NanoHTTPD pour ouvrir le port 8080
        handler.postDelayed({
            webView.loadUrl("http://127.0.0.1:8080/player")
        }, 400)
    }

    override fun onResume() {
        super.onResume()
        enableImmersiveMode()
        val filter = IntentFilter().apply {
            addAction(SyncService.ACTION_SCREEN_COMMAND)
            addAction(SyncService.ACTION_TAKE_SCREENSHOT)
            addAction(SyncService.ACTION_RELOAD_PLAYER)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            registerReceiver(commandReceiver, filter, RECEIVER_NOT_EXPORTED)
        } else {
            registerReceiver(commandReceiver, filter)
        }
    }

    override fun onPause() {
        try {
            unregisterReceiver(commandReceiver)
        } catch (_: Exception) {
        }
        super.onPause()
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent?): Boolean {
        // Touches télécommande Android TV pour ouvrir la config
        if (keyCode == KeyEvent.KEYCODE_MENU ||
            keyCode == KeyEvent.KEYCODE_SETTINGS ||
            keyCode == KeyEvent.KEYCODE_INFO
        ) {
            openConfig()
            return true
        }
        // Bloquer le bouton Retour en mode kiosque
        if (keyCode == KeyEvent.KEYCODE_BACK) {
            return true
        }
        return super.onKeyDown(keyCode, event)
    }

    private fun openConfig() {
        startActivity(Intent(this, ConfigActivity::class.java))
    }

    private fun applyOrientation() {
        requestedOrientation = when (config.orientation) {
            "landscape" -> ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE
            "portrait" -> ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
            else -> ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
        }
    }

    private fun enableImmersiveMode() {
        WindowCompat.setDecorFitsSystemWindows(window, false)
        WindowInsetsControllerCompat(window, window.decorView).apply {
            hide(WindowInsetsCompat.Type.systemBars())
            systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        }
    }

    private fun setSoftwareStandby(standby: Boolean) {
        standbyOverlay.visibility = if (standby) View.VISIBLE else View.GONE
        val lp = window.attributes
        lp.screenBrightness = if (standby) 0.01f else WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE
        window.attributes = lp
    }

    private fun captureWebViewScreenshot() {
        if (webView.width <= 0 || webView.height <= 0) return
        try {
            val bitmap = Bitmap.createBitmap(webView.width, webView.height, Bitmap.Config.ARGB_8888)
            val canvas = Canvas(bitmap)
            webView.draw(canvas)

            val out = ByteArrayOutputStream()
            bitmap.compress(Bitmap.CompressFormat.JPEG, 70, out)
            bitmap.recycle()

            val base64 = Base64.encodeToString(out.toByteArray(), Base64.NO_WRAP)
            sendBroadcast(Intent(SyncService.ACTION_SCREENSHOT_RESULT).apply {
                setPackage(packageName)
                putExtra(SyncService.EXTRA_SCREENSHOT_BASE64, base64)
            })
        } catch (_: Exception) {
        }
    }
}
