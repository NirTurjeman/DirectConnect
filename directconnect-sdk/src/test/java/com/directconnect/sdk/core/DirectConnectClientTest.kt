package com.directconnect.sdk.core

import android.content.Context
import android.content.pm.PackageManager
import com.directconnect.sdk.error.DirectConnectError
import com.directconnect.sdk.model.Capability
import com.directconnect.sdk.model.Peer
import com.directconnect.sdk.model.PeerPlatform
import com.directconnect.sdk.model.TransportType
import com.directconnect.sdk.testing.awaitUntil
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.mockito.ArgumentMatchers.anyString
import org.mockito.Mockito.mock
import org.mockito.Mockito.`when`

/** Behaviour of a client that has no usable Bluetooth transport. */
class DirectConnectClientTest {

    private val peer = Peer(
        id = "windows-1",
        displayName = "Lab PC",
        platform = PeerPlatform.WINDOWS,
        availableTransports = setOf(TransportType.WIFI_DIRECT),
        capabilities = setOf(Capability.MESSAGE),
        transportAddress = "CC:CC:CC:CC:CC:CC"
    )

    private lateinit var client: DirectConnectClient

    @After
    fun tearDown() {
        if (this::client.isInitialized) {
            client.close()
        }
    }

    @Test
    fun startDiscovery_withoutPermissions_reportsPermissionDenied() {
        client = DirectConnectClient(deniedContext())
        client.startDiscovery()
        val state = client.connectionState.value as ConnectionState.Error
        assertEquals(DirectConnectError.PermissionDenied, state.error)
    }

    @Test
    fun stopDiscovery_fromIdle_staysIdle() {
        client = DirectConnectClient(deniedContext())
        client.stopDiscovery()
        assertEquals(ConnectionState.Idle, client.connectionState.value)
    }

    @Test
    fun connect_wifiDirect_reportsNotImplementedWithoutCrashing() {
        client = DirectConnectClient(deniedContext())
        client.connect(peer)

        val state = client.connectionState.value as ConnectionState.Error
        assertTrue(state.error is DirectConnectError.NotImplemented)
        assertEquals(peer, state.peer)
    }

    @Test
    fun sendMessage_whenNotConnected_keepsIdle() {
        client = DirectConnectClient(deniedContext())
        client.sendMessage("hello")
        assertEquals(ConnectionState.Idle, client.connectionState.value)
    }

    @Test
    fun acceptConnection_withoutAPendingRequest_isIgnored() {
        client = DirectConnectClient(deniedContext())
        client.acceptConnection(peer)
        awaitUntil("the accept attempt is processed") { client.connectionState.value == ConnectionState.Idle }
        assertEquals(ConnectionState.Idle, client.connectionState.value)
    }

    @Test
    fun rejectConnection_withoutAPendingRequest_isIgnored() {
        client = DirectConnectClient(deniedContext())
        client.rejectConnection(peer)
        awaitUntil("the reject attempt is processed") { client.connectionState.value == ConnectionState.Idle }
        assertEquals(ConnectionState.Idle, client.connectionState.value)
    }

    @Test
    fun disconnect_movesToDisconnected() {
        client = DirectConnectClient(deniedContext())
        client.disconnect()
        val state = client.connectionState.value as ConnectionState.Disconnected
        assertEquals("Disconnected by local user", state.reason)
    }

    @Test
    fun localPeer_advertisesOnlyWhatIsImplemented() {
        client = DirectConnectClient(deniedContext())
        assertEquals(PeerPlatform.ANDROID, client.localPeer.platform)
        assertEquals(setOf(TransportType.BLUETOOTH), client.localPeer.availableTransports)
        assertEquals(setOf(Capability.MESSAGE, Capability.ACK_RETRY), client.localPeer.capabilities)
    }

    private fun deniedContext(): Context {
        val context = mock(Context::class.java)
        `when`(context.applicationContext).thenReturn(context)
        `when`(context.checkSelfPermission(anyString())).thenReturn(PackageManager.PERMISSION_DENIED)
        return context
    }
}
