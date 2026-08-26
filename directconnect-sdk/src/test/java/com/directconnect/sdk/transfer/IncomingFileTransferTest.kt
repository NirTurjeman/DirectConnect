package com.directconnect.sdk.transfer

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayInputStream
import java.io.File
import java.util.UUID

class IncomingFileTransferTest {

    @get:Rule
    val temporaryFolder = TemporaryFolder()

    private val chunkSize = 16
    private val content = ByteArray(40) { (it + 1).toByte() }

    @Test
    fun writesEveryChunkAndVerifiesTheFile() {
        val transfer = start(content)

        chunksOf(content).forEachIndexed { index, chunk ->
            assertEquals(IncomingFileTransfer.ChunkOutcome.Written, transfer.writeChunk(index, chunk))
        }

        assertNull(transfer.verify())
        assertEquals(IncomingFileTransfer.State.Completed, transfer.state)
        assertArrayEquals(content, transfer.destination.readBytes())
        assertEquals(content.size.toLong(), transfer.bytesWritten)
    }

    /** A retransmitted chunk must be acknowledged again but never written twice. */
    @Test
    fun duplicateChunkIsWrittenOnlyOnce() {
        val transfer = start(content)
        val chunks = chunksOf(content)

        assertEquals(IncomingFileTransfer.ChunkOutcome.Written, transfer.writeChunk(0, chunks[0]))
        assertEquals(IncomingFileTransfer.ChunkOutcome.Duplicate, transfer.writeChunk(0, chunks[0]))
        assertEquals(IncomingFileTransfer.ChunkOutcome.Duplicate, transfer.writeChunk(0, chunks[0]))
        assertEquals(chunkSize.toLong(), transfer.bytesWritten)

        assertEquals(IncomingFileTransfer.ChunkOutcome.Written, transfer.writeChunk(1, chunks[1]))
        assertEquals(IncomingFileTransfer.ChunkOutcome.Written, transfer.writeChunk(2, chunks[2]))

        assertNull(transfer.verify())
        assertArrayEquals(content, transfer.destination.readBytes())
    }

    @Test
    fun aMissingChunkFailsVerification() {
        val transfer = start(content)
        val chunks = chunksOf(content)

        transfer.writeChunk(0, chunks[0])
        transfer.writeChunk(1, chunks[1])

        assertEquals(FileFailureReason.MISSING_CHUNK, transfer.verify())
        assertEquals(IncomingFileTransfer.State.Failed, transfer.state)
    }

    @Test
    fun anOutOfOrderChunkIndexIsRejected() {
        val transfer = start(content)
        val chunks = chunksOf(content)

        val outcome = transfer.writeChunk(2, chunks[2])

        assertEquals(
            IncomingFileTransfer.ChunkOutcome.Failed(FileFailureReason.INVALID_CHUNK_INDEX),
            outcome
        )
    }

    @Test
    fun aCorruptedChunkFailsTheHashCheck() {
        val transfer = start(content)
        val chunks = chunksOf(content)
        chunks[1][0] = (chunks[1][0] + 1).toByte()

        chunks.forEachIndexed { index, chunk -> transfer.writeChunk(index, chunk) }

        assertEquals(FileFailureReason.HASH_MISMATCH, transfer.verify())
        assertEquals(IncomingFileTransfer.State.Failed, transfer.state)
    }

    @Test
    fun aWrongFileSizeIsDetectedBeforeTheHash() {
        val metadata = metadataFor(content).let {
            FileMetadata(it.transferId, it.fileName, it.fileSize + 1, it.chunkSize, it.totalChunks, it.sha256)
        }
        val transfer = IncomingFileTransfer(metadata, temporaryFolder.root)
        transfer.open()
        chunksOf(content).forEachIndexed { index, chunk -> transfer.writeChunk(index, chunk) }

        assertEquals(FileFailureReason.SIZE_MISMATCH, transfer.verify())
    }

    @Test
    fun anEmptyFileIsAValidTransfer() {
        val transfer = start(ByteArray(0))

        assertNull(transfer.verify())
        assertEquals(0L, transfer.destination.length())
    }

    @Test
    fun abortDeletesThePartialFile() {
        val transfer = start(content)
        transfer.writeChunk(0, chunksOf(content)[0])

        transfer.abortAndDelete()

        assertFalse("a partial file must not be left behind", transfer.destination.exists())
        assertEquals(IncomingFileTransfer.State.Failed, transfer.state)
    }

    @Test
    fun safeFileName_keepsOnlyTheBaseName() {
        assertEquals("something.exe", IncomingFileTransfer.safeFileName("..\\..\\something.exe"))
        assertEquals("passwd", IncomingFileTransfer.safeFileName("../../../etc/passwd"))
        assertEquals("photo.jpg", IncomingFileTransfer.safeFileName("C:\\Users\\bob\\photo.jpg"))
        assertEquals("file", IncomingFileTransfer.safeFileName(".."))
        assertEquals("file", IncomingFileTransfer.safeFileName("   "))
        assertEquals("report.pdf", IncomingFileTransfer.safeFileName("re<p>ort.pdf".replace("<p>", "p")))
    }

    @Test
    fun uniqueFile_neverOverwritesAnExistingFile() {
        val directory = temporaryFolder.root
        File(directory, "photo.jpg").writeText("first")

        val second = IncomingFileTransfer.uniqueFile(directory, "photo.jpg")
        assertEquals("photo (1).jpg", second.name)

        second.writeText("second")
        assertEquals("photo (2).jpg", IncomingFileTransfer.uniqueFile(directory, "photo.jpg").name)
    }

    @Test
    fun uniqueFile_handlesNamesWithoutAnExtension() {
        File(temporaryFolder.root, "notes").writeText("x")
        assertEquals("notes (1)", IncomingFileTransfer.uniqueFile(temporaryFolder.root, "notes").name)
    }

    @Test
    fun aTransferNeverEscapesItsDirectory() {
        val metadata = metadataFor(content, fileName = "..\\..\\escape.txt")
        val transfer = IncomingFileTransfer(metadata, temporaryFolder.root)

        assertEquals(temporaryFolder.root, transfer.destination.parentFile)
        assertEquals("escape.txt", transfer.destination.name)
    }

    private fun start(bytes: ByteArray): IncomingFileTransfer {
        val transfer = IncomingFileTransfer(metadataFor(bytes), temporaryFolder.root)
        assertNull(transfer.open())
        return transfer
    }

    private fun metadataFor(bytes: ByteArray, fileName: String = "payload.bin") = FileMetadata(
        transferId = UUID.randomUUID(),
        fileName = fileName,
        fileSize = bytes.size.toLong(),
        chunkSize = chunkSize,
        totalChunks = FileTransferCodec.totalChunks(bytes.size.toLong(), chunkSize),
        sha256 = FileTransferCodec.sha256(ByteArrayInputStream(bytes))
    )

    private fun chunksOf(bytes: ByteArray): List<ByteArray> =
        bytes.toList().chunked(chunkSize).map { it.toByteArray() }
}
