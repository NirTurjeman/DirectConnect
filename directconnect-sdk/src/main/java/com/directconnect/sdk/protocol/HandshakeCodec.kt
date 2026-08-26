package com.directconnect.sdk.protocol

import com.directconnect.sdk.model.Capability
import com.directconnect.sdk.model.Peer
import com.directconnect.sdk.model.PeerPlatform
import com.directconnect.sdk.model.TransportType
import java.nio.charset.StandardCharsets

data class ConnectionRequestInfo(
    val protocolVersion: Int,
    val peerId: String,
    val displayName: String,
    val platform: PeerPlatform
) {
    /**
     * The peer reports its logical id; how to reach it is local knowledge,
     * so the caller supplies the transport address of the current link.
     */
    fun toPeer(transportAddress: String?): Peer = Peer(
        id = peerId,
        displayName = displayName,
        platform = platform,
        availableTransports = setOf(TransportType.BLUETOOTH),
        capabilities = emptySet(),
        transportAddress = transportAddress
    )
}

/**
 * Tiny text payloads for handshake packets. Format is UTF-8 lines, not a serializer.
 *
 * CONNECTION_REQUEST / DEVICE_INFO:
 *   protocolVersion
 *   peerId
 *   displayName
 *   platform
 *
 * CAPABILITIES:
 *   MESSAGE,ACK_RETRY,...
 *
 * HELLO:
 *   protocolVersion
 */
object HandshakeCodec {
    fun encodePeerInfo(peer: Peer, protocolVersion: Int = ProtocolConstants.PROTOCOL_VERSION): ByteArray {
        return listOf(
            protocolVersion.toString(),
            peer.id,
            peer.displayName,
            peer.platform.name
        ).joinToString("\n").toByteArray(StandardCharsets.UTF_8)
    }

    fun decodePeerInfo(payload: ByteArray): ConnectionRequestInfo {
        val lines = payload.toString(StandardCharsets.UTF_8).split('\n')
        if (lines.size < 4) {
            throw MalformedPacketException("Peer info payload must have 4 lines")
        }
        val version = lines[0].toIntOrNull()
            ?: throw MalformedPacketException("Invalid protocol version in payload")
        val platform = try {
            PeerPlatform.valueOf(lines[3])
        } catch (_: IllegalArgumentException) {
            PeerPlatform.UNKNOWN
        }
        return ConnectionRequestInfo(
            protocolVersion = version,
            peerId = lines[1],
            displayName = lines[2],
            platform = platform
        )
    }

    fun encodeHello(protocolVersion: Int = ProtocolConstants.PROTOCOL_VERSION): ByteArray {
        return protocolVersion.toString().toByteArray(StandardCharsets.UTF_8)
    }

    fun decodeHello(payload: ByteArray): Int {
        return payload.toString(StandardCharsets.UTF_8).trim().toIntOrNull()
            ?: throw MalformedPacketException("Invalid HELLO payload")
    }

    fun encodeCapabilities(capabilities: Set<Capability>): ByteArray {
        return capabilities.map { it.name }.sorted().joinToString(",").toByteArray(StandardCharsets.UTF_8)
    }

    fun decodeCapabilities(payload: ByteArray): Set<Capability> {
        val text = payload.toString(StandardCharsets.UTF_8).trim()
        if (text.isEmpty()) return emptySet()
        return text.split(',')
            .mapNotNull { name ->
                try {
                    Capability.valueOf(name.trim())
                } catch (_: IllegalArgumentException) {
                    null
                }
            }
            .toSet()
    }

    fun encodeError(name: String): ByteArray = name.toByteArray(StandardCharsets.UTF_8)
}
