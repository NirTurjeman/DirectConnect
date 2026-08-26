package com.directconnect.sdk.transport

import android.Manifest
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothManager
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import com.directconnect.sdk.error.DirectConnectError
import java.util.UUID

object BluetoothConstants {
    val DIRECTCONNECT_SERVICE_UUID: UUID =
        UUID.fromString("c0dc0001-7e55-41dc-b1e7-00000000dc01")
    const val SERVICE_NAME = "DirectConnect"
}

/**
 * Bluetooth permission checks and adapter lookup.
 * The SDK only detects missing permissions; the demo app must request them.
 */
object BluetoothSupport {
    fun requiredPermissions(): Array<String> {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            arrayOf(
                Manifest.permission.BLUETOOTH_SCAN,
                Manifest.permission.BLUETOOTH_CONNECT,
                Manifest.permission.BLUETOOTH_ADVERTISE
            )
        } else {
            arrayOf(
                Manifest.permission.BLUETOOTH,
                Manifest.permission.BLUETOOTH_ADMIN,
                Manifest.permission.ACCESS_FINE_LOCATION,
                Manifest.permission.ACCESS_COARSE_LOCATION
            )
        }
    }

    fun missingPermissions(context: Context): List<String> {
        return requiredPermissions().filter { permission ->
            context.checkSelfPermission(permission) != PackageManager.PERMISSION_GRANTED
        }
    }

    fun hasRequiredPermissions(context: Context): Boolean = missingPermissions(context).isEmpty()

    fun adapter(context: Context): BluetoothAdapter? {
        val manager = context.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
        return manager?.adapter
    }

    fun verifyReady(context: Context): DirectConnectError? {
        if (!hasRequiredPermissions(context)) {
            return DirectConnectError.PermissionDenied
        }
        val adapter = adapter(context) ?: return DirectConnectError.Unknown("Bluetooth hardware not found")
        if (!adapter.isEnabled) {
            return DirectConnectError.BluetoothDisabled
        }
        return null
    }
}
