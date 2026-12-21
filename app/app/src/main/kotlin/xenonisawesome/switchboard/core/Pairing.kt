package xenonisawesome.switchboard.core

import org.json.JSONObject
import java.net.URLDecoder

/** What a pairing link, QR code or text code carries (P2, P6, P7). */
data class PairingOffer(val server: String, val token: String, val gatewayId: String, val gatewayKey: String, val secret: String, val gatewayName: String) {
    val gatewayKeyBytes: ByteArray get() = unb64u(gatewayKey)
}

object PairingParser {
    /** Accepts switchboard://pair?..., https://<server>/pair?..., or an SBP1- text code. Returns null if it is not a valid offer. */
    fun parse(raw: String): PairingOffer? {
        val text = raw.trim()
        return try {
            when {
                text.startsWith("SBP1-") -> fromJson(JSONObject(String(unb64u(text.removePrefix("SBP1-")))))
                text.startsWith("switchboard://pair") -> fromQuery(text.substringAfter('?', ""))
                // the HTTPS app link carries the offer in its fragment, which a browser never sends to the server
                text.startsWith("https://") && text.substringBefore('#').substringBefore('?').endsWith("/pair") && text.contains('#') ->
                    fromQuery(text.substringAfter('#'))
                else -> null
            }
        } catch (e: Exception) { null }
    }

    private fun fromQuery(q: String): PairingOffer? {
        val m = q.split('&').filter { it.contains('=') }.associate {
            URLDecoder.decode(it.substringBefore('='), "UTF-8") to URLDecoder.decode(it.substringAfter('='), "UTF-8")
        }
        return build(m["server"], m["token"], m["gateway"], m["key"], m["s"], m["name"])
    }

    private fun fromJson(o: JSONObject) = build(o.optString("server"), o.optString("token"), o.optString("gateway"), o.optString("key"), o.optString("s"), o.optString("name"))

    private fun build(server: String?, token: String?, gateway: String?, key: String?, s: String?, name: String?): PairingOffer? {
        if (server.isNullOrBlank() || token.isNullOrBlank() || gateway.isNullOrBlank() || key.isNullOrBlank() || s.isNullOrBlank()) return null
        if (!(server.startsWith("https://") || server.startsWith("http://"))) return null
        if (runCatching { unb64u(key).size }.getOrNull() != 32) return null
        return PairingOffer(server.trimEnd('/'), token, gateway, key, s, name ?: "")
    }
}
