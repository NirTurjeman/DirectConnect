package com.directconnect.sdk.security

import com.directconnect.sdk.protocol.MessageType
import com.directconnect.sdk.protocol.Packet
import com.directconnect.sdk.protocol.ProtocolConstants
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.GeneralSecurityException
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

class DecryptionFailedException(message: String) : GeneralSecurityException(message)

class ReplayDetectedException(message: String) : GeneralSecurityException(message)

class NonceExhaustedException(message: String) : GeneralSecurityException(message)

/**
 * AES-256-GCM for one session, one instance per connection.
 *
 * A secured packet keeps the normal DirectConnect envelope and carries
 * `sequenceNumber (8 bytes, big endian) || ciphertext || tag (16 bytes)` as its payload.
 *
 * The nonce is `noncePrefix (4 bytes) || sequenceNumber (8 bytes)`. The prefix differs
 * per direction and per session, and the sequence number never repeats within a
 * direction, so a nonce can never be reused with the same key.
 *
 * A retransmission (sent when an ACK was lost) carries the sequence number that was
 * already accepted, so the last [replayWindow] sequence numbers stay acceptable and are
 * simply decrypted again. Anything older than the window is refused. Not delivering a
 * retransmission twice is the job of the layer above, which dedupes by message id or by
 * chunk index.
 */
class SecureChannel(keys: SessionKeys, private val replayWindow: Int = DEFAULT_REPLAY_WINDOW) {

    private var transmitKey: SecretKeySpec? = SecretKeySpec(keys.transmitKey, "AES")
    private var receiveKey: SecretKeySpec? = SecretKeySpec(keys.receiveKey, "AES")
    private val transmitNoncePrefix = keys.transmitNoncePrefix.copyOf()
    private val receiveNoncePrefix = keys.receiveNoncePrefix.copyOf()

    private var transmitSequence = 0L
    private var highestReceivedSequence = 0L
    private val acceptedSequences = LinkedHashSet<Long>()

    fun encrypt(packet: Packet): Packet {
        val key = transmitKey ?: throw IllegalStateException("Secure channel already destroyed")
        if (transmitSequence >= MAX_SEQUENCE) {
            throw NonceExhaustedException("Transmit sequence exhausted; the session must be closed")
        }
        val sequence = ++transmitSequence
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, key, GCMParameterSpec(TAG_SIZE_BITS, nonce(transmitNoncePrefix, sequence)))
        cipher.updateAAD(additionalData(packet.messageType, packet.messageId, sequence))
        val sealed = cipher.doFinal(packet.payload)
        return packet.copy(payload = encodeSequence(sequence) + sealed)
    }

    fun decrypt(packet: Packet): Packet {
        val key = receiveKey ?: throw IllegalStateException("Secure channel already destroyed")
        if (packet.payload.size < SEQUENCE_SIZE + TAG_SIZE_BYTES) {
            throw DecryptionFailedException("Secured payload is too short")
        }
        val sequence = decodeSequence(packet.payload)
        if (sequence <= 0) {
            throw ReplayDetectedException("Invalid sequence $sequence")
        }
        val isRetransmission = sequence in acceptedSequences
        if (!isRetransmission && sequence <= highestReceivedSequence) {
            throw ReplayDetectedException("Sequence $sequence is older than the replay window")
        }

        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(TAG_SIZE_BITS, nonce(receiveNoncePrefix, sequence)))
        cipher.updateAAD(additionalData(packet.messageType, packet.messageId, sequence))
        val plaintext = try {
            cipher.doFinal(packet.payload, SEQUENCE_SIZE, packet.payload.size - SEQUENCE_SIZE)
        } catch (error: GeneralSecurityException) {
            throw DecryptionFailedException("GCM authentication failed for sequence $sequence")
        }

        if (!isRetransmission) {
            highestReceivedSequence = sequence
            acceptedSequences.add(sequence)
            if (acceptedSequences.size > replayWindow) {
                acceptedSequences.remove(acceptedSequences.first())
            }
        }
        return packet.copy(payload = plaintext)
    }

    fun destroy() {
        transmitKey = null
        receiveKey = null
        transmitNoncePrefix.fill(0)
        receiveNoncePrefix.fill(0)
        acceptedSequences.clear()
    }

    companion object {
        const val TRANSFORMATION = "AES/GCM/NoPadding"
        const val TAG_SIZE_BITS = 128
        const val TAG_SIZE_BYTES = 16
        const val NONCE_SIZE = 12
        const val SEQUENCE_SIZE = 8
        const val MAX_SEQUENCE = Long.MAX_VALUE - 1
        const val DEFAULT_REPLAY_WINDOW = 256

        /**
         * The header fields a receiver must be able to trust. They travel in clear text,
         * so authenticating them here means they cannot be changed without the tag failing.
         */
        fun additionalData(messageType: MessageType, messageId: Long, sequence: Long): ByteArray =
            ByteBuffer.allocate(18).order(ByteOrder.BIG_ENDIAN)
                .put(ProtocolConstants.PROTOCOL_VERSION.toByte())
                .put(messageType.code.toByte())
                .putLong(messageId)
                .putLong(sequence)
                .array()

        fun nonce(prefix: ByteArray, sequence: Long): ByteArray =
            ByteBuffer.allocate(NONCE_SIZE).order(ByteOrder.BIG_ENDIAN)
                .put(prefix)
                .putLong(sequence)
                .array()

        private fun encodeSequence(sequence: Long): ByteArray =
            ByteBuffer.allocate(SEQUENCE_SIZE).order(ByteOrder.BIG_ENDIAN).putLong(sequence).array()

        private fun decodeSequence(payload: ByteArray): Long =
            ByteBuffer.wrap(payload, 0, SEQUENCE_SIZE).order(ByteOrder.BIG_ENDIAN).long
    }
}
