package uz.remote.agent

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.os.Build
import android.os.Bundle
import android.os.CancellationSignal
import android.os.Handler
import android.os.Looper
import androidx.core.content.ContextCompat
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean

class LocationHelper(
    private val context: Context,
    private val getBattery: () -> Int,
    private val getNetwork: () -> String,
    private val sendJson: (JSONObject) -> Unit,
    private val sendError: (String) -> Unit,
    private val sendInfo: (String) -> Unit
) {
    private val mainHandler = Handler(Looper.getMainLooper())
    private val trackingActive = AtomicBoolean(false)
    private var liveListener: LocationListener? = null
    private var singleTimeoutRunnable: Runnable? = null
    private var activeCancelSignals = mutableListOf<CancellationSignal>()

    fun hasLocationPermission(): Boolean {
        val fine = ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED
        val coarse = ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED
        return fine || coarse
    }

    fun isTracking(): Boolean = trackingActive.get()

    @SuppressLint("MissingPermission")
    fun fetchSingleLocation() {
        if (!hasLocationPermission()) {
            sendError("Telefonda Lokatsiya (GPS) ruxsati berilmagan")
            return
        }

        val lm = context.getSystemService(Context.LOCATION_SERVICE) as LocationManager
        val gpsEnabled = try { lm.isProviderEnabled(LocationManager.GPS_PROVIDER) } catch (_: Exception) { false }
        val netEnabled = try { lm.isProviderEnabled(LocationManager.NETWORK_PROVIDER) } catch (_: Exception) { false }

        // 1. Avval eng yaxshi oxirgi saqlangan koordinatani darhol yuboramiz (tezkor javob)
        val bestLast = getBestLastKnown(lm)
        if (bestLast != null) {
            emitLocation(bestLast)
        }

        if (!gpsEnabled && !netEnabled) {
            if (bestLast == null) {
                sendError("Telefonda GPS (Геолокация) o'chirilgan")
            } else {
                sendInfo("GPS o'chirilgan — oxirgi saqlangan nuqta ko'rsatildi")
            }
            return
        }

        // 2. Yangi aniq koordinata so'rash (GPS + Network parallel)
        mainHandler.post {
            cancelPendingSingle()
            val deliveredFresh = AtomicBoolean(false)

            val providers = mutableListOf<String>()
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                try {
                    if (lm.allProviders.contains(LocationManager.FUSED_PROVIDER)) {
                        providers.add(LocationManager.FUSED_PROVIDER)
                    }
                } catch (_: Exception) {}
            }
            if (gpsEnabled) providers.add(LocationManager.GPS_PROVIDER)
            if (netEnabled) providers.add(LocationManager.NETWORK_PROVIDER)

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                for (prov in providers) {
                    try {
                        val cs = CancellationSignal()
                        activeCancelSignals.add(cs)
                        lm.getCurrentLocation(prov, cs, context.mainExecutor) { loc ->
                            if (loc != null) {
                                deliveredFresh.set(true)
                                emitLocation(loc)
                            }
                        }
                    } catch (_: Exception) {}
                }
            } else {
                for (prov in providers) {
                    try {
                        @Suppress("DEPRECATION")
                        lm.requestSingleUpdate(prov, object : LocationListener {
                            override fun onLocationChanged(location: Location) {
                                deliveredFresh.set(true)
                                emitLocation(location)
                            }
                            @Deprecated("Deprecated in Java")
                            override fun onStatusChanged(provider: String?, status: Int, extras: Bundle?) {}
                            override fun onProviderEnabled(provider: String) {}
                            override fun onProviderDisabled(provider: String) {}
                        }, Looper.getMainLooper())
                    } catch (_: Exception) {}
                }
            }

            val timeoutR = Runnable {
                cancelPendingSingle()
                if (!deliveredFresh.get() && bestLast == null) {
                    sendError("GPS signali topilmadi (bino ichida bo'lsa deraza yonida sinang)")
                }
            }
            singleTimeoutRunnable = timeoutR
            mainHandler.postDelayed(timeoutR, 15_000L)
        }
    }

    @SuppressLint("MissingPermission")
    fun startLiveTracking(intervalMs: Long = 8000L) {
        if (!hasLocationPermission()) {
            sendError("Telefonda Lokatsiya (GPS) ruxsati berilmagan")
            return
        }
        stopLiveTracking()
        val lm = context.getSystemService(Context.LOCATION_SERVICE) as LocationManager
        val safeInterval = intervalMs.coerceIn(3000L, 60_000L)

        getBestLastKnown(lm)?.let { emitLocation(it) }

        mainHandler.post {
            val listener = object : LocationListener {
                override fun onLocationChanged(location: Location) {
                    emitLocation(location)
                }
                @Deprecated("Deprecated in Java")
                override fun onStatusChanged(provider: String?, status: Int, extras: Bundle?) {}
                override fun onProviderEnabled(provider: String) {}
                override fun onProviderDisabled(provider: String) {}
            }
            liveListener = listener
            var registeredAny = false

            for (prov in listOf(LocationManager.GPS_PROVIDER, LocationManager.NETWORK_PROVIDER)) {
                try {
                    if (lm.isProviderEnabled(prov)) {
                        lm.requestLocationUpdates(prov, safeInterval, 3f, listener, Looper.getMainLooper())
                        registeredAny = true
                    }
                } catch (_: Exception) {}
            }

            if (registeredAny) {
                trackingActive.set(true)
                sendInfo("Jonli GPS kuzatuv yoqildi")
            } else {
                liveListener = null
                sendError("Telefonda GPS (Геолокация) o'chirilgan")
            }
        }
    }

    fun stopLiveTracking() {
        trackingActive.set(false)
        mainHandler.post {
            cancelPendingSingle()
            val listener = liveListener ?: return@post
            liveListener = null
            try {
                val lm = context.getSystemService(Context.LOCATION_SERVICE) as LocationManager
                lm.removeUpdates(listener)
            } catch (_: Exception) {}
        }
    }

    private fun cancelPendingSingle() {
        singleTimeoutRunnable?.let { mainHandler.removeCallbacks(it) }
        singleTimeoutRunnable = null
        activeCancelSignals.forEach {
            try { it.cancel() } catch (_: Exception) {}
        }
        activeCancelSignals.clear()
    }

    @SuppressLint("MissingPermission")
    private fun getBestLastKnown(lm: LocationManager): Location? {
        val candidates = mutableListOf<Location>()
        val provs = listOf(
            LocationManager.GPS_PROVIDER,
            LocationManager.NETWORK_PROVIDER,
            LocationManager.PASSIVE_PROVIDER
        )
        for (p in provs) {
            try {
                lm.getLastKnownLocation(p)?.let { candidates.add(it) }
            } catch (_: Exception) {}
        }
        if (candidates.isEmpty()) return null
        return candidates.maxByOrNull { loc ->
            // Yangiroq va aniqroq nuqtani tanlaymiz
            loc.time - (loc.accuracy.toLong() * 200L)
        }
    }

    private fun emitLocation(loc: Location) {
        val fmt = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US)
        val tsStr = fmt.format(Date(if (loc.time > 0) loc.time else System.currentTimeMillis()))
        val payload = JSONObject().apply {
            put("type", "location_update")
            put("lat", loc.latitude)
            put("lon", loc.longitude)
            put("accuracy", loc.accuracy.toDouble())
            put("altitude", loc.altitude)
            put("speed", loc.speed.toDouble())
            put("provider", loc.provider ?: "gps")
            put("battery", getBattery())
            put("network", getNetwork())
            put("recorded_at", tsStr)
        }
        sendJson(payload)
    }
}
