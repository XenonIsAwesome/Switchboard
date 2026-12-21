package xenonisawesome.switchboard

import android.app.Application
import android.content.ComponentName
import android.content.Intent
import android.telecom.PhoneAccountHandle
import android.util.Log
import com.goterl.lazysodium.LazySodiumAndroid
import com.goterl.lazysodium.SodiumAndroid
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import org.json.JSONObject
import xenonisawesome.switchboard.call.*
import xenonisawesome.switchboard.core.*
import xenonisawesome.switchboard.net.Api

class SwitchboardApp : Application() {
    companion object {
        lateinit var instance: SwitchboardApp
        fun get() = instance
    }

    val io = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    val vault: Vault by lazy { KeystoreVault() }
    val crypto: Crypto by lazy { Crypto(LazySodiumAndroid(SodiumAndroid())) }
    val settings by lazy { Settings(this) }
    val secrets by lazy { Secrets(this, vault, crypto) }
    val inbox by lazy { InboxStore(this, vault) }
    val api by lazy { Api({ settings.serverUrl }) }
    val inboxSync by lazy { InboxSync(this) }
    val coordinator by lazy { CallCoordinator(this) }
    lateinit var phoneAccount: PhoneAccountHandle

    override fun onCreate() {
        super.onCreate()
        instance = this
        Notifications.createChannels(this)
        phoneAccount = TelecomSetup.register(this)
        applyConnectionMode()
        refreshFcmToken()
        io.launch { syncPushToken() }
        // Loading libwebrtc and building its factory takes seconds on a phone and much longer on an emulator. Do it now, off the
        // main thread, so that answering a call does not wait for it (C1).
        io.launch { if (secrets.links.value.isNotEmpty()) runCatching { WebRtc.factory(this@SwitchboardApp) } }
    }

    /** The token the server stores. Debug builds without a real FCM token register a placeholder so the server treats the phone as
     *  reachable; the debug push injector then plays the part of FCM (see DebugPushReceiver). */
    fun pushToken(): String = settings.fcmToken.ifBlank { if (BuildConfig.DEBUG) "debug-injector" else "" }

    private suspend fun syncPushToken() {
        for (l in secrets.links.value) runCatching { api.updateDevice(l, fcmToken = pushToken()) }
    }

    /** B2/B3: Push mode holds no connection while idle; Persistent mode runs a foreground service. */
    fun applyConnectionMode() {
        val i = Intent(this, PersistentService::class.java)
        if (settings.connectionMode == "persistent" && secrets.links.value.isNotEmpty()) {
            runCatching { androidx.core.content.ContextCompat.startForegroundService(this, i) }
        } else stopService(i)
    }

    fun refreshFcmToken() {
        if (!BuildConfig.HAS_FIREBASE) return
        runCatching {
            com.google.firebase.messaging.FirebaseMessaging.getInstance().token.addOnSuccessListener { onNewFcmToken(it) }
        }
    }

    fun onNewFcmToken(token: String) {
        settings.fcmToken = token
        io.launch { syncPushToken() }
    }

    /** P3: pin the gateway's key from the pairing offer, register with the server, and send our key to the gateway sealed to its key. */
    suspend fun pair(offer: PairingOffer): GatewayLink {
        val current = settings.serverUrl
        if (current.isNotBlank() && current != offer.server) throw IllegalStateException("This phone is set up for $current, but the pairing link is for ${offer.server}.")
        val id = secrets.identity
        val blob = crypto.seal(offer.gatewayKeyBytes, id, "pair:${offer.gatewayId}", JSONObject().put("v", 1).put("name", settings.deviceName)
            .put("pubkey", id.publicB64).put("secret", offer.secret).toString().toByteArray())
        val r = api.enroll(offer.token, settings.deviceName, id.publicB64, pushToken(), blob, server = offer.server)
        if (current.isBlank()) settings.serverUrl = offer.server           // only now: a bogus or expired link must not tie the phone to its server
        val link = GatewayLink(offer.gatewayId, offer.gatewayName.ifBlank { offer.gatewayId }, offer.gatewayKey, r.deviceId, r.deviceToken)
        secrets.addLink(link)
        applyConnectionMode()
        return link
    }
}

/** D6: fetch sealed messages, decrypt them with the pinned gateway key, store them, confirm, and pop a notification (D7). */
class InboxSync(private val app: SwitchboardApp) {
    suspend fun sync(quiet: Boolean = false) {
        for (link in app.secrets.links.value) {
            val items = try { app.api.inbox(link) } catch (e: Exception) { Log.w("SbInbox", "inbox: ${e.message}"); continue }
            val done = mutableListOf<String>()
            for (it in items) {
                try {
                    val o = JSONObject(String(app.crypto.open(app.secrets.identity, link.gatewayKeyBytes, "msg", it.blob)))
                    val m = AgentMessage(it.id, o.optString("call_id"), o.optString("model"), o.optString("harness"), o.optString("session"), o.optString("text"),
                        System.currentTimeMillis(), false)
                    val isNew = app.inbox.messages.value.none { x -> x.id == m.id }
                    app.inbox.add(m)
                    if (isNew) Notifications.message(app, m, quiet || it.silent)
                    done += it.id
                } catch (e: CryptoFailure) { Log.w("SbInbox", "dropping a message that does not verify"); done += it.id }
            }
            if (done.isNotEmpty()) runCatching { app.api.ackInbox(link, done) }
        }
    }
}
