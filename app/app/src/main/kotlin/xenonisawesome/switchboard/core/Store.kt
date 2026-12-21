package xenonisawesome.switchboard.core

import android.content.Context
import android.os.Build
import android.util.Base64
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/** App preferences (B1). Plain values only; secrets live in [Secrets]. */
class Settings(ctx: Context) : xenonisawesome.switchboard.ui.ReplyStore {
    private val sp = ctx.getSharedPreferences("settings", Context.MODE_PRIVATE)
    private val _changes = MutableStateFlow(0)
    val changes: StateFlow<Int> = _changes

    private fun touch() { _changes.value++ }

    var serverUrl: String
        get() = sp.getString("serverUrl", "") ?: ""
        set(v) { sp.edit().putString("serverUrl", v.trim().trimEnd('/')).apply(); touch() }
    var deviceName: String
        get() = sp.getString("deviceName", null) ?: Build.MODEL
        set(v) { sp.edit().putString("deviceName", v.trim()).apply(); touch() }
    /** "" means the phone's own ringtone (default). */
    var ringtoneUri: String
        get() = sp.getString("ringtoneUri", "") ?: ""
        set(v) { sp.edit().putString("ringtoneUri", v).apply(); touch() }
    var ringtoneTitle: String
        get() = sp.getString("ringtoneTitle", "") ?: ""
        set(v) { sp.edit().putString("ringtoneTitle", v).apply(); touch() }
    var startOnSpeaker: Boolean
        get() = sp.getBoolean("startOnSpeaker", false)
        set(v) { sp.edit().putBoolean("startOnSpeaker", v).apply(); touch() }
    var bargeIn: Boolean
        get() = sp.getBoolean("bargeIn", true)
        set(v) { sp.edit().putBoolean("bargeIn", v).apply(); touch() }
    /** "push" (default) or "persistent" (B2, B3). */
    var connectionMode: String
        get() = sp.getString("connectionMode", "push") ?: "push"
        set(v) { sp.edit().putString("connectionMode", v).apply(); touch() }
    var onboardingDone: Boolean
        get() = sp.getBoolean("onboardingDone", false)
        set(v) { sp.edit().putBoolean("onboardingDone", v).apply(); touch() }
    var fcmToken: String
        get() = sp.getString("fcmToken", "") ?: ""
        set(v) { sp.edit().putString("fcmToken", v).apply() }

    /** Saved replies: each device keeps its own list; five defaults on first run (D3). */
    override var replies: List<String>
        get() = sp.getString("replies", null)?.let { s -> JSONArray(s).let { a -> (0 until a.length()).map { a.getString(it) } } } ?: DEFAULT_REPLIES
        set(v) { sp.edit().putString("replies", JSONArray(v).toString()).apply(); touch() }
}

/** Identity seed and gateway links, wrapped by the Android Keystore vault (X4). */
class Secrets(ctx: Context, private val vault: Vault, private val crypto: Crypto) {
    private val sp = ctx.getSharedPreferences("secrets", Context.MODE_PRIVATE)
    private val _links = MutableStateFlow(loadLinks())
    val links: StateFlow<List<GatewayLink>> = _links

    val identity: Identity by lazy {
        val stored = sp.getString("seed", null)
        if (stored != null) crypto.identityFromSeed(vault.unwrap(Base64.decode(stored, Base64.NO_WRAP)))
        else crypto.newIdentity().also { sp.edit().putString("seed", Base64.encodeToString(vault.wrap(it.seed), Base64.NO_WRAP)).apply() }
    }

    private fun loadLinks(): List<GatewayLink> = try {
        sp.getString("links", null)?.let { s ->
            JSONArray(String(vault.unwrap(Base64.decode(s, Base64.NO_WRAP)))).let { a -> (0 until a.length()).map { GatewayLink.fromJson(a.getJSONObject(it)) } }
        } ?: emptyList()
    } catch (e: Exception) { emptyList() }

    @Synchronized
    fun setLinks(list: List<GatewayLink>) {
        val json = JSONArray(list.map { it.toJson() }).toString().toByteArray()
        sp.edit().putString("links", Base64.encodeToString(vault.wrap(json), Base64.NO_WRAP)).apply()
        _links.value = list
    }

    fun addLink(l: GatewayLink) = setLinks(_links.value.filter { it.gatewayId != l.gatewayId } + l)
    fun removeLink(deviceId: String) = setLinks(_links.value.filter { it.deviceId != deviceId })
    fun link(gatewayId: String) = _links.value.firstOrNull { it.gatewayId == gatewayId }
}

/** The Messages inbox (D8): kept until deleted, stored encrypted with the Keystore key, read state per device. */
class InboxStore(ctx: Context, private val vault: Vault) {
    private val file = File(ctx.filesDir, "inbox.enc")
    private val _messages = MutableStateFlow(load())
    val messages: StateFlow<List<AgentMessage>> = _messages

    private fun load(): List<AgentMessage> = try {
        if (!file.exists()) emptyList() else JSONArray(String(vault.unwrap(file.readBytes()))).let { a -> (0 until a.length()).map { AgentMessage.fromJson(a.getJSONObject(it)) } }
    } catch (e: Exception) { emptyList() }

    @Synchronized
    private fun save(list: List<AgentMessage>) {
        file.writeBytes(vault.wrap(JSONArray(list.map { it.toJson() }).toString().toByteArray()))
        _messages.value = list
    }

    @Synchronized fun add(m: AgentMessage) { if (_messages.value.none { it.id == m.id }) save(_messages.value + m) }
    @Synchronized fun markRead(id: String) = save(_messages.value.map { if (it.id == id) it.copy(read = true) else it })
    @Synchronized fun delete(id: String) = save(_messages.value.filterNot { it.id == id })
    @Synchronized fun deleteAll() = save(emptyList())
    fun unread(): Int = _messages.value.count { !it.read }
}
