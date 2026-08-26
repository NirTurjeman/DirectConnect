package com.directconnect.sdk.security

import com.directconnect.sdk.protocol.MessageType
import com.directconnect.sdk.protocol.Packet
import com.directconnect.sdk.protocol.ProtocolConstants
import com.directconnect.sdk.transfer.FileFailureReason
import com.directconnect.sdk.transfer.FileMetadata
import com.directconnect.sdk.transfer.FileTransferCodec
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Test
import java.io.File
import java.math.BigInteger
import java.security.KeyFactory
import java.security.KeyPair
import java.security.spec.ECPrivateKeySpec

/**
 * Asserts the Android implementation against `security-test-vectors.json`.
 * The Windows peer runs the same assertions against the same file, so neither side
 * can change a label, a nonce layout or an encoding without the other side failing.
 */
class SharedTestVectorsTest {

    private val vectors = SharedTestVectors.load()

    @Test
    fun publicKeyEncodingMatches() {
        assertEquals(vectors["initiatorPublic"], hex(keyExchange("initiator").publicKey))
        assertEquals(vectors["responderPublic"], hex(keyExchange("responder").publicKey))
    }

    @Test
    fun ecdhSharedSecretMatches() {
        val initiator = keyExchange("initiator")
        val responder = keyExchange("responder")

        assertEquals(vectors["sharedSecret"], hex(initiator.computeSharedSecret(responder.publicKey)))
        assertEquals(vectors["sharedSecret"], hex(responder.computeSharedSecret(initiator.publicKey)))
    }

    @Test
    fun saltAndPseudoRandomKeyMatch() {
        val salt = KeyDerivation.transcriptSalt(bytes("initiatorPublic"), bytes("responderPublic"))
        assertEquals(vectors["salt"], hex(salt))
        assertEquals(vectors["prk"], hex(Hkdf.extract(salt, bytes("sharedSecret"))))
    }

    @Test
    fun directionalKeysAndVerificationCodeMatch() {
        val keys = KeyDerivation.deriveSessionKeys(
            sharedSecret = bytes("sharedSecret"),
            initiatorPublicKey = bytes("initiatorPublic"),
            responderPublicKey = bytes("responderPublic"),
            isInitiator = true
        )

        assertEquals(vectors["initiatorToResponderKey"], hex(keys.transmitKey))
        assertEquals(vectors["initiatorToResponderNoncePrefix"], hex(keys.transmitNoncePrefix))
        assertEquals(vectors["responderToInitiatorKey"], hex(keys.receiveKey))
        assertEquals(vectors["responderToInitiatorNoncePrefix"], hex(keys.receiveNoncePrefix))
        assertEquals(vectors["verificationCode"], keys.verificationCode)
    }

    @Test
    fun nonceAndAdditionalDataMatch() {
        val sequence = vectors.getValue("sequence").toLong()
        assertEquals(
            vectors["nonce"],
            hex(SecureChannel.nonce(bytes("initiatorToResponderNoncePrefix"), sequence))
        )
        assertEquals(
            vectors["aad"],
            hex(SecureChannel.additionalData(MessageType.MESSAGE, vectors.getValue("messageId").toLong(), sequence))
        )
    }

    @Test
    fun aesGcmCiphertextMatches() {
        val sealed = SecureChannel(sessionKeys()).encrypt(plaintextPacket())
        assertEquals(vectors["securedPayload"], hex(sealed.payload))
    }

    @Test
    fun aesGcmDecryptsTheRecordedCiphertext() {
        val receiver = SecureChannel(
            SessionKeys(
                transmitKey = bytes("responderToInitiatorKey"),
                receiveKey = bytes("initiatorToResponderKey"),
                transmitNoncePrefix = bytes("responderToInitiatorNoncePrefix"),
                receiveNoncePrefix = bytes("initiatorToResponderNoncePrefix"),
                verificationCode = vectors.getValue("verificationCode")
            )
        )
        val sealed = plaintextPacket().copy(payload = bytes("securedPayload"))

        assertArrayEquals(bytes("plaintext"), receiver.decrypt(sealed).payload)
    }

    @Test
    fun fileStartEncodingMatches() {
        val metadata = FileMetadata(
            transferId = FileTransferCodec.decodeTransferId(bytes("fileTransferId")),
            fileName = vectors.getValue("fileName"),
            fileSize = vectors.getValue("fileSize").toLong(),
            chunkSize = vectors.getValue("fileChunkSize").toInt(),
            totalChunks = vectors.getValue("fileTotalChunks").toInt(),
            sha256 = bytes("fileSha256")
        )

        assertEquals(vectors["fileStartPayload"], hex(FileTransferCodec.encodeFileStart(metadata)))
        assertEquals(metadata, FileTransferCodec.decodeFileStart(bytes("fileStartPayload")))
        assertEquals(FileTransferCodec.CHUNK_SIZE, vectors.getValue("fileChunkSize").toInt())
    }

    @Test
    fun fileChunkEncodingMatches() {
        val transferId = FileTransferCodec.decodeTransferId(bytes("fileTransferId"))
        val encoded = FileTransferCodec.encodeFileChunk(
            transferId,
            vectors.getValue("fileChunkIndex").toInt(),
            bytes("fileChunkData")
        )

        assertEquals(vectors["fileChunkPayload"], hex(encoded))
        val decoded = FileTransferCodec.decodeFileChunk(bytes("fileChunkPayload"))
        assertEquals(transferId, decoded.transferId)
        assertEquals(vectors.getValue("fileChunkIndex").toInt(), decoded.chunkIndex)
        assertEquals(vectors["fileChunkData"], hex(decoded.data))
    }

    @Test
    fun fileEndAndFileReceivedEncodingMatch() {
        val transferId = FileTransferCodec.decodeTransferId(bytes("fileTransferId"))
        assertEquals(vectors["fileEndPayload"], hex(FileTransferCodec.encodeTransferId(transferId)))
        assertEquals(vectors["fileReceivedPayload"], hex(FileTransferCodec.encodeTransferId(transferId)))
    }

    @Test
    fun fileFailedEncodingMatches() {
        val transferId = FileTransferCodec.decodeTransferId(bytes("fileTransferId"))
        val encoded = FileTransferCodec.encodeFileFailed(transferId, FileFailureReason.HASH_MISMATCH)

        assertEquals(vectors["fileFailedPayload"], hex(encoded))
        assertEquals(FileFailureReason.HASH_MISMATCH, FileTransferCodec.decodeFileFailedReason(bytes("fileFailedPayload")))
        assertEquals(
            vectors.getValue("fileFailedReasonHashMismatch").toInt(),
            FileFailureReason.HASH_MISMATCH.code
        )
    }

    /** An encrypted FILE_CHUNK must be byte identical on both platforms. */
    @Test
    fun encryptedFileChunkMatches() {
        val sealed = SecureChannel(sessionKeys()).encrypt(
            Packet(
                protocolVersion = ProtocolConstants.PROTOCOL_VERSION,
                messageType = MessageType.FILE_CHUNK,
                messageId = vectors.getValue("fileChunkMessageId").toLong(),
                payload = bytes("fileChunkPayload")
            )
        )
        assertEquals(vectors["encryptedFileChunkPayload"], hex(sealed.payload))
    }

    @Test
    fun messageTypeCodeMatches() {
        assertEquals(vectors.getValue("messageType").toInt(), MessageType.MESSAGE.code)
    }

    private fun plaintextPacket() = Packet(
        protocolVersion = ProtocolConstants.PROTOCOL_VERSION,
        messageType = MessageType.MESSAGE,
        messageId = vectors.getValue("messageId").toLong(),
        payload = bytes("plaintext")
    )

    private fun sessionKeys() = SessionKeys(
        transmitKey = bytes("initiatorToResponderKey"),
        receiveKey = bytes("responderToInitiatorKey"),
        transmitNoncePrefix = bytes("initiatorToResponderNoncePrefix"),
        receiveNoncePrefix = bytes("responderToInitiatorNoncePrefix"),
        verificationCode = vectors.getValue("verificationCode")
    )

    private fun keyExchange(role: String): KeyExchange {
        val scalar = BigInteger(1, bytes("${role}Private"))
        val privateKey = KeyFactory.getInstance("EC")
            .generatePrivate(ECPrivateKeySpec(scalar, KeyExchange.curveParameters()))
        return KeyExchange(KeyPair(KeyExchange.decodePublicKey(bytes("${role}Public")), privateKey))
    }

    private fun bytes(key: String) = SharedTestVectors.hexToBytes(vectors.getValue(key))

    private fun hex(bytes: ByteArray) = bytes.joinToString("") { "%02x".format(it) }
}

object SharedTestVectors {
    private const val FILE_NAME = "security-test-vectors.json"
    private val ENTRY = Regex("\"([A-Za-z_][A-Za-z0-9_]*)\"\\s*:\\s*\"([^\"]*)\"")

    fun load(): Map<String, String> {
        val text = locate().readText()
        return ENTRY.findAll(text).associate { it.groupValues[1] to it.groupValues[2] }
    }

    fun hexToBytes(text: String) =
        ByteArray(text.length / 2) { text.substring(it * 2, it * 2 + 2).toInt(16).toByte() }

    private fun locate(): File {
        var directory: File? = File(".").absoluteFile
        while (directory != null) {
            val candidate = File(directory, FILE_NAME)
            if (candidate.isFile) return candidate
            directory = directory.parentFile
        }
        throw IllegalStateException("$FILE_NAME was not found above ${File(".").absolutePath}")
    }
}
