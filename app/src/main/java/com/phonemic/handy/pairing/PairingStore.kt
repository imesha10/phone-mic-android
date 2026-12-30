package com.phonemic.handy.pairing

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.cert.X509Certificate
import java.security.spec.ECGenParameterSpec
import javax.security.auth.x500.X500Principal

/** The one PC this phone connects to. */
data class PairedPc(val name: String, val fingerprint: Fingerprint)

/**
 * Remembers the paired PC. In its own file, so `data_extraction_rules.xml` can keep it out of
 * backups: the key that goes with it never leaves this phone.
 */
class PairingStore(context: Context) {
    private val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    val pc: PairedPc?
        get() {
            val fingerprint = prefs.getString(KEY_FINGERPRINT, null) ?: return null
            return PairedPc(prefs.getString(KEY_NAME, null).orEmpty(), Fingerprint(fingerprint))
        }

    /** Returns false if it couldn't be written. */
    fun save(pc: PairedPc): Boolean =
        prefs.edit()
            .putString(KEY_NAME, pc.name)
            .putString(KEY_FINGERPRINT, pc.fingerprint.hex)
            .commit()

    fun forget() {
        prefs.edit().clear().apply()
    }

    private companion object {
        const val PREFS_NAME = "phone_mic_pairing"
        const val KEY_NAME = "pc_name"
        const val KEY_FINGERPRINT = "pc_fingerprint"
    }
}

/** This phone's own key. Created on first use in the Android Keystore, which never gives it out. */
object PhoneIdentity {
    private const val KEYSTORE = "AndroidKeyStore"
    private const val ALIAS = "handy_phone_mic"

    /** Can take a second the first time, so not for the main thread. Throws if the Keystore fails. */
    @Synchronized
    fun load(): Identity {
        val keyStore = KeyStore.getInstance(KEYSTORE).apply { load(null) }
        if (!keyStore.isKeyEntry(ALIAS)) create()
        val entry = keyStore.getEntry(ALIAS, null) as KeyStore.PrivateKeyEntry
        return Identity(entry.privateKey, entry.certificate as X509Certificate)
    }

    private fun create() {
        val spec = KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_SIGN)
            .setAlgorithmParameterSpec(ECGenParameterSpec("secp256r1"))
            // TLS hashes by itself and then asks for a plain signature.
            .setDigests(KeyProperties.DIGEST_NONE, KeyProperties.DIGEST_SHA256)
            .setCertificateSubject(X500Principal("CN=Phone Mic for Handy"))
            .build()
        KeyPairGenerator.getInstance(KeyProperties.KEY_ALGORITHM_EC, KEYSTORE).run {
            initialize(spec)
            generateKeyPair()
        }
    }
}
