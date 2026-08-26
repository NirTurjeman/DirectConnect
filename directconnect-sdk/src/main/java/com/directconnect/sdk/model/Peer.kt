package com.directconnect.sdk.model

import android.content.Context
import android.os.Build
import android.provider.Settings
import com.directconnect.sdk.transport.BluetoothSupport

/**
 * A device that can be discovered and connected to over DirectConnect.
 *
 * [id] is the logical DirectConnect identity the peer reports in DEVICE_INFO.
 * [transportAddress] is how the current transport reaches it (a Bluetooth address today).
 * Discovery fills both with the transport address until the handshake reveals the logical id.
 */
data class Peer(
    val id: String,
    val displayName: String,
    val platform: PeerPlatform,
    val availableTransports: Set<TransportType>,
    val capabilities: Set<Capability>,
    val transportAddress: String? = null
) {
    companion object {
        fun createLocalAndroidPeer(
            displayName: String = "Android Device",
            id: String = java.util.UUID.randomUUID().toString()
        ): Peer = Peer(
            id = id,
            displayName = displayName,
            platform = PeerPlatform.ANDROID,
            availableTransports = setOf(TransportType.BLUETOOTH),
            capabilities = setOf(Capability.MESSAGE, Capability.ACK_RETRY)
        )

        fun createLocalAndroidPeer(context: Context): Peer {
            val appContext = try {
                context.applicationContext
            } catch (_: Exception) {
                context
            }
            val id = try {
                Settings.Secure.getString(appContext.contentResolver, Settings.Secure.ANDROID_ID)
            } catch (_: Exception) {
                null
            }?.ifBlank { null } ?: java.util.UUID.randomUUID().toString()

            val bluetoothName = if (BluetoothSupport.hasRequiredPermissions(appContext)) {
                try {
                    BluetoothSupport.adapter(appContext)?.name
                } catch (_: SecurityException) {
                    null
                }
            } else {
                null
            }

            val displayName = bluetoothName?.ifBlank { null }
                ?: Build.MODEL?.ifBlank { null }
                ?: "Android Device"
            return createLocalAndroidPeer(displayName = displayName, id = id)
        }
    }
}
