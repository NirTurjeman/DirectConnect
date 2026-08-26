package com.directconnect.sdk.security

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class KeyDerivationTest {

    /** RFC 5869 Appendix A.1, so HKDF is checked against the standard and not only against itself. */
    @Test
    fun hkdf_matchesRfc5869TestCase1() {
        val inputKeyMaterial = ByteArray(22) { 0x0b }
        val salt = hex("000102030405060708090a0b0c")
        val info = hex("f0f1f2f3f4f5f6f7f8f9")

        val prk = Hkdf.extract(salt, inputKeyMaterial)
        assertEquals("077709362c2e32df0ddc3f0dc47bba6390b6c73bb50f9c3122ec844ad7c2b3e5", hex(prk))

        val okm = Hkdf.expand(prk, info, 42)
        assertEquals(
            "3cb25f25faacd57a90434f64d0362f2a2d2d0a90cf1a5a4c5db02d56ecc4c5bf34007208d5b887185865",
            hex(okm)
        )
    }

    @Test
    fun hkdf_isDeterministic() {
        val prk = Hkdf.extract(ByteArray(16) { 1 }, ByteArray(32) { 2 })
        val first = Hkdf.expand(prk, "label".toByteArray(), 32)
        val second = Hkdf.expand(prk, "label".toByteArray(), 32)
        assertArrayEquals(first, second)
    }

    @Test
    fun hkdf_differentLabelsGiveDifferentOutput() {
        val prk = Hkdf.extract(ByteArray(16) { 1 }, ByteArray(32) { 2 })
        assertFalse(
            Hkdf.expand(prk, "a".toByteArray(), 32)
                .contentEquals(Hkdf.expand(prk, "b".toByteArray(), 32))
        )
    }

    @Test
    fun bothSidesDeriveMatchingDirectionalKeys() {
        val session = agree()

        assertArrayEquals(session.initiator.transmitKey, session.responder.receiveKey)
        assertArrayEquals(session.initiator.receiveKey, session.responder.transmitKey)
        assertArrayEquals(session.initiator.transmitNoncePrefix, session.responder.receiveNoncePrefix)
        assertArrayEquals(session.initiator.receiveNoncePrefix, session.responder.transmitNoncePrefix)
    }

    @Test
    fun theTwoDirectionsUseDifferentKeys() {
        val session = agree()

        assertFalse(session.initiator.transmitKey.contentEquals(session.initiator.receiveKey))
        assertFalse(
            session.initiator.transmitNoncePrefix.contentEquals(session.initiator.receiveNoncePrefix)
        )
        assertEquals(KeyDerivation.KEY_SIZE, session.initiator.transmitKey.size)
        assertEquals(KeyDerivation.NONCE_PREFIX_SIZE, session.initiator.transmitNoncePrefix.size)
    }

    @Test
    fun verificationCodeMatchesOnBothEnds() {
        val session = agree()

        assertEquals(session.initiator.verificationCode, session.responder.verificationCode)
        assertEquals(KeyDerivation.VERIFICATION_CODE_DIGITS, session.initiator.verificationCode.length)
        assertTrue(session.initiator.verificationCode.all { it.isDigit() })
    }

    @Test
    fun verificationCodeChangesForANewEphemeralSession() {
        assertNotEquals(agree().initiator.verificationCode, agree().initiator.verificationCode)
    }

    @Test
    fun aNewSessionDerivesCompletelyDifferentKeys() {
        val first = agree()
        val second = agree()

        assertFalse(first.initiator.transmitKey.contentEquals(second.initiator.transmitKey))
        assertFalse(first.initiator.receiveKey.contentEquals(second.initiator.receiveKey))
        assertFalse(
            first.initiator.transmitNoncePrefix.contentEquals(second.initiator.transmitNoncePrefix)
        )
    }

    @Test
    fun saltDependsOnBothPublicKeysAndTheirOrder() {
        val a = ByteArray(65) { 1 }
        val b = ByteArray(65) { 2 }
        assertFalse(
            KeyDerivation.transcriptSalt(a, b).contentEquals(KeyDerivation.transcriptSalt(b, a))
        )
    }

    private class AgreedSession(val initiator: SessionKeys, val responder: SessionKeys)

    private fun agree(): AgreedSession {
        val initiator = KeyExchange()
        val responder = KeyExchange()
        return AgreedSession(
            initiator = KeyDerivation.deriveSessionKeys(
                sharedSecret = initiator.computeSharedSecret(responder.publicKey),
                initiatorPublicKey = initiator.publicKey,
                responderPublicKey = responder.publicKey,
                isInitiator = true
            ),
            responder = KeyDerivation.deriveSessionKeys(
                sharedSecret = responder.computeSharedSecret(initiator.publicKey),
                initiatorPublicKey = initiator.publicKey,
                responderPublicKey = responder.publicKey,
                isInitiator = false
            )
        )
    }

    private fun hex(text: String): ByteArray =
        ByteArray(text.length / 2) { text.substring(it * 2, it * 2 + 2).toInt(16).toByte() }

    private fun hex(bytes: ByteArray): String = bytes.joinToString("") { "%02x".format(it) }
}
