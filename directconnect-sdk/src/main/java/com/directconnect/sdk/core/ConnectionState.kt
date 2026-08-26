package com.directconnect.sdk.core

import com.directconnect.sdk.error.DirectConnectError
import com.directconnect.sdk.model.Peer
import com.directconnect.sdk.model.TransportType

/**
 * High-level connection lifecycle.
 *
 * Current flow:
 * Idle -> Discovering -> ConnectingTransport -> AwaitingApproval -> Handshaking -> Connected -> Disconnected
 *
 * SecuringSession sits between Handshaking and Connected once application-layer
 * encryption is implemented. It is never entered today.
 */
sealed class ConnectionState {
    data object Idle : ConnectionState()
    data object Discovering : ConnectionState()
    data class ConnectingTransport(
        val peer: Peer,
        val transportType: TransportType
    ) : ConnectionState()

    data class AwaitingApproval(val peer: Peer) : ConnectionState()
    data class Handshaking(val peer: Peer) : ConnectionState()
    data class SecuringSession(val peer: Peer) : ConnectionState()
    data class Connected(val peer: Peer) : ConnectionState()
    data class Disconnected(
        val peer: Peer? = null,
        val reason: String? = null
    ) : ConnectionState()

    data class Error(
        val error: DirectConnectError,
        val peer: Peer? = null
    ) : ConnectionState()
}
