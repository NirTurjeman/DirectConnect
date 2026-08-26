package com.directconnect.sdk.transfer

import com.directconnect.sdk.protocol.MalformedPacketException
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.security.MessageDigest
import java.util.UUID

class FileTransferCodecTest {

    private val transferId = UUID.fromString("7c421f1e-9f3a-4c6e-9b21-2f0d5a8e4411")

    @Test
    fun fileStart_roundTrip() {
        val original = FileMetadata(
            transferId = transferId,
            fileName = "photo.jpg",
            fileSize = 6_400_000L,
            chunkSize = FileTransferCodec.CHUNK_SIZE,
            totalChunks = FileTransferCodec.totalChunks(6_400_000L, FileTransferCodec.CHUNK_SIZE),
            sha256 = ByteArray(32) { it.toByte() }
        )

        val decoded = FileTransferCodec.decodeFileStart(FileTransferCodec.encodeFileStart(original))

        assertEquals(original, decoded)
        assertEquals("photo.jpg", decoded.fileName)
        assertEquals(98, decoded.totalChunks)
    }

    @Test
    fun fileStart_keepsUnicodeNames() {
        val metadata = metadata(fileName = "דוח סופי.pdf", fileSize = 10)
        assertEquals("דוח סופי.pdf", FileTransferCodec.decodeFileStart(FileTransferCodec.encodeFileStart(metadata)).fileName)
    }

    @Test
    fun fileStart_rejectsTruncatedPayload() {
        val encoded = FileTransferCodec.encodeFileStart(metadata(fileSize = 10))
        assertMalformed { FileTransferCodec.decodeFileStart(encoded.copyOf(encoded.size - 1)) }
        assertMalformed { FileTransferCodec.decodeFileStart(ByteArray(4)) }
    }

    @Test
    fun fileStart_rejectsAChunkCountThatDoesNotMatchTheSize() {
        val encoded = FileTransferCodec.encodeFileStart(metadata(fileSize = 10)).copyOf()
        encoded[31] = 99
        assertMalformed { FileTransferCodec.decodeFileStart(encoded) }
    }

    @Test
    fun fileChunk_roundTrip() {
        val data = ByteArray(1024) { (it % 251).toByte() }

        val decoded = FileTransferCodec.decodeFileChunk(
            FileTransferCodec.encodeFileChunk(transferId, 37, data)
        )

        assertEquals(transferId, decoded.transferId)
        assertEquals(37, decoded.chunkIndex)
        assertArrayEquals(data, decoded.data)
    }

    @Test
    fun fileChunk_onlyEncodesTheRequestedLength() {
        val buffer = ByteArray(64) { 1 }

        val decoded = FileTransferCodec.decodeFileChunk(
            FileTransferCodec.encodeFileChunk(transferId, 0, buffer, length = 10)
        )

        assertEquals(10, decoded.data.size)
    }

    @Test
    fun fileChunk_rejectsTruncatedPayload() {
        assertMalformed { FileTransferCodec.decodeFileChunk(ByteArray(8)) }
    }

    @Test
    fun transferId_roundTrip() {
        assertEquals(transferId, FileTransferCodec.decodeTransferId(FileTransferCodec.encodeTransferId(transferId)))
        assertEquals(16, FileTransferCodec.encodeTransferId(transferId).size)
    }

    @Test
    fun fileFailed_roundTrip() {
        val encoded = FileTransferCodec.encodeFileFailed(transferId, FileFailureReason.HASH_MISMATCH)

        assertEquals(transferId, FileTransferCodec.decodeTransferId(encoded))
        assertEquals(FileFailureReason.HASH_MISMATCH, FileTransferCodec.decodeFileFailedReason(encoded))
    }

    @Test
    fun failureReasonCodesAreStable() {
        assertEquals(1, FileFailureReason.MALFORMED_START.code)
        assertEquals(6, FileFailureReason.HASH_MISMATCH.code)
        assertEquals(
            FileFailureReason.entries.size,
            FileFailureReason.entries.map { it.code }.toSet().size
        )
    }

    @Test
    fun sha256_matchesTheJdkDigest() {
        val content = ByteArray(200_000) { (it % 97).toByte() }
        val expected = MessageDigest.getInstance("SHA-256").digest(content)

        assertArrayEquals(expected, FileTransferCodec.sha256(ByteArrayInputStream(content)))
    }

    @Test
    fun sha256_ofAnEmptyFile() {
        assertEquals(
            "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855",
            FileTransferCodec.sha256(ByteArrayInputStream(ByteArray(0))).joinToString("") { "%02x".format(it) }
        )
    }

    @Test
    fun chunkSplitting_coversEmptySmallExactAndMultiChunkFiles() {
        val size = FileTransferCodec.CHUNK_SIZE.toLong()

        assertEquals(0, FileTransferCodec.totalChunks(0, FileTransferCodec.CHUNK_SIZE))
        assertEquals(1, FileTransferCodec.totalChunks(1, FileTransferCodec.CHUNK_SIZE))
        assertEquals(1, FileTransferCodec.totalChunks(size - 1, FileTransferCodec.CHUNK_SIZE))
        assertEquals(1, FileTransferCodec.totalChunks(size, FileTransferCodec.CHUNK_SIZE))
        assertEquals(2, FileTransferCodec.totalChunks(size + 1, FileTransferCodec.CHUNK_SIZE))
        assertEquals(3, FileTransferCodec.totalChunks(size * 2 + 5, FileTransferCodec.CHUNK_SIZE))
    }

    @Test
    fun chunkSizeIsSixtyFourKibibytes() {
        assertEquals(65_536, FileTransferCodec.CHUNK_SIZE)
    }

    private fun metadata(fileName: String = "a.txt", fileSize: Long) = FileMetadata(
        transferId = transferId,
        fileName = fileName,
        fileSize = fileSize,
        chunkSize = FileTransferCodec.CHUNK_SIZE,
        totalChunks = FileTransferCodec.totalChunks(fileSize, FileTransferCodec.CHUNK_SIZE),
        sha256 = ByteArray(32)
    )

    private fun assertMalformed(block: () -> Unit) {
        try {
            block()
            throw AssertionError("Expected MalformedPacketException")
        } catch (expected: MalformedPacketException) {
            assertTrue(expected.message!!.isNotBlank())
        }
    }
}
