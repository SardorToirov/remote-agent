package uz.remote.agent

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import androidx.core.content.ContextCompat

class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Intent.ACTION_BOOT_COMPLETED &&
            intent.action != Intent.ACTION_MY_PACKAGE_REPLACED
        ) {
            return
        }
        if (!AgentConfig.isPaired(context)) return

        try {
            val svc = Intent(context, RemoteControlService::class.java).apply {
                action = RemoteControlService.ACTION_START
            }
            ContextCompat.startForegroundService(context, svc)
        } catch (_: Exception) {
            // Android 15+ fonda cheklagan bo'lsa, ilovani ochganda ishga tushadi
        }
    }
}
