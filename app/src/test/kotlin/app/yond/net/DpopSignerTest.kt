package app.yond.net

import java.security.KeyPairGenerator
import java.security.MessageDigest
import java.security.Signature
import java.security.interfaces.ECPublicKey
import java.security.spec.ECGenParameterSpec
import java.util.Base64
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DpopSignerTest {
    private val keys = KeyPairGenerator.getInstance("EC").apply { initialize(ECGenParameterSpec("secp256r1")) }.generateKeyPair()
    private val signer = DpopSigner(keys.private, keys.public as ECPublicKey)
    private val url = "http://10.0.2.2:3773/ws?orchestrationProtocol=2".toHttpUrl()

    private fun decode(part: String) = Base64.getUrlDecoder().decode(part)

    @Test fun claims() {
        val claims = JSONObject(String(decode(signer.proof("GET", url, "token", now = 5_999).split(".")[1])))
        assertEquals("GET", claims.getString("htm"))
        assertEquals("http://10.0.2.2:3773/ws", claims.getString("htu"))
        assertEquals(5, claims.getInt("iat"))
        assertEquals("token".sha256(), claims.getString("ath"))
        assertFalse(JSONObject(String(decode(signer.proof("GET", url).split(".")[1]))).has("ath"))
    }

    @Test fun signatureVerifies() {
        // Many rounds: r or s is short, or needs a leading zero, only now and then.
        repeat(500) {
            val (header, claims, signature) = signer.proof("GET", url).split(".")
            val raw = decode(signature)
            assertEquals(64, raw.size)
            val verifier = Signature.getInstance("SHA256withECDSAinP1363Format")
            verifier.initVerify(keys.public)
            verifier.update("$header.$claims".toByteArray())
            assertTrue(verifier.verify(raw))
        }
    }

    private fun String.sha256() =
        Base64.getUrlEncoder().withoutPadding().encodeToString(MessageDigest.getInstance("SHA-256").digest(toByteArray()))
}
