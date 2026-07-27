package com.example.lywsdbridge

import org.json.JSONObject
import java.time.Instant
import java.util.concurrent.atomic.AtomicReference

data class SensorSnapshot(
    val serviceRunning: Boolean = false,
    val connected: Boolean = false,
    val status: String = "Сервіс не запущено",
    val deviceName: String? = null,
    val deviceAddress: String? = null,
    val temperature: Double? = null,
    val humidity: Int? = null,
    val batteryMillivolts: Int? = null,
    val rawHex: String? = null,
    val rssi: Int? = null,
    val updatedAt: String? = null,
    val error: String? = null,
    val rememberedDeviceName: String? = null,
    val rememberedDeviceAddress: String? = null,
    val rememberedLastRssi: Int? = null,
    val rememberedLastSeenAt: String? = null,
    val rememberedLastConnectedAt: String? = null,
    val connectionMode: String? = null,
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("ok", true)
        put("service_running", serviceRunning)
        put("connected", connected)
        put("available", temperature != null && humidity != null && batteryMillivolts != null)
        put("status", status)
        putNullable("device_name", deviceName)
        putNullable("device_address", deviceAddress)
        putNullable("temperature_c", temperature)
        putNullable("humidity_percent", humidity)
        putNullable("battery_mv", batteryMillivolts)
        putNullable("raw_hex", rawHex)
        putNullable("rssi", rssi)
        putNullable("updated_at", updatedAt)
        putNullable("error", error)
        putNullable("remembered_device_name", rememberedDeviceName)
        putNullable("remembered_device_address", rememberedDeviceAddress)
        putNullable("remembered_last_rssi", rememberedLastRssi)
        putNullable("remembered_last_seen_at", rememberedLastSeenAt)
        putNullable("remembered_last_connected_at", rememberedLastConnectedAt)
        putNullable("connection_mode", connectionMode)
        put("api_local", "http://127.0.0.1:${AppConfig.HTTP_PORT}/api/latest")
        put("api_lan", NetworkUtils.latestApiUrl())
    }
}

private fun JSONObject.putNullable(key: String, value: Any?) {
    if (value == null) put(key, JSONObject.NULL) else put(key, value)
}

object SensorState {
    private val value = AtomicReference(SensorSnapshot())

    fun snapshot(): SensorSnapshot = value.get()

    fun markServiceRunning(running: Boolean) {
        update {
            it.copy(
                serviceRunning = running,
                status = if (running) "Запуск BLE-сервісу" else "Сервіс зупинено",
                connected = if (running) it.connected else false,
            )
        }
    }

    fun setStatus(status: String, error: String? = null, connectionMode: String? = null) {
        update {
            it.copy(
                status = status,
                error = error,
                connectionMode = connectionMode ?: it.connectionMode,
            )
        }
    }

    fun setRememberedDevice(device: RememberedDevice?) {
        update {
            it.copy(
                rememberedDeviceName = device?.name,
                rememberedDeviceAddress = device?.address,
                rememberedLastRssi = device?.lastRssi,
                rememberedLastSeenAt = device?.lastSeenAt,
                rememberedLastConnectedAt = device?.lastConnectedAt,
            )
        }
    }

    fun clearRememberedDevice() {
        setRememberedDevice(null)
    }

    fun setConnected(
        connected: Boolean,
        deviceName: String? = null,
        deviceAddress: String? = null,
        rssi: Int? = null,
    ) {
        update {
            it.copy(
                connected = connected,
                deviceName = deviceName ?: it.deviceName,
                deviceAddress = deviceAddress ?: it.deviceAddress,
                rssi = rssi ?: it.rssi,
                error = if (connected) null else it.error,
            )
        }
    }

    fun setMeasurement(
        temperature: Double,
        humidity: Int,
        batteryMillivolts: Int,
        rawHex: String,
    ) {
        update {
            it.copy(
                connected = true,
                status = "Дані отримано",
                temperature = temperature,
                humidity = humidity,
                batteryMillivolts = batteryMillivolts,
                rawHex = rawHex,
                updatedAt = Instant.now().toString(),
                error = null,
            )
        }
    }

    private inline fun update(transform: (SensorSnapshot) -> SensorSnapshot) {
        while (true) {
            val current = value.get()
            val updated = transform(current)
            if (value.compareAndSet(current, updated)) return
        }
    }
}

object AppConfig {
    const val TARGET_MAC = "A4:C1:38:98:6B:39"
    const val TARGET_NAME = "LYWSD03MMC"
    const val HTTP_PORT = 8765
    const val SERVICE_UUID = "ebe0ccb0-7a0a-4b0c-8a1a-6ff2997da3a6"
    const val DATA_CHARACTERISTIC_UUID = "ebe0ccc1-7a0a-4b0c-8a1a-6ff2997da3a6"
    const val CCCD_UUID = "00002902-0000-1000-8000-00805f9b34fb"
}
