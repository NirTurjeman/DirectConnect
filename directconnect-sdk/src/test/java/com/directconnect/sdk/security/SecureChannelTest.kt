package com.directconnect.sdk.security

import com.directconnect.sdk.protocol.MessageType
import com.directconnect.sdk.protocol.Packet
import com.directconnect.sdk.protocol.ProtocolConstants
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.charset.StandardCharsets

class SecureChannelTest {

    private val plaintext = "Hello Secure Windows".toByteArray(StandardCharsets.UTF_8)

    @Test
    fun encryptThenDecrypt_returnsTheOriginalPlaintext() {
        val (sender, receiver) = channelPair()
        val sealed = sender.encrypt(message(1L))

        assertFalse("payload must not be readable", sealed.payload.contentEquals(plaintext))
        assertArrayEquals(plaintext, receiver.decrypt(sealed).payload)
    }

    @Test
    fun securedPayloadCarriesSequenceCiphertextAndTag() {
        val (sender, _) = channelPair()
        val sealed = sender.encrypt(message(1L))

        val expectedSize = SecureChannel.SEQUENCE_SIZE + plaintext.size + SecureChannel.TAG_SIZE_BYTES
        assertEquals(expectedSize, sealed.payload.size)
        assertEquals(MessageType.MESSAGE, sealed.messageType)
        assertEquals(1L, sealed.messageId)
    }

    @Test
    fun modifiedCiphertextFailsAuthentication() {
        val (sender, receiver) = channelPair()
        val sealed = sender.encrypt(message(1L))
        val tampered = sealed.payload.copyOf()
        tampered[SecureChannel.SEQUENCE_SIZE] = (tampered[SecureChannel.SEQUENCE_SIZE] + 1).toByte()

        assertDecryptionFails(receiver, sealed.copy(payload = tampered))
    }

    @Test
    fun modifiedTagFailsAuthentication() {
        val (sender, receiver) = channelPair()
        val sealed = sender.encrypt(message(1L))
        val tampered = sealed.payload.copyOf()
        tampered[tampered.size - 1] = (tampered[tampered.size - 1] + 1).toByte()

        assertDecryptionFails(receiver, sealed.copy(payload = tampered))
    }

    @Test
    fun modifiedMessageIdFailsAuthenticationBecauseItIsInTheAad() {
        val (sender, receiver) = channelPair()
        val sealed = sender.encrypt(message(1L))

        assertDecryptionFails(receiver, sealed.copy(messageId = 2L))
    }

    @Test
    fun modifiedMessageTypeFailsAuthenticationBecauseItIsInTheAad() {
        val (sender, receiver) = channelPair()
        val sealed = sender.encrypt(message(1L))

        assertDecryptionFails(receiver, sealed.copy(messageType = MessageType.PING))
    }

    @Test
    fun wrongKeyFailsAuthentication() {
        val (sender, _) = channelPair()
        val stranger = SecureChannel(
            keys(
                transmit = ByteArray(32) { 9 },
                receive = ByteArray(32) { 9 },
                transmitPrefix = byteArrayOf(1, 2, 3, 4),
                receivePrefix = byteArrayOf(1, 2, 3, 4)
            )
        )

        assertDecryptionFails(stranger, sender.encrypt(message(1L)))
    }

    @Test
    fun samePlaintextWithDifferentSequencesProducesDifferentCiphertext() {
        val (sender, _) = channelPair()
        val first = sender.encrypt(message(1L))
        val second = sender.encrypt(message(1L))

        assertFalse(first.payload.contentEquals(second.payload))
    }

    /**
     * A retransmission carries a sequence number that was already accepted, because the
     * sender must resend identical bytes rather than encrypt again. The channel decrypts it
     * again; not delivering it twice is the job of the layer above.
     */
    @Test
    fun retransmissionInsideTheWindowIsDecryptedAgain() {
        val (sender, receiver) = channelPair()
        val sealed = sender.encrypt(message(1L))

        assertArrayEquals(plaintext, receiver.decrypt(sealed).payload)
        assertArrayEquals(plaintext, receiver.decrypt(sealed).payload)
    }

    @Test
    fun anEarlierSequenceIsStillAcceptedWhileItIsInTheWindow() {
        val (sender, receiver) = channelPair()
        val first = sender.encrypt(message(1L))
        val second = sender.encrypt(message(2L))

        receiver.decrypt(first)
        receiver.decrypt(second)
        assertArrayEquals(plaintext, receiver.decrypt(first).payload)
    }

    @Test
    fun aSequenceOlderThanTheWindowIsRejected() {
        val (sender, receiver) = channelPair()
        val stale = sender.encrypt(message(1L))
        val narrowReceiver = SecureChannel(receiverKeysFor(sender), replayWindow = 1)

        narrowReceiver.decrypt(stale)
        narrowReceiver.decrypt(sender.encrypt(message(2L)))

        try {
            narrowReceiver.decrypt(stale)
            throw AssertionError("Expected ReplayDetectedException")
        } catch (expected: ReplayDetectedException) {
            assertTrue(expected.message!!.contains("older than the replay window"))
        }
    }

    @Test
    fun aSequenceThatWasNeverSentIsRejected() {
        val (_, receiver) = channelPair()
        val forged = Packet(
            protocolVersion = ProtocolConstants.PROTOCOL_VERSION,
            messageType = MessageType.MESSAGE,
            messageId = 1L,
            payload = ByteArray(SecureChannel.SEQUENCE_SIZE + SecureChannel.TAG_SIZE_BYTES)
        )
        try {
            receiver.decrypt(forged)
            throw AssertionError("Expected ReplayDetectedException")
        } catch (expected: ReplayDetectedException) {
            assertTrue(expected.message!!.contains("Invalid sequence"))
        }
    }

    @Test
    fun bothDirectionsWorkIndependently() {
        val (androidSide, windowsSide) = channelPair()

        val toWindows = androidSide.encrypt(message(1L))
        assertArrayEquals(plaintext, windowsSide.decrypt(toWindows).payload)

        val reply = "Hello Secure Android".toByteArray(StandardCharsets.UTF_8)
        val toAndroid = windowsSide.encrypt(message(2L, reply))
        assertArrayEquals(reply, androidSide.decrypt(toAndroid).payload)
    }

    @Test
    fun truncatedPayloadIsRejected() {
        val (sender, receiver) = channelPair()
        val sealed = sender.encrypt(message(1L))

        assertDecryptionFails(receiver, sealed.copy(payload = sealed.payload.copyOf(4)))
    }

    @Test
    fun nonceIsThePrefixFollowedByTheSequence() {
        val nonce = SecureChannel.nonce(byteArrayOf(0x0A, 0x0B, 0x0C, 0x0D), 258L)
        assertEquals(SecureChannel.NONCE_SIZE, nonce.size)
        assertArrayEquals(
            byteArrayOf(0x0A, 0x0B, 0x0C, 0x0D, 0, 0, 0, 0, 0, 0, 1, 2),
            nonce
        )
    }

    @Test
    fun additionalDataIsTheStableHeaderFields() {
        val aad = SecureChannel.additionalData(MessageType.MESSAGE, 1L, 1L)
        assertEquals(18, aad.size)
        assertEquals(ProtocolConstants.PROTOCOL_VERSION.toByte(), aad[0])
        assertEquals(MessageType.MESSAGE.code.toByte(), aad[1])
    }

    @Test
    fun destroyedChannelCannotEncryptAgain() {
        val (sender, _) = channelPair()
        sender.destroy()
        try {
            sender.encrypt(message(1L))
            throw AssertionError("Expected IllegalStateException")
        } catch (expected: IllegalStateException) {
            assertTrue(expected.message!!.contains("destroyed"))
        }
    }

    private fun assertDecryptionFails(channel: SecureChannel, packet: Packet) {
        try {
            channel.decrypt(packet)
            throw AssertionError("Expected DecryptionFailedException")
        } catch (expected: DecryptionFailedException) {
            assertFalse(expected.message.isNullOrBlank())
        }
    }

    private fun message(id: Long, body: ByteArray = plaintext) = Packet(
        protocolVersion = ProtocolConstants.PROTOCOL_VERSION,
        messageType = MessageType.MESSAGE,
        messageId = id,
        payload = body
    )

    /** Rebuilds the receiving half of the pair so a test can choose the replay window. */
    private fun receiverKeysFor(@Suppress("UNUSED_PARAMETER") sender: SecureChannel): SessionKeys =
        lastResponderKeys ?: throw IllegalStateException("channelPair() must be called first")

    private var lastResponderKeys: SessionKeys? = null

    /** Two channels wired like a real session: one side's transmit is the other's receive. */
    private fun channelPair(): Pair<SecureChannel, SecureChannel> {
        val initiator = KeyExchange()
        val responder = KeyExchange()
        val initiatorKeys = KeyDerivation.deriveSessionKeys(
            sharedSecret = initiator.computeSharedSecret(responder.publicKey),
            initiatorPublicKey = initiator.publicKey,
            responderPublicKey = responder.publicKey,
            isInitiator = true
        )
        val responderKeys = KeyDerivation.deriveSessionKeys(
            sharedSecret = responder.computeSharedSecret(initiator.publicKey),
            initiatorPublicKey = initiator.publicKey,
            responderPublicKey = responder.publicKey,
            isInitiator = false
        )
        lastResponderKeys = responderKeys
        return SecureChannel(initiatorKeys) to SecureChannel(responderKeys)
    }

    private fun keys(
        transmit: ByteArray,
        receive: ByteArray,
        transmitPrefix: ByteArray,
        receivePrefix: ByteArray
    ) = SessionKeys(transmit, receive, transmitPrefix, receivePrefix, "000000")
}
