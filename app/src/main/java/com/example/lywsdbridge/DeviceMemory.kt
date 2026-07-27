package com.example.lywsdbridge

import android.bluetooth.BluetoothAdapter
import android.content.Context
import java.time.Instant

data class RememberedDevice(
    val address: String,
    val name: String?,
    val lastRssi: Int?,
    val lastSeenAt: String?,
    val lastConnectedAt: String?,
)

object DeviceMemory {
    private const val PREFERENCES = "remembered_ble_device"
    private const val KEY_ADDRESS = "address"
    private const val KEY_NAME = "name"
    private const val KEY_LAST_RSSI = "last_rssi"
    private const val KEY_HAS_RSSI = "has_rssi"
    private const val KEY_LAST_SEEN_AT = "last_seen_at"
    private const val KEY_LAST_CONNECTED_AT = "last_connected_at"

    fun load(context: Context): RememberedDevice? {
        val preferences = context.getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE)
        val address = preferences.getString(KEY_ADDRESS, null)?.trim().orEmpty()
        if (!isValidAddress(address)) return null

        return RememberedDevice(
            address = address.uppercase(),
            name = preferences.getString(KEY_NAME, null)?.takeIf { it.isNotBlank() },
            lastRssi = if (preferences.getBoolean(KEY_HAS_RSSI, false)) {
                preferences.getInt(KEY_LAST_RSSI, 0)
            } else {
                null
            },
            lastSeenAt = preferences.getString(KEY_LAST_SEEN_AT, null),
            lastConnectedAt = preferences.getString(KEY_LAST_CONNECTED_AT, null),
        )
    }

    fun rememberSeen(
        context: Context,
        address: String,
        name: String?,
        rssi: Int?,
    ): RememberedDevice? {
        if (!isValidAddress(address)) return load(context)

        val previous = load(context)
        val now = Instant.now().toString()
        val normalizedAddress = address.uppercase()
        val normalizedName = name?.takeIf { it.isNotBlank() }

        val editor = context.getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_ADDRESS, normalizedAddress)
            .putString(KEY_NAME, normalizedName ?: previous?.name)
            .putString(KEY_LAST_SEEN_AT, now)

        if (rssi != null) {
            editor.putBoolean(KEY_HAS_RSSI, true)
            editor.putInt(KEY_LAST_RSSI, rssi)
        }

        editor.apply()
        return load(context)
    }

    fun rememberConnected(
        context: Context,
        address: String,
        name: String?,
        rssi: Int?,
    ): RememberedDevice? {
        if (!isValidAddress(address)) return load(context)

        val previous = load(context)
        val now = Instant.now().toString()
        val normalizedAddress = address.uppercase()
        val normalizedName = name?.takeIf { it.isNotBlank() }

        val editor = context.getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_ADDRESS, normalizedAddress)
            .putString(KEY_NAME, normalizedName ?: previous?.name)
            .putString(KEY_LAST_SEEN_AT, now)
            .putString(KEY_LAST_CONNECTED_AT, now)

        if (rssi != null) {
            editor.putBoolean(KEY_HAS_RSSI, true)
            editor.putInt(KEY_LAST_RSSI, rssi)
        }

        editor.apply()
        return load(context)
    }

    fun clear(context: Context) {
        context.getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE)
            .edit()
            .clear()
            .apply()
    }

    private fun isValidAddress(address: String): Boolean =
        runCatching { BluetoothAdapter.checkBluetoothAddress(address) }.getOrDefault(false)
}
