package com.raofflineproxy.adb

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.provider.Settings
import android.util.Log
import kotlinx.coroutines.delay

private const val TAG = "RAProxy/AdbSwitch"
private const val ADB_WIFI_ENABLED = "adb_wifi_enabled"
private const val RESTART_PAUSE_MS = 1_500L

/** Turns Android's Wireless debugging on and off for the app. Needs WRITE_SECURE_SETTINGS, which
 *  the app gives itself with [AdbFileCommand.GrantSecureSettings] on its first ADB connection.
 *  This is the only place that writes a secure setting, and it writes only [ADB_WIFI_ENABLED]. */
internal object AdbWirelessSwitch {

    fun hasPermission(context: Context): Boolean =
        context.checkSelfPermission(Manifest.permission.WRITE_SECURE_SETTINGS) == PackageManager.PERMISSION_GRANTED

    fun isOn(context: Context): Boolean =
        Settings.Global.getInt(context.contentResolver, ADB_WIFI_ENABLED, 0) == 1

    /** True when [turnOn] can work now: permission, Developer options and Wi-Fi. */
    fun canTurnOn(context: Context): Boolean =
        hasPermission(context) && developerOptionsOn(context) && wifiConnected(context)

    fun describe(context: Context): String =
        "on=${isOn(context)} permission=${hasPermission(context)} developerOptions=${developerOptionsOn(context)} wifi=${wifiConnected(context)}"

    /** Returns true only when this call turned it on, so the caller turns it off again later.
     *  On a network the user has not allowed yet, Android asks first. */
    fun turnOn(context: Context): Boolean {
        if (isOn(context) || !canTurnOn(context)) return false
        return write(context, 1).also { Log.i(TAG, "turned on: $it") }
    }

    /** Off and on again, so Android announces Wireless debugging anew. Leaves it on. */
    suspend fun restart(context: Context): Boolean {
        if (!isOn(context) || !hasPermission(context)) return false
        if (!write(context, 0)) return false
        delay(RESTART_PAUSE_MS)
        return write(context, 1).also { Log.i(TAG, "restarted: $it") }
    }

    fun turnOff(context: Context) {
        if (!isOn(context) || !hasPermission(context)) return
        Log.i(TAG, "turned off: ${write(context, 0)}")
    }

    private fun write(context: Context, value: Int): Boolean = try {
        Settings.Global.putInt(context.contentResolver, ADB_WIFI_ENABLED, value)
    } catch (e: SecurityException) {
        Log.w(TAG, "no permission to change Wireless debugging")
        false
    }

    private fun developerOptionsOn(context: Context): Boolean =
        Settings.Global.getInt(context.contentResolver, Settings.Global.DEVELOPMENT_SETTINGS_ENABLED, 0) == 1

    /** Any Wi-Fi, not only the default network: a Wi-Fi without internet is often not the default
     *  next to mobile data, and Wireless debugging still works on it. */
    @Suppress("DEPRECATION")
    private fun wifiConnected(context: Context): Boolean {
        val connectivity = context.getSystemService(ConnectivityManager::class.java) ?: return false
        return connectivity.allNetworks.any { network ->
            connectivity.getNetworkCapabilities(network)?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true
        }
    }
}
