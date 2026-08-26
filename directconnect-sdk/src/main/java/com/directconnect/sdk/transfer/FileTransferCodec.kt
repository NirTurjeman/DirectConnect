package com.directconnect.sdk.transfer

import com.directconnect.sdk.protocol.MalformedPacketException
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.util.UUID

/** Why a receiver could not accept a file. Values must match the Windows peer. */
enum class FileFailureReason(val code: Int) {
    MALFORMED_START(1),
    UNKNOWN_TRANSFER(2),
    INVALID_CHUNK_INDEX(3),
    MISSING_CHUNK(4),
    SIZE_MISMATCH(5),
    HASH_MISMATCH(6),
    WRITE_FAILED(7),
    REJECTED(8);

    companion object {
        fun fromCode(code: Int): FileFailureReason? = entries.find { it.code == code }
    }
}

class FileMetadata(
    val transferId: UUID,
    val fileName: String,
    val fileSize: Long,
    val chunkSize: Int,
    val totalChunks: Int,
    val sha256: ByteArray
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is FileMetadata) return false
        return transferId == other.transferId &&
            fileName == other.fileName &&
            fileSize == other.fileSize &&
            chunkSize == other.chunkSize &&
            totalChunks == other.totalChunks &&
            sha256.contentEquals(other.sha256)
    }

    override fun hashCode(): Int {
        var result = transferId.hashCode()
        result = 31 * result + fileName.hashCode()
        result = 31 * result + fileSize.hashCode()
        result = 31 * result + chunkSize
        result = 31 * result + totalChunks
        result = 31 * result + sha256.contentHashCode()
        return result
    }
}

class FileChunk(
    val transferId: UUID,
    val chunkIndex: Int,
    val data: ByteArray
)

/**
 * Payload layouts for the FILE_* packets. Everything is big endian, and the transfer id
 * travels as its 16 raw UUID bytes so both platforms read it the same way.
 *
 * FILE_START:
 *   transferId 16 | fileSize 8 | chunkSize 4 | totalChunks 4 | sha256 32 | nameLength 2 | name N
 * FILE_CHUNK:
 *   transferId 16 | chunkIndex 4 | data N
 * FILE_END / FILE_RECEIVED:
 *   transferId 16
 * FILE_FAILED:
 *   transferId 16 | reasonCode 1
 *
 * These payloads are what goes into AES-GCM, so the file name is never on the wire in clear.
 */
object FileTransferCodec {

    const val CHUNK_SIZE = 64 * 1024
    const val TRANSFER_ID_SIZE = 16
    const val SHA256_SIZE = 32
    private const val START_FIXED_SIZE = TRANSFER_ID_SIZE + 8 + 4 + 4 + SHA256_SIZE + 2
    private const val CHUNK_HEADER_SIZE = TRANSFER_ID_SIZE + 4

    fun totalChunks(fileSize: Long, chunkSize: Int): Int {
        require(chunkSize > 0) { "chunkSize must be positive" }
        return ((fileSize + chunkSize - 1) / chunkSize).toInt()
    }

    fun encodeFileStart(metadata: FileMetadata): ByteArray {
        val name = metadata.fileName.toByteArray(StandardCharsets.UTF_8)
        require(name.size <= 0xFFFF) { "File name is too long" }
        return ByteBuffer.allocate(START_FIXED_SIZE + name.size).order(ByteOrder.BIG_ENDIAN)
            .put(encodeTransferId(metadata.transferId))
            .putLong(metadata.fileSize)
            .putInt(metadata.chunkSize)
            .putInt(metadata.totalChunks)
            .put(metadata.sha256)
            .putShort(name.size.toShort())
            .put(name)
            .array()
    }

    fun decodeFileStart(payload: ByteArray): FileMetadata {
        if (payload.size < START_FIXED_SIZE) {
            throw MalformedPacketException("FILE_START payload is too short")
        }
        val buffer = ByteBuffer.wrap(payload).order(ByteOrder.BIG_ENDIAN)
        val transferId = readTransferId(buffer)
        val fileSize = buffer.long
        val chunkSize = buffer.int
        val totalChunks = buffer.int
        val sha256 = ByteArray(SHA256_SIZE).also { buffer.get(it) }
        val nameLength = buffer.short.toInt() and 0xFFFF

        if (fileSize < 0) throw MalformedPacketException("Negative file size: $fileSize")
        if (chunkSize <= 0) throw MalformedPacketException("Invalid chunk size: $chunkSize")
        if (totalChunks < 0) throw MalformedPacketException("Invalid chunk count: $totalChunks")
        if (totalChunks != totalChunks(fileSize, chunkSize)) {
            throw MalformedPacketException("Chunk count does not match the file size")
        }
        if (buffer.remaining() != nameLength) {
            throw MalformedPacketException("FILE_START name length does not match the payload")
        }
        val name = ByteArray(nameLength).also { buffer.get(it) }

        return FileMetadata(
            transferId = transferId,
            fileName = name.toString(StandardCharsets.UTF_8),
            fileSize = fileSize,
            chunkSize = chunkSize,
            totalChunks = totalChunks,
            sha256 = sha256
        )
    }

    fun encodeFileChunk(transferId: UUID, chunkIndex: Int, data: ByteArray, length: Int = data.size): ByteArray =
        ByteBuffer.allocate(CHUNK_HEADER_SIZE + length).order(ByteOrder.BIG_ENDIAN)
            .put(encodeTransferId(transferId))
            .putInt(chunkIndex)
            .put(data, 0, length)
            .array()

    fun decodeFileChunk(payload: ByteArray): FileChunk {
        if (payload.size < CHUNK_HEADER_SIZE) {
            throw MalformedPacketException("FILE_CHUNK payload is too short")
        }
        val buffer = ByteBuffer.wrap(payload).order(ByteOrder.BIG_ENDIAN)
        val transferId = readTransferId(buffer)
        val chunkIndex = buffer.int
        if (chunkIndex < 0) throw MalformedPacketException("Negative chunk index: $chunkIndex")
        val data = ByteArray(buffer.remaining()).also { buffer.get(it) }
        return FileChunk(transferId, chunkIndex, data)
    }

    fun encodeTransferId(transferId: UUID): ByteArray =
        ByteBuffer.allocate(TRANSFER_ID_SIZE).order(ByteOrder.BIG_ENDIAN)
            .putLong(transferId.mostSignificantBits)
            .putLong(transferId.leastSignificantBits)
            .array()

    fun decodeTransferId(payload: ByteArray): UUID {
        if (payload.size < TRANSFER_ID_SIZE) {
            throw MalformedPacketException("Payload does not contain a transfer id")
        }
        return readTransferId(ByteBuffer.wrap(payload).order(ByteOrder.BIG_ENDIAN))
    }

    fun encodeFileFailed(transferId: UUID, reason: FileFailureReason): ByteArray =
        encodeTransferId(transferId) + byteArrayOf(reason.code.toByte())

    fun decodeFileFailedReason(payload: ByteArray): FileFailureReason {
        if (payload.size < TRANSFER_ID_SIZE + 1) {
            throw MalformedPacketException("FILE_FAILED payload is too short")
        }
        val code = payload[TRANSFER_ID_SIZE].toInt() and 0xFF
        return FileFailureReason.fromCode(code)
            ?: throw MalformedPacketException("Unknown failure reason: $code")
    }

    /** Streams the whole file so a large file is never held in memory. */
    fun sha256(input: InputStream): ByteArray {
        val digest = MessageDigest.getInstance("SHA-256")
        val buffer = ByteArray(CHUNK_SIZE)
        input.use { stream ->
            while (true) {
                val read = stream.read(buffer)
                if (read == -1) break
                digest.update(buffer, 0, read)
            }
        }
        return digest.digest()
    }

    private fun readTransferId(buffer: ByteBuffer): UUID {
        val high = buffer.long
        val low = buffer.long
        return UUID(high, low)
    }
}
