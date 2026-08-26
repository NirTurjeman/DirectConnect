package com.directconnect.sdk.transport

import com.directconnect.sdk.error.DirectConnectError
import com.directconnect.sdk.model.Peer
import com.directconnect.sdk.model.TransportType
import com.directconnect.sdk.protocol.Packet
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow

sealed class LinkEvent {
    /** A socket became active. [remoteAddress] is how this transport reaches the other side. */
    data class LinkReady(val remoteAddress: String?) : LinkEvent()
    data object LinkClosed : LinkEvent()
    data class LinkFailed(val error: DirectConnectError) : LinkEvent()
}

/**
 * A physical communication channel (Bluetooth today, Wi-Fi Direct later).
 * The transport owns sockets and the wire; protocol decisions stay in DirectConnectClient.
 */
interface Transport {
    val type: TransportType
    val incomingPackets: SharedFlow<Packet>
    val linkEvents: SharedFlow<LinkEvent>
    val isAdvertising: StateFlow<Boolean>

    /** @return the reason this transport cannot be used right now, or null if it is ready. */
    fun verifyReady(): DirectConnectError?

    fun startAdvertising()
    fun stopAdvertising()
    fun discover(): Flow<Peer>
    fun stopDiscovery()
    suspend fun connect(peer: Peer)
    suspend fun disconnect()
    suspend fun send(bytes: ByteArray)
    fun close()
}

/**
 * Chooses a concrete transport when the caller asks for [TransportType.AUTO].
 * Wi-Fi Direct is preferred when both are available because it is typically faster.
 */
fun selectTransport(peer: Peer, requested: TransportType): TransportType {
    if (requested != TransportType.AUTO) return requested
    return when {
        TransportType.WIFI_DIRECT in peer.availableTransports -> TransportType.WIFI_DIRECT
        TransportType.BLUETOOTH in peer.availableTransports -> TransportType.BLUETOOTH
        else -> TransportType.AUTO
    }
}
