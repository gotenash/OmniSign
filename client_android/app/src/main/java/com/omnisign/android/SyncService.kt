package com.omnisign.android

import android.app.ActivityManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.media.AudioManager
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.os.Build
import android.os.Environment
import android.os.IBinder
import android.os.StatFs
import android.util.Base64
import android.util.DisplayMetrics
import android.util.Log
import android.view.WindowManager
import androidx.core.app.NotificationCompat
import io.socket.client.IO
import io.socket.client.Socket
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.net.Inet4Address
import java.net.URI
import java.net.URLDecoder
import java.security.SecureRandom
import java.security.cert.X509Certificate
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLContext
import javax.net.ssl.TrustManager
import javax.net.ssl.X509TrustManager

/**
 * Service en arrière-plan (équivalent de sync-engine.js) :
 * - Héberge le serveur HTTP local (127.0.0.1:8080)
 * - Maintient la connexion Socket.IO avec le CMS OmniSign
 * - Synchronise les playlists, médias, cantine, réunions et templates hors-ligne
 * - Exécute les commandes à distance (alertes, volume, capture, logs, purge cache)
 */
class SyncService : Service() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private lateinit var config: ConfigManager
    private var localServer: LocalHttpServer? = null
    private var socket: Socket? = null
    private var telemetryJob: Job? = null

    private val logBuffer = ArrayDeque<String>(300)
    private val activeAlerts = mutableListOf<JSONObject>()

    private val httpClient: OkHttpClient by lazy {
        // Permet les certificats auto-signés sur réseau local (comme rejectUnauthorized: false dans sync-engine.js)
        val trustAllCerts = arrayOf<TrustManager>(object : X509TrustManager {
            override fun checkClientTrusted(chain: Array<X509Certificate>, authType: String) {}
            override fun checkServerTrusted(chain: Array<X509Certificate>, authType: String) {}
            override fun getAcceptedIssuers(): Array<X509Certificate> = arrayOf()
        })
        val sslContext = SSLContext.getInstance("TLS").apply {
            init(null, trustAllCerts, SecureRandom())
        }
        OkHttpClient.Builder()
            .sslSocketFactory(sslContext.socketFactory, trustAllCerts[0] as X509TrustManager)
            .hostnameVerifier { _, _ -> true }
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(60, TimeUnit.SECONDS)
            .build()
    }

    private val screenshotResultReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            val base64 = intent?.getStringExtra(EXTRA_SCREENSHOT_BASE64) ?: return
            val payload = JSONObject().apply {
                put("deviceId", config.deviceId)
                put("image", "data:image/jpeg;base64,$base64")
            }
            socket?.emit("screenshot-taken", payload)
            addLog("📸 Capture d'écran envoyée au CMS.")
        }
    }

    override fun onCreate() {
        super.onCreate()
        config = ConfigManager(this)
        createNotificationChannel()
        startForeground(NOTIFICATION_ID, buildNotification())

        val filter = IntentFilter(ACTION_SCREENSHOT_RESULT)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            registerReceiver(screenshotResultReceiver, filter, RECEIVER_NOT_EXPORTED)
        } else {
            registerReceiver(screenshotResultReceiver, filter)
        }

        ensureInitialManifest()
        startLocalHttpServer()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_RECONNECT -> {
                disconnectSocket()
                connectSocket()
            }
            ACTION_CLEAR_CACHE -> {
                scope.launch { clearLocalCache() }
            }
            else -> {
                if (socket == null || socket?.connected() == false) {
                    connectSocket()
                }
            }
        }
        return START_STICKY
    }

    override fun onDestroy() {
        try {
            unregisterReceiver(screenshotResultReceiver)
        } catch (_: Exception) {
        }
        telemetryJob?.cancel()
        disconnectSocket()
        localServer?.stop()
        scope.cancel()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun startLocalHttpServer() {
        try {
            localServer = LocalHttpServer(this, 8080).apply { start() }
            addLog("🌐 Serveur HTTP local démarré sur http://127.0.0.1:8080")
        } catch (e: Exception) {
            addLog("❌ Erreur démarrage serveur local : ${e.message}")
        }
    }

    private fun ensureInitialManifest() {
        val manifestFile = File(filesDir, "playlist.json")
        if (!manifestFile.exists()) {
            val initial = JSONObject().apply {
                put("id", "waiting")
                put("deviceId", config.deviceId)
                put("serverUrl", config.serverUrl)
                put("items", JSONArray())
                put("status", "waiting_approval")
                put("disableClientLogs", false)
                put("disableDebugLogs", false)
                put("splashScreenUrl", "/img/splashscreen.png")
            }
            manifestFile.writeText(initial.toString(2))
            addLog("📄 Manifest initial créé.")
        }
    }

    private fun connectSocket() {
        if (!config.isConfigured()) {
            addLog("⚠️ Serveur non configuré. En attente de configuration.")
            return
        }

        try {
            val opts = IO.Options().apply {
                auth = mapOf("token" to config.apiKey)
                query = "deviceId=${config.deviceId}"
                reconnection = true
                reconnectionAttempts = Int.MAX_VALUE
                reconnectionDelay = 2000
                reconnectionDelayMax = 10000
                timeout = 20000
            }

            val s = IO.socket(URI.create(config.serverUrl), opts)
            socket = s

            s.on(Socket.EVENT_CONNECT) {
                addLog("✅ Connecté au CMS (${config.serverUrl}) en tant que ${config.deviceId}")
                setServerOnlineStatus(true)
                emitTelemetry()
                startTelemetryLoop()
            }

            s.on(Socket.EVENT_DISCONNECT) { args ->
                val reason = args.firstOrNull()?.toString() ?: "unknown"
                addLog("🔌 Déconnecté du serveur ($reason)")
                setServerOnlineStatus(false)
            }

            s.on(Socket.EVENT_CONNECT_ERROR) { args ->
                val err = args.firstOrNull()?.toString() ?: "unknown"
                addLog("❌ Erreur de connexion CMS : $err")
            }

            s.on("playlist-updated") { args ->
                val data = args.firstOrNull() as? JSONObject ?: return@on
                scope.launch { syncPlaylist(data) }
            }

            s.on("show-alert") { args ->
                val alert = args.firstOrNull() as? JSONObject ?: return@on
                synchronized(activeAlerts) {
                    activeAlerts.removeAll { it.optString("id") == alert.optString("id") }
                    activeAlerts.add(alert)
                    File(filesDir, "alerts.json").writeText(JSONArray(activeAlerts).toString(2))
                }
                addLog("🚨 Alerte reçue : ${alert.optString("title")}")
            }

            s.on("clear-alert") { args ->
                val alertId = args.firstOrNull()?.toString()
                synchronized(activeAlerts) {
                    if (alertId.isNullOrBlank()) {
                        activeAlerts.clear()
                    } else {
                        activeAlerts.removeAll { it.optString("id") == alertId }
                    }
                    File(filesDir, "alerts.json").writeText(JSONArray(activeAlerts).toString(2))
                }
                addLog("🧹 Alerte effacée ($alertId)")
            }

            s.on("volume-change") { args ->
                val data = args.firstOrNull() as? JSONObject ?: return@on
                val volPercent = data.optInt("volume", -1)
                if (volPercent in 0..100) {
                    setSystemVolume(volPercent)
                }
            }

            s.on("request-logs") {
                val payload = JSONObject().apply {
                    put("deviceId", config.deviceId)
                    put("logs", synchronized(logBuffer) { logBuffer.joinToString("\n") })
                }
                s.emit("logs-response", payload)
            }

            s.on("screen-command") { args ->
                val data = args.firstOrNull() as? JSONObject ?: return@on
                val command = data.optString("command")
                addLog("📺 Commande écran reçue : $command")
                sendBroadcast(Intent(ACTION_SCREEN_COMMAND).apply {
                    setPackage(packageName)
                    putExtra(EXTRA_SCREEN_COMMAND, command)
                })
            }

            s.on("request-screenshot") {
                addLog("📸 Demande de capture d'écran reçue.")
                sendBroadcast(Intent(ACTION_TAKE_SCREENSHOT).setPackage(packageName))
            }

            s.on("clear-local-cache") {
                scope.launch { clearLocalCache() }
            }

            s.on("restart-service") {
                addLog("🔄 Redémarrage du service demandé par le CMS.")
                disconnectSocket()
                connectSocket()
                sendBroadcast(Intent(ACTION_RELOAD_PLAYER).setPackage(packageName))
            }

            s.on("reboot-device") {
                addLog("⚠️ Commande reboot-device reçue (non supporté sans root/MDM sur Android).")
            }

            s.connect()
        } catch (e: Exception) {
            addLog("❌ Exception Socket.IO : ${e.message}")
        }
    }

    private fun disconnectSocket() {
        telemetryJob?.cancel()
        socket?.disconnect()
        socket?.off()
        socket = null
    }

    private fun startTelemetryLoop() {
        telemetryJob?.cancel()
        telemetryJob = scope.launch {
            while (isActive) {
                delay(60_000L)
                if (socket?.connected() == true) {
                    emitTelemetry()
                }
            }
        }
    }

    private fun emitTelemetry() {
        val info = JSONObject().apply {
            put("ip", getLocalIpAddress())
            put("mac", config.deviceId)
            put("platform", "Android (${Build.MODEL})")
            put("osVersion", "Android ${Build.VERSION.RELEASE}")
            put("resolution", getScreenResolution())

            val am = getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
            val memInfo = ActivityManager.MemoryInfo()
            am.getMemoryInfo(memInfo)
            put("ramTotalMB", memInfo.totalMem / (1024 * 1024))
            put("ramFreeMB", memInfo.availMem / (1024 * 1024))

            val stat = StatFs(Environment.getDataDirectory().path)
            put("diskFreeMB", (stat.availableBlocksLong * stat.blockSizeLong) / (1024 * 1024))
        }
        socket?.emit("player-info-update", info)
    }

    private fun syncPlaylist(playlistData: JSONObject) {
        addLog("🔄 Synchronisation de la playlist...")
        playlistData.put("deviceId", config.deviceId)
        playlistData.put("serverUrl", config.serverUrl)
        playlistData.put("serverOnline", true)

        val urlsToDownload = mutableListOf<String>()
        playlistData.optString("backgroundUrl").takeIf { it.isNotBlank() }?.let { urlsToDownload.add(it) }
        playlistData.optString("splashScreenUrl").takeIf { it.isNotBlank() }?.let { urlsToDownload.add(it) }

        val items = playlistData.optJSONArray("items") ?: JSONArray()
        for (i in 0 until items.length()) {
            val item = items.optJSONObject(i) ?: continue
            item.optString("url").takeIf { it.isNotBlank() }?.let { urlsToDownload.add(it) }
            item.optString("audioUrl").takeIf { it.isNotBlank() }?.let { urlsToDownload.add(it) }
        }

        val uniqueUrls = urlsToDownload.distinct()
        var processed = 0

        fun downloadMedia(rawUrl: String): String {
            if (rawUrl.isBlank()) return rawUrl
            val relPath = buildRelativeMediaPath(rawUrl)
            val localFile = File(filesDir, "media/$relPath")
            if (!localFile.exists() || localFile.length() == 0L) {
                localFile.parentFile?.mkdirs()
                val fullUrl = resolveServerUrl(rawUrl)
                try {
                    val req = Request.Builder()
                        .url(fullUrl)
                        .addHeader("X-API-KEY", config.apiKey)
                        .build()
                    httpClient.newCall(req).execute().use { resp ->
                        if (resp.isSuccessful) {
                            resp.body?.byteStream()?.use { input ->
                                localFile.outputStream().use { output -> input.copyTo(output) }
                            }
                            addLog("📥 Téléchargé : $relPath")
                        } else {
                            addLog("⚠️ HTTP ${resp.code} pour $relPath")
                            return rawUrl
                        }
                    }
                } catch (e: Exception) {
                    addLog("❌ Échec téléchargement $relPath : ${e.message}")
                    localFile.delete()
                    return rawUrl
                }
            }
            processed++
            if (uniqueUrls.isNotEmpty()) {
                socket?.emit("player-status-update", JSONObject().apply {
                    put("downloading", true)
                    put("progress", (processed * 100) / uniqueUrls.size)
                })
            }
            return "./media/${relPath.replace("\\", "/")}"
        }

        playlistData.optString("backgroundUrl").takeIf { it.isNotBlank() }?.let {
            playlistData.put("localBackgroundUrl", downloadMedia(it))
        }
        playlistData.optString("splashScreenUrl").takeIf { it.isNotBlank() }?.let {
            playlistData.put("localSplashScreenUrl", downloadMedia(it))
        }

        for (i in 0 until items.length()) {
            val item = items.optJSONObject(i) ?: continue
            val url = item.optString("url")
            if (url.isNotBlank() && !url.startsWith("template:") && !url.startsWith("http")) {
                item.put("localUrl", downloadMedia(url))
            } else if (url.startsWith("http") && (url.contains("/media/") || url.contains("/api/admin/qrcode"))) {
                item.put("localUrl", downloadMedia(url))
            }
            val audioUrl = item.optString("audioUrl")
            if (audioUrl.isNotBlank()) {
                item.put("localAudioUrl", downloadMedia(audioUrl))
            }
        }

        // Sauvegarde playlist.json
        File(filesDir, "playlist.json").writeText(playlistData.toString(2))

        // Synchro offline Cantine, Réunions, Templates
        val siteId = playlistData.optString("siteId", "")
        fetchAndSaveJson("/api/player/canteen/current?deviceId=${config.deviceId}", "canteen.json")
        fetchAndSaveJson("/api/player/meetings/today?deviceId=${config.deviceId}&siteId=$siteId", "meetings.json")
        fetchAndSaveJson("/api/player/templates?siteId=$siteId", "templates.json")

        socket?.emit("player-status-update", JSONObject().apply { put("downloading", false) })
        addLog("✅ Playlist et données locales à jour.")
    }

    private fun fetchAndSaveJson(endpoint: String, targetFileName: String) {
        try {
            val req = Request.Builder()
                .url(resolveServerUrl(endpoint))
                .addHeader("X-API-KEY", config.apiKey)
                .build()
            httpClient.newCall(req).execute().use { resp ->
                if (resp.isSuccessful) {
                    val body = resp.body?.string() ?: return
                    if (body.isNotBlank() && body != "{}") {
                        File(filesDir, targetFileName).writeText(body)
                    }
                }
            }
        } catch (_: Exception) {
        }
    }

    private fun buildRelativeMediaPath(rawUrl: String): String {
        val clean = rawUrl.substringBefore('?')
        return when {
            clean.contains("/media/") -> URLDecoder.decode(clean.substringAfter("/media/"), "UTF-8")
            clean.contains("/img/") -> "img/" + URLDecoder.decode(clean.substringAfter("/img/"), "UTF-8")
            rawUrl.contains("/api/admin/qrcode") -> {
                val encoded = Base64.encodeToString(rawUrl.toByteArray(), Base64.URL_SAFE or Base64.NO_WRAP).take(30)
                "qrcodes/qr_$encoded.png"
            }
            else -> clean.substringAfterLast('/', "asset_${rawUrl.hashCode()}")
        }
    }

    private fun resolveServerUrl(url: String): String {
        val base = if (url.startsWith("http://") || url.startsWith("https://")) {
            url
        } else {
            "${config.serverUrl}${if (url.startsWith("/")) "" else "/"}$url"
        }
        return if (base.contains("apiKey=")) base else {
            val sep = if (base.contains("?")) "&" else "?"
            "$base${sep}apiKey=${config.apiKey}"
        }
    }

    private fun setServerOnlineStatus(online: Boolean) {
        try {
            val file = File(filesDir, "playlist.json")
            if (file.exists()) {
                val json = JSONObject(file.readText())
                if (json.optBoolean("serverOnline") != online) {
                    json.put("serverOnline", online)
                    file.writeText(json.toString(2))
                }
            }
        } catch (_: Exception) {
        }
    }

    private fun setSystemVolume(percent: Int) {
        try {
            val audioManager = getSystemService(Context.AUDIO_SERVICE) as AudioManager
            val max = audioManager.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
            val target = (max * percent / 100).coerceIn(0, max)
            audioManager.setStreamVolume(AudioManager.STREAM_MUSIC, target, 0)
            addLog("🔊 Volume réglé sur $percent% ($target/$max)")
        } catch (e: Exception) {
            addLog("⚠️ Erreur réglage volume : ${e.message}")
        }
    }

    private fun clearLocalCache() {
        addLog("🧹 Purge du cache local...")
        File(filesDir, "media").deleteRecursively()
        listOf("playlist.json", "canteen.json", "meetings.json", "templates.json", "alerts.json").forEach {
            File(filesDir, it).delete()
        }
        ensureInitialManifest()
        sendBroadcast(Intent(ACTION_RELOAD_PLAYER).setPackage(packageName))
    }

    private fun getLocalIpAddress(): String {
        try {
            val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
            val linkProps: LinkProperties? = cm.getLinkProperties(cm.activeNetwork)
            linkProps?.linkAddresses?.forEach { la ->
                val addr = la.address
                if (addr is Inet4Address && !addr.isLoopbackAddress) {
                    return addr.hostAddress ?: "Inconnue"
                }
            }
        } catch (_: Exception) {
        }
        return "Inconnue"
    }

    private fun getScreenResolution(): String {
        return try {
            val wm = getSystemService(Context.WINDOW_SERVICE) as WindowManager
            val metrics = DisplayMetrics()
            @Suppress("DEPRECATION")
            wm.defaultDisplay.getRealMetrics(metrics)
            "${metrics.widthPixels}x${metrics.heightPixels}"
        } catch (_: Exception) {
            "1920x1080"
        }
    }

    private fun addLog(message: String) {
        val ts = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.getDefault()).format(Date())
        val line = "[$ts] $message"
        Log.d("OmniSignSync", line)
        synchronized(logBuffer) {
            if (logBuffer.size >= 300) logBuffer.removeFirst()
            logBuffer.addLast(line)
        }
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                getString(R.string.notification_channel_name),
                NotificationManager.IMPORTANCE_LOW
            )
            getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
        }
    }

    private fun buildNotification(): Notification {
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle(getString(R.string.notification_title))
            .setContentText(getString(R.string.notification_text))
            .setSmallIcon(android.R.drawable.ic_media_play)
            .setOngoing(true)
            .build()
    }

    companion object {
        private const val CHANNEL_ID = "omnisign_sync_channel"
        private const val NOTIFICATION_ID = 1001

        const val ACTION_RECONNECT = "com.omnisign.android.ACTION_RECONNECT"
        const val ACTION_CLEAR_CACHE = "com.omnisign.android.ACTION_CLEAR_CACHE"
        const val ACTION_SCREEN_COMMAND = "com.omnisign.android.ACTION_SCREEN_COMMAND"
        const val EXTRA_SCREEN_COMMAND = "command"
        const val ACTION_TAKE_SCREENSHOT = "com.omnisign.android.ACTION_TAKE_SCREENSHOT"
        const val ACTION_SCREENSHOT_RESULT = "com.omnisign.android.ACTION_SCREENSHOT_RESULT"
        const val EXTRA_SCREENSHOT_BASE64 = "base64"
        const val ACTION_RELOAD_PLAYER = "com.omnisign.android.ACTION_RELOAD_PLAYER"
    }
}
