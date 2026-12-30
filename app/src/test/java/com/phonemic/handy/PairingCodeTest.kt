package com.phonemic.handy

import com.phonemic.handy.pairing.Fingerprint
import com.phonemic.handy.pairing.PairingCode
import com.phonemic.handy.pairing.hexToBytesOrNull
import com.phonemic.handy.pairing.toHex
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Test

class PairingCodeTest {
    private val pc = Fingerprint("11".repeat(32))
    private val phone = Fingerprint("22".repeat(32))
    private val pcNonce = ByteArray(32) { 0x33 }
    private val phoneNonce = ByteArray(32) { 0x44 }

    /** The example in `PROTOCOL.md`, which Handy's tests check too. */
    @Test
    fun matchesTheExampleInTheProtocol() {
        assertEquals(
            "933f3d05aa640a2efb73d1381cb3c44abeb343fe24573a46cc6fe20583b587cf",
            PairingCode.commitment(pcNonce, pc, phone).toHex()
        )
        assertEquals("288833", PairingCode.code(pc, phone, pcNonce, phoneNonce))
    }

    @Test
    fun everythingChangesTheCode() {
        val other = ByteArray(32) { 0x55 }
        val code = PairingCode.code(pc, phone, pcNonce, phoneNonce)
        assertNotEquals(code, PairingCode.code(phone, pc, pcNonce, phoneNonce))
        assertNotEquals(code, PairingCode.code(pc, phone, other, phoneNonce))
        assertNotEquals(code, PairingCode.code(pc, phone, pcNonce, other))
    }

    @Test
    fun readsHexStrictly() {
        assertArrayEquals(byteArrayOf(0, -1, 16), "00ff10".hexToBytesOrNull())
        assertNull("00f".hexToBytesOrNull())
        assertNull("0g".hexToBytesOrNull())
        assertNull("+1".hexToBytesOrNull())
    }
}
