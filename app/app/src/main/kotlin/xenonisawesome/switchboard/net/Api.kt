package xenonisawesome.switchboard.net

import kotlinx.coroutines.suspendCancellableCoroutine
import okhttp3.Call
import okhttp3.Callback
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONArray
import org.json.JSONObject
import xenonisawesome.switchboard.core.*
import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

class ApiException(val code: Int, message: String) : IOException("server returned $code: $message")

/** REST client for the Switchboard server (HTTPS under /v1). */
class Api(private val baseUrl: () -> String, val client: OkHttpClient = defaultClient()) {
    companion object {
        fun defaultClient(): OkHttpClient = OkHttpClient.Builder().connectTimeout(10, TimeUnit.SECONDS).readTimeout(20, TimeUnit.SECONDS)
            .pingInterval(25, TimeUnit.SECONDS).build()
        private val JSON = "application/json".toMediaType()
    }

    private fun url(path: String) = baseUrl().trimEnd('/') + path

    private suspend fun exec(req: Request): JSONObject = suspendCancellableCoroutine { cont ->
        val call = client.newCall(req)
        cont.invokeOnCancellation { call.cancel() }
        call.enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) { cont.resumeWithException(e) }
            override fun onResponse(call: Call, response: Response) {
                response.use {
                    val text = it.body?.string().orEmpty()
                    val obj = runCatching { JSONObject(text) }.getOrDefault(JSONObject())
                    if (it.code >= 400) cont.resumeWithException(ApiException(it.code, obj.optString("error")))
                    else cont.resume(obj)
                }
            }
        })
    }

    private fun req(path: String, token: String?, method: String = "GET", body: JSONObject? = null, base: String? = null): Request {
        val b = Request.Builder().url((base ?: baseUrl()).trimEnd('/') + path)
        if (token != null) b.header("Authorization", "Bearer $token")
        b.method(method, if (method == "GET" || method == "DELETE") null else (body ?: JSONObject()).toString().toRequestBody(JSON))
        return b.build()
    }

    data class Enrolled(val deviceId: String, val deviceToken: String, val gatewayId: String)

    /** P3: exchange the one-time token for a device credential; the sealed blob carries our key to the gateway. */
    suspend fun enroll(token: String, name: String, publicKey: String, fcmToken: String, pairBlob: String, server: String? = null): Enrolled {
        val o = exec(req("/v1/enroll", null, "POST", JSONObject().put("kind", "device").put("token", token).put("name", name)
            .put("pubkey", publicKey).put("fcm_token", fcmToken).put("pair_blob", pairBlob), base = server))
        return Enrolled(o.getString("device_id"), o.getString("device_token"), o.getString("gateway_id"))
    }

    suspend fun devices(l: GatewayLink): List<DeviceInfo> {
        val a = exec(req("/v1/devices", l.deviceToken)).getJSONArray("devices")
        return (0 until a.length()).map { a.getJSONObject(it).let { d -> DeviceInfo(d.getString("id"), d.getString("name"), d.optBoolean("reachable"), d.optBoolean("self")) } }
    }

    suspend fun renameDevice(l: GatewayLink, id: String, name: String) { exec(req("/v1/devices/$id", l.deviceToken, "PUT", JSONObject().put("name", name))) }

    suspend fun removeDevice(l: GatewayLink, id: String) { exec(req("/v1/devices/$id", l.deviceToken, "DELETE")) }

    suspend fun updateDevice(l: GatewayLink, name: String? = null, fcmToken: String? = null) {
        val b = JSONObject()
        name?.let { b.put("name", it) }
        fcmToken?.let { b.put("fcm_token", it) }
        exec(req("/v1/devices/me", l.deviceToken, "PUT", b))
    }

    suspend fun availability(l: GatewayLink): Availability = Availability.fromJson(exec(req("/v1/availability", l.deviceToken)))

    suspend fun putAvailability(l: GatewayLink, a: Availability): Availability =
        Availability.fromJson(exec(req("/v1/availability", l.deviceToken, "PUT", a.toJson())))

    suspend fun turn(l: GatewayLink): IceConfig {
        val o = exec(req("/v1/turn", l.deviceToken))
        val urls = o.optJSONArray("urls") ?: JSONArray()
        return IceConfig((0 until urls.length()).map { urls.getString(it) }, o.optString("username"), o.optString("credential"))
    }

    data class InboxItem(val id: String, val blob: String, val silent: Boolean, val createdAt: Long)

    suspend fun inbox(l: GatewayLink): List<InboxItem> {
        val a = exec(req("/v1/inbox", l.deviceToken)).getJSONArray("messages")
        return (0 until a.length()).map { a.getJSONObject(it).let { m -> InboxItem(m.getString("id"), m.getString("blob"), m.optBoolean("silent"), m.optLong("created_at")) } }
    }

    suspend fun ackInbox(l: GatewayLink, ids: List<String>) { exec(req("/v1/inbox/ack", l.deviceToken, "POST", JSONObject().put("ids", JSONArray(ids)))) }

    /** Live connection status for Settings: is the server reachable and does it accept our credential? */
    suspend fun check(l: GatewayLink?): Boolean = try {
        if (l == null) { exec(req("/healthz", null)); true } else { exec(req("/v1/availability", l.deviceToken)); true }
    } catch (e: IOException) { false }

    /** Opens the device WebSocket (only while a call rings or is active, or in Persistent mode: B2). */
    fun openSocket(l: GatewayLink, listener: WebSocketListener): WebSocket {
        val u = baseUrl().trimEnd('/').let { if (it.startsWith("https")) "wss" + it.removePrefix("https") else "ws" + it.removePrefix("http") } + "/v1/device"
        return client.newWebSocket(Request.Builder().url(u).header("Authorization", "Bearer ${l.deviceToken}").build(), listener)
    }
}
