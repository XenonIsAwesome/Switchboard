package xenonisawesome.switchboard

import com.goterl.lazysodium.LazySodiumJava
import com.goterl.lazysodium.SodiumJava
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import xenonisawesome.switchboard.core.*
import java.io.File

class CryptoTest {
    private val c = Crypto(LazySodiumJava(SodiumJava()))
    private val vectors = File("../../gateway/tests/vectors")

    @Test fun roundTripAndAuthentication() {
        val gw = c.newIdentity(); val ph = c.newIdentity(); val evil = c.newIdentity()
        val blob = c.seal(ph.publicKey, gw, "ring:c1", """{"model":"Claude"}""".toByteArray())
        assertFalse(blob.contains("Claude"))
        assertEquals("""{"model":"Claude"}""", String(c.open(ph, gw.publicKey, "ring:c1", blob)))
        assertThrows(CryptoFailure::class.java) { c.open(ph, evil.publicKey, "ring:c1", blob) }       // swapped key (X2)
        assertThrows(CryptoFailure::class.java) { c.open(ph, gw.publicKey, "ring:c2", blob) }         // replay under another context
        assertThrows(CryptoFailure::class.java) { c.open(evil, gw.publicKey, "ring:c1", blob) }       // not the recipient
        val raw = unb64u(blob); raw[40] = (raw[40].toInt() xor 1).toByte()
        assertThrows(CryptoFailure::class.java) { c.open(ph, gw.publicKey, "ring:c1", b64u(raw)) }    // tampered
    }

    @Test fun decryptsWhatThePythonGatewaySealed() {
        val f = File(vectors, "python_to_android.json")
        assertTrue("run the gateway tests first to generate ${f.absolutePath}", f.exists())
        val v = JSONObject(f.readText())
        val ph = c.identityFromSeed(unb64u(v.getString("phone_seed")))
        assertEquals(v.getString("phone_public"), ph.publicB64)                                       // same key derivation as PyNaCl
        val pt = c.open(ph, unb64u(v.getString("gateway_public")), v.getString("ctx"), v.getString("to_phone_blob"))
        assertEquals(v.getString("plaintext"), String(pt))
    }

    @Test fun sealsSomethingThePythonGatewayCanOpen() {
        // The gateway test suite opens this file when it exists (gateway/tests/test_crypto.py).
        val gw = c.identityFromSeed(ByteArray(32) { 1 }); val ph = c.identityFromSeed(ByteArray(32) { 2 })
        val plaintext = """{"hello":"from android"}"""
        val blob = c.seal(gw.publicKey, ph, "reply:c_vec", plaintext.toByteArray())
        vectors.mkdirs()
        File(vectors, "android_to_python.json").writeText(JSONObject().put("ctx", "reply:c_vec").put("plaintext", plaintext).put("blob", blob).toString(1))
    }

    @Test fun fingerprintHasFiveGroups() {
        assertEquals(5, c.fingerprint(c.identityFromSeed(ByteArray(32) { 2 }).publicKey).split(" ").size)
    }
}
