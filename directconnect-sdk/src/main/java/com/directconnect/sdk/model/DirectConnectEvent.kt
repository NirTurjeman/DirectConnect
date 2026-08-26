package com.directconnect.sdk.model

import com.directconnect.sdk.core.DirectConnectSession
import com.directconnect.sdk.error.DirectConnectError

/**
 * Application-level events emitted by [com.directconnect.sdk.core.DirectConnectClient].
 */
sealed class DirectConnectEvent {
    data class PeerDiscovered(val peer: Peer) : DirectConnectEvent()
    data class ConnectionRequested(val peer: Peer) : DirectConnectEvent()
    /** Both users must compare [verificationCode] before the session becomes CONNECTED. */
    data class SecurityVerificationRequired(
        val peer: Peer,
        val verificationCode: String
    ) : DirectConnectEvent()

    data class Connected(val session: DirectConnectSession) : DirectConnectEvent()
    data class Disconnected(val peer: Peer?, val reason: String? = null) : DirectConnectEvent()
    data class MessageReceived(
        val from: Peer?,
        val message: String,
        val data: ByteArray
    ) : DirectConnectEvent() {
        override fun equals(other: Any?): Boolean {
            if (this === other) return true
            if (other !is MessageReceived) return false
            return from == other.from && message == other.message && data.contentEquals(other.data)
        }

        override fun hashCode(): Int {
            var result = from.hashCode()
            result = 31 * result + message.hashCode()
            result = 31 * result + data.contentHashCode()
            return result
        }
    }

    data class TransferStarted(
        val transferId: String,
        val fileName: String,
        val totalBytes: Long,
        val outgoing: Boolean
    ) : DirectConnectEvent()

    data class TransferProgress(
        val transferId: String,
        val fileName: String,
        val bytesTransferred: Long,
        val totalBytes: Long
    ) : DirectConnectEvent() {
        val percentage: Int
            get() = if (totalBytes <= 0) 100 else ((bytesTransferred * 100) / totalBytes).toInt()
    }

    /**
     * For an outgoing transfer this only fires after the receiver reported FILE_RECEIVED,
     * which means the whole file was verified and saved. A packet ACK is not enough.
     */
    data class TransferCompleted(
        val transferId: String,
        val fileName: String,
        val savedPath: String?
    ) : DirectConnectEvent()

    data class TransferFailed(
        val transferId: String,
        val fileName: String,
        val error: DirectConnectError
    ) : DirectConnectEvent()

    data class Error(val error: DirectConnectError) : DirectConnectEvent()
}
