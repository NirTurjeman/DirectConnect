package com.directconnect.sdk.transfer

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Job
import java.util.UUID

/**
 * Sender-side state for one file.
 *
 * The distinction that matters:
 * a packet ACK only says a FILE_CHUNK arrived, while FILE_RECEIVED says the whole file
 * arrived, passed its checks and was saved. That is why [State.WaitingForReceiverConfirmation]
 * exists between the last ACK and [State.Completed].
 */
internal class OutgoingFileTransfer(
    val transferId: UUID,
    val source: FileSource
) {
    enum class State { Preparing, Sending, WaitingForReceiverConfirmation, Completed, Failed }

    /** Known once the file has been hashed, which is what FILE_START announces. */
    var metadata: FileMetadata? = null

    var state: State = State.Preparing
    var bytesSent: Long = 0L
    var job: Job? = null

    /** The chunk currently waiting for its packet ACK, and the message id that carries it. */
    var awaitedChunkMessageId: Long? = null
    var awaitedChunkAck: CompletableDeferred<Unit>? = null

    /** Completed when the receiver reports FILE_RECEIVED or FILE_FAILED. */
    val receiverConfirmation = CompletableDeferred<ReceiverConfirmation>()

    /** The receiver's answer, also kept plainly so it can be read without awaiting. */
    @Volatile var receiverFailure: FileFailureReason? = null

    fun onReceiverAnswered(failure: FileFailureReason?) {
        receiverFailure = failure
        receiverConfirmation.complete(ReceiverConfirmation(failure))
    }

    fun onPacketAcknowledged(messageId: Long) {
        if (messageId == awaitedChunkMessageId) {
            awaitedChunkAck?.complete(Unit)
        }
    }

    fun onPacketDeliveryFailed(messageId: Long) {
        if (messageId == awaitedChunkMessageId) {
            awaitedChunkAck?.completeExceptionally(ChunkDeliveryFailedException(messageId))
        }
    }

    fun cancel() {
        state = State.Failed
        job?.cancel()
        awaitedChunkAck?.completeExceptionally(ChunkDeliveryFailedException(awaitedChunkMessageId ?: -1))
        receiverConfirmation.complete(ReceiverConfirmation(FileFailureReason.REJECTED))
    }
}

/** The receiver's file-level answer: null failure means FILE_RECEIVED. */
internal class ReceiverConfirmation(val failure: FileFailureReason?)

internal class ChunkDeliveryFailedException(messageId: Long) :
    Exception("FILE_CHUNK message $messageId was never acknowledged")
