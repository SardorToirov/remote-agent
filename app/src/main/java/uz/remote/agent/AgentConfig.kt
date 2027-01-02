package uz.remote.agent

import android.content.Context
import android.provider.Settings
import java.util.UUID

object AgentConfig {
    private const val PREFS_NAME = "remote_cfg_v4"
    private const val KEY_API = "api"
    private const val KEY_WS = "ws"
    private const val KEY_FALLBACK_API = "fallback_api"
    private const val KEY_FALLBACK_WS = "fallback_ws"
    private const val KEY_DEVICE_ID = "device_id"
    private const val KEY_DEVICE_TOKEN = "device_token"
    private const val KEY_DEVICE_NAME = "device_name"

    private fun prefs(ctx: Context) = ctx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    fun getOrCreateDeviceId(ctx: Context): String {
        val p = prefs(ctx)
        val existing = p.getString(KEY_DEVICE_ID, null)
        if (!existing.isNullOrBlank()) return existing
        val androidId = Settings.Secure.getString(ctx.contentResolver, Settings.Secure.ANDROID_ID)
        val generated = if (!androidId.isNullOrBlank()) "and-$androidId" else "and-${UUID.randomUUID().toString().take(12)}"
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
        fallbackApi: String = "",
        fallbackWs: String = ""
    ) {
        prefs(ctx).edit()
            .putString(KEY_API, api.trimEnd('/'))
            .putString(KEY_WS, ws.trimEnd('/'))
            .putString(KEY_FALLBACK_API, fallbackApi.trimEnd('/'))
            .putString(KEY_FALLBACK_WS, fallbackWs.trimEnd('/'))
            .putString(KEY_DEVICE_ID, deviceId)
            .putString(KEY_DEVICE_TOKEN, token)
            .putString(KEY_DEVICE_NAME, name)
            .apply()
    }

    fun getApiUrl(ctx: Context): String = prefs(ctx).getString(KEY_API, "") ?: ""
    fun getWsUrl(ctx: Context): String = prefs(ctx).getString(KEY_WS, "") ?: ""
    fun getFallbackApiUrl(ctx: Context): String = prefs(ctx).getString(KEY_FALLBACK_API, "") ?: ""
    fun getFallbackWsUrl(ctx: Context): String = prefs(ctx).getString(KEY_FALLBACK_WS, "") ?: ""
    fun getDeviceToken(ctx: Context): String = prefs(ctx).getString(KEY_DEVICE_TOKEN, "") ?: ""
    fun getDeviceName(ctx: Context): String = prefs(ctx).getString(KEY_DEVICE_NAME, null) ?: android.os.Build.MODEL

    fun isPaired(ctx: Context): Boolean =
        getWsUrl(ctx).isNotBlank() && getDeviceToken(ctx).isNotBlank()

    fun clearPairing(ctx: Context) {
        val id = getOrCreateDeviceId(ctx)
        prefs(ctx).edit().clear().putString(KEY_DEVICE_ID, id).apply()
    }
}
