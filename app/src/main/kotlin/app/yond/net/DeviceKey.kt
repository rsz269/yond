package app.yond.net

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.PrivateKey
import java.security.interfaces.ECPublicKey
import java.security.spec.ECGenParameterSpec

/**
 * The key this device proves itself with. T3 ties the access token to it, so a token copied from the
 * network or from storage is worthless. The key lives in the Android Keystore and cannot be exported.
 */
object DeviceKey : ProofKey {
    private const val PROVIDER = "AndroidKeyStore"
    private const val ALIAS = "t3-device"

    /** The signer for this device, creating the key on first use. Slow (Keystore calls); not for the main thread. */
    override fun signer(): DpopSigner {
        val store = KeyStore.getInstance(PROVIDER).apply { load(null) }
        if (!store.containsAlias(ALIAS)) create()
        return DpopSigner(
            store.getKey(ALIAS, null) as PrivateKey,
            store.getCertificate(ALIAS).publicKey as ECPublicKey,
        )
    }

    private fun create() {
        val spec = KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_SIGN)
            .setAlgorithmParameterSpec(ECGenParameterSpec("secp256r1"))
            .setDigests(KeyProperties.DIGEST_SHA256)
            .build()
        KeyPairGenerator.getInstance(KeyProperties.KEY_ALGORITHM_EC, PROVIDER).run {
            initialize(spec)
            generateKeyPair()
        }
    }

    override fun delete() = KeyStore.getInstance(PROVIDER).apply { load(null) }.deleteEntry(ALIAS)
}
