package com.directconnect.sdk.transfer

import java.io.BufferedOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.io.OutputStream

/**
 * Receives one file: writes chunks straight to disk, then checks the reconstructed file
 * before telling the sender anything.
 *
 * Chunks arrive in order over the reliable transport, so a chunk that is neither the next
 * expected one nor an already written one is treated as a protocol error.
 */
internal class IncomingFileTransfer(
    val metadata: FileMetadata,
    directory: File
) {
    enum class State { Receiving, Verifying, Completed, Failed }

    var state: State = State.Receiving
        private set

    var bytesWritten: Long = 0L
        private set

    val destination: File = uniqueFile(directory, safeFileName(metadata.fileName))

    private val receivedChunkIndexes = HashSet<Int>()
    private var output: OutputStream? = null

    /** Opens the destination file. Returns the reason it could not be created, or null. */
    fun open(): FileFailureReason? = try {
        destination.parentFile?.mkdirs()
        output = BufferedOutputStream(FileOutputStream(destination))
        null
    } catch (_: IOException) {
        state = State.Failed
        FileFailureReason.WRITE_FAILED
    } catch (_: SecurityException) {
        state = State.Failed
        FileFailureReason.WRITE_FAILED
    }

    /**
     * @return [ChunkOutcome.WRITTEN] the first time a chunk arrives, [ChunkOutcome.DUPLICATE]
     * for a retransmission (which must still be acknowledged), or a failure reason.
     */
    fun writeChunk(chunkIndex: Int, data: ByteArray): ChunkOutcome {
        if (state != State.Receiving) return ChunkOutcome.Failed(FileFailureReason.INVALID_CHUNK_INDEX)
        if (chunkIndex in receivedChunkIndexes) return ChunkOutcome.Duplicate
        if (chunkIndex != receivedChunkIndexes.size || chunkIndex >= metadata.totalChunks) {
            return ChunkOutcome.Failed(FileFailureReason.INVALID_CHUNK_INDEX)
        }

        val stream = output ?: return ChunkOutcome.Failed(FileFailureReason.WRITE_FAILED)
        return try {
            stream.write(data)
            receivedChunkIndexes.add(chunkIndex)
            bytesWritten += data.size
            ChunkOutcome.Written
        } catch (_: IOException) {
            ChunkOutcome.Failed(FileFailureReason.WRITE_FAILED)
        }
    }

    /**
     * Closes the file and checks it as a whole: every chunk present, the expected size, and
     * the expected SHA-256. Only a null result means the file may be reported as received.
     */
    fun verify(): FileFailureReason? {
        state = State.Verifying
        try {
            output?.flush()
            output?.close()
        } catch (_: IOException) {
            state = State.Failed
            return FileFailureReason.WRITE_FAILED
        } finally {
            output = null
        }

        if (receivedChunkIndexes.size != metadata.totalChunks) {
            state = State.Failed
            return FileFailureReason.MISSING_CHUNK
        }
        if (destination.length() != metadata.fileSize) {
            state = State.Failed
            return FileFailureReason.SIZE_MISMATCH
        }

        val actual = try {
            FileTransferCodec.sha256(FileInputStream(destination))
        } catch (_: IOException) {
            state = State.Failed
            return FileFailureReason.WRITE_FAILED
        }
        if (!actual.contentEquals(metadata.sha256)) {
            state = State.Failed
            return FileFailureReason.HASH_MISMATCH
        }

        state = State.Completed
        return null
    }

    /** Releases the file handle and removes the incomplete file. */
    fun abortAndDelete() {
        state = State.Failed
        try {
            output?.close()
        } catch (_: IOException) {
            // Nothing useful left to do; the file is being discarded anyway.
        }
        output = null
        receivedChunkIndexes.clear()
        destination.delete()
    }

    sealed class ChunkOutcome {
        data object Written : ChunkOutcome()
        data object Duplicate : ChunkOutcome()
        data class Failed(val reason: FileFailureReason) : ChunkOutcome()
    }

    companion object {
        /**
         * An incoming name is never a path. Only the base name is kept, so "..\\..\\evil.exe"
         * becomes "evil.exe" and can never escape the download directory.
         */
        fun safeFileName(name: String): String {
            val baseName = name.substringAfterLast('/').substringAfterLast('\\')
            val cleaned = baseName
                .filter { it.code >= 0x20 && it !in ILLEGAL_CHARACTERS }
                .trim()
                .trimEnd('.')
            return if (cleaned.isEmpty() || cleaned == "." || cleaned == "..") "file" else cleaned.take(150)
        }

        /** Never silently overwrites: "photo.jpg" becomes "photo (1).jpg" if it already exists. */
        fun uniqueFile(directory: File, fileName: String): File {
            val candidate = File(directory, fileName)
            if (!candidate.exists()) return candidate

            val stem = fileName.substringBeforeLast('.', fileName)
            val extension = fileName.substringAfterLast('.', "")
            val suffix = if (extension.isEmpty()) "" else ".$extension"
            var counter = 1
            while (counter < 10_000) {
                val next = File(directory, "$stem ($counter)$suffix")
                if (!next.exists()) return next
                counter += 1
            }
            return File(directory, "$stem (${System.currentTimeMillis()})$suffix")
        }

        private val ILLEGAL_CHARACTERS = charArrayOf('<', '>', ':', '"', '|', '?', '*')
    }
}
