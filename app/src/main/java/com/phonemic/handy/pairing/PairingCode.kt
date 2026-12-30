package com.phonemic.handy.pairing

import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest

/** The 6-digit code both screens show. See `PROTOCOL.md`, section 5. */
internal object PairingCode {
    const val NONCE_LEN = 32

    private const val COMMIT_LABEL = "handy-phone-mic/2 commit"
    private const val CODE_LABEL = "handy-phone-mic/2 code"

    /** What the PC sends before it knows the phone's number, so it can't choose its own to fit. */
    fun commitment(pcNonce: ByteArray, pc: Fingerprint, phone: Fingerprint): ByteArray =
        sha256(COMMIT_LABEL.toByteArray(Charsets.US_ASCII), pcNonce, pc.bytes, phone.bytes)

    fun code(pc: Fingerprint, phone: Fingerprint, pcNonce: ByteArray, phoneNonce: ByteArray): String {
        val digest = sha256(
            CODE_LABEL.toByteArray(Charsets.US_ASCII), pc.bytes, phone.bytes, pcNonce, phoneNonce
        )
        val number = ByteBuffer.wrap(digest).order(ByteOrder.BIG_ENDIAN).long
        return java.lang.Long.remainderUnsigned(number, 1_000_000L).toString().padStart(6, '0')
    }

    private fun sha256(vararg parts: ByteArray): ByteArray {
        val digest = MessageDigest.getInstance("SHA-256")
        parts.forEach(digest::update)
        return digest.digest()
    }
}
