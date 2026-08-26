package com.directconnect.sdk.testing

import com.directconnect.sdk.error.DirectConnectError
import com.directconnect.sdk.model.Peer
import com.directconnect.sdk.model.TransportType
import com.directconnect.sdk.protocol.MessageType
import com.directconnect.sdk.protocol.Packet
import com.directconnect.sdk.protocol.PacketDecoder
import com.directconnect.sdk.transport.BluetoothTransport
import com.directconnect.sdk.transport.LinkEvent
import com.directconnect.sdk.transport.Transport
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.first
import java.io.IOException
import java.util.Collections

/**
 * In-memory stand-in for a real socket, used to run two DirectConnectClients against
 * each other in a JVM test. Bytes still go through the real encoder and decoder.
 */
class FakeTransport(val address: String) : Transport {

    override val type: TransportType = TransportType.BLUETOOTH

    private val _incomingPackets = MutableSharedFlow<Packet>(extraBufferCapacity = 64)
    override val incomingPackets: SharedFlow<Packet> = _incomingPackets.asSharedFlow()

    private val _linkEvents = MutableSharedFlow<LinkEvent>(extraBufferCapacity = 16)
    override val linkEvents: SharedFlow<LinkEvent> = _linkEvents.asSharedFlow()

    private val _isAdvertising = MutableStateFlow(false)
    override val isAdvertising: StateFlow<Boolean> = _isAdvertising.asStateFlow()

    private val sent = Collections.synchronizedList(mutableListOf<Packet>())
    private var remote: FakeTransport? = null
    @Volatile private var linked = false
    @Volatile private var acksToDrop = 0
    @Volatile private var holdFileResults = false
    @Volatile private var fileChunksToForward = Int.MAX_VALUE
    private val heldFileResults = Collections.synchronizedList(mutableListOf<Packet>())

    /** Exactly what this side put on the wire, so tests can check it is really encrypted. */
    fun sentPackets(): List<Packet> = synchronized(sent) { sent.toList() }

    /** Makes the two transports reachable from each other, like two phones in range. */
    fun pairWith(other: FakeTransport) {
        remote = other
        other.remote = this
    }

    /** The next [count] outgoing ACK packets are silently thrown away. */
    fun dropNextAcks(count: Int) {
        acksToDrop = count
    }

    /**
     * Queues the file-level result so a test can observe the gap between "every chunk was
     * acknowledged" and "the receiver confirmed the file". Releasing delivers what was held;
     * never releasing is what a final-confirmation timeout looks like.
     */
    fun holdFileResults(hold: Boolean) {
        holdFileResults = hold
    }

    suspend fun releaseFileResults() {
        holdFileResults = false
        val queued = synchronized(heldFileResults) { heldFileResults.toList().also { heldFileResults.clear() } }
        queued.forEach { remote?._incomingPackets?.emitWhenSubscribed(it) }
    }

    /** Delivers only the first [count] FILE_CHUNK packets, so a transfer stalls mid file. */
    fun forwardOnlyFirstFileChunks(count: Int) {
        fileChunksToForward = count
    }

    /** The peer walked away: the socket dies on both sides with no DISCONNECT packet. */
    suspend fun simulateRemoteDrop() {
        val other = remote
        linked = false
        other?.linked = false
        _linkEvents.emitWhenSubscribed(LinkEvent.LinkClosed)
        other?._linkEvents?.emitWhenSubscribed(LinkEvent.LinkClosed)
    }

    override fun verifyReady(): DirectConnectError? = null

    override fun startAdvertising() {
        _isAdvertising.value = true
    }

    override fun stopAdvertising() {
        _isAdvertising.value = false
    }

    override fun discover(): Flow<Peer> = emptyFlow()

    override fun stopDiscovery() = Unit

    override suspend fun connect(peer: Peer) {
        if (linked) throw IOException(BluetoothTransport.ALREADY_CONNECTED)
        val other = remote ?: throw IOException(BluetoothTransport.PEER_NOT_FOUND)
        if (peer.transportAddress != other.address) throw IOException(BluetoothTransport.PEER_NOT_FOUND)
        attachLink(other.address)
        other.attachLink(address)
    }

    override suspend fun disconnect() {
        linked = false
    }

    override suspend fun send(bytes: ByteArray) {
        if (!linked) throw IOException("Not connected")
        val other = remote ?: throw IOException("Not connected")
        val packet = PacketDecoder.decode(bytes)
        sent.add(packet)
        if (packet.messageType == MessageType.ACK && acksToDrop > 0) {
            acksToDrop -= 1
            return
        }
        if (holdFileResults &&
            (packet.messageType == MessageType.FILE_RECEIVED || packet.messageType == MessageType.FILE_FAILED)
        ) {
            heldFileResults.add(packet)
            return
        }
        if (packet.messageType == MessageType.FILE_CHUNK) {
            if (fileChunksToForward <= 0) return
            fileChunksToForward -= 1
        }
        other._incomingPackets.emitWhenSubscribed(packet)
    }

    override fun close() {
        linked = false
        _isAdvertising.value = false
    }

    private suspend fun attachLink(remoteAddress: String) {
        linked = true
        _linkEvents.emitWhenSubscribed(LinkEvent.LinkReady(remoteAddress))
    }

    /**
     * A client subscribes from its own coroutine, so an emission sent immediately after
     * construction could otherwise be dropped and make the test flaky.
     */
    private suspend fun <T> MutableSharedFlow<T>.emitWhenSubscribed(value: T) {
        subscriptionCount.first { it > 0 }
        emit(value)
    }
}
