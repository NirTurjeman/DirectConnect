package com.directconnect.sdk.security

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class KeyExchangeTest {

    @Test
    fun bothSidesDeriveTheSameSharedSecret() {
        val alice = KeyExchange()
        val bob = KeyExchange()

        val aliceSecret = alice.computeSharedSecret(bob.publicKey)
        val bobSecret = bob.computeSharedSecret(alice.publicKey)

        assertArrayEquals(aliceSecret, bobSecret)
        assertEquals(32, aliceSecret.size)
    }

    @Test
    fun publicKeyIsAnUncompressedP256Point() {
        val exchange = KeyExchange()
        assertEquals(KeyExchange.PUBLIC_KEY_SIZE, exchange.publicKey.size)
        assertEquals(0x04.toByte(), exchange.publicKey[0])
    }

    @Test
    fun publicKeyEncodingSurvivesADecodeEncodeRoundTrip() {
        val exchange = KeyExchange()
        val decoded = KeyExchange.decodePublicKey(exchange.publicKey)
        assertArrayEquals(exchange.publicKey, KeyExchange.encodePublicKey(decoded))
    }

    @Test
    fun everySessionUsesAFreshKeyPair() {
        val first = KeyExchange()
        val second = KeyExchange()
        assertFalse(first.publicKey.contentEquals(second.publicKey))
    }

    @Test
    fun differentPeersDeriveDifferentSecrets() {
        val alice = KeyExchange()
        val bob = KeyExchange()
        val eve = KeyExchange()

        val withBob = alice.computeSharedSecret(bob.publicKey)
        val withEve = alice.computeSharedSecret(eve.publicKey)

        assertFalse(withBob.contentEquals(withEve))
    }

    @Test
    fun malformedPublicKeyIsRejected() {
        val exchange = KeyExchange()
        assertRejected(ByteArray(0), exchange)
        assertRejected(ByteArray(KeyExchange.PUBLIC_KEY_SIZE), exchange)
        assertRejected(exchange.publicKey.copyOf(KeyExchange.PUBLIC_KEY_SIZE - 1), exchange)
    }

    @Test
    fun destroyedExchangeCannotDeriveAgain() {
        val alice = KeyExchange()
        val bob = KeyExchange()
        alice.destroy()
        try {
            alice.computeSharedSecret(bob.publicKey)
            throw AssertionError("Expected IllegalStateException")
        } catch (expected: IllegalStateException) {
            assertTrue(expected.message!!.contains("destroyed"))
        }
    }

    private fun assertRejected(publicKey: ByteArray, exchange: KeyExchange) {
        try {
            exchange.computeSharedSecret(publicKey)
            throw AssertionError("Expected the key to be rejected")
        } catch (expected: IllegalArgumentException) {
            // Bad length or bad tag.
        } catch (expected: java.security.GeneralSecurityException) {
            // Right length but not a point on the curve.
        }
    }
}
