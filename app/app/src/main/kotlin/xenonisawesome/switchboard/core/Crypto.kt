package xenonisawesome.switchboard.core

import com.goterl.lazysodium.LazySodium
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64

/**
 * End-to-end crypto, byte-for-byte compatible with the gateway's Python module (requirements X2, X3, X4).
 *
 * Identity is an Ed25519 key pair. The same key signs and, converted to X25519, receives sealed boxes.
 * Every message is crypto_box_seal(signature || plaintext) where the detached signature covers
 * DOMAIN || len(ctx) (2 bytes, big endian) || ctx || plaintext. The signature is checked against a pinned key.
 */
class CryptoFailure(message: String) : Exception(message)

class Identity(val seed: ByteArray, val publicKey: ByteArray, val secretKey: ByteArray) {
    val publicB64: String get() = b64u(publicKey)
}

fun b64u(b: ByteArray): String = Base64.getUrlEncoder().withoutPadding().encodeToString(b)
fun unb64u(s: String): ByteArray = Base64.getUrlDecoder().decode(s)

class Crypto(private val s: LazySodium) {
    private val domain = "switchboard/v1\u0000".toByteArray()

    fun newIdentity(): Identity = identityFromSeed(ByteArray(32).also { SecureRandom().nextBytes(it) })

    fun identityFromSeed(seed: ByteArray): Identity {
        val pk = ByteArray(32)
        val sk = ByteArray(64)
        check(s.cryptoSignSeedKeypair(pk, sk, seed)) { "key generation failed" }
        return Identity(seed, pk, sk)
    }

    private fun signedBytes(ctx: String, plaintext: ByteArray): ByteArray {
        val c = ctx.toByteArray()
        return domain + byteArrayOf((c.size shr 8).toByte(), c.size.toByte()) + c + plaintext
    }

    /** Sign with [sender] and seal to [recipientPublic]. Returns base64url. */
    fun seal(recipientPublic: ByteArray, sender: Identity, ctx: String, plaintext: ByteArray): String {
        val msg = signedBytes(ctx, plaintext)
        val sig = ByteArray(64)
        check(s.cryptoSignDetached(sig, msg, msg.size.toLong(), sender.secretKey))
        val curvePk = ByteArray(32)
        check(s.convertPublicKeyEd25519ToCurve25519(curvePk, recipientPublic)) { "bad recipient key" }
        val inner = sig + plaintext
        val out = ByteArray(inner.size + 48)
        check(s.cryptoBoxSeal(out, inner, inner.size.toLong(), curvePk))
        return b64u(out)
    }

    /** Decrypt and verify against the sender's pinned public key. Throws [CryptoFailure] on any mismatch. */
    fun open(me: Identity, senderPublic: ByteArray, ctx: String, blob: String): ByteArray {
        val raw = try { unb64u(blob) } catch (e: IllegalArgumentException) { throw CryptoFailure("bad encoding") }
        if (raw.size < 48 + 64) throw CryptoFailure("truncated")
        val curvePk = ByteArray(32)
        val curveSk = ByteArray(32)
        check(s.convertPublicKeyEd25519ToCurve25519(curvePk, me.publicKey))
        check(s.convertSecretKeyEd25519ToCurve25519(curveSk, me.secretKey))
        val inner = ByteArray(raw.size - 48)
        if (!s.cryptoBoxSealOpen(inner, raw, raw.size.toLong(), curvePk, curveSk)) throw CryptoFailure("cannot decrypt")
        val sig = inner.copyOfRange(0, 64)
        val pt = inner.copyOfRange(64, inner.size)
        val msg = signedBytes(ctx, pt)
        if (!s.cryptoSignVerifyDetached(sig, msg, msg.size, senderPublic)) throw CryptoFailure("signature does not match the pinned key")
        return pt
    }

    fun fingerprint(publicKey: ByteArray): String {
        val h = MessageDigest.getInstance("SHA-256").digest(publicKey).joinToString("") { "%02X".format(it) }.take(20)
        return h.chunked(4).joinToString(" ")
    }
}

/** Wraps secrets at rest. The Android implementation uses a non-exportable Android Keystore key (X4). */
interface Vault {
    fun wrap(data: ByteArray): ByteArray
    fun unwrap(data: ByteArray): ByteArray
}
