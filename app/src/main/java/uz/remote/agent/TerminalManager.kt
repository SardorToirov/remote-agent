package uz.remote.agent

import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.BatteryManager
import android.os.Build
import android.os.Environment
import android.os.StatFs
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okio.BufferedSink
import okio.source
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.net.URLEncoder
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

class TerminalManager(
    private val context: Context,
    private val httpClient: OkHttpClient,
    private val getActiveApiUrl: () -> String,
    private val onRequestLocation: () -> Unit,
    private val sendJson: (JSONObject) -> Unit
) {
    private val executor = Executors.newSingleThreadExecutor()

    @Volatile
    private var currentDir: File = Environment.getExternalStorageDirectory()

    fun getDeviceInfoJson(): JSONObject {
        val batIntent = context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        val level = batIntent?.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) ?: -1
        val scale = batIntent?.getIntExtra(BatteryManager.EXTRA_SCALE, 100) ?: 100
        val pct = if (level >= 0 && scale > 0) (level * 100) / scale else -1
        val status = batIntent?.getIntExtra(BatteryManager.EXTRA_STATUS, -1) ?: -1
        val charging = status == BatteryManager.BATTERY_STATUS_CHARGING || status == BatteryManager.BATTERY_STATUS_FULL

        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        val caps = cm.getNetworkCapabilities(cm.activeNetwork)
        val netType = when {
            caps == null -> "Offline"
            caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> "Wi-Fi"
            caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> "4G/5G"
            else -> "Net"
        }

        val stat = StatFs(Environment.getExternalStorageDirectory().path)
        val freeMb = (stat.availableBlocksLong * stat.blockSizeLong) / (1024 * 1024)
        val totalMb = (stat.blockCountLong * stat.blockSizeLong) / (1024 * 1024)

        return JSONObject().apply {
            put("battery", pct)
            put("charging", charging)
            put("network", netType)
            put("free_mb", freeMb)
            put("total_mb", totalMb)
            put("android", Build.VERSION.RELEASE)
            put("model", "${Build.MANUFACTURER} ${Build.MODEL}")
        }
    }

    fun execute(rawCmd: String, requestedCwd: String?) {
        executor.execute {
            if (!requestedCwd.isNullOrBlank()) {
                val cand = File(requestedCwd)
                if (cand.exists() && cand.isDirectory) currentDir = cand
            }

            val cmd = rawCmd.trim()
            if (cmd.isEmpty()) return@execute

            if (cmd.startsWith("cd ") && cmd.contains("&&")) {
                val parts = cmd.split("&&", limit = 2)
                if (handleCd(parts[0].trim().removePrefix("cd ").trim())) {
                    val nextPart = parts[1].trim()
                    if (nextPart == "ls") handleLs(null) else runShell(nextPart)
                }
                return@execute
            }

            when {
                cmd == "pwd" -> sendOutput(currentDir.absolutePath)
                cmd == "loc" || cmd == "gps" -> {
                    sendOutput("GPS koordinata olinmoqda (Xarita bo'limida yangilanadi)...")
                    onRequestLocation()
                }
                cmd == "info" -> {
                    val i = getDeviceInfoJson()
                    val text = buildString {
                        appendLine("Model: ${i.optString("model")} (Android ${i.optString("android")})")
                        appendLine("Batareya: ${i.optInt("battery")}% ${if (i.optBoolean("charging")) "(Zaryadda)" else ""}")
                        appendLine("Tarmoq: ${i.optString("network")} (${LocalWakeupServer.getLocalIpv4()})")
                        appendLine("Xotira: ${i.optLong("free_mb")} MB bo'sh / ${i.optLong("total_mb")} MB jami")
                    }.trim()
                    sendOutput(text)
                }
                cmd == "ls" -> handleLs(null)
                cmd.startsWith("ls ") -> handleLs(cmd.removePrefix("ls ").trim())
                cmd == "cd" -> {
                    currentDir = Environment.getExternalStorageDirectory()
                    sendOutput("Papka: ${currentDir.absolutePath}")
                }
                cmd.startsWith("cd ") -> handleCd(cmd.removePrefix("cd ").trim())
                cmd.startsWith("pull ") -> pullFile(cmd.removePrefix("pull ").trim())
                cmd.startsWith("download ") -> pullFile(cmd.removePrefix("download ").trim())
                else -> runShell(cmd)
            }
        }
    }

    fun pullFile(rawPath: String) {
        executor.execute {
            val cleaned = rawPath.trim().trim('"', '\'')
            val target = resolvePath(cleaned)
            if (!target.exists() || !target.isFile) {
                sendOutput("Fayl topilmadi: ${target.absolutePath}", isError = true)
                return@execute
            }
            if (!target.canRead()) {
                sendOutput("Faylni o'qishga ruxsat yo'q. Ilovada 'Fayl ko'chirish ruxsati' ni yoqing.", isError = true)
                return@execute
            }

            val api = getActiveApiUrl().ifBlank { AgentConfig.getApiUrl(context) }.trimEnd('/')
            val deviceId = AgentConfig.getOrCreateDeviceId(context)
            val token = AgentConfig.getDeviceToken(context)
            val encodedName = URLEncoder.encode(target.name, "UTF-8")
            val uploadUrl = "$api/api/files/upload?device_id=$deviceId&token=$token&filename=$encodedName"

            try {
                val body = object : RequestBody() {
                    override fun contentType() = "application/octet-stream".toMediaType()
                    override fun contentLength() = target.length()
                    override fun writeTo(sink: BufferedSink) {
                        target.source().use { src -> sink.writeAll(src) }
                    }
                }
                val req = Request.Builder().url(uploadUrl).post(body).build()
                httpClient.newCall(req).execute().use { resp ->
                    if (!resp.isSuccessful) {
                        sendOutput("Yuklashda xato (${resp.code})", isError = true)
                    }
                }
            } catch (e: Exception) {
                sendOutput("Ko'chirishda xato: ${e.message}", isError = true)
            }
        }
    }

    fun pushFile(url: String, pathOnly: String, filename: String, destDirPath: String) {
        executor.execute {
            try {
                val dir = resolvePath(destDirPath.ifBlank { "/sdcard/Download" })
                if (!dir.exists()) dir.mkdirs()
                val outFile = File(dir, filename)

                val activeApi = getActiveApiUrl().trimEnd('/')
                val effectiveBaseUrl = if (activeApi.isNotBlank() && pathOnly.isNotBlank()) {
                    "$activeApi$pathOnly"
                } else {
                    url
                }

                val deviceId = AgentConfig.getOrCreateDeviceId(context)
                val token = AgentConfig.getDeviceToken(context)
                val sep = if (effectiveBaseUrl.contains("?")) "&" else "?"
                val fullUrl = "$effectiveBaseUrl${sep}device_id=$deviceId&token=$token"

                val req = Request.Builder().url(fullUrl).get().build()
                httpClient.newCall(req).execute().use { resp ->
                    if (!resp.isSuccessful || resp.body == null) {
                        sendOutput("Faylni yuklab bo'lmadi (${resp.code})", isError = true)
                        return@execute
                    }
                    FileOutputStream(outFile).use { fos -> resp.body!!.byteStream().copyTo(fos) }
                }
                sendOutput("✔ Telefonga saqlandi: ${outFile.absolutePath}")
            } catch (e: Exception) {
                sendOutput("Telefonga yozishda xato: ${e.message}", isError = true)
            }
        }
    }

    private fun resolvePath(p: String): File {
        val clean = p.trim().trim('"', '\'')
        return if (clean.startsWith("/")) File(clean) else File(currentDir, clean)
    }

    private fun handleCd(arg: String): Boolean {
        val cleaned = arg.trim().trim('"', '\'')
        val target = when (cleaned) {
            ".." -> currentDir.parentFile ?: currentDir
            "~", "" -> Environment.getExternalStorageDirectory()
            else -> resolvePath(cleaned)
        }.canonicalFile

        if (!target.exists() || !target.isDirectory) {
            sendOutput("Papka topilmadi: ${target.absolutePath}", isError = true)
            return false
        }
        currentDir = target
        sendOutput("", isError = false)
        return true
    }

    private fun handleLs(arg: String?) {
        val dir = if (arg.isNullOrBlank()) currentDir else resolvePath(arg)
        if (!dir.exists() || !dir.isDirectory) {
            sendOutput("Papka topilmadi: ${dir.absolutePath}", isError = true)
            return
        }
        val list = dir.listFiles()
        if (list == null) {
            sendOutput("Papkaga kirish cheklangan. Ilovada 'Fayl ko'chirish ruxsati' ni yoqing.", isError = true)
            return
        }
        val sorted = list.sortedWith(compareBy<File>({ !it.isDirectory }, { it.name.lowercase() }))
        val arr = JSONArray()
        for (f in sorted.take(200)) {
            arr.put(JSONObject().apply {
                put("name", f.name)
                put("path", f.absolutePath)
                put("is_dir", f.isDirectory)
                put("size", if (f.isFile) f.length() else 0L)
            })
        }
        sendJson(JSONObject().apply {
            put("type", "file_list")
            put("cwd", dir.absolutePath)
            put("entries", arr)
        })
    }

    private fun runShell(cmd: String) {
        try {
            val pb = ProcessBuilder("/system/bin/sh", "-c", cmd)
            pb.directory(currentDir)
            pb.redirectErrorStream(true)
            val proc = pb.start()
            val finished = proc.waitFor(15, TimeUnit.SECONDS)
            if (!finished) {
                proc.destroyForcibly()
                sendOutput("Buyruq 15 soniyadan oshdi va to'xtatildi", isError = true)
                return
            }
            val output = proc.inputStream.bufferedReader().readText().take(16000)
            sendOutput(output.ifBlank { "(bajarildi)" }, isError = proc.exitValue() != 0)
        } catch (e: Exception) {
            sendOutput("Shell xatosi: ${e.message}", isError = true)
        }
    }

    private fun sendOutput(text: String, isError: Boolean = false) {
        sendJson(JSONObject().apply {
            put("type", "terminal_output")
            put("cwd", currentDir.absolutePath)
            put("output", text)
            put("is_error", isError)
        })
    }

    fun shutdown() {
        executor.shutdownNow()
    }
}
