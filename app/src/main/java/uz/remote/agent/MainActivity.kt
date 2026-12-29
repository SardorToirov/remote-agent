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
import android.os.PowerManager
import android.provider.Settings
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

class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
    private val httpClient = OkHttpClient()

    private val qrLauncher = registerForActivityResult(ScanContract()) { result ->
        val raw = result.contents
        if (raw.isNullOrBlank()) {
            toast("Skaner bekor qilindi")
            return@registerForActivityResult
        }
        handleQrResult(raw)
    }

    private val runtimePermsLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) {
        updatePermissionsSummary()
    }

    private val screenConsentLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode == Activity.RESULT_OK && result.data != null) {
            AgentState.screenProjectionResultCode = result.resultCode
            AgentState.screenProjectionData = result.data
            toast("Ekran ulashishga ruxsat saqlandi")
            updatePermissionsSummary()
        } else {
            toast("Ekran ruxsati berilmadi")
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        binding.etDeviceName.setText(AgentConfig.getDeviceName(this))

        AgentState.setListener { text, connected ->
            binding.tvStatus.text = text
            val colorRes = if (connected) R.color.accent_green else R.color.accent_amber
            binding.tvStatus.setTextColor(ContextCompat.getColor(this, colorRes))
        }

        binding.btnScanQr.setOnClickListener {
            val name = binding.etDeviceName.text?.toString()?.trim().orEmpty()
            if (name.isNotBlank()) AgentConfig.saveDeviceName(this, name)
            val options = ScanOptions().apply {
                setDesiredBarcodeFormats(ScanOptions.QR_CODE)
                setPrompt("PC paneldagi QR kodni ramka ichiga keltiring")
                setBeepEnabled(true)
                setOrientationLocked(true)
            }
            qrLauncher.launch(options)
        }

        binding.btnRuntimePerms.setOnClickListener { requestRuntimePermissions() }

        binding.btnAccessibility.setOnClickListener {
            startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
        }

        binding.btnBattery.setOnClickListener { requestIgnoreBatteryOptimization() }

        binding.btnScreenConsent.setOnClickListener {
            val mgr = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
            screenConsentLauncher.launch(mgr.createScreenCaptureIntent())
        }

        binding.btnStartService.setOnClickListener { startAgentService() }

        binding.btnStopService.setOnClickListener {
            val intent = Intent(this, RemoteControlService::class.java).apply {
                action = RemoteControlService.ACTION_STOP
            }
            startService(intent)
        }

        binding.btnResetPairing.setOnClickListener {
            val stopIntent = Intent(this, RemoteControlService::class.java).apply {
                action = RemoteControlService.ACTION_STOP
            }
            startService(stopIntent)
            AgentConfig.clearPairing(this)
            updateDeviceInfo()
            AgentState.update("Ulanmagan", false)
            toast("Bog'lanish tozalandi")
        }

        updateDeviceInfo()
        updatePermissionsSummary()

        if (AgentConfig.isPaired(this)) {
            startAgentService()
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

    private fun requestRuntimePermissions() {
        val perms = mutableListOf(
            Manifest.permission.CAMERA,
            Manifest.permission.RECORD_AUDIO
        )
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            perms.add(Manifest.permission.POST_NOTIFICATIONS)
        }
        runtimePermsLauncher.launch(perms.toTypedArray())
    }

    private fun requestIgnoreBatteryOptimization() {
        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        if (pm.isIgnoringBatteryOptimizations(packageName)) {
            toast("Batareya cheklovi allaqachon o'chirilgan")
            return
        }
        try {
            val intent = Intent(
                Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                Uri.parse("package:$packageName")
            )
            startActivity(intent)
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
            val name = binding.etDeviceName.text?.toString()?.trim().takeUnless { it.isNullOrBlank() }
                ?: Build.MODEL
            val model = "${Build.MANUFACTURER} ${Build.MODEL}"

            val bodyJson = JSONObject().apply {
                put("owner_key", ownerKey)
                put("device_id", deviceId)
                put("name", name)
                put("model", model)
            }

            AgentState.update("Serverda ro'yxatdan o'tmoqda...", false)

            val req = Request.Builder()
                .url("$api/api/pair")
                .post(bodyJson.toString().toRequestBody("application/json".toMediaType()))
                .build()

            httpClient.newCall(req).enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) {
                    runOnUiThread {
                        AgentState.update("Serverga ulanib bo'lmadi: ${e.message}", false)
                        toast("Xato: ${e.message}")
                    }
                }

                override fun onResponse(call: Call, response: Response) {
                    val respText = response.body?.string().orEmpty()
                    runOnUiThread {
                        if (!response.isSuccessful) {
                            AgentState.update("Pairing xatosi (${response.code})", false)
                            toast("Pairing xatosi: $respText")
                            return@runOnUiThread
                        }
                        try {
                            val obj = JSONObject(respText)
                            val token = obj.getString("device_token")
                            val status = obj.optString("status", "pending")

                            AgentConfig.savePairing(
                                ctx = this@MainActivity,
                                api = api,
                                ws = ws,
                                deviceId = deviceId,
                                token = token,
                                name = name,
                                status = status
                            )
                            updateDeviceInfo()
                            toast("Bog'landi! Endi PC panelda 'Tasdiqlash' ni bosing")
                            startAgentService()
                        } catch (e: Exception) {
                            AgentState.update("Javobni o'qishda xato", false)
                            toast("Xato: ${e.message}")
                        }
                    }
                }
            })
        } catch (e: Exception) {
            toast("Noto'g'ri QR kod! PC paneldagi QR kodni skaner qiling.")
        }
    }

    private fun startAgentService() {
        if (!AgentConfig.isPaired(this)) {
            toast("Avval PC paneldagi QR kodni skaner qiling")
            return
        }
        val intent = Intent(this, RemoteControlService::class.java).apply {
            action = RemoteControlService.ACTION_START
        }
        ContextCompat.startForegroundService(this, intent)
    }

    private fun updateDeviceInfo() {
        if (AgentConfig.isPaired(this)) {
            val api = AgentConfig.getApiUrl(this)
            val id = AgentConfig.getOrCreateDeviceId(this)
            val status = AgentConfig.getPairStatus(this)
            binding.tvDeviceInfo.text = "Server: $api\nID: $id\nHolat: $status"
        } else {
            binding.tvDeviceInfo.text = "Qurilma hali QR kod bilan bog'lanmagan"
        }
    }

    private fun updatePermissionsSummary() {
        val camOk = hasPerm(Manifest.permission.CAMERA)
        val micOk = hasPerm(Manifest.permission.RECORD_AUDIO)
        val accOk = RemoteAccessibilityService.isEnabled(this)
        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        val batOk = pm.isIgnoringBatteryOptimizations(packageName)
        val scrOk = AgentState.hasScreenConsent()

        val notifOk = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            hasPerm(Manifest.permission.POST_NOTIFICATIONS)
        } else true

        fun mark(ok: Boolean) = if (ok) "✅ Yoqilgan" else "❌ Yoqilmagan"

        binding.tvPermissionsSummary.text =
            "Kamera: ${mark(camOk)}\n" +
            "Mikrofon: ${mark(micOk)}\n" +
            "Bildirishnoma: ${mark(notifOk)}\n" +
            "Bosish (Accessibility): ${mark(accOk)}\n" +
            "Batareya cheklovi o'chirilgan: ${mark(batOk)}\n" +
            "Ekran ulashish ruxsati: ${mark(scrOk)}"
    }

    private fun hasPerm(p: String): Boolean =
        ContextCompat.checkSelfPermission(this, p) == PackageManager.PERMISSION_GRANTED

    private fun toast(msg: String) {
        Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
    }
}
