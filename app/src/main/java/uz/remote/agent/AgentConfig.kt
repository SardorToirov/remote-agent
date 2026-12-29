package uz.remote.agent

import android.content.Context
import android.provider.Settings
import java.util.UUID

object AgentConfig {
    private const val PREFS_NAME = "remote_cfg"
    private const val KEY_API = "api"
    private const val KEY_WS = "ws"
    private const val KEY_DEVICE_ID = "device_id"
    private const val KEY_DEVICE_TOKEN = "device_token"
    private const val KEY_DEVICE_NAME = "device_name"
    private const val KEY_PAIR_STATUS = "pair_status"

    private fun prefs(ctx: Context) = ctx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    fun getOrCreateDeviceId(ctx: Context): String {
        val p = prefs(ctx)
        val existing = p.getString(KEY_DEVICE_ID, null)
        if (!existing.isNullOrBlank()) return existing

        val androidId = Settings.Secure.getString(ctx.contentResolver, Settings.Secure.ANDROID_ID)
        val generated = if (!androidId.isNullOrBlank()) {
            "and-$androidId"
        } else {
            "and-${UUID.randomUUID().toString().take(12)}"
        }
        p.edit().putString(KEY_DEVICE_ID, generated).apply()
        return generated
    }

    fun savePairing(
        ctx: Context,
        api: String,
        ws: String,
        deviceId: String,
        token: String,
        name: String,
        status: String
    ) {
        prefs(ctx).edit()
            .putString(KEY_API, api.trimEnd('/'))
            .putString(KEY_WS, ws.trimEnd('/'))
            .putString(KEY_DEVICE_ID, deviceId)
            .putString(KEY_DEVICE_TOKEN, token)
            .putString(KEY_DEVICE_NAME, name)
            .putString(KEY_PAIR_STATUS, status)
            .apply()
    }

    fun saveDeviceName(ctx: Context, name: String) {
        prefs(ctx).edit().putString(KEY_DEVICE_NAME, name).apply()
    }

    fun getDeviceName(ctx: Context): String =
        prefs(ctx).getString(KEY_DEVICE_NAME, null) ?: android.os.Build.MODEL

    fun getApiUrl(ctx: Context): String = prefs(ctx).getString(KEY_API, "") ?: ""
    fun getWsUrl(ctx: Context): String = prefs(ctx).getString(KEY_WS, "") ?: ""
    fun getDeviceToken(ctx: Context): String = prefs(ctx).getString(KEY_DEVICE_TOKEN, "") ?: ""
    fun getPairStatus(ctx: Context): String = prefs(ctx).getString(KEY_PAIR_STATUS, "none") ?: "none"

    fun setPairStatus(ctx: Context, status: String) {
        prefs(ctx).edit().putString(KEY_PAIR_STATUS, status).apply()
    }

    fun isPaired(ctx: Context): Boolean =
        getWsUrl(ctx).isNotBlank() && getDeviceToken(ctx).isNotBlank()

    fun clearPairing(ctx: Context) {
        val id = getOrCreateDeviceId(ctx)
        val name = getDeviceName(ctx)
        prefs(ctx).edit()
            .clear()
            .putString(KEY_DEVICE_ID, id)
            .putString(KEY_DEVICE_NAME, name)
            .apply()
    }
}
