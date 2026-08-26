package com.directconnect.sdk.core

import com.directconnect.sdk.error.DirectConnectError
import com.directconnect.sdk.model.Capability
import com.directconnect.sdk.model.Peer
import com.directconnect.sdk.model.PeerPlatform
import com.directconnect.sdk.model.TransportType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ConnectionStateMachineTest {

    private val machine = ConnectionStateMachine()
    private val peer = samplePeer()

    @Test
    fun startsIdle() {
        assertEquals(ConnectionState.Idle, machine.state.value)
    }

    @Test
    fun startAndStopDiscovery() {
        machine.startDiscovery()
        assertEquals(ConnectionState.Discovering, machine.state.value)

        machine.stopDiscovery()
        assertEquals(ConnectionState.Idle, machine.state.value)
    }

    @Test
    fun stopDiscovery_doesNotClearConnectingState() {
        machine.connectingTransport(peer, TransportType.BLUETOOTH)
        machine.stopDiscovery()
        assertTrue(machine.state.value is ConnectionState.ConnectingTransport)
    }

    @Test
    fun typicalInboundApprovalFlow() {
        machine.startDiscovery()
        machine.connectingTransport(peer, TransportType.WIFI_DIRECT)
        machine.awaitingApproval(peer)
        machine.handshaking(peer)
        machine.securingSession(peer)
        machine.connected(peer)

        val connected = machine.state.value as ConnectionState.Connected
        assertEquals(peer, connected.peer)

        machine.disconnected(peer, "remote closed")
        val disconnected = machine.state.value as ConnectionState.Disconnected
        assertEquals("remote closed", disconnected.reason)
    }

    @Test
    fun errorStateCarriesErrorAndPeer() {
        machine.error(DirectConnectError.ConnectionTimeout, peer)
        val error = machine.state.value as ConnectionState.Error
        assertEquals(DirectConnectError.ConnectionTimeout, error.error)
        assertEquals(peer, error.peer)
    }

    @Test
    fun incomingRequest_movesToAwaitingApproval() {
        machine.awaitingApproval(peer)
        val state = machine.state.value as ConnectionState.AwaitingApproval
        assertEquals(peer, state.peer)
    }

    @Test
    fun accept_movesToHandshakingThenConnected() {
        machine.awaitingApproval(peer)
        machine.handshaking(peer)
        machine.connected(peer)
        val connected = machine.state.value as ConnectionState.Connected
        assertEquals(peer, connected.peer)
    }

    @Test
    fun reject_movesToConnectionRejected() {
        machine.awaitingApproval(peer)
        machine.error(DirectConnectError.ConnectionRejected, peer)
        val error = machine.state.value as ConnectionState.Error
        assertEquals(DirectConnectError.ConnectionRejected, error.error)
    }

    @Test
    fun protocolVersionMismatch_isReportedAsError() {
        machine.handshaking(peer)
        machine.error(DirectConnectError.ProtocolVersionMismatch, peer)
        val error = machine.state.value as ConnectionState.Error
        assertEquals(DirectConnectError.ProtocolVersionMismatch, error.error)
    }

    private fun samplePeer(): Peer = Peer(
        id = "peer-1",
        displayName = "Test Phone",
        platform = PeerPlatform.ANDROID,
        availableTransports = setOf(TransportType.BLUETOOTH, TransportType.WIFI_DIRECT),
        capabilities = setOf(Capability.MESSAGE, Capability.ACK_RETRY)
    )
}
