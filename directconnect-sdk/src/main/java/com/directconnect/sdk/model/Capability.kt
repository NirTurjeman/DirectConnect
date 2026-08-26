package com.directconnect.sdk.model

/**
 * FILE_TRANSFER and ENCRYPTION are reserved for later phases and are not
 * advertised by the local peer yet.
 */
enum class Capability {
    MESSAGE,
    FILE_TRANSFER,
    ENCRYPTION,
    ACK_RETRY
}
