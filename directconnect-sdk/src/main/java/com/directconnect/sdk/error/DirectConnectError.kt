package com.directconnect.sdk.error

/**
 * Recoverable SDK errors. These are reported through connection state and events
 * instead of crashing the host application.
 */
sealed class DirectConnectError(val message: String) {
    data object PermissionDenied : DirectConnectError("Required permission was denied")
    data object BluetoothDisabled : DirectConnectError("Bluetooth is disabled")
    data object PeerNotFound : DirectConnectError("Peer was not found")
    data object AlreadyConnected : DirectConnectError("A connection is already active")
    data object ConnectionTimeout : DirectConnectError("Connection timed out")
    data object ConnectionRejected : DirectConnectError("Connection was rejected")
    data object ConnectionLost : DirectConnectError("Connection was lost")
    data object ProtocolVersionMismatch : DirectConnectError("Protocol version mismatch")
    data object DeliveryFailed : DirectConnectError("Message delivery failed after retries")
    data object KeyExchangeFailed : DirectConnectError("Secure key exchange failed")
    data object SecurityVerificationRejected : DirectConnectError("Security code was rejected")
    data object DecryptionFailed : DirectConnectError("A packet failed authenticated decryption")
    data object ReplayDetected : DirectConnectError("A replayed packet was rejected")
    data object SecureSessionRequired : DirectConnectError("Protected traffic arrived before the secure session existed")
    data object TransferAlreadyInProgress : DirectConnectError("Another file transfer is already running")
    data object FileNotReadable : DirectConnectError("The file could not be read")
    data object FileWriteFailed : DirectConnectError("The file could not be written")
    data object FileIntegrityMismatch : DirectConnectError("The received file failed its size or SHA-256 check")
    data object FinalConfirmationTimeout : DirectConnectError("The receiver never confirmed the file")
    data class TransferRejectedByPeer(val reason: String) :
        DirectConnectError("The receiver could not accept the file: $reason")
    data class NotImplemented(val detail: String) : DirectConnectError(detail)

    data class Unknown(
        val detail: String = "An unknown error occurred",
        val cause: Throwable? = null
    ) : DirectConnectError(detail)

    override fun toString(): String = "${this::class.simpleName}: $message"
}
