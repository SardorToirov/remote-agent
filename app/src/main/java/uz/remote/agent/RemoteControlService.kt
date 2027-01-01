package uz.remote.agent

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.net.ConnectivityManager
import android.net.Network
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString.Companion.toByteString
import org.json.JSONObject
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

class RemoteControlService : Service() {

    companion object {
        const val ACTION_START = "uz.remote.agent.ACTION_START"
        const val ACTION_RECONNECT = "uz.remote.agent.ACTION_RECONNECT"
        const val ACTION_STOP = "uz.remote.agent.ACTION_STOP"
        const val ACTION_START_SCREEN_NOW = "uz.remote.agent.ACTION_START_SCREEN_NOW"

        private const val CHANNEL_ID = "remote_agent_v3"
        private const val NOTIF_ID = 101
        private const val SCREEN_REQ_NOTIF_ID = 102
    }

    // pingInterval=0 -> Cloudflare/4G da OkHttp RFC ping bilan to'qnashmaslik uchun JSON heartbeat ishlatamiz
    private val client = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .pingInterval(0, TimeUnit.SECONDS)
        .readTimeout(0, TimeUnit.MILLISECONDS)
        .retryOnConnectionFailure(true)
        .build()

    private val handler = Handler(Looper.getMainLooper())
    private val cmdExecutor = Executors.newSingleThreadExecutor()
    private val connSeq = AtomicLong(0L)

    @Volatile
    private var webSocket: WebSocket? = null

    @Volatile
    private var isConnecting = false

    @Volatile
    private var lastActivityMs = 0L

    private var wsUrl: String = ""
    private var shouldRun = false
    private var reconnectDelay = 2000L
    private var reconnectRunnable: Runnable? = null
    private var mediaStreamer: DirectMediaStreamer? = null
    private var terminalManager: TerminalManager? = null
    private var networkCallback: ConnectivityManager.NetworkCallback? = null
    private var networkWatcherReady = false
    private var wakeLock: PowerManager.WakeLock? = null
    private var torchOn = false

    private val watchdogRunnable = object : Runnable {
        override fun run() {
            if (!shouldRun) return
            val ws = webSocket
            if (ws != null && AgentState.isConnected) {
                val idle = System.currentTimeMillis() - lastActivityMs
                if (idle > 45_000L) {
                    // Server 45 soniya javob bermadi -> qayta ulanish
                    connectWebSocket(force = true)
                } else {
                    sendJson(JSONObject().apply {
                        put("type", "ping")
                        put("ts", System.currentTimeMillis())
                    })
                }
            }
            handler.postDelayed(this, 15_000L)
        }
    }

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
        mediaStreamer = DirectMediaStreamer(
            context = this,
            sendBinary = { bytes -> sendBinaryFrame(bytes) },
            canSendMore = { (webSocket?.queueSize() ?: Long.MAX_VALUE) < 262_144L },
            sendInfo = { msg -> sendInfo(msg) },
            sendError = { msg -> sendError(msg) },
            onStopped = {
                releaseWakeLock()
                updateForegroundType(false, false, false)
            }
        )
        terminalManager = TerminalManager(
            context = this,
            httpClient = client,
            sendJson = { payload -> sendJson(payload) }
        )
        registerNetworkWatcher()
        handler.postDelayed(watchdogRunnable, 15_000L)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                stopAgent()
                return START_NOT_STICKY
            }
            ACTION_START_SCREEN_NOW -> {
                shouldRun = true
                promoteForeground(ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
                ensureConnected(force = false)
                cmdExecutor.execute { startScreenCaptureIfReady() }
                return START_STICKY
            }
        }

        if (!AgentConfig.isPaired(this)) {
            AgentState.update("Bog'lanmagan", false)
            stopSelf()
            return START_NOT_STICKY
        }

        shouldRun = true
        promoteForeground(ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        val force = intent?.action == ACTION_RECONNECT
        ensureConnected(force = force)
        return START_STICKY
    }

    private fun registerNetworkWatcher() {
        try {
            val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
            val cb = object : ConnectivityManager.NetworkCallback() {
                override fun onAvailable(network: Network) {
                    if (!networkWatcherReady) {
                        networkWatcherReady = true
                        return
                    }
                    handler.post {
                        if (shouldRun && !AgentState.isConnected && !isConnecting && webSocket == null) {
                            reconnectDelay = 2000L
                            connectWebSocket(force = false)
                        }
                    }
                }
            }
            cm.registerDefaultNetworkCallback(cb)
            networkCallback = cb
        } catch (_: Exception) {
        }
    }

    private fun buildWsUrl(): String {
        val baseWs = AgentConfig.getWsUrl(this)
        val deviceId = AgentConfig.getOrCreateDeviceId(this)
        val token = AgentConfig.getDeviceToken(this)
        return "$baseWs/ws/phone/$deviceId?token=$token"
    }

    private fun ensureConnected(force: Boolean) {
        if (!AgentConfig.isPaired(this)) return
        val targetUrl = buildWsUrl()
        val urlChanged = targetUrl != wsUrl
        wsUrl = targetUrl

        if (!force && !urlChanged && (AgentState.isConnected || isConnecting) && webSocket != null) {
            return
        }
        reconnectDelay = 2000L
        connectWebSocket(force = true)
    }

    private fun connectWebSocket(force: Boolean) {
        if (!shouldRun || wsUrl.isBlank()) return
        if (!force && (AgentState.isConnected || isConnecting) && webSocket != null) return

        cancelReconnect()
        val myId = connSeq.incrementAndGet()
        val oldWs = webSocket
        webSocket = null
        isConnecting = true
        if (oldWs != null) {
            try { oldWs.close(1000, "Replaced") } catch (_: Exception) {}
        }

        AgentState.update("Ulanmoqda...", false)
        val request = Request.Builder().url(wsUrl).build()
        val newWs = client.newWebSocket(request, object : WebSocketListener() {
            override fun onOpen(ws: WebSocket, response: Response) {
                if (connSeq.get() != myId) {
                    try { ws.close(1000, "Stale") } catch (_: Exception) {}
                    return
                }
                isConnecting = false
                reconnectDelay = 2000L
                lastActivityMs = System.currentTimeMillis()
                AgentState.update("Ulandi (Online)", true)
                updateNotification("PC bilan aloqa faol")
                sendDeviceInfo()
            }

            override fun onMessage(ws: WebSocket, text: String) {
                if (connSeq.get() != myId) return
                lastActivityMs = System.currentTimeMillis()
                handleServerMessage(text)
            }

            override fun onClosing(ws: WebSocket, code: Int, reason: String) {
                try { ws.close(code, reason) } catch (_: Exception) {}
            }

            override fun onClosed(ws: WebSocket, code: Int, reason: String) {
                if (connSeq.get() != myId) return
                isConnecting = false
                webSocket = null
                mediaStreamer?.stopAll()
                releaseWakeLock()
                when (code) {
                    4000 -> {}
                    4003 -> {
                        AgentState.update("PC da tasdiqlash kutilmoqda...", false)
                        scheduleReconnect(4000L)
                    }
                    4001 -> {
                        AgentState.update("Kalit mos emas — qayta QR skaner qiling", false)
                        shouldRun = false
                    }
                    else -> {
                        AgentState.update("Aloqa uzildi ($code). Qayta ulanmoqda...", false)
                        scheduleBackoffReconnect()
                    }
                }
            }

            override fun onFailure(ws: WebSocket, t: Throwable, response: Response?) {
                if (connSeq.get() != myId) return
                isConnecting = false
                webSocket = null
                mediaStreamer?.stopAll()
                releaseWakeLock()
                if (shouldRun) {
                    val code = response?.code
                    val detail = if (code != null) "HTTP $code" else (t.javaClass.simpleName)
                    AgentState.update("Qayta ulanmoqda ($detail)...", false)
                    updateNotification("Qayta ulanish kutilmoqda")
                    scheduleBackoffReconnect()
                }
            }
        })
        webSocket = newWs
    }

    private fun handleServerMessage(text: String) {
        try {
            val msg = JSONObject(text)
            when (msg.optString("type")) {
                "ping" -> sendJson(JSONObject().apply {
                    put("type", "pong")
                    put("ts", msg.optLong("ts", 0L))
                })
                "pong" -> {}
                "command" -> {
                    val action = msg.optString("action")
                    val params = msg.optJSONObject("params")
                    // Barcha og'ir buyruqlarni alohida oqimda bajaramiz — WebSocket hech qachon qotmaydi!
                    cmdExecutor.execute { handleCommand(action, params) }
                }
            }
        } catch (e: Exception) {
            sendError("Xabar xatosi: ${e.message}")
        }
    }

    private fun handleCommand(action: String, params: JSONObject?) {
        val acc = RemoteAccessibilityService.instance
        when (action) {
            "tap" -> {
                if (acc == null) return sendError("Ekranni bosish uchun Accessibility yoqilmagan")
                if (params != null) acc.performTap(params.optDouble("x", 0.5).toFloat(), params.optDouble("y", 0.5).toFloat())
            }
            "swipe" -> {
                if (acc == null) return sendError("Ekranni surish uchun Accessibility yoqilmagan")
                if (params != null) {
                    acc.performSwipe(
                        params.optDouble("x1", 0.5).toFloat(),
                        params.optDouble("y1", 0.5).toFloat(),
                        params.optDouble("x2", 0.5).toFloat(),
                        params.optDouble("y2", 0.5).toFloat(),
                        params.optLong("duration", 280L)
                    )
                }
            }
            "key" -> {
                if (acc == null) return sendError("Tugmalar uchun Accessibility yoqilmagan")
                if (params != null) acc.performKey(params.optString("action", ""))
            }
            "vibrate" -> {
                vibrate(params?.optLong("ms", 300L) ?: 300L)
                sendInfo("Vibratsiya bajarildi")
            }
            "torch_toggle" -> toggleTorch()
            "device_info" -> sendDeviceInfo()
            "terminal" -> {
                val cmd = params?.optString("cmd", "") ?: ""
                val cwd = params?.optString("cwd", "")
                terminalManager?.execute(cmd, cwd)
            }
            "file_pull" -> {
                val path = params?.optString("path", "") ?: ""
                if (path.isNotBlank()) terminalManager?.pullFile(path)
            }
            "file_push" -> {
                val url = params?.optString("url", "") ?: ""
                val filename = params?.optString("filename", "file.bin") ?: "file.bin"
                val dest = params?.optString("dest_dir", "/sdcard/Download") ?: "/sdcard/Download"
                if (url.isNotBlank()) terminalManager?.pushFile(url, filename, dest)
            }
            "start_camera" -> {
                if (!hasPermission(Manifest.permission.CAMERA)) {
                    return sendError("Telefonda Kamera ruxsati berilmagan (Ilova sozlamalaridan yoqing)")
                }
                val hasMic = hasPermission(Manifest.permission.RECORD_AUDIO)
                acquireWakeLock()
                updateForegroundType(includeCamera = true, includeMic = hasMic, includeScreen = false)
                mediaStreamer?.startCamera(params?.optString("facing", "back") ?: "back", includeAudio = hasMic)
            }
            "start_mic" -> {
                if (!hasPermission(Manifest.permission.RECORD_AUDIO)) {
                    return sendError("Telefonda Mikrofon ruxsati berilmagan (Ilova sozlamalaridan yoqing)")
                }
                acquireWakeLock()
                updateForegroundType(includeCamera = false, includeMic = true, includeScreen = false)
                mediaStreamer?.startMicOnly()
            }
            "start_screen" -> startScreenCaptureIfReady()
            "stop_stream" -> {
                mediaStreamer?.stopAll()
                releaseWakeLock()
                updateForegroundType(false, false, false)
            }
        }
    }

    private fun toggleTorch() {
        try {
            val cm = getSystemService(Context.CAMERA_SERVICE) as CameraManager
            val camId = cm.cameraIdList.firstOrNull { id ->
                cm.getCameraCharacteristics(id).get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true
            } ?: return sendError("Telefonda fonar topilmadi")
            torchOn = !torchOn
            cm.setTorchMode(camId, torchOn)
            sendInfo(if (torchOn) "Fonar yoqildi" else "Fonar o'chirildi")
        } catch (e: Exception) {
            sendError("Fonar xatosi: ${e.message}")
        }
    }

    private fun sendDeviceInfo() {
        val info = terminalManager?.getDeviceInfoJson() ?: return
        sendJson(JSONObject().apply {
            put("type", "device_info")
            put("info", info)
        })
    }

    private fun startScreenCaptureIfReady() {
        val consent = AgentState.consumeScreenConsent()
        if (consent == null) {
            sendError("Telefonda kelgan bildirishnomani bosib ekranni tasdiqlang")
            showScreenConsentNotification()
            return
        }
        acquireWakeLock()
        updateForegroundType(includeCamera = false, includeMic = false, includeScreen = true)
        mediaStreamer?.startScreen(consent.first, consent.second)
    }

    private fun acquireWakeLock() {
        try {
            if (wakeLock == null) {
                val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
                wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "RemoteAgent:StreamLock")
            }
            if (wakeLock?.isHeld == false) {
                wakeLock?.acquire(30 * 60 * 1000L)
            }
        } catch (_: Exception) {
        }
    }

    private fun releaseWakeLock() {
        try {
            if (wakeLock?.isHeld == true) wakeLock?.release()
        } catch (_: Exception) {
        }
    }

    private fun hasPermission(perm: String): Boolean =
        ContextCompat.checkSelfPermission(this, perm) == PackageManager.PERMISSION_GRANTED

    private fun sendJson(obj: JSONObject) {
        try { webSocket?.send(obj.toString()) } catch (_: Exception) {}
    }

    private fun sendBinaryFrame(bytes: ByteArray): Boolean {
        return try {
            webSocket?.send(bytes.toByteString()) ?: false
        } catch (_: Exception) {
            false
        }
    }

    private fun sendError(message: String) {
        sendJson(JSONObject().apply {
            put("type", "error")
            put("message", message)
        })
    }

    private fun sendInfo(message: String) {
        sendJson(JSONObject().apply {
            put("type", "info")
            put("message", message)
        })
    }

    private fun vibrate(ms: Long) {
        val dur = ms.coerceIn(50L, 3000L)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            val vm = getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as VibratorManager
            vm.defaultVibrator.vibrate(VibrationEffect.createOneShot(dur, VibrationEffect.DEFAULT_AMPLITUDE))
        } else {
            @Suppress("DEPRECATION")
            val v = getSystemService(Context.VIBRATOR_SERVICE) as Vibrator
            v.vibrate(VibrationEffect.createOneShot(dur, VibrationEffect.DEFAULT_AMPLITUDE))
        }
    }

    private fun scheduleBackoffReconnect() {
        scheduleReconnect(reconnectDelay)
        reconnectDelay = (reconnectDelay * 2).coerceAtMost(10_000L)
    }

    private fun scheduleReconnect(delayMs: Long) {
        cancelReconnect()
        if (!shouldRun) return
        val r = Runnable { connectWebSocket(force = false) }
        reconnectRunnable = r
        handler.postDelayed(r, delayMs)
    }

    private fun cancelReconnect() {
        reconnectRunnable?.let { handler.removeCallbacks(it) }
        reconnectRunnable = null
    }

    private fun createNotificationChannel() {
        val nm = getSystemService(NotificationManager::class.java)
        val ch = NotificationChannel(CHANNEL_ID, "Remote Agent", NotificationManager.IMPORTANCE_LOW)
        nm.createNotificationChannel(ch)
    }

    private fun buildNotification(text: String): Notification {
        val openIntent = Intent(this, MainActivity::class.java)
        val pi = PendingIntent.getActivity(this, 0, openIntent, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("Remote Agent")
            .setContentText(text)
            .setSmallIcon(android.R.drawable.ic_menu_mylocation)
            .setOngoing(true)
            .setContentIntent(pi)
            .build()
    }

    private fun updateNotification(text: String) {
        getSystemService(NotificationManager::class.java).notify(NOTIF_ID, buildNotification(text))
    }

    private fun showScreenConsentNotification() {
        val intent = Intent(this, ScreenCaptureRequestActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        val pi = PendingIntent.getActivity(this, 1, intent, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        val notif = NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("Ekran ulashish")
            .setContentText("Tasdiqlash uchun bosing")
            .setSmallIcon(android.R.drawable.ic_menu_view)
            .setAutoCancel(true)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setContentIntent(pi)
            .build()
        getSystemService(NotificationManager::class.java).notify(SCREEN_REQ_NOTIF_ID, notif)
    }

    private fun promoteForeground(typeMask: Int) {
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                ServiceCompat.startForeground(this, NOTIF_ID, buildNotification("Faol"), typeMask)
            } else {
                startForeground(NOTIF_ID, buildNotification("Faol"))
            }
        } catch (_: Exception) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                ServiceCompat.startForeground(this, NOTIF_ID, buildNotification("Faol"), ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
            }
        }
    }

    private fun updateForegroundType(includeCamera: Boolean, includeMic: Boolean, includeScreen: Boolean) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return
        var mask = ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            if (includeCamera && hasPermission(Manifest.permission.CAMERA)) mask = mask or ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA
            if (includeMic && hasPermission(Manifest.permission.RECORD_AUDIO)) mask = mask or ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
        }
        if (includeScreen) mask = mask or ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
        promoteForeground(mask)
    }

    private fun stopAgent() {
        shouldRun = false
        connSeq.incrementAndGet()
        isConnecting = false
        cancelReconnect()
        mediaStreamer?.stopAll()
        releaseWakeLock()
        try { webSocket?.close(1000, "Stopped") } catch (_: Exception) {}
        webSocket = null
        AgentState.update("Uzilgan", false)
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    override fun onDestroy() {
        shouldRun = false
        connSeq.incrementAndGet()
        isConnecting = false
        handler.removeCallbacks(watchdogRunnable)
        cancelReconnect()
        try {
            networkCallback?.let {
                (getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager).unregisterNetworkCallback(it)
            }
        } catch (_: Exception) {}
        mediaStreamer?.stopAll()
        releaseWakeLock()
        terminalManager?.shutdown()
        cmdExecutor.shutdownNow()
        try { webSocket?.close(1000, "Destroyed") } catch (_: Exception) {}
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null
}
