package uz.remote.agent

import android.content.Context
import android.content.Intent
import android.media.projection.MediaProjection
import android.util.DisplayMetrics
import android.view.WindowManager
import org.json.JSONArray
import org.json.JSONObject
import org.webrtc.AudioSource
import org.webrtc.AudioTrack
import org.webrtc.Camera2Enumerator
import org.webrtc.DataChannel
import org.webrtc.DefaultVideoDecoderFactory
import org.webrtc.DefaultVideoEncoderFactory
import org.webrtc.EglBase
import org.webrtc.IceCandidate
import org.webrtc.MediaConstraints
import org.webrtc.MediaStream
import org.webrtc.PeerConnection
import org.webrtc.PeerConnectionFactory
import org.webrtc.RtpReceiver
import org.webrtc.ScreenCapturerAndroid
import org.webrtc.SdpObserver
import org.webrtc.SessionDescription
import org.webrtc.SurfaceTextureHelper
import org.webrtc.VideoCapturer
import org.webrtc.VideoSource
import org.webrtc.VideoTrack

class WebRtcManager(
    private val context: Context,
    private val sendSignal: (JSONObject) -> Unit,
    private val onStreamStopped: () -> Unit = {}
) {
    private val eglBase: EglBase = EglBase.create()
    private val factory: PeerConnectionFactory

    private var peerConnection: PeerConnection? = null
    private var videoCapturer: VideoCapturer? = null
    private var surfaceTextureHelper: SurfaceTextureHelper? = null
    private var videoSource: VideoSource? = null
    private var videoTrack: VideoTrack? = null
    private var audioSource: AudioSource? = null
    private var audioTrack: AudioTrack? = null

    private val pendingIceCandidates = mutableListOf<IceCandidate>()
    private var remoteDescriptionSet = false

    init {
        val initOptions = PeerConnectionFactory.InitializationOptions.builder(context)
            .setEnableInternalTracer(false)
            .createInitializationOptions()
        PeerConnectionFactory.initialize(initOptions)

        val encoderFactory = DefaultVideoEncoderFactory(eglBase.eglBaseContext, true, true)
        val decoderFactory = DefaultVideoDecoderFactory(eglBase.eglBaseContext)
        factory = PeerConnectionFactory.builder()
            .setVideoEncoderFactory(encoderFactory)
            .setVideoDecoderFactory(decoderFactory)
            .createPeerConnectionFactory()
    }

    @Synchronized
    fun startCamera(facing: String, includeAudio: Boolean) {
        stopStreamInternal()
        val enumerator = Camera2Enumerator(context)
        val wantFront = facing.equals("front", ignoreCase = true)

        val deviceName = enumerator.deviceNames.firstOrNull { name ->
            if (wantFront) enumerator.isFrontFacing(name) else enumerator.isBackFacing(name)
        } ?: enumerator.deviceNames.firstOrNull()

        if (deviceName == null) {
            sendError("Telefonda kamera topilmadi")
            return
        }

        val capturer = enumerator.createCapturer(deviceName, null)
        if (capturer == null) {
            sendError("Kamerani ochib bo'lmadi")
            return
        }

        try {
            val pc = createPeerConnection() ?: return
            peerConnection = pc

            surfaceTextureHelper = SurfaceTextureHelper.create("CameraCaptureThread", eglBase.eglBaseContext)
            videoSource = factory.createVideoSource(false)
            capturer.initialize(surfaceTextureHelper, context, videoSource!!.capturerObserver)
            capturer.startCapture(640, 480, 20)
            videoCapturer = capturer

            videoTrack = factory.createVideoTrack("VIDEO_TRACK_1", videoSource)
            pc.addTrack(videoTrack, listOf("remote_stream"))

            if (includeAudio) addMicTrack(pc)
            createAndSendOffer(pc)
        } catch (e: Exception) {
            stopStreamInternal()
            sendError("Kamera xatosi: ${e.message}")
        }
    }

    @Synchronized
    fun startMic() {
        stopStreamInternal()
        try {
            val pc = createPeerConnection() ?: return
            peerConnection = pc
            addMicTrack(pc)
            createAndSendOffer(pc)
        } catch (e: Exception) {
            stopStreamInternal()
            sendError("Mikrofon xatosi: ${e.message}")
        }
    }

    @Synchronized
    fun startScreen(mediaProjectionData: Intent) {
        stopStreamInternal()
        try {
            val pc = createPeerConnection() ?: return
            peerConnection = pc

            val (width, height) = getScaledScreenSize()
            val capturer = ScreenCapturerAndroid(
                mediaProjectionData,
                object : MediaProjection.Callback() {
                    override fun onStop() {
                        stopStream()
                        onStreamStopped()
                    }
                }
            )
            surfaceTextureHelper = SurfaceTextureHelper.create("ScreenCaptureThread", eglBase.eglBaseContext)
            videoSource = factory.createVideoSource(true)
            capturer.initialize(surfaceTextureHelper, context, videoSource!!.capturerObserver)
            capturer.startCapture(width, height, 15)
            videoCapturer = capturer

            videoTrack = factory.createVideoTrack("SCREEN_TRACK_1", videoSource)
            pc.addTrack(videoTrack, listOf("remote_stream"))

            createAndSendOffer(pc)
        } catch (e: Exception) {
            stopStreamInternal()
            sendError("Ekran ulashish xatosi: ${e.message}")
        }
    }

    @Synchronized
    fun handleAnswer(sdpText: String) {
        val pc = peerConnection ?: return
        val desc = SessionDescription(SessionDescription.Type.ANSWER, sdpText)
        pc.setRemoteDescription(object : SimpleSdpObserver() {
            override fun onSetSuccess() {
                synchronized(this@WebRtcManager) {
                    remoteDescriptionSet = true
                    pendingIceCandidates.forEach { pc.addIceCandidate(it) }
                    pendingIceCandidates.clear()
                }
            }
        }, desc)
    }

    @Synchronized
    fun addIceCandidate(sdpMid: String, sdpMLineIndex: Int, candidateText: String) {
        val candidate = IceCandidate(sdpMid, sdpMLineIndex, candidateText)
        val pc = peerConnection
        if (pc != null && remoteDescriptionSet) {
            pc.addIceCandidate(candidate)
        } else {
            pendingIceCandidates.add(candidate)
        }
    }

    @Synchronized
    fun stopStream() = stopStreamInternal()

    @Synchronized
    fun release() {
        stopStreamInternal()
        try {
            factory.dispose()
            eglBase.release()
        } catch (_: Exception) {
        }
    }

    private fun stopStreamInternal() {
        remoteDescriptionSet = false
        pendingIceCandidates.clear()
        try { videoCapturer?.stopCapture() } catch (_: Exception) {}
        try { videoCapturer?.dispose() } catch (_: Exception) {}
        videoCapturer = null
        try { videoTrack?.dispose() } catch (_: Exception) {}
        videoTrack = null
        try { videoSource?.dispose() } catch (_: Exception) {}
        videoSource = null
        try { audioTrack?.dispose() } catch (_: Exception) {}
        audioTrack = null
        try { audioSource?.dispose() } catch (_: Exception) {}
        audioSource = null
        try { surfaceTextureHelper?.dispose() } catch (_: Exception) {}
        surfaceTextureHelper = null
        try {
            peerConnection?.close()
            peerConnection?.dispose()
        } catch (_: Exception) {}
        peerConnection = null
    }

    private fun addMicTrack(pc: PeerConnection) {
        audioSource = factory.createAudioSource(MediaConstraints())
        audioTrack = factory.createAudioTrack("AUDIO_TRACK_1", audioSource)
        pc.addTrack(audioTrack, listOf("remote_stream"))
    }

    private fun loadIceServers(): List<PeerConnection.IceServer> {
        val servers = mutableListOf<PeerConnection.IceServer>()
        try {
            val arr = JSONArray(AgentConfig.getIceJson(context))
            for (i in 0 until arr.length()) {
                val obj = arr.getJSONObject(i)
                val url = obj.optString("urls", "")
                if (url.isNotBlank()) {
                    val b = PeerConnection.IceServer.builder(url)
                    val user = obj.optString("username", "")
                    val cred = obj.optString("credential", "")
                    if (user.isNotBlank()) b.setUsername(user)
                    if (cred.isNotBlank()) b.setPassword(cred)
                    servers.add(b.createIceServer())
                }
            }
        } catch (_: Exception) {
        }
        if (servers.isEmpty()) {
            servers.add(PeerConnection.IceServer.builder("stun:stun.l.google.com:19302").createIceServer())
            servers.add(PeerConnection.IceServer.builder("stun:stun1.l.google.com:19302").createIceServer())
            servers.add(PeerConnection.IceServer.builder("stun:stun2.l.google.com:19302").createIceServer())
            servers.add(PeerConnection.IceServer.builder("stun:stun.cloudflare.com:3478").createIceServer())
        }
        return servers
    }

    private fun createPeerConnection(): PeerConnection? {
        val rtcConfig = PeerConnection.RTCConfiguration(loadIceServers()).apply {
            sdpSemantics = PeerConnection.SdpSemantics.UNIFIED_PLAN
            continualGatheringPolicy = PeerConnection.ContinualGatheringPolicy.GATHER_CONTINUALLY
        }

        return factory.createPeerConnection(rtcConfig, object : PeerConnection.Observer {
            override fun onIceCandidate(candidate: IceCandidate?) {
                candidate ?: return
                val candObj = JSONObject().apply {
                    put("candidate", candidate.sdp)
                    put("sdpMid", candidate.sdpMid ?: "0")
                    put("sdpMLineIndex", candidate.sdpMLineIndex)
                }
                sendSignal(JSONObject().apply {
                    put("type", "webrtc_ice")
                    put("candidate", candObj)
                })
            }

            override fun onSignalingChange(state: PeerConnection.SignalingState?) {}
            override fun onIceConnectionChange(state: PeerConnection.IceConnectionState?) {}
            override fun onIceConnectionReceivingChange(receiving: Boolean) {}
            override fun onIceGatheringChange(state: PeerConnection.IceGatheringState?) {}
            override fun onIceCandidatesRemoved(candidates: Array<out IceCandidate>?) {}
            override fun onAddStream(stream: MediaStream?) {}
            override fun onRemoveStream(stream: MediaStream?) {}
            override fun onDataChannel(channel: DataChannel?) {}
            override fun onRenegotiationNeeded() {}
            override fun onAddTrack(receiver: RtpReceiver?, streams: Array<out MediaStream>?) {}
        })
    }

    private fun createAndSendOffer(pc: PeerConnection) {
        val constraints = MediaConstraints().apply {
            mandatory.add(MediaConstraints.KeyValuePair("OfferToReceiveAudio", "false"))
            mandatory.add(MediaConstraints.KeyValuePair("OfferToReceiveVideo", "false"))
        }
        pc.createOffer(object : SimpleSdpObserver() {
            override fun onCreateSuccess(sdp: SessionDescription?) {
                sdp ?: return
                pc.setLocalDescription(object : SimpleSdpObserver() {
                    override fun onSetSuccess() {
                        val sdpJson = JSONObject().apply {
                            put("type", "offer")
                            put("sdp", sdp.description)
                        }
                        sendSignal(JSONObject().apply {
                            put("type", "webrtc_offer")
                            put("sdp", sdpJson)
                        })
                    }
                }, sdp)
            }

            override fun onCreateFailure(error: String?) {
                sendError("WebRTC offer xatosi: $error")
            }
        }, constraints)
    }

    @Suppress("DEPRECATION")
    private fun getScaledScreenSize(): Pair<Int, Int> {
        val wm = context.getSystemService(Context.WINDOW_SERVICE) as WindowManager
        val dm = DisplayMetrics()
        wm.defaultDisplay.getRealMetrics(dm)
        val srcW = dm.widthPixels.coerceAtLeast(360)
        val srcH = dm.heightPixels.coerceAtLeast(640)
        val scale = (720f / srcW.coerceAtMost(srcH)).coerceAtMost(1f)
        val w = ((srcW * scale).toInt() / 2) * 2
        val h = ((srcH * scale).toInt() / 2) * 2
        return w.coerceAtLeast(240) to h.coerceAtLeast(320)
    }

    private fun sendError(message: String) {
        sendSignal(JSONObject().apply {
            put("type", "error")
            put("message", message)
        })
    }

    private open class SimpleSdpObserver : SdpObserver {
        override fun onCreateSuccess(sdp: SessionDescription?) {}
        override fun onSetSuccess() {}
        override fun onCreateFailure(error: String?) {}
        override fun onSetFailure(error: String?) {}
    }
}
