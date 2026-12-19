package top.cloudgateapp.arielvpn3

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Log
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.MessageDigest
import java.security.spec.ECGenParameterSpec
import java.util.UUID

/**
 * Stable device id: SHA-256 hash of an Android Keystore EC public key
 * (same approach as Arielvpn-v2). The private key never leaves the
 * keystore and is never used; only the public-key hash is sent.
 * Falls back to a stored random UUID if the keystore is unavailable.
 */
object DeviceId {
    private const val TAG = "DeviceId"
    private const val ALIAS = "arielvpn3_device_id"

    @Volatile
    private var cached: String? = null

    // Debug/CI only: set from MainActivity when the build is debuggable
    // and a device_id intent extra is present, so one test voucher can
    // be reused across fresh emulators. Never set in release builds.
    @Volatile
    var debugOverride: String? = null

    fun get(): String {
        debugOverride?.let { return it }
        cached?.let { return it }
        val id = runCatching { keystoreId() }
            .onFailure { Log.w(TAG, "keystore device id failed, using fallback", it) }
            .getOrNull() ?: fallbackId()
        cached = id
        return id
    }

    private fun keystoreId(): String {
        val keyStore = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        if (!keyStore.containsAlias(ALIAS)) {
            val generator = KeyPairGenerator.getInstance(
                KeyProperties.KEY_ALGORITHM_EC,
                "AndroidKeyStore",
            )
            val spec = KeyGenParameterSpec.Builder(
                ALIAS,
                KeyProperties.PURPOSE_SIGN or KeyProperties.PURPOSE_VERIFY,
            )
                .setAlgorithmParameterSpec(ECGenParameterSpec("secp256r1"))
                .setDigests(KeyProperties.DIGEST_SHA256)
                .build()
            generator.initialize(spec)
            generator.generateKeyPair()
        }
        val certificate = keyStore.getCertificate(ALIAS)
            ?: error("device key certificate missing")
        val publicKeyBytes = certificate.publicKey.encoded
            ?: error("device public key encoding missing")
        val hash = MessageDigest.getInstance("SHA-256").digest(publicKeyBytes)
        return hash.joinToString("") { "%02x".format(it) }
    }

    private fun fallbackId(): String {
        Store.fallbackDeviceId?.let { return it }
        val id = UUID.randomUUID().toString()
        Store.fallbackDeviceId = id
        return id
    }
}
