package uz.remote.agent

import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.ImageFormat
import android.graphics.PixelFormat
import android.graphics.Rect
import android.graphics.YuvImage
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.Image
import android.media.ImageReader
import android.media.MediaRecorder
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Handler
import android.os.HandlerThread
import android.util.DisplayMetrics
import android.view.WindowManager
import java.io.ByteArrayOutputStream
import java.util.concurrent.atomic.AtomicBoolean

class DirectMediaStreamer(
    private val context: Context,
    private val sendBinary: (ByteArray) -> Boolean,
    private val canSendMore: () -> Boolean,
    private val sendInfo: (String) -> Unit,
    private val sendError: (String) -> Unit,
    private val onStopped: () -> Unit = {}
) {
    // Camera state
    private var camThread: HandlerThread? = null
    private var camHandler: Handler? = null
    private var cameraDevice: CameraDevice? = null
    private var captureSession: CameraCaptureSession? = null
    private var camImageReader: ImageReader? = null
    private var camSensorRotCode: Byte = 1
    private var lastCamFrameTs: Long = 0L

    // Screen state
    private var scrThread: HandlerThread? = null
    private var scrHandler: Handler? = null
    private var mediaProjection: MediaProjection? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var scrImageReader: ImageReader? = null
    private var lastScrFrameTs: Long = 0L

    // Mic state
    private val micRunning = AtomicBoolean(false)
    private var micThread: Thread? = null
    private var audioRecord: AudioRecord? = null

    @Synchronized
    @SuppressLint("MissingPermission")
    fun startCamera(facing: String, includeAudio: Boolean) {
        stopAllInternal()

        try {
            val cm = context.getSystemService(Context.CAMERA_SERVICE) as CameraManager
            val wantFacing = if (facing.equals("front", ignoreCase = true)) {
                CameraCharacteristics.LENS_FACING_FRONT
            } else {
                CameraCharacteristics.LENS_FACING_BACK
            }

            val camId = cm.cameraIdList.firstOrNull { id ->
                cm.getCameraCharacteristics(id).get(CameraCharacteristics.LENS_FACING) == wantFacing
            } ?: cm.cameraIdList.firstOrNull()

            if (camId == null) {
                sendError("Telefonda kamera topilmadi")
                return
            }

            val chars = cm.getCameraCharacteristics(camId)
            val sensorOrientation = chars.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 90
            camSensorRotCode = (((sensorOrientation / 90) % 4 + 4) % 4).toByte()

            val t = HandlerThread("CameraStreamThread").apply { start() }
            camThread = t
            val h = Handler(t.looper)
            camHandler = h

            val reader = ImageReader.newInstance(640, 480, ImageFormat.YUV_420_888, 2)
            camImageReader = reader
            reader.setOnImageAvailableListener({ r ->
                val img = try { r.acquireLatestImage() } catch (_: Exception) { null } ?: return@setOnImageAvailableListener
                try {
                    val now = System.currentTimeMillis()
                    if (now - lastCamFrameTs >= 100L && canSendMore()) {
                        lastCamFrameTs = now
                        val jpeg = yuv420ToJpeg(img, 58)
                        if (jpeg != null) {
                            val packet = ByteArray(2 + jpeg.size)
                            packet[0] = 1
                            packet[1] = camSensorRotCode
                            System.arraycopy(jpeg, 0, packet, 2, jpeg.size)
                            sendBinary(packet)
                        }
                    }
                } catch (_: Exception) {
                } finally {
                    try { img.close() } catch (_: Exception) {}
                }
            }, h)

            cm.openCamera(camId, object : CameraDevice.StateCallback() {
                override fun onOpened(camera: CameraDevice) {
                    cameraDevice = camera
                    try {
                        val surface = reader.surface
                        val reqBuilder = camera.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW).apply {
                            addTarget(surface)
                        }
                        @Suppress("DEPRECATION")
                        camera.createCaptureSession(
                            listOf(surface),
                            object : CameraCaptureSession.StateCallback() {
                                override fun onConfigured(session: CameraCaptureSession) {
                                    captureSession = session
                                    try {
                                        session.setRepeatingRequest(reqBuilder.build(), null, h)
                                        sendInfo("Kamera yoqildi (${if (wantFacing == CameraCharacteristics.LENS_FACING_FRONT) "Old" else "Orqa"})")
                                    } catch (e: Exception) {
                                        sendError("Kamera oqim xatosi: ${e.message}")
                                    }
                                }

                                override fun onConfigureFailed(session: CameraCaptureSession) {
                                    sendError("Kamera sessiyasi sozlanmadi")
                                }
                            },
                            h
                        )
                    } catch (e: Exception) {
                        sendError("Kamera sessiya xatosi: ${e.message}")
                    }
                }

                override fun onDisconnected(camera: CameraDevice) {
                    try { camera.close() } catch (_: Exception) {}
                    sendError("Kamera boshqa ilova tomonidan uzildi")
                }

                override fun onError(camera: CameraDevice, error: Int) {
                    try { camera.close() } catch (_: Exception) {}
                    val msg = when (error) {
                        ERROR_CAMERA_IN_USE -> "Kamera band"
                        ERROR_CAMERA_DISABLED -> "Kamera tizim tomonidan bloklangan (fonda cheklov)"
                        else -> "Kamera xato kodi: $error"
                    }
                    sendError(msg)
                }
            }, h)

            if (includeAudio) {
                startMicInternal()
            }
        } catch (se: SecurityException) {
            stopAllInternal()
            sendError("Kamera ruxsati bloklangan: telefon sozlamalaridan ruxsat bering")
        } catch (e: Exception) {
            stopAllInternal()
            sendError("Kamerani ochib bo'lmadi: ${e.message}")
        }
    }

    @Synchronized
    fun startMicOnly() {
        stopAllInternal()
        startMicInternal()
    }

    @SuppressLint("MissingPermission")
    private fun startMicInternal() {
        if (micRunning.get()) return
        val sampleRate = 16000
        val minBuf = AudioRecord.getMinBufferSize(
            sampleRate,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT
        )
        if (minBuf <= 0) {
            sendError("Mikrofon buferi yaratilmadi")
            return
        }
        val bufSize = (minBuf * 2).coerceAtLeast(6400)

        var rec: AudioRecord? = null
        for (source in intArrayOf(MediaRecorder.AudioSource.MIC, MediaRecorder.AudioSource.VOICE_COMMUNICATION)) {
            try {
                val candidate = AudioRecord(
                    source,
                    sampleRate,
                    AudioFormat.CHANNEL_IN_MONO,
                    AudioFormat.ENCODING_PCM_16BIT,
                    bufSize
                )
                if (candidate.state == AudioRecord.STATE_INITIALIZED) {
                    rec = candidate
                    break
                } else {
                    candidate.release()
                }
            } catch (_: Exception) {
            }
        }

        if (rec == null) {
            sendError("Mikrofonni ishga tushirib bo'lmadi (ruxsat yoki fonda cheklov)")
            return
        }

        audioRecord = rec
        micRunning.set(true)

        val t = Thread({
            try {
                rec.startRecording()
                sendInfo("Mikrofon yoqildi")
                val chunk = ByteArray(3200) // ~100ms @ 16kHz 16-bit mono
                while (micRunning.get()) {
                    val read = rec.read(chunk, 0, chunk.size)
                    if (read > 0 && canSendMore()) {
                        val packet = ByteArray(1 + read)
                        packet[0] = 2
                        System.arraycopy(chunk, 0, packet, 1, read)
                        sendBinary(packet)
                    }
                }
            } catch (e: Exception) {
                if (micRunning.get()) {
                    sendError("Mikrofon xatosi: ${e.message}")
                }
            } finally {
                try { rec.stop() } catch (_: Exception) {}
                try { rec.release() } catch (_: Exception) {}
            }
        }, "MicStreamThread")
        micThread = t
        t.start()
    }

    @Synchronized
    @Suppress("DEPRECATION")
    fun startScreen(resultCode: Int, data: Intent) {
        stopAllInternal()
        try {
            val mgr = context.getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
            val proj = mgr.getMediaProjection(resultCode, data)
            if (proj == null) {
                sendError("Ekran ulashish tokeni eskirgan, qayta ruxsat bering")
                return
            }
            mediaProjection = proj

            val t = HandlerThread("ScreenStreamThread").apply { start() }
            scrThread = t
            val h = Handler(t.looper)
            scrHandler = h

            // Android 14+ talabi: createVirtualDisplay dan OLDIN registerCallback chaqirilishi shart
            proj.registerCallback(object : MediaProjection.Callback() {
                override fun onStop() {
                    stopAll()
                    onStopped()
                }
            }, h)

            val wm = context.getSystemService(Context.WINDOW_SERVICE) as WindowManager
            val dm = DisplayMetrics()
            wm.defaultDisplay.getRealMetrics(dm)
            val srcW = dm.widthPixels.coerceAtLeast(360)
            val srcH = dm.heightPixels.coerceAtLeast(640)
            val scale = (540f / srcW.coerceAtMost(srcH)).coerceAtMost(1f)
            val w = (((srcW * scale).toInt()) / 2) * 2
            val hPx = (((srcH * scale).toInt()) / 2) * 2

            val reader = ImageReader.newInstance(w, hPx, PixelFormat.RGBA_8888, 2)
            scrImageReader = reader

            reader.setOnImageAvailableListener({ r ->
                val img = try { r.acquireLatestImage() } catch (_: Exception) { null } ?: return@setOnImageAvailableListener
                try {
                    val now = System.currentTimeMillis()
                    if (now - lastScrFrameTs >= 125L && canSendMore()) {
                        lastScrFrameTs = now
                        val jpeg = rgbaImageToJpeg(img, w, hPx, 55)
                        if (jpeg != null) {
                            val packet = ByteArray(2 + jpeg.size)
                            packet[0] = 1
                            packet[1] = 0
                            System.arraycopy(jpeg, 0, packet, 2, jpeg.size)
                            sendBinary(packet)
                        }
                    }
                } catch (_: Exception) {
                } finally {
                    try { img.close() } catch (_: Exception) {}
                }
            }, h)

            virtualDisplay = proj.createVirtualDisplay(
                "RemoteScreen",
                w,
                hPx,
                dm.densityDpi,
                DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
                reader.surface,
                null,
                h
            )
            sendInfo("Ekran ulashish boshlandi")
        } catch (e: Exception) {
            stopAllInternal()
            sendError("Ekran ulashish xatosi: ${e.message}")
        }
    }

    @Synchronized
    fun stopAll() {
        stopAllInternal()
    }

    private fun stopAllInternal() {
        // Stop Mic
        micRunning.set(false)
        try { audioRecord?.stop() } catch (_: Exception) {}
        audioRecord = null
        try { micThread?.join(300) } catch (_: Exception) {}
        micThread = null

        // Stop Camera
        try { captureSession?.close() } catch (_: Exception) {}
        captureSession = null
        try { cameraDevice?.close() } catch (_: Exception) {}
        cameraDevice = null
        try { camImageReader?.close() } catch (_: Exception) {}
        camImageReader = null
        try { camThread?.quitSafely() } catch (_: Exception) {}
        camThread = null
        camHandler = null

        // Stop Screen
        try { virtualDisplay?.release() } catch (_: Exception) {}
        virtualDisplay = null
        try { scrImageReader?.close() } catch (_: Exception) {}
        scrImageReader = null
        try { mediaProjection?.stop() } catch (_: Exception) {}
        mediaProjection = null
        try { scrThread?.quitSafely() } catch (_: Exception) {}
        scrThread = null
        scrHandler = null
    }

    private fun yuv420ToJpeg(image: Image, quality: Int): ByteArray? {
        val width = image.width
        val height = image.height
        val yPlane = image.planes[0]
        val uPlane = image.planes[1]
        val vPlane = image.planes[2]

        val nv21 = ByteArray(width * height * 3 / 2)

        // Copy Y plane
        val yBuf = yPlane.buffer
        val yRowStride = yPlane.rowStride
        val yPixelStride = yPlane.pixelStride
        var pos = 0
        for (row in 0 until height) {
            val rowOffset = row * yRowStride
            if (yPixelStride == 1) {
                yBuf.position(rowOffset)
                yBuf.get(nv21, pos, width)
                pos += width
            } else {
                for (col in 0 until width) {
                    nv21[pos++] = yBuf.get(rowOffset + col * yPixelStride)
                }
            }
        }

        // Copy VU (NV21)
        val uBuf = uPlane.buffer
        val vBuf = vPlane.buffer
        val uvRowStride = vPlane.rowStride
        val uvPixelStride = vPlane.pixelStride
        val halfH = height / 2
        val halfW = width / 2

        for (row in 0 until halfH) {
            val vRowOffset = row * uvRowStride
            val uRowOffset = row * uPlane.rowStride
            for (col in 0 until halfW) {
                val vIdx = vRowOffset + col * uvPixelStride
                val uIdx = uRowOffset + col * uPlane.pixelStride
                nv21[pos++] = vBuf.get(vIdx)
                nv21[pos++] = uBuf.get(uIdx)
            }
        }

        val baos = ByteArrayOutputStream()
        val yuv = YuvImage(nv21, ImageFormat.NV21, width, height, null)
        yuv.compressToJpeg(Rect(0, 0, width, height), quality, baos)
        return baos.toByteArray()
    }

    private fun rgbaImageToJpeg(image: Image, width: Int, height: Int, quality: Int): ByteArray? {
        val plane = image.planes[0]
        val buffer = plane.buffer
        val pixelStride = plane.pixelStride
        val rowStride = plane.rowStride
        val rowPadding = rowStride - pixelStride * width
        val fullW = width + rowPadding / pixelStride

        val rawBmp = Bitmap.createBitmap(fullW, height, Bitmap.Config.ARGB_8888)
        rawBmp.copyPixelsFromBuffer(buffer)
        val cropped = if (fullW != width) Bitmap.createBitmap(rawBmp, 0, 0, width, height) else rawBmp

        val baos = ByteArrayOutputStream()
        cropped.compress(Bitmap.CompressFormat.JPEG, quality, baos)
        if (cropped !== rawBmp) cropped.recycle()
        rawBmp.recycle()
        return baos.toByteArray()
    }
}
