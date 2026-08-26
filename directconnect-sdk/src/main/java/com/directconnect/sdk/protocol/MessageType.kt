package com.directconnect.sdk.protocol

/**
 * [requiresAck] describes what the SDK actually does today: MESSAGE and FILE_CHUNK are
 * the packets that are retried until the peer acknowledges them.
 */
enum class MessageType(val code: Int, val requiresAck: Boolean) {
    HELLO(0x01, false),
    CONNECTION_REQUEST(0x02, false),
    CONNECTION_ACCEPT(0x03, false),
    CONNECTION_REJECT(0x04, false),
    DEVICE_INFO(0x05, false),
    CAPABILITIES(0x06, false),
    AUTH_REQUEST(0x07, false),
    AUTH_OK(0x08, false),
    MESSAGE(0x09, true),
    FILE_START(0x0A, false),
    FILE_CHUNK(0x0B, true),
    FILE_END(0x0C, false),
    ACK(0x0D, false),
    NACK(0x0E, false),
    PING(0x0F, false),
    PONG(0x10, false),
    ERROR(0x11, false),
    DISCONNECT(0x12, false),
    KEY_EXCHANGE(0x13, false),
    SECURE_CONFIRM(0x14, false),
    SECURE_REJECT(0x15, false),
    FILE_RECEIVED(0x16, false),
    FILE_FAILED(0x17, false);

    companion object {
        fun fromCode(code: Int): MessageType? = entries.find { it.code == code }

        /**
         * Carried inside AES-GCM once the secure session is active. The security
         * handshake itself stays in clear text because it is what creates the keys.
         */
        val PROTECTED_BY_SECURE_SESSION = setOf(
            MESSAGE,
            ACK,
            PING,
            PONG,
            DISCONNECT,
            FILE_START,
            FILE_CHUNK,
            FILE_END,
            FILE_RECEIVED,
            FILE_FAILED
        )
    }
}
