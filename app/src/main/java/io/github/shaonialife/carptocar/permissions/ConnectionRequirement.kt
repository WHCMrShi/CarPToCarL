package io.github.shaonialife.carptocar.permissions

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothManager
import android.content.Context
import android.content.pm.PackageManager
import android.location.LocationManager
import android.os.Build

/** Radio and permission checks shared by the phone UI and the launcher widget. */
internal enum class ConnectionRequirement {
    PERMISSIONS, LOCATION, BLUETOOTH;

    companion object {
        @SuppressLint("MissingPermission")
        fun missing(context: Context): ConnectionRequirement? {
            fun granted(permission: String) = context.checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED
            if (!granted(Manifest.permission.BLUETOOTH_CONNECT) || !granted(Manifest.permission.ACCESS_FINE_LOCATION) ||
                (Build.VERSION.SDK_INT >= 33 && !granted(Manifest.permission.NEARBY_WIFI_DEVICES))) return PERMISSIONS
            if (context.getSystemService(LocationManager::class.java)?.isLocationEnabled != true) return LOCATION
            try {
                if (context.getSystemService(BluetoothManager::class.java)?.adapter?.isEnabled != true) return BLUETOOTH
            } catch (_: SecurityException) {
                return PERMISSIONS
            }
            return null
        }
    }
}
