package com.directconnect.sdk.protocol

import java.io.ByteArrayOutputStream
import java.io.DataOutputStream

object PacketEncoder {
    fun encode(packet: Packet): ByteArray {
        require(packet.protocolVersion in 0..255) { "protocolVersion must fit in one byte" }
        require(packet.payload.size <= ProtocolConstants.MAX_PAYLOAD_SIZE) {
            "Payload exceeds maximum size of ${ProtocolConstants.MAX_PAYLOAD_SIZE} bytes"
        }

        val output = ByteArrayOutputStream(ProtocolConstants.HEADER_SIZE + packet.payload.size)
        DataOutputStream(output).use { data ->
            data.writeShort(ProtocolConstants.MAGIC)
            data.writeByte(packet.protocolVersion)
            data.writeByte(packet.messageType.code)
            data.writeLong(packet.messageId)
            data.writeInt(packet.payload.size)
            data.write(packet.payload)
        }
        return output.toByteArray()
    }
}
