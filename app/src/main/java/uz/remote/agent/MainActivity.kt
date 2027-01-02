package uz.remote.agent

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.os.PowerManager
import android.provider.Settings
import android.view.View
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import com.journeyapps.barcodescanner.ScanContract
import com.journeyapps.barcodescanner.ScanOptions
import okhttp3.Call
import okhttp3.Callback
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import org.json.JSONObject
import uz.remote.agent.databinding.ActivityMainBinding
import java.io.IOException
import java.util.concurrent.TimeUnit

class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
    private var permRequestTriggeredByButton = false

    private val httpClient = OkHttpClient.Builder()
        .connectTimeout(12, TimeUnit.SECONDS)
        .readTimeout(15, TimeUnit.SECONDS)
        .build()

    private val qrLauncher = registerForActivityResult(ScanContract()) { result ->
        val raw = result.contents
        if (!raw.isNullOrBlank()) handleQrResult(raw)
    }

    private val runtimePermsLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) {
        updatePermissionsSummary()
        val camOk = hasPerm(Manifest.permission.CAMERA)
        val micOk = hasPerm(Manifest.permission.RECORD_AUDIO)
        val gpsOk = hasPerm(Manifest.permission.ACCESS_FINE_LOCATION) || hasPerm(Manifest.permission.ACCESS_COARSE_LOCATION)
        if (permRequestTriggeredByButton && (!camOk || !micOk || !gpsOk)) {
            toast("Ba'zi ruxsatlar yopilgan — sozlamalardan yoqing")
            openAppSettings()
        }
        permRequestTriggeredByButton = false
    }

    private val screenConsentLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode == Activity.RESULT_OK && result.data != null) {
            AgentState.screenProjectionResultCode = result.resultCode
            AgentState.screenProjectionData = result.data
            toast("Ekran ulashishga tayyor")
            updatePermissionsSummary()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        AgentState.setListener { text, connected ->
            binding.tvStatus.text = text
            binding.tvBadge.text = if (connected) "Online" else "Wi-Fi Tayyor"
            val colorRes = if (connected) R.color.accent_green else R.color.accent_blue
            binding.tvBadge.setTextColor(ContextCompat.getColor(this, colorRes))
        }

        binding.btnScanQr.setOnClickListener {
            val options = ScanOptions().apply {
                setDesiredBarcodeFormats(ScanOptions.QR_CODE)
                setPrompt("4G/5G uchun PC paneldagi QR kodni skaner qiling")
                setBeepEnabled(false)
                setOrientationLocked(true)
            }
            qrLauncher.launch(options)
        }

        binding.btnToggleSettings.setOnClickListener {
            val showing = binding.settingsPanel.visibility == View.VISIBLE
            binding.settingsPanel.visibility = if (showing) View.GONE else View.VISIBLE
            binding.btnToggleSettings.text = if (showing) {
                "1 martalik ruxsatlarni yoqish ▾"
            } else {
                "1 martalik ruxsatlarni yoqish ▴"
            }
        }

        binding.btnRuntimePerms.setOnClickListener { requestEssentialPermissions(fromButton = true) }
        binding.btnBgLocation.setOnClickListener { requestBackgroundLocation() }
        binding.btnAppSettings.setOnClickListener { openAppSettings() }
        binding.btnStoragePerm.setOnClickListener { requestStorageAccess() }
        binding.btnAccessibility.setOnClickListener { startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)) }
        binding.btnBattery.setOnClickListener { requestIgnoreBatteryOptimization() }
        binding.btnScreenConsent.setOnClickListener {
            val mgr = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
            screenConsentLauncher.launch(mgr.createScreenCaptureIntent())
        }

        binding.btnReconnect.setOnClickListener { startAgentService(forceReconnect = true) }
        binding.btnStopService.setOnClickListener {
            startService(Intent(this, RemoteControlService::class.java).apply {
                action = RemoteControlService.ACTION_STOP
            })
        }
        binding.btnResetPairing.setOnClickListener {
            AgentConfig.clearPairing(this)
            updateDeviceInfo()
            startAgentService(forceReconnect = false)
            toast("Tozalandi — Wi-Fi orqali ulashga tayyor")
        }

        updateDeviceInfo()
        updatePermissionsSummary()

        // Fonda lokal Wi-Fi tinglashni darhol yoqamiz
        startAgentService(forceReconnect = false)

        // Birinchi kirishda kamera, mikrofon va GPS ruxsatini 1 marta so'raymiz
        val needBasic = !hasPerm(Manifest.permission.CAMERA) ||
            !hasPerm(Manifest.permission.RECORD_AUDIO) ||
            !hasPerm(Manifest.permission.ACCESS_FINE_LOCATION)
        if (needBasic) {
            requestEssentialPermissions(fromButton = false)
        }
    }

    override fun onResume() {
        super.onResume()
        updatePermissionsSummary()
        updateDeviceInfo()
    }

    override fun onDestroy() {
        AgentState.setListener(null)
        super.onDestroy()
    }

    private fun openAppSettings() {
        startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$packageName")))
    }

    private fun requestEssentialPermissions(fromButton: Boolean) {
        val perms = mutableListOf<String>()
        if (!hasPerm(Manifest.permission.CAMERA)) perms.add(Manifest.permission.CAMERA)
        if (!hasPerm(Manifest.permission.RECORD_AUDIO)) perms.add(Manifest.permission.RECORD_AUDIO)
        if (!hasPerm(Manifest.permission.ACCESS_FINE_LOCATION)) perms.add(Manifest.permission.ACCESS_FINE_LOCATION)
        if (!hasPerm(Manifest.permission.ACCESS_COARSE_LOCATION)) perms.add(Manifest.permission.ACCESS_COARSE_LOCATION)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU && !hasPerm(Manifest.permission.POST_NOTIFICATIONS)) {
            perms.add(Manifest.permission.POST_NOTIFICATIONS)
        }
        if (Build.VERSION.SDK_INT <= Build.VERSION_CODES.S_V2 && !hasPerm(Manifest.permission.READ_EXTERNAL_STORAGE)) {
            perms.add(Manifest.permission.READ_EXTERNAL_STORAGE)
        }
        if (perms.isEmpty()) {
            if (fromButton) toast("Kamera, Mikrofon va GPS ruxsati yoqilgan ✔")
            return
        }
        permRequestTriggeredByButton = fromButton
        runtimePermsLauncher.launch(perms.toTypedArray())
    }

    private fun requestBackgroundLocation() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
            toast("Bu Android versiyada alohida fonda GPS shart emas ✔")
            return
        }
        if (!hasPerm(Manifest.permission.ACCESS_FINE_LOCATION) && !hasPerm(Manifest.permission.ACCESS_COARSE_LOCATION)) {
            toast("Avval 'Kamera / Mikrofon / GPS ruxsati' tugmasini bosing")
            requestEssentialPermissions(fromButton = true)
            return
        }
        if (hasPerm(Manifest.permission.ACCESS_BACKGROUND_LOCATION)) {
            toast("Fonda GPS (Har doim) yoqilgan ✔")
            return
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            toast("Ruxsatlar → Геолокация → Разрешить в любом режиме ni tanlang")
            openAppSettings()
        } else {
            runtimePermsLauncher.launch(arrayOf(Manifest.permission.ACCESS_BACKGROUND_LOCATION))
        }
    }

    private fun requestStorageAccess() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            if (Environment.isExternalStorageManager()) {
                toast("Fayl ruxsati yoqilgan ✔")
                return
            }
            try {
                startActivity(Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION, Uri.parse("package:$packageName")))
            } catch (_: Exception) {
                startActivity(Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION))
            }
        } else {
            runtimePermsLauncher.launch(arrayOf(Manifest.permission.READ_EXTERNAL_STORAGE, Manifest.permission.WRITE_EXTERNAL_STORAGE))
        }
    }

    private fun requestIgnoreBatteryOptimization() {
        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        if (pm.isIgnoringBatteryOptimizations(packageName)) {
            toast("Batareya cheklovi o'chirilgan ✔")
            return
        }
        try {
            startActivity(Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:$packageName")))
        } catch (_: Exception) {
            startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
        }
    }

    private fun handleQrResult(rawJson: String) {
        try {
            val qr = JSONObject(rawJson)
            val api = qr.getString("api").trimEnd('/')
            val ws = qr.getString("ws").trimEnd('/')
            val ownerKey = qr.getString("owner_key")

            val deviceId = AgentConfig.getOrCreateDeviceId(this)
            val name = Build.MODEL
            val model = "${Build.MANUFACTURER} ${Build.MODEL}"

            val bodyJson = JSONObject().apply {
                put("owner_key", ownerKey)
                put("device_id", deviceId)
                put("name", name)
                put("model", model)
            }

            AgentState.update("Ulanmoqda...", false)

            val req = Request.Builder()
                .url("$api/api/pair")
                .post(bodyJson.toString().toRequestBody("application/json".toMediaType()))
                .build()

            httpClient.newCall(req).enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) {
                    runOnUiThread {
                        AgentState.update("Serverga ulanib bo'lmadi", false)
                        toast("Xato: ${e.message}")
                    }
                }

                override fun onResponse(call: Call, response: Response) {
                    val respText = response.body?.string().orEmpty()
                    runOnUiThread {
                        if (!response.isSuccessful) {
                            AgentState.update("QR rad etildi (${response.code})", false)
                            return@runOnUiThread
                        }
                        try {
                            val obj = JSONObject(respText)
                            val token = obj.getString("device_token")
                            AgentConfig.savePairing(this@MainActivity, api, ws, deviceId, token, name)
                            updateDeviceInfo()
                            startAgentService(forceReconnect = true)
                        } catch (_: Exception) {
                            AgentState.update("Javob xatosi", false)
                        }
                    }
                }
            })
        } catch (_: Exception) {
            toast("Noto'g'ri QR kod")
        }
    }

    private fun startAgentService(forceReconnect: Boolean) {
        val action = when {
            forceReconnect && AgentConfig.isPaired(this) -> RemoteControlService.ACTION_RECONNECT
            AgentConfig.isPaired(this) -> RemoteControlService.ACTION_START
            else -> RemoteControlService.ACTION_LISTEN_LOCAL
        }
        val intent = Intent(this, RemoteControlService::class.java).apply { this.action = action }
        ContextCompat.startForegroundService(this, intent)
    }

    private fun updateDeviceInfo() {
        val ip = LocalWakeupServer.getLocalIpv4()
        binding.tvLocalIp.text = ip
        binding.tvDeviceInfo.text = if (AgentConfig.isPaired(this)) {
            "Server: ${AgentConfig.getApiUrl(this)}  |  Port: ${LocalWakeupServer.HTTP_PORT}"
        } else {
            "Lokal port: ${LocalWakeupServer.HTTP_PORT} (PC Wi-Fi skaneriga tayyor)"
        }
    }

    private fun updatePermissionsSummary() {
        val camOk = hasPerm(Manifest.permission.CAMERA)
        val micOk = hasPerm(Manifest.permission.RECORD_AUDIO)
        val gpsOk = hasPerm(Manifest.permission.ACCESS_FINE_LOCATION) || hasPerm(Manifest.permission.ACCESS_COARSE_LOCATION)
        val bgGpsOk = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            hasPerm(Manifest.permission.ACCESS_BACKGROUND_LOCATION)
        } else gpsOk
        val accOk = RemoteAccessibilityService.isEnabled(this)
        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        val batOk = pm.isIgnoringBatteryOptimizations(packageName)
        val scrOk = AgentState.hasScreenConsent()
        val filesOk = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            Environment.isExternalStorageManager()
        } else {
            hasPerm(Manifest.permission.READ_EXTERNAL_STORAGE)
        }

        fun m(ok: Boolean) = if (ok) "● Yoqilgan" else "○ Yoqilmagan"
        binding.tvPermissionsSummary.text =
            "Kamera: ${m(camOk)}   |   Mikrofon: ${m(micOk)}\n" +
            "GPS: ${m(gpsOk)}   |   Fonda GPS: ${m(bgGpsOk)}\n" +
            "Fayllar: ${m(filesOk)}   |   Bosish: ${m(accOk)}\n" +
            "Batareya: ${m(batOk)}   |   Ekran: ${m(scrOk)}"
    }

    private fun hasPerm(p: String): Boolean =
        ContextCompat.checkSelfPermission(this, p) == PackageManager.PERMISSION_GRANTED

    private fun toast(msg: String) = Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
}
