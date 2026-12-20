package xenonisawesome.switchboard.core

import org.json.JSONArray
import org.json.JSONObject

/** One pairing of this phone with one gateway. The gateway's public key is pinned here (P3). */
data class GatewayLink(val gatewayId: String, val name: String, val gatewayKey: String, val deviceId: String, val deviceToken: String) {
    val gatewayKeyBytes: ByteArray get() = unb64u(gatewayKey)
    fun toJson() = JSONObject().put("gatewayId", gatewayId).put("name", name).put("gatewayKey", gatewayKey).put("deviceId", deviceId).put("deviceToken", deviceToken)
    companion object {
        fun fromJson(o: JSONObject) = GatewayLink(o.getString("gatewayId"), o.optString("name"), o.getString("gatewayKey"), o.getString("deviceId"), o.getString("deviceToken"))
    }
}

/** Caller details, sealed end to end from the agent's gateway (R3, R4). */
data class CallerDetails(val callId: String, val model: String, val harness: String, val session: String, val topic: String, val ringTimeout: Int, val others: Int = 0) {
    companion object {
        fun fromJson(o: JSONObject, others: Int) = CallerDetails(o.getString("call_id"), o.optString("model"), o.optString("harness"), o.optString("session"),
            o.optString("topic"), o.optInt("ring_timeout", 30), others)
    }
}

data class AgentMessage(val id: String, val callId: String, val model: String, val harness: String, val session: String, val text: String,
                        val receivedAt: Long, val read: Boolean) {
    fun toJson() = JSONObject().put("id", id).put("callId", callId).put("model", model).put("harness", harness).put("session", session)
        .put("text", text).put("receivedAt", receivedAt).put("read", read)
    companion object {
        fun fromJson(o: JSONObject) = AgentMessage(o.getString("id"), o.optString("callId"), o.optString("model"), o.optString("harness"),
            o.optString("session"), o.optString("text"), o.optLong("receivedAt"), o.optBoolean("read"))
    }
}

data class Window(val days: List<Int>, val start: String, val end: String) {
    fun toJson() = JSONObject().put("days", JSONArray(days)).put("start", start).put("end", end)
    companion object {
        fun fromJson(o: JSONObject) = Window((0 until o.getJSONArray("days").length()).map { o.getJSONArray("days").getInt(it) }, o.getString("start"), o.getString("end"))
    }
}

data class AvailabilityStatus(val availableNow: Boolean, val now: String, val nextAvailableAt: String?, val availableForMinutes: Int?)

data class Availability(val enabled: Boolean, val timezone: String, val windows: List<Window>, val status: AvailabilityStatus?) {
    fun toJson() = JSONObject().put("enabled", enabled).put("timezone", timezone).put("windows", JSONArray(windows.map { it.toJson() }))
    companion object {
        val default = Availability(false, java.util.TimeZone.getDefault().id, emptyList(), null)
        fun fromJson(o: JSONObject): Availability {
            val ws = o.optJSONArray("windows") ?: JSONArray()
            val st = o.optJSONObject("status")?.let {
                AvailabilityStatus(it.optBoolean("available_now"), it.optString("now"), if (it.isNull("next_available_at")) null else it.getString("next_available_at"),
                    if (it.isNull("available_for_minutes")) null else it.getInt("available_for_minutes"))
            }
            return Availability(o.optBoolean("enabled"), o.optString("timezone", "UTC"), (0 until ws.length()).map { Window.fromJson(ws.getJSONObject(it)) }, st)
        }
    }
}

data class DeviceInfo(val id: String, val name: String, val reachable: Boolean, val self: Boolean)

data class IceConfig(val urls: List<String>, val username: String, val credential: String)

/** The replies shipped on first run (D3). */
val DEFAULT_REPLIES = listOf("I can't talk now. Try again later.", "Call me back in 15 minutes.", "Send me the details as text.", "Yes, go ahead.", "No, don't proceed.")
