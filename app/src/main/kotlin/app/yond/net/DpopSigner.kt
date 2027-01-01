package app.yond.net

import java.math.BigInteger
import java.security.MessageDigest
import java.security.PrivateKey
import java.security.Signature
import java.security.interfaces.ECPublicKey
import java.util.Base64
import java.util.UUID
import okhttp3.HttpUrl
import org.json.JSONObject

/** The key a pairing is tied to. */
interface ProofKey {
    /** Creates the key if there is none. */
    fun signer(): DpopSigner
    fun delete()
}

/** Makes DPoP proofs (RFC 9449): small signed tokens, each good for one request. */
class DpopSigner(private val privateKey: PrivateKey, publicKey: ECPublicKey) {
    private val header = JSONObject()
        .put("typ", "dpop+jwt")
        .put("alg", "ES256")
        .put(
            "jwk",
            JSONObject()
                .put("kty", "EC")
                .put("crv", "P-256")
                .put("x", base64(publicKey.w.affineX.toFixed32()))
                .put("y", base64(publicKey.w.affineY.toFixed32())),
        )
        .toString()

    /** [accessToken] is the token sent with the request, if there is one. */
    fun proof(method: String, url: HttpUrl, accessToken: String? = null, now: Long = System.currentTimeMillis()): String {
        val claims = JSONObject()
            .put("htm", method)
            .put("htu", url.newBuilder().query(null).fragment(null).build().toString())
            .put("jti", UUID.randomUUID().toString())
            .put("iat", now / 1000)
        if (accessToken != null) {
            claims.put("ath", base64(MessageDigest.getInstance("SHA-256").digest(accessToken.toByteArray())))
        }
        val signed = base64(header.toByteArray()) + "." + base64(claims.toString().toByteArray())
        val der = Signature.getInstance("SHA256withECDSA").run {
            initSign(privateKey)
            update(signed.toByteArray())
            sign()
        }
        return signed + "." + base64(derToRaw(der))
    }

    companion object {
        private fun base64(bytes: ByteArray): String = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)

        private fun BigInteger.toFixed32(): ByteArray {
            val bytes = toByteArray() // may have a leading zero, or be short
            return ByteArray(32).also {
                val length = minOf(bytes.size, 32)
                bytes.copyInto(it, 32 - length, bytes.size - length)
            }
        }

        /** Java signs as DER, SEQUENCE { INTEGER r, INTEGER s }; JWTs want r and s as 32 bytes each. */
        internal fun derToRaw(der: ByteArray): ByteArray {
            val rLength = der[3].toInt() // P-256 lengths always fit one byte
            val sStart = 4 + rLength + 2
            val r = BigInteger(der.copyOfRange(4, 4 + rLength))
            val s = BigInteger(der.copyOfRange(sStart, sStart + der[sStart - 1]))
            return r.toFixed32() + s.toFixed32()
        }
    }
}
