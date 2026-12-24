package com.mbuchoff.camwich.pairing

import android.content.Context
import android.content.SharedPreferences
import android.os.Build
import android.provider.Settings
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import java.io.IOException
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.MessageDigest
import java.security.PublicKey
import java.security.spec.ECGenParameterSpec
import java.util.Base64

class Identity private constructor(val phone: Phone, val key: KeyStore.PrivateKeyEntry) {
    companion object {
        private const val ALIAS = "camwich.identity.tls"

        @Synchronized
        fun open(context: Context): Identity {
            val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
            if (!store.containsAlias(ALIAS)) {
                KeyPairGenerator.getInstance(KeyProperties.KEY_ALGORITHM_EC, "AndroidKeyStore").apply {
                    initialize(
                        KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_SIGN or KeyProperties.PURPOSE_VERIFY)
                            .setAlgorithmParameterSpec(ECGenParameterSpec("secp256r1"))
                            // Conscrypt hashes the TLS transcript before handing it to the EC signer.
                            .setDigests(KeyProperties.DIGEST_NONE, KeyProperties.DIGEST_SHA256)
                            .build()
                    )
                    generateKeyPair()
                }
            }
            val key = store.getEntry(ALIAS, null) as KeyStore.PrivateKeyEntry
            val prefs = context.getSharedPreferences("identity", Context.MODE_PRIVATE)
            val id = prefs.getString("phone", null) ?: Tap.randomId()
            // A failed commit may leave the generated ID in the process's preference cache.
            if (!prefs.edit().putString("phone", id).commit()) {
                throw IOException("Could not persist the Camwich identity")
            }
            return Identity(Phone(id, currentName(context), fingerprint(key.certificate.publicKey)), key)
        }

        fun currentName(context: Context): String = Tap.shortName(
            runCatching { Settings.Global.getString(context.contentResolver, Settings.Global.DEVICE_NAME) }
                .getOrNull()?.takeIf { it.isNotBlank() } ?: Build.MODEL
        )

        fun fingerprint(key: PublicKey): String = Base64.getUrlEncoder().withoutPadding()
            .encodeToString(MessageDigest.getInstance("SHA-256").digest(key.encoded))
    }
}

class PairStore internal constructor(private val preferences: SharedPreferences) {
    constructor(context: Context) : this(context.getSharedPreferences("pair", Context.MODE_PRIVATE))

    fun read(): Pairing? = synchronized(lock) {
        preferences.getString("record", null)?.let(Pairing::restore)
    }

    fun write(pair: Pairing?): Boolean = synchronized(lock) {
        val previous = preferences.getString("record", null)
        val written = preferences.edit().putString("record", pair?.encode()).commit()
        // A failed disk commit can already have replaced the process's preference cache.
        if (!written) preferences.edit().putString("record", previous).commit()
        written
    }

    private companion object {
        val lock = Any()
    }
}
