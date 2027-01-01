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
import org.json.JSONObject
import java.util.concurrent.TimeUnit

class RemoteControlService : Service() {

    companion object {
        const val ACTION_START = "uz.remote.agent.ACTION_START"
        const val ACTION_STOP = "uz.remote.agent.ACTION_STOP"
        const val ACTION_START_SCREEN_NOW = "uz.remote.agent.ACTION_START_SCREEN_NOW"

        private const val CHANNEL_ID = "remote_agent_v2"
        private const val NOTIF_ID = 101
        private const val SCREEN_REQ_NOTIF_ID = 102
    }

    private val client = OkHttpClient.Builder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .pingInterval(15, TimeUnit.SECONDS)
        .readTimeout(0, TimeUnit.MILLISECONDS)
        .retryOnConnectionFailure(true)
        .build()

    private val handler = Handler(Looper.getMainLooper())
    private var webSocket: WebSocket? = null
    private var wsUrl: String = ""
    private var shouldRun = false
    private var reconnectDelay = 1000L
    private var reconnectRunnable: Runnable? = null
    private var webRtcManager: WebRtcManager? = null
    private var terminalManager: TerminalManager? = null
    private var networkCallback: ConnectivityManager.NetworkCallback? = null
    private var torchOn = false

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
        webRtcManager = WebRtcManager(
            context = this,
            sendSignal = { payload -> sendJson(payload) },
            onStreamStopped = { updateForegroundType(false, false, false) }
        )
        terminalManager = TerminalManager(
            context = this,
            httpClient = client,
            sendJson = { payload -> sendJson(payload) }
        )
        registerNetworkWatcher()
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
                ensureConnected()
                startScreenCaptureIfReady()
                return START_STICKY
            }
        }

        if (!AgentConfig.isPaired(this)) {
            AgentState.update("Bog'lanmagan", false)
            stopSelf()
            return START_NOT_STICKY
        }

        shouldRun = true
        reconnectDelay = 1000L
        promoteForeground(ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)

        val baseWs = AgentConfig.getWsUrl(this)
        val deviceId = AgentConfig.getOrCreateDeviceId(this)
        val token = AgentConfig.getDeviceToken(this)
        wsUrl = "$baseWs/ws/phone/$deviceId?token=$token"

        connectWebSocket()
        return START_STICKY
    }

    private fun registerNetworkWatcher() {
        try {
            val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
            val cb = object : ConnectivityManager.NetworkCallback() {
                override fun onAvailable(network: Network) {
                    if (shouldRun && !AgentState.isConnected) {
                        reconnectDelay = 1000L
                        handler.post { connectWebSocket() }
                    }
                }
            }
            cm.registerDefaultNetworkCallback(cb)
            networkCallback = cb
        } catch (_: Exception) {
        }
    }

    private fun ensureConnected() {
        if (webSocket == null && AgentConfig.isPaired(this)) {
            val baseWs = AgentConfig.getWsUrl(this)
            val deviceId = AgentConfig.getOrCreateDeviceId(this)
            val token = AgentConfig.getDeviceToken(this)
            wsUrl = "$baseWs/ws/phone/$deviceId?token=$token"
            connectWebSocket()
        }
    }

    private fun connectWebSocket() {
        if (!shouldRun || wsUrl.isBlank()) return
        cancelReconnect()

        try { webSocket?.cancel() } catch (_: Exception) {}

        AgentState.update("Ulanmoqda...", false)
        val request = Request.Builder().url(wsUrl).build()
        webSocket = client.newWebSocket(request, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                reconnectDelay = 1000L
                AgentState.update("Ulandi (Online)", true)
                updateNotification("PC bilan aloqa faol")
                sendDeviceInfo()
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                handleServerMessage(text)
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                if (this@RemoteControlService.webSocket === webSocket) {
                    this@RemoteControlService.webSocket = null
                }
                when (code) {
                    4000 -> { /* Yangi socket almashtirdi */ }
                    4003 -> {
                        AgentState.update("PC da tasdiqlash kutilmoqda...", false)
                        scheduleReconnect(3000L)
                    }
                    4001 -> {
                        AgentState.update("Qayta QR skaner qiling", false)
                        shouldRun = false
                    }
                    else -> {
                        AgentState.update("Qayta ulanmoqda...", false)
                        scheduleBackoffReconnect()
                    }
                }
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                if (this@RemoteControlService.webSocket === webSocket) {
                    this@RemoteControlService.webSocket = null
                }
                if (shouldRun) {
                    AgentState.update("Qayta ulanmoqda...", false)
                    updateNotification("Aloqa kutilmoqda")
                    scheduleBackoffReconnect()
                }
            }
        })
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
                "command" -> handleCommand(msg.optString("action"), msg.optJSONObject("params"))
                "webrtc_answer" -> {
                    val sdp = msg.optJSONObject("sdp")?.optString("sdp") ?: ""
                    if (sdp.isNotBlank()) webRtcManager?.handleAnswer(sdp)
                }
                "webrtc_ice" -> {
                    val cand = msg.optJSONObject("candidate") ?: return
                    webRtcManager?.addIceCandidate(
                        cand.optString("sdpMid", "0"),
                        cand.optInt("sdpMLineIndex", 0),
                        cand.optString("candidate", "")
                    )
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
                if (!hasPermission(Manifest.permission.CAMERA)) return sendError("Telefonda Kamera ruxsati berilmagan")
                val hasMic = hasPermission(Manifest.permission.RECORD_AUDIO)
                updateForegroundType(includeCamera = true, includeMic = hasMic, includeScreen = false)
                webRtcManager?.startCamera(params?.optString("facing", "back") ?: "back", includeAudio = hasMic)
            }
            "start_mic" -> {
                if (!hasPermission(Manifest.permission.RECORD_AUDIO)) return sendError("Telefonda Mikrofon ruxsati berilmagan")
                updateForegroundType(includeCamera = false, includeMic = true, includeScreen = false)
                webRtcManager?.startMic()
            }
            "start_screen" -> startScreenCaptureIfReady()
            "stop_stream" -> {
                webRtcManager?.stopStream()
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
        updateForegroundType(includeCamera = false, includeMic = false, includeScreen = true)
        webRtcManager?.startScreen(consent.second)
    }

    private fun hasPermission(perm: String): Boolean =
        ContextCompat.checkSelfPermission(this, perm) == PackageManager.PERMISSION_GRANTED

    private fun sendJson(obj: JSONObject) {
        try { webSocket?.send(obj.toString()) } catch (_: Exception) {}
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
        reconnectDelay = (reconnectDelay * 2).coerceAtMost(4000L)
    }

    private fun scheduleReconnect(delayMs: Long) {
        cancelReconnect()
        if (!shouldRun) return
        val r = Runnable { connectWebSocket() }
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
        cancelReconnect()
        webRtcManager?.stopStream()
        try { webSocket?.close(1000, "Stopped") } catch (_: Exception) {}
        webSocket = null
        AgentState.update("Uzilgan", false)
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    override fun onDestroy() {
        shouldRun = false
        cancelReconnect()
        try {
            networkCallback?.let {
                (getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager).unregisterNetworkCallback(it)
            }
        } catch (_: Exception) {}
        webRtcManager?.release()
        terminalManager?.shutdown()
        try { webSocket?.close(1000, "Destroyed") } catch (_: Exception) {}
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null
}
