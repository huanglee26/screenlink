package com.makitian.screenlink

import android.content.Context
import android.media.MediaRecorder
import android.media.projection.MediaProjection
import android.os.Handler
import android.os.Looper
import org.json.JSONArray
import org.json.JSONObject
import org.webrtc.AudioSource
import org.webrtc.AudioTrack
import org.webrtc.DataChannel
import org.webrtc.DefaultVideoDecoderFactory
import org.webrtc.DefaultVideoEncoderFactory
import org.webrtc.EglBase
import org.webrtc.IceCandidate
import org.webrtc.MediaConstraints
import org.webrtc.MediaStream
import org.webrtc.MediaStreamTrack
import org.webrtc.PeerConnection
import org.webrtc.PeerConnectionFactory
import org.webrtc.RTCStatsReport
import org.webrtc.RtpParameters
import org.webrtc.RtpTransceiver
import org.webrtc.SdpObserver
import org.webrtc.SessionDescription
import org.webrtc.SurfaceTextureHelper
import org.webrtc.audio.JavaAudioDeviceModule

/** Captures once and sends to every approved viewer. Call from the main thread only. */
class Streamer(
    context: Context,
    projection: MediaProjection,
    withSound: Boolean,
    private var quality: Quality,
    private val signal: Signal,
    private val onStatus: (id: String, status: String) -> Unit,
    private val playerOf: (id: String) -> Int,
    private val onWantsToPlay: (id: String, wants: Boolean) -> Unit,
    /** Called on a WebRTC thread, to keep button presses fast. */
    private val onPad: (player: Int, report: ByteArray) -> Unit,
) {
    private val main = Handler(Looper.getMainLooper())
    private val egl = EglBase.create()
    private val sound = if (withSound) PhoneSound(projection) else null
    private val audioDevice: JavaAudioDeviceModule
    private val factory: PeerConnectionFactory
    private val helper = SurfaceTextureHelper.create("ScreenCapture", egl.eglBaseContext)
    private val audioSource: AudioSource?
    private val audioTrack: AudioTrack?
    private val videoSource: org.webrtc.VideoSource
    private val videoTrack: org.webrtc.VideoTrack
    val screen: ScreenSource
    private val peers = HashMap<String, Peer>()
    private var nextEpoch = 1
    var iceServers: List<PeerConnection.IceServer> = emptyList()

    init {
        PeerConnectionFactory.initialize(
            PeerConnectionFactory.InitializationOptions.builder(context.applicationContext)
                // Viewers may buffer just enough to hide Wi-Fi hiccups, but never more than this.
                // Zero makes every hiccup a visible stutter.
                .setFieldTrials(
                    "WebRTC-ForceSendPlayoutDelay/min_ms:0,max_ms:80/" +
                        // By default each frame is trickled out over almost a whole frame's time. Send it promptly instead.
                        "WebRTC-Video-Pacing/factor:2.5,max_delay:100ms/",
                )
                .createInitializationOptions(),
        )
        audioDevice = JavaAudioDeviceModule.builder(context.applicationContext)
            .setAudioSource(MediaRecorder.AudioSource.MIC)
            .setUseStereoInput(true)
            .setUseHardwareAcousticEchoCanceler(false)
            .setUseHardwareNoiseSuppressor(false)
            .apply { sound?.let { setAudioBufferCallback(it) } }
            .createAudioDeviceModule()
        factory = PeerConnectionFactory.builder()
            .setAudioDeviceModule(audioDevice)
            .setVideoEncoderFactory(DefaultVideoEncoderFactory(egl.eglBaseContext, false, true))
            .setVideoDecoderFactory(DefaultVideoDecoderFactory(egl.eglBaseContext))
            .createPeerConnectionFactory()
        videoSource = factory.createVideoSource(false)
        videoTrack = factory.createVideoTrack("screen", videoSource)
        // Voice clean-up would damage music and game sound.
        audioSource = sound?.let {
            factory.createAudioSource(MediaConstraints().apply {
                for (k in listOf("googEchoCancellation", "googAutoGainControl", "googNoiseSuppression", "googHighpassFilter"))
                    mandatory.add(MediaConstraints.KeyValuePair(k, "false"))
            })
        }
        audioTrack = audioSource?.let { factory.createAudioTrack("sound", it) }
        screen = ScreenSource(context, projection, helper, videoSource.capturerObserver, quality).apply { start() }
    }

    /** [fresh] means the viewer has no running connection, for example after a page reload. */
    fun add(id: String, fresh: Boolean) {
        val old = peers[id]
        if (old != null && !fresh) return old.restartIfNeeded()
        old?.close()
        peers[id] = Peer(id, nextEpoch++).apply { offer(false) }
    }

    fun remove(id: String) { peers.remove(id)?.close() }

    fun handle(id: String, m: JSONObject) { peers[id]?.handle(m) }

    /** Tells a viewer which player they are now. */
    fun playerChanged(id: String) { peers[id]?.sendPlayer() }

    fun setQuality(q: Quality) {
        if (q == quality) return
        quality = q
        screen.setQuality(q)
        peers.values.forEach { it.applyQuality() }
    }

    fun close() {
        main.removeCallbacksAndMessages(null)
        peers.values.toList().forEach { it.close() }
        peers.clear()
        screen.stop()
        videoTrack.dispose()
        videoSource.dispose()
        audioTrack?.dispose()
        audioSource?.dispose()
        helper.dispose()
        factory.dispose()
        audioDevice.release()
        sound?.stop()
        egl.release()
    }

    private inner class Peer(val id: String, val epoch: Int) : PeerConnection.Observer {
        private var closed = false
        private var hasAnswer = false
        private val early = ArrayList<IceCandidate>()
        private val pc: PeerConnection
        private val video: RtpTransceiver
        // Old button states are useless, so lost ones are never sent again.
        private val pad: DataChannel
        private val control: DataChannel
        @Volatile private var player = 0
        private var lastSeq = -1
        private val guard = RateGuard(quality.maxBitrate)
        private var appliedCap = quality.maxBitrate
        @Volatile private var phoneDelay = 0

        init {
            val config = PeerConnection.RTCConfiguration(iceServers).apply {
                sdpSemantics = PeerConnection.SdpSemantics.UNIFIED_PLAN
                bundlePolicy = PeerConnection.BundlePolicy.MAXBUNDLE
                // Lets Wi-Fi put the game ahead of other traffic.
                enableDscp = true
                // Encoding happens in hardware, so WebRTC's guess that the processor is busy only hurts the picture.
                enableCpuOveruseDetection = false
                continualGatheringPolicy = PeerConnection.ContinualGatheringPolicy.GATHER_CONTINUALLY
            }
            pc = checkNotNull(factory.createPeerConnection(config, this)) { "Could not start a connection" }
            // Separate stream names: browsers hold video back to match late sound when both share one.
            fun sendOnly(stream: String) = RtpTransceiver.RtpTransceiverInit(RtpTransceiver.RtpTransceiverDirection.SEND_ONLY, listOf(stream))
            video = pc.addTransceiver(videoTrack, sendOnly("screen"))
            // H.264 is what the phone encodes and Apple devices decode in hardware.
            val codecs = factory.getRtpSenderCapabilities(MediaStreamTrack.MediaType.MEDIA_TYPE_VIDEO).codecs
            video.setCodecPreferences(codecs.sortedBy { if (it.name.equals("H264", true)) 0 else 1 })
            audioTrack?.let { track ->
                val sender = pc.addTransceiver(track, sendOnly("sound")).sender
                sender.parameters = sender.parameters.apply { encodings.forEach { it.maxBitrateBps = 128_000 } }
            }
            pad = pc.createDataChannel("pad", DataChannel.Init().apply { ordered = false; maxRetransmits = 0 })
            pad.registerObserver(object : ChannelObserver() {
                override fun onMessage(b: DataChannel.Buffer) {
                    if (b.binary && b.data.remaining() == 9 && b.data.get(b.data.position()).toInt() == 2) return echo(b.data)
                    val n = player
                    val seq = PadReport.sequence(b.data)
                    if (n == 0 || !b.binary || seq == null || (lastSeq >= 0 && !PadReport.isNewer(seq, lastSeq))) return
                    lastSeq = seq
                    onPad(n, PadReport.fromPacket(b.data))
                }
            })
            control = pc.createDataChannel("control", DataChannel.Init())
            control.registerObserver(object : ChannelObserver() {
                override fun onStateChange() = post { sendPlayer() }
                override fun onMessage(b: DataChannel.Buffer) {
                    if (b.data.remaining() > 200) return
                    val raw = ByteArray(b.data.remaining())
                    b.data.get(raw)
                    when (String(raw)) {
                        "play" -> post { onWantsToPlay(id, true) }
                        "stop" -> post { onWantsToPlay(id, false) }
                    }
                }
            })
            applyQuality()
            main.postDelayed(::tick, 2000)
        }

        fun applyQuality() {
            if (closed) return
            video.sender.parameters = video.sender.parameters.apply {
                degradationPreference =
                    if (quality == Quality.SHARP) RtpParameters.DegradationPreference.MAINTAIN_RESOLUTION
                    else RtpParameters.DegradationPreference.MAINTAIN_FRAMERATE
                encodings.forEach {
                    it.maxBitrateBps = quality.maxBitrate
                    it.maxFramerate = quality.fps
                    it.networkPriority = org.webrtc.Priority.HIGH
                }
            }
            guard.max = quality.maxBitrate
            appliedCap = quality.maxBitrate
            // Start near the target instead of opening with a blurry picture.
            pc.setBitrate(150_000, quality.maxBitrate / 2, quality.maxBitrate + 200_000)
        }

        private fun applyCap(cap: Int) {
            appliedCap = cap
            video.sender.parameters = video.sender.parameters.apply { encodings.forEach { it.maxBitrateBps = cap } }
        }

        /** Sends a viewer's time stamp straight back with this phone's own delay, so they can see the real total. */
        private fun echo(stamp: java.nio.ByteBuffer) {
            val reply = java.nio.ByteBuffer.allocateDirect(11).order(java.nio.ByteOrder.LITTLE_ENDIAN)
            reply.put(stamp.duplicate()).putShort(phoneDelay.toShort()).flip()
            pad.send(DataChannel.Buffer(reply, true))
        }

        fun sendPlayer() {
            player = playerOf(id)
            if (closed || control.state() != DataChannel.State.OPEN) return
            control.send(DataChannel.Buffer(java.nio.ByteBuffer.wrap("player $player".toByteArray()), false))
        }

        fun offer(restart: Boolean) {
            if (closed || pc.signalingState() != PeerConnection.SignalingState.STABLE) return
            val constraints = MediaConstraints()
            if (restart) constraints.mandatory.add(MediaConstraints.KeyValuePair("IceRestart", "true"))
            pc.createOffer(object : Sdp() {
                override fun onCreateSuccess(sdp: SessionDescription) = post {
                    pc.setLocalDescription(Sdp(), sdp)
                    signal.send("offer", id) { put("epoch", epoch); put("sdp", sdp.description) }
                }
            }, constraints)
        }

        fun handle(m: JSONObject) {
            if (closed || m.optInt("epoch") != epoch) return
            when (m.getString("t")) {
                "answer" -> pc.setRemoteDescription(object : Sdp() {
                    override fun onSetSuccess() = post {
                        hasAnswer = true
                        early.forEach { pc.addIceCandidate(it) }
                        early.clear()
                    }
                }, SessionDescription(SessionDescription.Type.ANSWER, m.getString("sdp")))
                "ice" -> m.optJSONObject("candidate")?.let { c ->
                    val candidate = IceCandidate(c.optString("sdpMid"), c.optInt("sdpMLineIndex"), c.optString("candidate"))
                    if (hasAnswer) pc.addIceCandidate(candidate) else early.add(candidate)
                }
            }
        }

        fun restartIfNeeded() {
            if (pc.connectionState() != PeerConnection.PeerConnectionState.CONNECTED) recover()
        }

        private fun recover() {
            if (closed) return
            if (pc.signalingState() == PeerConnection.SignalingState.STABLE) offer(true)
            // The last offer got lost while a side was offline, so begin again.
            else add(id, true)
        }

        private var ticks = 0
        private var badTicks = 0
        private var lastAt = 0L
        private var last = emptyMap<String, Double>()

        private fun tick() {
            if (closed) return
            main.postDelayed(::tick, 500)
            if (pc.connectionState() == PeerConnection.PeerConnectionState.CONNECTED) {
                badTicks = 0
                pc.getStats { report -> post { measure(report) } }
            } else if (++badTicks % 20 == 0) recover()
        }

        private fun measure(report: RTCStatsReport) {
            val all = report.statsMap
            val pair = all.values.firstOrNull { it.type == "transport" }?.members?.get("selectedCandidatePairId")?.let { all[it] }?.members
            val rtt = ((pair?.get("currentRoundTripTime") as? Number)?.toDouble() ?: 0.0) * 1000
            val out = all.values.firstOrNull { it.type == "outbound-rtp" && it.members["kind"] == "video" }?.members ?: return
            val keys = listOf("totalPacketSendDelay", "packetsSent", "totalEncodeTime", "framesEncoded", "bytesSent")
            val now = keys.associateWith { (out[it] as? Number)?.toDouble() ?: 0.0 }
            val was = last
            val seconds = (System.nanoTime() - lastAt) / 1e9
            last = now
            lastAt = System.nanoTime()
            if (was.isEmpty()) return
            fun change(key: String) = now.getValue(key) - was.getValue(key)
            fun perItem(total: String, count: String) = if (change(count) > 0) change(total) / change(count) * 1000 else 0.0
            val queue = perItem("totalPacketSendDelay", "packetsSent")
            val encode = perItem("totalEncodeTime", "framesEncoded")
            phoneDelay = (encode + queue).toInt().coerceIn(0, 60_000)
            val cap = guard.update(queue, rtt, change("bytesSent") * 8 / seconds)
            if (kotlin.math.abs(cap - appliedCap) > appliedCap / 25 || (cap == guard.max && cap != appliedCap)) applyCap(cap)

            if (ticks++ % 4 != 0) return
            val relayed = listOf("localCandidateId", "remoteCandidateId").any { all[pair?.get(it)]?.members?.get("candidateType") == "relay" }
            val fps = (out["framesPerSecond"] as? Number)?.toInt() ?: 0
            val easing = if (appliedCap < guard.max) " · slow upload, eased to %.1f Mbps".format(appliedCap / 1e6) else ""
            onStatus(id, "${if (relayed) "Relay" else "Direct"} · ping ${rtt.toInt()} ms · $fps fps\n" +
                "screen ${screen.framesPerSecond()} fps · encode ${encode.toInt()} ms · queue ${queue.toInt()} ms$easing")
        }

        fun close() {
            if (closed) return
            closed = true
            for (c in listOf(pad, control)) {
                c.unregisterObserver()
                c.dispose()
            }
            pc.dispose()
        }

        private fun post(block: () -> Unit) { main.post { if (!closed) block() } }

        override fun onIceCandidate(c: IceCandidate) = post {
            signal.send("ice", id) {
                put("epoch", epoch)
                put("candidate", JSONObject().put("sdpMid", c.sdpMid).put("sdpMLineIndex", c.sdpMLineIndex).put("candidate", c.sdp))
            }
        }

        override fun onConnectionChange(s: PeerConnection.PeerConnectionState) = post {
            when (s) {
                PeerConnection.PeerConnectionState.CONNECTED -> onStatus(id, "Watching")
                PeerConnection.PeerConnectionState.DISCONNECTED -> onStatus(id, "Reconnecting…")
                PeerConnection.PeerConnectionState.FAILED -> { onStatus(id, "Reconnecting…"); recover() }
                else -> {}
            }
        }

        override fun onSignalingChange(s: PeerConnection.SignalingState) {}
        override fun onIceConnectionChange(s: PeerConnection.IceConnectionState) {}
        override fun onIceConnectionReceivingChange(b: Boolean) {}
        override fun onIceGatheringChange(s: PeerConnection.IceGatheringState) {}
        override fun onIceCandidatesRemoved(c: Array<out IceCandidate>) {}
        override fun onAddStream(s: MediaStream) {}
        override fun onRemoveStream(s: MediaStream) {}
        override fun onDataChannel(c: DataChannel) {}
        override fun onRenegotiationNeeded() {}
    }

    private open class ChannelObserver : DataChannel.Observer {
        override fun onBufferedAmountChange(previous: Long) {}
        override fun onStateChange() {}
        override fun onMessage(b: DataChannel.Buffer) {}
    }

    private open class Sdp : SdpObserver {
        override fun onCreateSuccess(sdp: SessionDescription) {}
        override fun onSetSuccess() {}
        override fun onCreateFailure(e: String?) { android.util.Log.e("ScreenLink", "Offer failed: $e") }
        override fun onSetFailure(e: String?) { android.util.Log.e("ScreenLink", "Description failed: $e") }
    }

    companion object {
        fun parseIce(list: JSONArray): List<PeerConnection.IceServer> = (0 until list.length()).map { i ->
            val s = list.getJSONObject(i)
            val urls = s.getJSONArray("urls").let { u -> (0 until u.length()).map(u::getString) }
            PeerConnection.IceServer.builder(urls).setUsername(s.optString("username")).setPassword(s.optString("credential")).createIceServer()
        }
    }
}
