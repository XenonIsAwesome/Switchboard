package xenonisawesome.switchboard.call

import android.content.ComponentName
import android.content.Context
import android.telecom.*
import xenonisawesome.switchboard.SwitchboardApp

/** The self-managed calling integration (R2): Android treats Switchboard's calls as real calls. */
object TelecomSetup {
    fun handle(ctx: Context) = PhoneAccountHandle(ComponentName(ctx, SbConnectionService::class.java), "switchboard")

    fun register(ctx: Context): PhoneAccountHandle {
        val h = handle(ctx)
        val tm = ctx.getSystemService(TelecomManager::class.java)
        runCatching {
            tm.registerPhoneAccount(PhoneAccount.builder(h, "Switchboard").setCapabilities(PhoneAccount.CAPABILITY_SELF_MANAGED)
                .addSupportedUriScheme("sb").build())
        }
        return h
    }
}

class SbConnection(val callId: String) : Connection() {
    private val coord get() = SwitchboardApp.get().coordinator
    override fun onShowIncomingCallUi() { coord.showIncomingUi() }
    override fun onAnswer() { coord.answer() }
    override fun onAnswer(videoState: Int) { coord.answer() }
    override fun onReject() { coord.decline() }
    override fun onReject(replyMessage: String?) { if (replyMessage.isNullOrBlank()) coord.decline() else coord.replyWith(replyMessage) }
    override fun onDisconnect() { coord.hangup() }
    override fun onAbort() { coord.hangup() }
    override fun onHold() { coord.setHold(true) }
    override fun onUnhold() { coord.setHold(false) }
    @Suppress("DEPRECATION", "OVERRIDE_DEPRECATION")   // onCallEndpointChanged needs API 34; this one is still delivered and works from API 29
    override fun onCallAudioStateChanged(state: CallAudioState?) { state?.let { coord.onAudioRouteChanged(it.route) } }
}

class SbConnectionService : ConnectionService() {
    override fun onCreateIncomingConnection(account: PhoneAccountHandle?, request: ConnectionRequest?): Connection {
        val callId = request?.extras?.getString("callId").orEmpty()
        return SbConnection(callId).apply {
            connectionProperties = Connection.PROPERTY_SELF_MANAGED
            connectionCapabilities = Connection.CAPABILITY_HOLD or Connection.CAPABILITY_SUPPORT_HOLD
            setAddress(request?.address, TelecomManager.PRESENTATION_ALLOWED)
            setCallerDisplayName(request?.address?.schemeSpecificPart ?: "Agent", TelecomManager.PRESENTATION_ALLOWED)
            setAudioModeIsVoip(true)
            setRinging()
            SwitchboardApp.get().coordinator.onTelecomConnection(this)
        }
    }

    override fun onCreateIncomingConnectionFailed(account: PhoneAccountHandle?, request: ConnectionRequest?) {
        SwitchboardApp.get().coordinator.telecomFailed(request?.extras?.getString("callId").orEmpty())
    }
}
