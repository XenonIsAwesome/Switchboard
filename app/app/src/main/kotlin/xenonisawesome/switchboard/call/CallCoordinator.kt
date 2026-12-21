package xenonisawesome.switchboard.call

import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.media.AudioManager
import android.net.ConnectivityManager
import android.net.Network
import android.os.Build
import android.os.VibrationEffect
import android.os.Vibrator
import android.telecom.CallAudioState
import android.telecom.DisconnectCause
import android.util.Log
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONObject
import org.webrtc.IceCandidate
import org.webrtc.PeerConnection
import xenonisawesome.switchboard.SwitchboardApp
import xenonisawesome.switchboard.core.*

data class Line(val role: String, val text: String)

sealed interface CallUi {
    data object Idle : CallUi
    data class Ringing(val d: CallerDetails, val showReplies: Boolean = false) : CallUi
    data class Connecting(val d: CallerDetails) : CallUi
    data class Active(val d: CallerDetails, val startedAt: Long, val held: Boolean = false, val muted: Boolean = false, val speaker: Boolean = false,
                      val agentSpeaking: Boolean = false, val lines: List<Line> = emptyList(), val deviceName: String = "",
                      val agentLineOpen: Boolean = false) : CallUi
    data class Ended(val d: CallerDetails?, val message: String) : CallUi
}

/**
 * Owns the one call this phone can have at a time: wake-up, ringing, answering, the WebRTC session, the data channel,
 * hold, mute, speaker and hangup. All state changes happen on the main thread.
 */
class CallCoordinator(private val app: SwitchboardApp) {
    private val tag = "SbCall"
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val _ui = MutableStateFlow<CallUi>(CallUi.Idle)
    val ui: StateFlow<CallUi> = _ui

    /** A socket that goes nowhere: the self-test ring (B4) runs the real ringing pipeline without a server. */
    class Sock(ws: WebSocket?, val standing: Boolean = false) {
        @Volatile var ws: WebSocket? = ws
        @Volatile var open: Boolean = ws != null
        fun send(s: String): Boolean = ws?.takeIf { open }?.send(s) ?: false
        /** A standing socket belongs to Persistent mode and outlives the call. */
        fun close(code: Int, reason: String) { if (!standing) ws?.close(code, reason) }
    }

    private class Live(val link: GatewayLink, var socket: Sock, val d: CallerDetails, val expiresAt: Long) {
        var engine: WebRtcEngine? = null
        var answered = false
        var connected = false
        var ended = false
        var lastPeer = System.currentTimeMillis()
        var reconnecting: Job? = null
        var connection: SbConnection? = null
        var ringJob: Job? = null
        val early = mutableListOf<String>()      // signaling that arrived before the engine existed
    }

    /** Debug only (set from DebugPushReceiver): an emulator without hardware acceleration runs real-time media many times too slowly
     *  for the 5 s and 15 s silence timers and sees spurious network changes, so these are stretched and network recovery is off. */
    @Volatile var relaxedTimers = false
    /** Debug only: what to do automatically, once, a moment after the next ring arrives ("answer", "decline", "reply:<text>"). */
    @Volatile var autoAction: String? = null

    private var live: Live? = null
    private val seeking = mutableMapOf<String, List<WebSocket>>()    // call id -> sockets opened while looking for the ring
    private var ring: RingPlayer? = null
    private var watchdog: Job? = null
    private var netCallback: ConnectivityManager.NetworkCallback? = null
    private val ctx: Context get() = app

    // ---- wake-up --------------------------------------------------------------------------------------------
    /** An FCM data message (or the debug injector) arrived. It carries only a type and an ID (R3, D6). */
    fun onPush(type: String, id: String?) {
        Log.i(tag, "push $type $id")
        when (type) {
            "ring" -> if (id != null) scope.launch { seekRing(id) }
            "cancel" -> if (id != null) scope.launch { onCancelled(id, "push") }
            "message", "message_silent" -> scope.launch(Dispatchers.IO) { app.inboxSync.sync(quiet = type == "message_silent") }
        }
    }

    /** Opens the device WebSocket of every pairing and waits for the server to deliver the ring with its sealed details. */
    private fun seekRing(callId: String) {
        Log.i(tag, "seeking ring for $callId on ${app.secrets.links.value.size} pairing(s)")
        if (live != null || seeking.containsKey(callId)) return
        // Persistent mode already holds a socket per pairing, and a second one would make the server evict the first
        val links = app.secrets.links.value.filter { it.deviceId !in PersistentService.connected }
        if (links.isEmpty()) return
        val sockets = mutableListOf<WebSocket>()
        for (link in links) {
            lateinit var ws: WebSocket
            ws = app.api.openSocket(link, object : WebSocketListener() {
                override fun onMessage(webSocket: WebSocket, text: String) { scope.launch { onSocketMessage(link, webSocket, JSONObject(text), callId) } }
                override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) { Log.w(tag, "socket failed: ${t.message}"); scope.launch { onSocketClosed(webSocket) } }
                override fun onClosing(webSocket: WebSocket, code: Int, reason: String) { webSocket.close(1000, "closing"); scope.launch { onSocketClosed(webSocket) } }
                override fun onClosed(webSocket: WebSocket, code: Int, reason: String) { scope.launch { onSocketClosed(webSocket) } }
            })
            sockets += ws
        }
        Log.i(tag, "opened ${sockets.size} socket(s)")
        seeking[callId] = sockets
        scope.launch { delay(45_000); seeking.remove(callId)?.forEach { it.close(1000, "done") } }
    }

    /** Persistent mode hands us ring messages from its standing sockets. */
    fun onStandingMessage(link: GatewayLink, ws: WebSocket, m: JSONObject) { scope.launch { onSocketMessage(link, ws, m, null) } }

    /** A socket died: if it carries the live call, remember that, so recovery reopens it (C6). */
    fun onSocketClosed(ws: WebSocket) { live?.socket?.takeIf { it.ws === ws }?.open = false }

    private fun onSocketMessage(link: GatewayLink, ws: WebSocket, m: JSONObject, seekId: String?) {
        when (m.optString("type")) {
            "ring" -> onRing(link, ws, m, seekId)
            "cancel" -> onCancelled(m.optString("call_id"), m.optString("reason"))
            "accept.ok" -> live?.takeIf { it.d.callId == m.optString("call_id") }?.let { ui(CallUi.Connecting(it.d)) }
            "accept.lost" -> live?.takeIf { it.d.callId == m.optString("call_id") && !it.connected }?.let { finish("Answered on another device") }
            "signal" -> live?.takeIf { it.d.callId == m.optString("call_id") }?.let { scope.launch { onSignal(it, m.getString("blob")) } }
            "inbox.new" -> scope.launch(Dispatchers.IO) { app.inboxSync.sync(quiet = m.optBoolean("silent")) }
        }
    }

    private fun onRing(link: GatewayLink, ws: WebSocket, m: JSONObject, seekId: String?) {
        val callId = m.getString("call_id")
        Log.i(tag, "ring received for $callId")
        val cur = live
        if (cur != null) {
            if (cur.d.callId == callId) {
                // The server replays a pending ring whenever a socket attaches (a reconnect, or a push that opens a second socket).
                // That is the call already ringing, not a new one: keep it and follow the newest socket.
                if (cur.socket.ws !== ws) { val old = cur.socket; cur.socket = Sock(ws, standing = seekId == null); old.close(1000, "replaced") }
            } else if (seekId != null) {
                ws.close(1000, "busy")      // busy with another call: say nothing; a decline would stop the owner's other phones ringing for it
            }
            return
        }
        val d = try {
            CallerDetails.fromJson(JSONObject(String(app.crypto.open(app.secrets.identity, link.gatewayKeyBytes, "ring:$callId", m.getString("blob")))), m.optInt("others"))
        } catch (e: CryptoFailure) {
            Log.w(tag, "ignoring ring that does not verify against the pinned gateway key: ${e.message}")
            return
        }
        seeking.remove(callId ?: "")?.forEach { if (it !== ws) it.close(1000, "other") }
        val l = Live(link, Sock(ws, standing = seekId == null), d, m.optLong("expires_at") * 1000)
        live = l
        ui(CallUi.Ringing(d))
        startRinging(l)
        autoAction?.let { a -> autoAction = null; scope.launch { delay(3000); when { a == "answer" -> answer(); a == "decline" -> decline(); a.startsWith("reply:") -> replyWith(a.removePrefix("reply:")) } } }
        l.ringJob = scope.launch {
            delay(maxOf(1000L, if (l.expiresAt > 0) l.expiresAt - System.currentTimeMillis() else d.ringTimeout * 1000L))
            if (live === l && !l.answered) finish("")             // R5: stop ringing when the time is up
        }
    }

    /** B4: ring this phone with a made-up call, to check the full-screen screen, the sound and the notification. */
    fun selfTest() {
        if (live != null) return
        val d = CallerDetails("selftest", "Switchboard test", "claude-code", "Self-test", "Checking that your phone rings", 15)
        val l = Live(GatewayLink("selftest", "", "", "", ""), Sock(null), d, System.currentTimeMillis() + 15_000)
        live = l
        ui(CallUi.Ringing(d))
        startRinging(l)
        l.ringJob = scope.launch { delay(15_000); if (live === l && !l.answered) finish("") }
    }

    private fun onCancelled(callId: String, reason: String) {
        seeking.remove(callId)?.forEach { it.close(1000, "cancelled") }
        val l = live ?: return
        if (l.d.callId != callId) return
        when {
            !l.answered -> finish("")                                          // R6: another device answered, or the agent hung up
            reason == "answered_elsewhere" -> {}
            else -> if (!l.connected || reason == "ended") finish("Call ended") // the gateway ended an active call
        }
    }

    // ---- ringing ---------------------------------------------------------------------------------------------
    private fun startRinging(l: Live) {
        val tm = ctx.getSystemService(android.telecom.TelecomManager::class.java)
        var viaTelecom = false
        try {
            tm.addNewIncomingCall(app.phoneAccount, android.os.Bundle().apply {
                putString("callId", l.d.callId)
                putParcelable(android.telecom.TelecomManager.EXTRA_INCOMING_CALL_ADDRESS, android.net.Uri.fromParts("sb", l.d.model.ifBlank { "agent" }, null))
            })
            viaTelecom = true
        } catch (e: Exception) {
            Log.w(tag, "Telecom refused the incoming call, using the notification directly: ${e.message}")
        }
        if (!viaTelecom) showIncomingUi()
        startRingtone()
    }

    /** Called by the Connection (or directly): show the call-style notification with the full-screen intent (R2, R7). */
    fun showIncomingUi() {
        val l = live ?: return
        if (l.answered) return
        val nm = ctx.getSystemService(NotificationManager::class.java)
        nm.notify(Notifications.ID_CALL, Notifications.incomingCall(ctx, l.d))
        runCatching { ctx.startActivity(Intent(ctx, xenonisawesome.switchboard.CallActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)) }
    }

    fun onTelecomConnection(c: SbConnection) { live?.takeIf { it.d.callId == c.callId }?.connection = c }
    fun telecomFailed(callId: String) { if (live?.d?.callId == callId) showIncomingUi() }

    private fun startRingtone() {
        val am = ctx.getSystemService(AudioManager::class.java)
        val nm = ctx.getSystemService(NotificationManager::class.java)
        val callsOk = runCatching { nm.notificationPolicy.priorityCallSenders == android.app.NotificationManager.Policy.PRIORITY_SENDERS_ANY &&
            (nm.notificationPolicy.priorityCategories and android.app.NotificationManager.Policy.PRIORITY_CATEGORY_CALLS) != 0 }.getOrDefault(false)
        val mode = RingPolicy.decide(am.ringerMode, nm.currentInterruptionFilter, callsOk)
        ring = RingPlayer(ctx, app.settings.ringtoneUri).also { it.start(mode) }
    }

    private fun stopRinging() { ring?.stop(); ring = null }

    // ---- user actions ----------------------------------------------------------------------------------------------
    fun answer() {
        val l = live ?: return
        if (l.answered) return
        if (androidx.core.content.ContextCompat.checkSelfPermission(ctx, android.Manifest.permission.RECORD_AUDIO) != android.content.pm.PackageManager.PERMISSION_GRANTED) {
            // Answered from a watch, headset or the system UI without the microphone permission: let the call screen ask for it,
            // so the call never connects with a dead microphone. The activity calls answer() again once it is granted.
            runCatching { ctx.startActivity(Intent(ctx, xenonisawesome.switchboard.CallActivity::class.java).setAction(Notifications.ACTION_ANSWER).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)) }
            return
        }
        l.answered = true
        stopRinging()
        Notifications.cancel(ctx, Notifications.ID_CALL)
        l.connection?.setActive()
        ui(CallUi.Connecting(l.d))
        if (l.d.callId == "selftest") { finish("Self-test finished"); return }
        ContextCompatStart.callService(ctx, l.d)
        l.socket.send(JSONObject().put("type", "call.accept").put("call_id", l.d.callId).toString())
        scope.launch {
            try {
                val ice = withContext(Dispatchers.IO) { app.api.turn(l.link) }
                l.engine = withContext(Dispatchers.Default) { WebRtcEngine(ctx, ice, engineListener(l)) }
                val queued = l.early.toList(); l.early.clear()
                queued.forEach { onSignal(l, it) }
            } catch (e: Exception) {
                Log.e(tag, "could not start the call", e)
                finish("Call failed")
            }
        }
        scope.launch { delay(60_000); if (live === l && !l.connected) finish("Call failed") }
    }

    fun decline() {
        val l = live ?: return
        if (l.answered) return
        l.socket.send(JSONObject().put("type", "call.decline").put("call_id", l.d.callId).toString())
        finish("")
    }

    /** D2: tapping a saved reply sends its text, sealed to the gateway, and ends ringing everywhere. */
    fun replyWith(text: String) {
        val l = live ?: return
        if (l.answered) return
        val blob = app.crypto.seal(l.link.gatewayKeyBytes, app.secrets.identity, "reply:${l.d.callId}", text.toByteArray())
        l.socket.send(JSONObject().put("type", "call.message").put("call_id", l.d.callId).put("blob", blob).toString())
        finish("")
    }

    fun showReplies(show: Boolean) { (ui.value as? CallUi.Ringing)?.let { ui(it.copy(showReplies = show)) } }

    fun hangup() {
        val l = live ?: return
        if (!l.answered) { decline(); return }
        l.engine?.send(JSONObject().put("type", "bye").put("reason", "user_hung_up"))
        l.socket.send(JSONObject().put("type", "call.end").put("call_id", l.d.callId).toString())
        finish("Call ended")
    }

    fun setHold(on: Boolean) {
        val l = live ?: return
        val a = ui.value as? CallUi.Active ?: return
        l.engine?.setMicEnabled(!on && !a.muted)
        l.engine?.setRemoteAudioEnabled(!on)
        l.engine?.send(JSONObject().put("type", if (on) "hold" else "resume"))
        ui(a.copy(held = on))
    }

    fun toggleHold() { (ui.value as? CallUi.Active)?.let { setHold(!it.held) } }

    fun toggleMute() {
        val l = live ?: return
        val a = ui.value as? CallUi.Active ?: return
        val on = !a.muted
        l.engine?.setMicEnabled(!on && !a.held)
        l.engine?.send(JSONObject().put("type", "mute").put("on", on))            // informational; audio already stops here (C4)
        ui(a.copy(muted = on))
    }

    fun toggleSpeaker() { (ui.value as? CallUi.Active)?.let { setSpeaker(!it.speaker) } }

    fun setSpeaker(on: Boolean) {
        val a = ui.value as? CallUi.Active ?: return
        val conn = live?.connection
        if (conn != null) {
            // The call is a self-managed Telecom call, so Telecom owns the audio route and silently ignores AudioManager routing.
            // Ask Telecom; the button follows the route Telecom reports (onAudioRouteChanged), so it never shows a route that did not happen.
            @Suppress("DEPRECATION") run {
                val supported = conn.callAudioState?.supportedRouteMask ?: 0
                conn.setAudioRoute(when {
                    on -> CallAudioState.ROUTE_SPEAKER
                    supported and CallAudioState.ROUTE_BLUETOOTH != 0 -> CallAudioState.ROUTE_BLUETOOTH      // headset route first (C4)
                    supported and CallAudioState.ROUTE_WIRED_HEADSET != 0 -> CallAudioState.ROUTE_WIRED_HEADSET
                    else -> CallAudioState.ROUTE_EARPIECE
                })
            }
            return
        }
        val am = ctx.getSystemService(AudioManager::class.java)
        if (Build.VERSION.SDK_INT >= 31) {
            val devices = am.availableCommunicationDevices
            val headset = listOf(android.media.AudioDeviceInfo.TYPE_BLE_HEADSET, android.media.AudioDeviceInfo.TYPE_BLUETOOTH_SCO, android.media.AudioDeviceInfo.TYPE_WIRED_HEADSET,
                android.media.AudioDeviceInfo.TYPE_WIRED_HEADPHONES, android.media.AudioDeviceInfo.TYPE_USB_HEADSET).firstNotNullOfOrNull { t -> devices.firstOrNull { it.type == t } }
            val target = if (on) devices.firstOrNull { it.type == android.media.AudioDeviceInfo.TYPE_BUILTIN_SPEAKER }
                else headset ?: devices.firstOrNull { it.type == android.media.AudioDeviceInfo.TYPE_BUILTIN_EARPIECE }   // headset route first (C4)
            target?.let { am.setCommunicationDevice(it) }
        } else {
            @Suppress("DEPRECATION") run { am.isSpeakerphoneOn = on }
        }
        ui(a.copy(speaker = on))
    }

    /** Telecom reports the audio route in use (including changes made by a headset or the system): the speaker button mirrors it. */
    fun onAudioRouteChanged(route: Int) {
        val a = ui.value as? CallUi.Active ?: return
        val on = route == CallAudioState.ROUTE_SPEAKER
        if (a.speaker != on) ui(a.copy(speaker = on))
    }

    // ---- WebRTC and the data channel -------------------------------------------------------------------------------------
    private fun engineListener(l: Live) = object : WebRtcEngine.Listener {
        override fun onIceCandidate(c: IceCandidate) {
            sendSignal(l, JSONObject().put("kind", "ice").put("candidate", c.sdp).put("sdpMid", c.sdpMid).put("sdpMLineIndex", c.sdpMLineIndex))
        }
        override fun onChannelOpen() { scope.launch { channelOpened(l) } }
        override fun onChannelMessage(m: JSONObject) { scope.launch { onChannelMessage(l, m) } }
        override fun onConnectionState(state: PeerConnection.PeerConnectionState) {
            scope.launch {
                Log.i(tag, "peer connection $state")
                if ((state == PeerConnection.PeerConnectionState.FAILED || state == PeerConnection.PeerConnectionState.DISCONNECTED) && l.connected) beginRecovery(l)
                if (state == PeerConnection.PeerConnectionState.CONNECTED) { l.reconnecting?.cancel(); l.reconnecting = null }
            }
        }
    }

    private fun sendSignal(l: Live, payload: JSONObject) {
        payload.put("call_id", l.d.callId)
        val blob = app.crypto.seal(l.link.gatewayKeyBytes, app.secrets.identity, "sig:${l.d.callId}", payload.toString().toByteArray())
        l.socket.send(JSONObject().put("type", "signal").put("call_id", l.d.callId).put("blob", blob).toString())
    }

    /** X2: signaling must verify against the pinned gateway key. A swapped key or fingerprint ends the call. */
    private suspend fun onSignal(l: Live, blob: String) {
        val p = try {
            JSONObject(String(app.crypto.open(app.secrets.identity, l.link.gatewayKeyBytes, "sig:${l.d.callId}", blob)))
        } catch (e: CryptoFailure) {
            Log.e(tag, "signaling failed verification: ${e.message}")
            l.socket.send(JSONObject().put("type", "call.end").put("call_id", l.d.callId).toString())
            finish("Call failed: could not verify the caller")
            return
        }
        if (p.optString("call_id") != l.d.callId) return
        when (p.optString("kind")) {
            "offer", "restart_answer" -> {
                val engine = l.engine ?: run { l.early += blob; return }     // the offer can beat the engine on a slow phone
                try {
                    val answer = engine.answerOffer(p.getString("sdp"))
                    sendSignal(l, JSONObject().put("kind", "answer").put("sdp", answer))
                } catch (e: Exception) { Log.e(tag, "offer failed", e); finish("Call failed") }
            }
            "ice" -> l.engine?.addRemoteCandidate(p.optString("sdpMid"), p.optInt("sdpMLineIndex"), p.optString("candidate"))
        }
    }

    private fun channelOpened(l: Live) {
        l.engine?.send(JSONObject().put("type", "hello").put("version", 1).put("barge_in", app.settings.bargeIn))
        if (l.connected) { l.reconnecting?.cancel(); l.reconnecting = null; return }
        l.connected = true
        l.lastPeer = System.currentTimeMillis()
        val cur = ui.value
        ui(CallUi.Active(l.d, System.currentTimeMillis(), deviceName = app.settings.deviceName))
        if (app.settings.startOnSpeaker) setSpeaker(true)
        l.connection?.setAudioModeIsVoip(true)
        startWatchdog(l)
        registerNetworkCallback(l)
        if (cur is CallUi.Ringing) Unit
    }

    private fun onChannelMessage(l: Live, m: JSONObject) {
        l.lastPeer = System.currentTimeMillis()
        val a = ui.value as? CallUi.Active
        when (m.optString("type")) {
            "ping" -> l.engine?.send(JSONObject().put("type", "pong").put("t", m.opt("t")))
            "transcript" -> if (a != null && m.optBoolean("final", true)) {
                val role = m.optString("role"); val text = m.optString("text")
                val last = a.lines.lastOrNull()
                // sentences of one utterance share a bubble; a user line or the end of speech closes it
                val merge = role == "agent" && last?.role == "agent" && a.agentLineOpen
                val lines = if (merge) a.lines.dropLast(1) + Line("agent", last!!.text + " " + text) else a.lines + Line(role, text)
                ui(a.copy(lines = lines, agentLineOpen = role == "agent"))
            }
            "speaking" -> a?.let { val on = m.optString("state") == "start"; ui(it.copy(agentSpeaking = on, agentLineOpen = it.agentLineOpen && on)) }
            "tts.flush" -> {                        // drop audio already buffered on this phone (S5)
                l.engine?.setRemoteAudioEnabled(false)
                scope.launch { delay(350); if (!((ui.value as? CallUi.Active)?.held ?: false)) l.engine?.setRemoteAudioEnabled(true) }
                a?.let { ui(it.copy(agentSpeaking = false)) }
            }
            "bye" -> finish("Call ended")
        }
    }

    /**
     * C6: a network switch or a dropped link. The signaling socket usually died with the old network, so reopen it first and keep trying
     * inside the 10 second budget, then ask the gateway for a fresh peer connection. Give up (and tell the gateway) when the time is up.
     */
    private fun beginRecovery(l: Live) {
        if (l.reconnecting != null || l.ended) return
        l.reconnecting = scope.launch {
            val deadline = System.currentTimeMillis() + if (relaxedTimers) 120_000 else 10_000
            var sentOn: Sock? = null
            while (live === l && !l.ended && System.currentTimeMillis() < deadline) {
                if (!l.socket.open) reopenSocket(l)
                if (l.socket.open && sentOn !== l.socket) { sendSignal(l, JSONObject().put("kind", "reconnect")); sentOn = l.socket }
                delay(500)
            }
            if (live === l && !l.ended) {
                l.socket.send(JSONObject().put("type", "call.end").put("call_id", l.d.callId).toString())
                finish("Connection lost")
            }
        }
    }

    private suspend fun reopenSocket(l: Live) {
        val s = Sock(null)
        l.socket = s
        val opened = CompletableDeferred<Boolean>()
        app.api.openSocket(l.link, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) { s.ws = webSocket; s.open = true; opened.complete(true) }
            override fun onMessage(webSocket: WebSocket, text: String) { scope.launch { onSocketMessage(l.link, webSocket, JSONObject(text), null) } }
            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) { s.open = false; webSocket.close(1000, "closing") }
            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) { s.open = false }
            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) { s.open = false; opened.complete(false) }
        })
        withTimeoutOrNull(3000) { opened.await() }
    }

    private fun registerNetworkCallback(l: Live) {
        val cm = ctx.getSystemService(ConnectivityManager::class.java)
        var first = true
        val cb = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) { if (first) { first = false; return }; scope.launch { if (live === l && l.connected && !relaxedTimers) beginRecovery(l) } }
        }
        netCallback = cb
        cm.registerDefaultNetworkCallback(cb)
    }

    private fun startWatchdog(l: Live) {
        watchdog?.cancel()
        watchdog = scope.launch {
            while (live === l) {
                delay(1000)
                val quiet = System.currentTimeMillis() - l.lastPeer
                val k = if (relaxedTimers) 12 else 1
                if (quiet > 5_000L * k && l.reconnecting == null) beginRecovery(l)
                if (quiet > 15_000L * k) { finish("Connection lost"); return@launch }
            }
        }
    }

    // ---- ending -------------------------------------------------------------------------------------------------------------
    private fun finish(message: String) {
        val l = live ?: return
        if (l.ended) return
        l.ended = true
        l.ringJob?.cancel(); l.reconnecting?.cancel(); watchdog?.cancel()
        stopRinging()
        netCallback?.let { runCatching { ctx.getSystemService(ConnectivityManager::class.java).unregisterNetworkCallback(it) } }; netCallback = null
        Notifications.cancel(ctx, Notifications.ID_CALL)
        ContextCompatStart.stopCallService(ctx)
        l.engine?.close()
        runCatching { l.socket.close(1000, "done") }
        l.connection?.let { it.setDisconnected(DisconnectCause(DisconnectCause.LOCAL)); it.destroy() }
        live = null
        if (message.isEmpty()) { ui(CallUi.Idle); return }
        ui(CallUi.Ended(l.d, message))
        scope.launch { delay(1500); if (live == null && ui.value is CallUi.Ended) ui(CallUi.Idle) }     // C5: a brief "Call ended"
    }

    /** The user removed a pairing or the phone is shutting the service down. */
    fun endAnything() { if (live != null) hangup() }

    private fun ui(s: CallUi) { _ui.value = s }

    /** For instrumented tests: show a state without a server behind it. */
    @androidx.annotation.VisibleForTesting
    fun debugSetUi(s: CallUi) { _ui.value = s }
}

/** Starts and stops the foreground service that keeps the microphone usable during a call. */
object ContextCompatStart {
    fun callService(ctx: Context, d: CallerDetails) {
        runCatching { androidx.core.content.ContextCompat.startForegroundService(ctx, Intent(ctx, CallService::class.java).putExtra("model", d.model).putExtra("session", d.session).putExtra("harness", d.harness).putExtra("callId", d.callId)) }
    }
    fun stopCallService(ctx: Context) { ctx.stopService(Intent(ctx, CallService::class.java)) }
}
