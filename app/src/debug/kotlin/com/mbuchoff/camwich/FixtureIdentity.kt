package com.mbuchoff.camwich

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import com.mbuchoff.camwich.pairing.Identity
import com.mbuchoff.camwich.pairing.Phone
import com.mbuchoff.camwich.pairing.Tap
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.spec.ECGenParameterSpec
import java.util.UUID

internal class FixtureIdentity(name: String) : AutoCloseable {
    private val alias = "camwich-fixture-" + UUID.randomUUID()
    private val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
    val key: KeyStore.PrivateKeyEntry
    val phone: Phone

    init {
        KeyPairGenerator.getInstance(KeyProperties.KEY_ALGORITHM_EC, "AndroidKeyStore").apply {
            initialize(KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_SIGN or KeyProperties.PURPOSE_VERIFY)
                .setAlgorithmParameterSpec(ECGenParameterSpec("secp256r1"))
                .setDigests(KeyProperties.DIGEST_NONE, KeyProperties.DIGEST_SHA256)
                .build())
            generateKeyPair()
        }
        key = store.getEntry(alias, null) as KeyStore.PrivateKeyEntry
        phone = Phone(Tap.randomId(), name, Identity.fingerprint(key.certificate.publicKey))
    }

    override fun close() {
        store.deleteEntry(alias)
    }
}
