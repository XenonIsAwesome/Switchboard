package xenonisawesome.switchboard.call

import android.content.Context
import kotlinx.coroutines.suspendCancellableCoroutine
import org.json.JSONObject
import org.webrtc.*
import org.webrtc.audio.JavaAudioDeviceModule
import xenonisawesome.switchboard.core.IceConfig
import java.nio.ByteBuffer
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/** Process-wide WebRTC factory. Hardware echo cancellation and noise suppression are used when the phone has them,
 *  with libwebrtc's own processing as the fallback (S6). */
object WebRtc {
    @Volatile private var factory: PeerConnectionFactory? = null

    @Synchronized
    fun factory(ctx: Context): PeerConnectionFactory {
        factory?.let { return it }
        PeerConnectionFactory.initialize(PeerConnectionFactory.InitializationOptions.builder(ctx.applicationContext).createInitializationOptions())
        val adm = JavaAudioDeviceModule.builder(ctx.applicationContext)
            .setUseHardwareAcousticEchoCanceler(true).setUseHardwareNoiseSuppressor(true).createAudioDeviceModule()
        return PeerConnectionFactory.builder().setAudioDeviceModule(adm).createPeerConnectionFactory().also { factory = it }
    }
}

/** The phone end of one call's peer connection: one audio track each way plus the "sb" data channel. */
class WebRtcEngine(private val ctx: Context, private val ice: IceConfig, private val listener: Listener) {
    interface Listener {
        fun onIceCandidate(c: IceCandidate)
        fun onChannelOpen()
        fun onChannelMessage(m: JSONObject)
        fun onConnectionState(state: PeerConnection.PeerConnectionState)
    }

    private val factory = WebRtc.factory(ctx)
    private val audioSource: AudioSource = factory.createAudioSource(MediaConstraints().apply {
        mandatory.add(MediaConstraints.KeyValuePair("googEchoCancellation", "true"))
        mandatory.add(MediaConstraints.KeyValuePair("googNoiseSuppression", "true"))
        mandatory.add(MediaConstraints.KeyValuePair("googAutoGainControl", "true"))
        mandatory.add(MediaConstraints.KeyValuePair("googHighpassFilter", "true"))
    })
    private val micTrack: AudioTrack = factory.createAudioTrack("mic", audioSource)
    private var pc: PeerConnection? = null
    private var channel: DataChannel? = null
    private var remoteAudio: AudioTrack? = null
    @Volatile private var closed = false
    var micEnabled = true
        private set

    /** Builds a fresh peer connection and answers the gateway's offer. Used for the first offer and for a
     *  gateway-offered reconnect after a network switch (C6). Returns the answer SDP. */
    suspend fun answerOffer(sdp: String): String {
        val old = pc
        val conn = newPeer()
        pc = conn
        old?.close()
        conn.await { setRemoteDescription(it, SessionDescription(SessionDescription.Type.OFFER, sdp)) }
        val answer = conn.awaitSdp { createAnswer(it, MediaConstraints()) }
        conn.await { setLocalDescription(it, answer) }
        return answer.description
    }

    fun addRemoteCandidate(mid: String?, index: Int, sdp: String) { pc?.addIceCandidate(IceCandidate(mid, index, sdp)) }

    private fun newPeer(): PeerConnection {
        val servers = mutableListOf<PeerConnection.IceServer>()
        ice.urls.filter { it.startsWith("stun") }.takeIf { it.isNotEmpty() }?.let { servers += PeerConnection.IceServer.builder(it).createIceServer() }
        ice.urls.filter { it.startsWith("turn") }.takeIf { it.isNotEmpty() }?.let {
            servers += PeerConnection.IceServer.builder(it).setUsername(ice.username).setPassword(ice.credential).createIceServer()
        }
        val cfg = PeerConnection.RTCConfiguration(servers).apply { sdpSemantics = PeerConnection.SdpSemantics.UNIFIED_PLAN }
        val conn = factory.createPeerConnection(cfg, object : PeerConnection.Observer {
            override fun onIceCandidate(c: IceCandidate) { if (!closed) listener.onIceCandidate(c) }
            override fun onConnectionChange(s: PeerConnection.PeerConnectionState) { if (!closed) listener.onConnectionState(s) }
            override fun onDataChannel(dc: DataChannel) { attach(dc) }
            override fun onTrack(t: RtpTransceiver) { (t.receiver.track() as? AudioTrack)?.let { remoteAudio = it } }
            override fun onSignalingChange(s: PeerConnection.SignalingState) {}
            override fun onIceConnectionChange(s: PeerConnection.IceConnectionState) {}
            override fun onIceConnectionReceivingChange(b: Boolean) {}
            override fun onIceGatheringChange(s: PeerConnection.IceGatheringState) {}
            override fun onIceCandidatesRemoved(c: Array<out IceCandidate>) {}
            override fun onAddStream(s: MediaStream) {}
            override fun onRemoveStream(s: MediaStream) {}
            override fun onRenegotiationNeeded() {}
            override fun onAddTrack(r: RtpReceiver, s: Array<out MediaStream>) {}
        }) ?: throw IllegalStateException("could not create a peer connection")
        conn.addTrack(micTrack, listOf("sb"))
        micTrack.setEnabled(micEnabled)
        return conn
    }

    private fun attach(dc: DataChannel) {
        channel = dc
        dc.registerObserver(object : DataChannel.Observer {
            override fun onBufferedAmountChange(p: Long) {}
            override fun onStateChange() { if (dc.state() == DataChannel.State.OPEN && !closed) listener.onChannelOpen() }
            override fun onMessage(b: DataChannel.Buffer) {
                val bytes = ByteArray(b.data.remaining()).also { b.data.get(it) }
                runCatching { JSONObject(String(bytes)) }.getOrNull()?.let { if (!closed) listener.onChannelMessage(it) }
            }
        })
        if (dc.state() == DataChannel.State.OPEN) listener.onChannelOpen()
    }

    fun send(o: JSONObject): Boolean {
        val dc = channel ?: return false
        if (dc.state() != DataChannel.State.OPEN) return false
        return dc.send(DataChannel.Buffer(ByteBuffer.wrap(o.toString().toByteArray()), false))
    }

    /** Mute and hold both stop microphone audio from being sent (C3, C4). */
    fun setMicEnabled(on: Boolean) { micEnabled = on; micTrack.setEnabled(on) }
    fun setRemoteAudioEnabled(on: Boolean) { remoteAudio?.setEnabled(on) }

    fun close() {
        closed = true
        runCatching { channel?.close() }
        runCatching { pc?.close() }
        runCatching { micTrack.dispose() }
        runCatching { audioSource.dispose() }
    }

    // --- coroutine adapters for the callback API ---
    private abstract class Obs : SdpObserver {
        override fun onCreateSuccess(d: SessionDescription) {}
        override fun onSetSuccess() {}
        override fun onCreateFailure(e: String?) {}
        override fun onSetFailure(e: String?) {}
    }

    private suspend fun PeerConnection.await(block: PeerConnection.(SdpObserver) -> Unit) = suspendCancellableCoroutine<Unit> { c ->
        block(object : Obs() {
            override fun onSetSuccess() { c.resume(Unit) }
            override fun onSetFailure(e: String?) { c.resumeWithException(IllegalStateException(e)) }
        })
    }

    private suspend fun PeerConnection.awaitSdp(block: PeerConnection.(SdpObserver) -> Unit) = suspendCancellableCoroutine<SessionDescription> { c ->
        block(object : Obs() {
            override fun onCreateSuccess(d: SessionDescription) { c.resume(d) }
            override fun onCreateFailure(e: String?) { c.resumeWithException(IllegalStateException(e)) }
        })
    }
}
