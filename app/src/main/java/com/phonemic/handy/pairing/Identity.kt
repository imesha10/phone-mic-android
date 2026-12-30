package com.phonemic.handy.pairing

import java.security.MessageDigest
import java.security.PrivateKey
import java.security.cert.Certificate
import java.security.cert.X509Certificate

/** Identifies a device: the SHA-256 of its certificate, as lowercase hex. */
@JvmInline
value class Fingerprint(val hex: String) {
    val bytes: ByteArray
        get() = hex.hexToBytesOrNull() ?: ByteArray(0)

    companion object {
        fun of(certificate: Certificate) =
            Fingerprint(MessageDigest.getInstance("SHA-256").digest(certificate.encoded).toHex())
    }
}

/** The key and self-signed certificate a device proves itself with. */
class Identity(val privateKey: PrivateKey, val certificate: X509Certificate) {
    val fingerprint = Fingerprint.of(certificate)
}

internal fun ByteArray.toHex(): String = joinToString("") { "%02x".format(it) }

internal fun String.hexToBytesOrNull(): ByteArray? {
    if (length % 2 != 0) return null
    val bytes = ByteArray(length / 2)
    for (i in bytes.indices) {
        val high = Character.digit(this[2 * i], 16)
        val low = Character.digit(this[2 * i + 1], 16)
        if (high < 0 || low < 0) return null
        bytes[i] = (high * 16 + low).toByte()
    }
    return bytes
}
