package uz.remote.agent

import android.content.Intent
import android.os.Handler
import android.os.Looper

object AgentState {
    private val mainHandler = Handler(Looper.getMainLooper())

    @Volatile
    var statusText: String = "Ulanmagan"
        private set

    @Volatile
    var isConnected: Boolean = false
        private set

    @Volatile
    var screenProjectionResultCode: Int = 0

    @Volatile
    var screenProjectionData: Intent? = null

    @Volatile
    private var listener: ((String, Boolean) -> Unit)? = null

    fun setListener(cb: ((String, Boolean) -> Unit)?) {
        listener = cb
        cb?.let { mainHandler.post { it(statusText, isConnected) } }
    }

    fun update(status: String, connected: Boolean = isConnected) {
        statusText = status
        isConnected = connected
        val cb = listener ?: return
        mainHandler.post { cb(status, connected) }
    }

    fun hasScreenConsent(): Boolean =
        screenProjectionResultCode != 0 && screenProjectionData != null

    fun consumeScreenConsent(): Pair<Int, Intent>? {
        val code = screenProjectionResultCode
        val data = screenProjectionData ?: return null
        // Android 14+ da bitta MediaProjection ruxsat tokeni qayta ishlatilmaydi
        screenProjectionResultCode = 0
        screenProjectionData = null
        return code to data
    }
}
