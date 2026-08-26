package com.directconnect.sdk.core

import com.directconnect.sdk.error.DirectConnectError
import com.directconnect.sdk.model.Peer
import com.directconnect.sdk.model.TransportType
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Small state holder for the connection lifecycle.
 * Transition rules stay simple so they are easy to follow.
 */
class ConnectionStateMachine {
    private val _state = MutableStateFlow<ConnectionState>(ConnectionState.Idle)
    val state: StateFlow<ConnectionState> = _state.asStateFlow()

    fun startDiscovery() {
        _state.value = ConnectionState.Discovering
    }

    fun stopDiscovery() {
        if (_state.value is ConnectionState.Discovering) {
            _state.value = ConnectionState.Idle
        }
    }

    fun connectingTransport(peer: Peer, transportType: TransportType) {
        _state.value = ConnectionState.ConnectingTransport(peer, transportType)
    }

    fun awaitingApproval(peer: Peer) {
        _state.value = ConnectionState.AwaitingApproval(peer)
    }

    fun handshaking(peer: Peer) {
        _state.value = ConnectionState.Handshaking(peer)
    }

    /** Reserved for the application-layer encryption phase; nothing enters this state yet. */
    fun securingSession(peer: Peer) {
        _state.value = ConnectionState.SecuringSession(peer)
    }

    fun connected(peer: Peer) {
        _state.value = ConnectionState.Connected(peer)
    }

    fun disconnected(peer: Peer? = null, reason: String? = null) {
        _state.value = ConnectionState.Disconnected(peer, reason)
    }

    fun error(error: DirectConnectError, peer: Peer? = null) {
        _state.value = ConnectionState.Error(error, peer)
    }
}
