package com.directconnect.sdk.protocol

/**
 * One DirectConnect protocol packet.
 *
 * Binary layout (big endian):
 * [magic: 2][protocolVersion: 1][messageType: 1][messageId: 8][payloadLength: 4][payload: N]
 */
data class Packet(
    val protocolVersion: Int,
    val messageType: MessageType,
    val messageId: Long,
    val payload: ByteArray
) {
    val payloadLength: Int get() = payload.size

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is Packet) return false
        return protocolVersion == other.protocolVersion &&
            messageType == other.messageType &&
            messageId == other.messageId &&
            payload.contentEquals(other.payload)
    }

    override fun hashCode(): Int {
        var result = protocolVersion
        result = 31 * result + messageType.hashCode()
        result = 31 * result + messageId.hashCode()
        result = 31 * result + payload.contentHashCode()
        return result
    }
}
