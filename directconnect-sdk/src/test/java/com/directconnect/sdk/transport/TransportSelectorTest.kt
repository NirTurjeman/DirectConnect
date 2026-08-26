package com.directconnect.sdk.transport

import com.directconnect.sdk.model.Capability
import com.directconnect.sdk.model.Peer
import com.directconnect.sdk.model.PeerPlatform
import com.directconnect.sdk.model.TransportType
import org.junit.Assert.assertEquals
import org.junit.Test

class TransportSelectorTest {

    @Test
    fun auto_prefersWifiDirectWhenAvailable() {
        val peer = peer(TransportType.BLUETOOTH, TransportType.WIFI_DIRECT)
        assertEquals(TransportType.WIFI_DIRECT, selectTransport(peer, TransportType.AUTO))
    }

    @Test
    fun auto_fallsBackToBluetooth() {
        val peer = peer(TransportType.BLUETOOTH)
        assertEquals(TransportType.BLUETOOTH, selectTransport(peer, TransportType.AUTO))
    }

    @Test
    fun explicitRequest_isHonored() {
        val peer = peer(TransportType.BLUETOOTH, TransportType.WIFI_DIRECT)
        assertEquals(TransportType.BLUETOOTH, selectTransport(peer, TransportType.BLUETOOTH))
    }

    private fun peer(vararg transports: TransportType): Peer = Peer(
        id = "p1",
        displayName = "Peer",
        platform = PeerPlatform.ANDROID,
        availableTransports = transports.toSet(),
        capabilities = setOf(Capability.MESSAGE)
    )
}
