package com.example.lywsdbridge

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.UUID
import kotlin.math.min

class BleBridgeService : Service() {
    private val mainHandler = Handler(Looper.getMainLooper())
    private var httpServer: LocalHttpServer? = null
    private var bluetoothAdapter: BluetoothAdapter? = null
    private var scannerActive = false
    private var bluetoothGatt: BluetoothGatt? = null
    private var dataCharacteristic: BluetoothGattCharacteristic? = null
    private var reconnectAttempt = 0
    private val seenDevices = linkedSetOf<String>()
    private var directConnectInProgress = false
    private var directConnectGeneration = 0
    private var fastReconnectAttempted = false
    private var rememberedDevice: RememberedDevice? = null
    private var activeConnectionMode = CONNECTION_MODE_SCAN

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()

        try {
            startAsForeground(buildNotification("Запуск сервісу"))
        } catch (error: Exception) {
            SensorState.setStatus("Не вдалося запустити foreground service", error.message)
            stopSelf()
            return
        }

        rememberedDevice = DeviceMemory.load(this)
        SensorState.setRememberedDevice(rememberedDevice)
        SensorState.markServiceRunning(true)
        httpServer = LocalHttpServer().also { it.start() }
        mainHandler.post { startBleFlow() }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            stopSelf()
            return START_NOT_STICKY
        }

        if (intent?.action == ACTION_FORGET_DEVICE) {
            mainHandler.post { forgetRememberedDeviceAndRescan() }
            return START_STICKY
        }

        if (!PermissionUtils.hasBlePermissions(this)) {
            SensorState.setStatus("Немає дозволу Nearby devices / Bluetooth")
            stopSelf()
            return START_NOT_STICKY
        }

        if (!scannerActive && bluetoothGatt == null) {
            mainHandler.post { startBleFlow() }
        }

        return START_STICKY
    }

    override fun onDestroy() {
        mainHandler.removeCallbacksAndMessages(null)
        stopScan()
        closeGatt()
        httpServer?.stop()
        httpServer = null
        SensorState.markServiceRunning(false)
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun startBleFlow() {
        if (!PermissionUtils.hasBlePermissions(this)) {
            SensorState.setStatus("Надайте застосунку дозвіл Bluetooth")
            return
        }

        val manager = getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager
        val adapter = manager.adapter
        bluetoothAdapter = adapter

        if (adapter == null) {
            SensorState.setStatus("На пристрої немає Bluetooth")
            return
        }

        if (!adapter.isEnabled) {
            SensorState.setStatus("Bluetooth вимкнено")
            scheduleScan(15_000L)
            return
        }

        if (!fastReconnectAttempted && tryRememberedConnection()) {
            return
        }

        startScan()
    }

    private fun tryRememberedConnection(): Boolean {
        val remembered = rememberedDevice ?: DeviceMemory.load(this)?.also {
            rememberedDevice = it
            SensorState.setRememberedDevice(it)
        } ?: return false

        fastReconnectAttempted = true
        startDirectConnection(
            address = remembered.address,
            deviceName = remembered.name ?: AppConfig.TARGET_NAME,
            rssi = remembered.lastRssi,
            mode = CONNECTION_MODE_REMEMBERED,
            status = "Швидке підключення до збереженого датчика ${remembered.address}",
            timeoutMs = FAST_RECONNECT_TIMEOUT_MS,
            onTimeout = {
                SensorState.setStatus(
                    "Збережений датчик не відповів; запускається BLE-пошук",
                    connectionMode = CONNECTION_MODE_SCAN,
                )
                startScan()
            },
        )
        return true
    }

    private fun startScan() {
        if (scannerActive || bluetoothGatt != null) return

        val adapter = bluetoothAdapter ?: return
        val scanner = adapter.bluetoothLeScanner
        if (scanner == null) {
            SensorState.setStatus("BLE-сканер Android недоступний")
            scheduleScan(15_000L)
            return
        }

        // Не застосовуємо апаратний фільтр за MAC. Частина Android-пристроїв
        // не повертає результат через такий фільтр, а деякі BLE-периферійні
        // пристрої можуть рекламуватися з приватною адресою. Замість цього
        // скануємо всі пакети й зіставляємо MAC або назву в callback.
        seenDevices.clear()
        directConnectInProgress = false
        directConnectGeneration += 1
        activeConnectionMode = CONNECTION_MODE_SCAN

        val settings = ScanSettings.Builder()
            .setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY)
            .setCallbackType(ScanSettings.CALLBACK_TYPE_ALL_MATCHES)
            .setReportDelay(0L)
            .build()

        try {
            scanner.startScan(emptyList(), settings, scanCallback)
            scannerActive = true
            SensorState.setStatus(
                "Пошук ${AppConfig.TARGET_NAME}; сканування всіх BLE-пристроїв",
                connectionMode = CONNECTION_MODE_SCAN,
            )
            updateNotification()

            mainHandler.postDelayed({
                if (scannerActive) {
                    stopScan()
                    if (seenDevices.isEmpty()) {
                        SensorState.setStatus(
                            "Android не повернув жодного BLE-пристрою. Перевірте дозволи, геолокацію та Bluetooth",
                        )
                    } else {
                        SensorState.setStatus(
                            "Датчик не знайдено серед ${seenDevices.size} BLE-пристроїв; пряме підключення за MAC",
                        )
                    }
                    tryConfiguredConnectionByMac()
                }
            }, SCAN_TIMEOUT_MS)
        } catch (error: SecurityException) {
            SensorState.setStatus("Android заборонив BLE-сканування", error.message)
        } catch (error: Exception) {
            SensorState.setStatus("Помилка запуску BLE-сканера", error.message)
            scheduleScan(15_000L)
        }
    }

    private fun stopScan() {
        if (!scannerActive) return
        scannerActive = false

        try {
            bluetoothAdapter?.bluetoothLeScanner?.stopScan(scanCallback)
        } catch (_: Exception) {
            // Сканер міг уже бути зупинений Android.
        }
    }

    private fun safeDeviceName(result: ScanResult): String? {
        return result.scanRecord?.deviceName
            ?: runCatching { result.device.name }.getOrNull()
    }

    private fun isTarget(result: ScanResult): Boolean {
        val address = runCatching { result.device.address }.getOrNull()
        val name = safeDeviceName(result)
        val saved = rememberedDevice

        return address.equals(saved?.address, ignoreCase = true) ||
            address.equals(AppConfig.TARGET_MAC, ignoreCase = true) ||
            name.equals(saved?.name, ignoreCase = true) ||
            name.equals(AppConfig.TARGET_NAME, ignoreCase = true) ||
            name?.startsWith("LYWSD03", ignoreCase = true) == true
    }

    private fun recordScanResult(result: ScanResult) {
        val address = runCatching { result.device.address }.getOrNull() ?: "невідома адреса"
        val name = safeDeviceName(result) ?: "без назви"
        val key = "$address|$name"
        if (seenDevices.add(key)) {
            SensorState.setStatus(
                "BLE-пошук: ${seenDevices.size} пристр.; останній: $name · $address · ${result.rssi} dBm",
            )
        }
    }

    private fun rememberScanResult(result: ScanResult) {
        val address = runCatching { result.device.address }.getOrNull() ?: return
        val name = safeDeviceName(result)
        rememberedDevice = DeviceMemory.rememberSeen(
            context = this,
            address = address,
            name = name,
            rssi = result.rssi,
        )
        SensorState.setRememberedDevice(rememberedDevice)
    }

    private fun tryConfiguredConnectionByMac() {
        val rememberedAddress = rememberedDevice?.address
        if (rememberedAddress.equals(AppConfig.TARGET_MAC, ignoreCase = true)) {
            fastReconnectAttempted = false
            scheduleScan(5_000L)
            return
        }

        startDirectConnection(
            address = AppConfig.TARGET_MAC,
            deviceName = AppConfig.TARGET_NAME,
            rssi = null,
            mode = CONNECTION_MODE_CONFIGURED,
            status = "Резервне пряме BLE-підключення до ${AppConfig.TARGET_MAC}",
            onTimeout = {
                fastReconnectAttempted = false
                SensorState.setStatus(
                    "Пряме підключення не вдалося; повторний BLE-пошук",
                    connectionMode = CONNECTION_MODE_SCAN,
                )
                scheduleScan(5_000L)
            },
        )
    }

    private fun startDirectConnection(
        address: String,
        deviceName: String,
        rssi: Int?,
        mode: String,
        status: String,
        timeoutMs: Long = DIRECT_CONNECT_TIMEOUT_MS,
        onTimeout: () -> Unit,
    ) {
        if (bluetoothGatt != null || directConnectInProgress) return
        val adapter = bluetoothAdapter ?: run {
            onTimeout()
            return
        }

        val generation = ++directConnectGeneration
        try {
            directConnectInProgress = true
            activeConnectionMode = mode
            val device = adapter.getRemoteDevice(address)
            SensorState.setStatus(status, connectionMode = mode)
            connectToDevice(device, rssi, mode, deviceName)

            mainHandler.postDelayed({
                if (
                    generation == directConnectGeneration &&
                    directConnectInProgress &&
                    !SensorState.snapshot().connected
                ) {
                    directConnectInProgress = false
                    closeGatt()
                    onTimeout()
                }
            }, timeoutMs)
        } catch (error: SecurityException) {
            directConnectInProgress = false
            SensorState.setStatus("Android заборонив пряме BLE-підключення", error.message, mode)
            onTimeout()
        } catch (error: Exception) {
            directConnectInProgress = false
            SensorState.setStatus("Помилка прямого BLE-підключення", error.message, mode)
            onTimeout()
        }
    }

    private fun connectToDevice(
        device: BluetoothDevice,
        rssi: Int?,
        mode: String = CONNECTION_MODE_SCAN,
        fallbackName: String = AppConfig.TARGET_NAME,
    ) {
        stopScan()
        closeGatt()

        activeConnectionMode = mode
        val name = runCatching { device.name }.getOrNull() ?: fallbackName
        SensorState.setConnected(
            connected = false,
            deviceName = name,
            deviceAddress = device.address,
            rssi = rssi,
        )
        SensorState.setStatus("Підключення до $name", connectionMode = mode)
        updateNotification()

        try {
            bluetoothGatt = device.connectGatt(
                this,
                false,
                gattCallback,
                BluetoothDevice.TRANSPORT_LE,
            )
        } catch (error: SecurityException) {
            bluetoothGatt = null
            directConnectInProgress = false
            SensorState.setStatus("Немає дозволу на BLE-підключення", error.message)
            scheduleScan(15_000L)
        } catch (error: Exception) {
            bluetoothGatt = null
            directConnectInProgress = false
            SensorState.setStatus("Помилка BLE-підключення", error.message)
            scheduleScan(15_000L)
        }
    }

    private fun configureGatt(gatt: BluetoothGatt) {
        val service = gatt.getService(UUID.fromString(AppConfig.SERVICE_UUID))
        if (service == null) {
            SensorState.setStatus("Не знайдено сервіс LYWSD03MMC")
            reconnectLater()
            return
        }

        val characteristic = service.getCharacteristic(
            UUID.fromString(AppConfig.DATA_CHARACTERISTIC_UUID),
        )
        if (characteristic == null) {
            SensorState.setStatus("Не знайдено характеристику даних")
            reconnectLater()
            return
        }

        dataCharacteristic = characteristic
        enableNotifications(gatt, characteristic)
        readCharacteristic(gatt, characteristic)
        runCatching { gatt.readRemoteRssi() }
        schedulePeriodicRead()
    }

    private fun enableNotifications(
        gatt: BluetoothGatt,
        characteristic: BluetoothGattCharacteristic,
    ) {
        try {
            val enabled = gatt.setCharacteristicNotification(characteristic, true)
            if (!enabled) {
                SensorState.setStatus("Android не активував BLE notifications")
                return
            }

            val descriptor = characteristic.getDescriptor(UUID.fromString(AppConfig.CCCD_UUID))
            if (descriptor == null) {
                SensorState.setStatus("CCCD відсутній; використовується періодичне читання")
                return
            }

            val value = if (
                characteristic.properties and BluetoothGattCharacteristic.PROPERTY_INDICATE != 0
            ) {
                BluetoothGattDescriptor.ENABLE_INDICATION_VALUE
            } else {
                BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
            }

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                gatt.writeDescriptor(descriptor, value)
            } else {
                @Suppress("DEPRECATION")
                run {
                    descriptor.value = value
                    gatt.writeDescriptor(descriptor)
                }
            }
        } catch (error: SecurityException) {
            SensorState.setStatus("Немає дозволу для BLE notifications", error.message)
        } catch (error: Exception) {
            SensorState.setStatus("Не вдалося активувати BLE notifications", error.message)
        }
    }

    private fun readCharacteristic(
        gatt: BluetoothGatt,
        characteristic: BluetoothGattCharacteristic,
    ) {
        try {
            @Suppress("DEPRECATION")
            gatt.readCharacteristic(characteristic)
        } catch (error: Exception) {
            SensorState.setStatus("Помилка читання BLE-характеристики", error.message)
        }
    }

    private fun schedulePeriodicRead() {
        mainHandler.removeCallbacks(periodicReadRunnable)
        mainHandler.postDelayed(periodicReadRunnable, READ_INTERVAL_MS)
    }

    private val periodicReadRunnable = object : Runnable {
        override fun run() {
            val gatt = bluetoothGatt
            val characteristic = dataCharacteristic
            if (gatt != null && characteristic != null) {
                readCharacteristic(gatt, characteristic)
                runCatching { gatt.readRemoteRssi() }
                mainHandler.postDelayed(this, READ_INTERVAL_MS)
            }
        }
    }

    private fun handlePayload(value: ByteArray) {
        if (value.size < 5) {
            SensorState.setStatus(
                "Отримано закороткий BLE-пакет",
                "${value.size} байт: ${value.toHex()}",
            )
            return
        }

        val buffer = ByteBuffer.wrap(value).order(ByteOrder.LITTLE_ENDIAN)
        val temperature = buffer.short.toInt() / 100.0
        val humidity = buffer.get().toInt() and 0xFF
        val batteryMillivolts = buffer.short.toInt() and 0xFFFF

        if (temperature !in -50.0..100.0 || humidity !in 0..100 || batteryMillivolts !in 1000..5000) {
            SensorState.setStatus(
                "BLE-пакет має неочікуваний формат",
                "T=$temperature H=$humidity V=$batteryMillivolts RAW=${value.toHex()}",
            )
            return
        }

        reconnectAttempt = 0
        SensorState.setMeasurement(
            temperature = temperature,
            humidity = humidity,
            batteryMillivolts = batteryMillivolts,
            rawHex = value.toHex(),
        )
        updateNotification()
    }

    private fun reconnectLater() {
        closeGatt()
        fastReconnectAttempted = false
        reconnectAttempt += 1
        val delay = min(60_000L, 5_000L * reconnectAttempt)
        SensorState.setStatus("Повторне підключення через ${delay / 1000} с")
        scheduleScan(delay)
    }

    private fun scheduleScan(delayMs: Long) {
        mainHandler.postDelayed({
            if (bluetoothGatt == null && !scannerActive) startBleFlow()
        }, delayMs)
    }

    private fun closeGatt() {
        dataCharacteristic = null
        val gatt = bluetoothGatt
        bluetoothGatt = null
        if (gatt != null) {
            runCatching { gatt.disconnect() }
            runCatching { gatt.close() }
        }
        SensorState.setConnected(false)
    }

    private val scanCallback = object : ScanCallback() {
        override fun onScanResult(callbackType: Int, result: ScanResult) {
            recordScanResult(result)
            if (isTarget(result)) {
                rememberScanResult(result)
                connectToDevice(result.device, result.rssi, CONNECTION_MODE_SCAN)
            }
        }

        override fun onBatchScanResults(results: MutableList<ScanResult>) {
            results.forEach(::recordScanResult)
            results.firstOrNull(::isTarget)?.let {
                rememberScanResult(it)
                connectToDevice(it.device, it.rssi, CONNECTION_MODE_SCAN)
            }
        }

        override fun onScanFailed(errorCode: Int) {
            scannerActive = false
            fastReconnectAttempted = false
            SensorState.setStatus("BLE-сканування завершилось помилкою $errorCode")
            scheduleScan(15_000L)
        }
    }

    private val gattCallback = object : BluetoothGattCallback() {
        override fun onConnectionStateChange(gatt: BluetoothGatt, status: Int, newState: Int) {
            if (gatt !== bluetoothGatt) {
                runCatching { gatt.close() }
                return
            }

            when (newState) {
                BluetoothProfile.STATE_CONNECTED -> {
                    reconnectAttempt = 0
                    directConnectInProgress = false
                    directConnectGeneration += 1
                    SensorState.setConnected(
                        connected = true,
                        deviceName = runCatching { gatt.device.name }.getOrNull(),
                        deviceAddress = gatt.device.address,
                    )
                    SensorState.setStatus(
                        "Підключено; пошук GATT-сервісів",
                        connectionMode = activeConnectionMode,
                    )
                    updateNotification()
                    runCatching { gatt.requestConnectionPriority(BluetoothGatt.CONNECTION_PRIORITY_HIGH) }
                    runCatching { gatt.discoverServices() }
                }

                BluetoothProfile.STATE_DISCONNECTED -> {
                    directConnectInProgress = false
                    SensorState.setStatus("BLE-з'єднання втрачено (status=$status)")
                    reconnectLater()
                }
            }
        }

        override fun onServicesDiscovered(gatt: BluetoothGatt, status: Int) {
            if (gatt !== bluetoothGatt) return
            if (status == BluetoothGatt.GATT_SUCCESS) {
                rememberedDevice = DeviceMemory.rememberConnected(
                    context = this@BleBridgeService,
                    address = gatt.device.address,
                    name = runCatching { gatt.device.name }.getOrNull(),
                    rssi = SensorState.snapshot().rssi,
                )
                SensorState.setRememberedDevice(rememberedDevice)
                configureGatt(gatt)
            } else {
                SensorState.setStatus("Помилка пошуку GATT-сервісів: $status")
                reconnectLater()
            }
        }

        @Deprecated("Deprecated in API 33")
        override fun onCharacteristicChanged(
            gatt: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic,
        ) {
            if (gatt !== bluetoothGatt) return
            @Suppress("DEPRECATION")
            handlePayload(characteristic.value ?: return)
        }

        override fun onCharacteristicChanged(
            gatt: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic,
            value: ByteArray,
        ) {
            if (gatt !== bluetoothGatt) return
            handlePayload(value)
        }

        @Deprecated("Deprecated in API 33")
        override fun onCharacteristicRead(
            gatt: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic,
            status: Int,
        ) {
            if (gatt !== bluetoothGatt) return
            if (status == BluetoothGatt.GATT_SUCCESS) {
                @Suppress("DEPRECATION")
                handlePayload(characteristic.value ?: return)
            }
        }

        override fun onCharacteristicRead(
            gatt: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic,
            value: ByteArray,
            status: Int,
        ) {
            if (gatt !== bluetoothGatt) return
            if (status == BluetoothGatt.GATT_SUCCESS) handlePayload(value)
        }

        override fun onReadRemoteRssi(gatt: BluetoothGatt, rssi: Int, status: Int) {
            if (gatt !== bluetoothGatt) return
            if (status == BluetoothGatt.GATT_SUCCESS) {
                SensorState.setConnected(
                    connected = true,
                    deviceName = runCatching { gatt.device.name }.getOrNull(),
                    deviceAddress = gatt.device.address,
                    rssi = rssi,
                )
            }
        }
    }

    private fun forgetRememberedDeviceAndRescan() {
        DeviceMemory.clear(this)
        rememberedDevice = null
        SensorState.clearRememberedDevice()
        fastReconnectAttempted = true
        directConnectInProgress = false
        directConnectGeneration += 1
        stopScan()
        closeGatt()

        if (!PermissionUtils.hasBlePermissions(this)) {
            SensorState.setStatus("Збережений датчик видалено; надайте дозвіл Bluetooth")
            return
        }

        SensorState.setStatus(
            "Збережений датчик видалено; запускається новий пошук",
            connectionMode = CONNECTION_MODE_SCAN,
        )
        startBleFlow()
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                NOTIFICATION_CHANNEL_ID,
                "LYWSD BLE Bridge",
                NotificationManager.IMPORTANCE_LOW,
            ).apply {
                description = "Постійне BLE-з'єднання з датчиком LYWSD03MMC"
                setShowBadge(false)
            }

            getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
        }
    }

    private fun buildNotification(text: String): Notification {
        val openIntent = Intent(this, MainActivity::class.java)
        val pendingIntent = PendingIntent.getActivity(
            this,
            0,
            openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )

        return Notification.Builder(this, NOTIFICATION_CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_sensor)
            .setContentTitle("LYWSD BLE Bridge")
            .setContentText(text)
            .setContentIntent(pendingIntent)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setCategory(Notification.CATEGORY_SERVICE)
            .build()
    }

    private fun startAsForeground(notification: Notification) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(
                NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE,
            )
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    private fun updateNotification() {
        val state = SensorState.snapshot()
        val text = if (state.temperature != null && state.humidity != null) {
            "${"%.2f".format(state.temperature)} °C · ${state.humidity}% · ${state.batteryMillivolts} мВ"
        } else {
            state.status
        }

        getSystemService(NotificationManager::class.java)
            .notify(NOTIFICATION_ID, buildNotification(text))
    }

    private fun ByteArray.toHex(): String = joinToString(" ") { "%02x".format(it.toInt() and 0xFF) }

    companion object {
        const val ACTION_START = "com.example.lywsdbridge.action.START"
        const val ACTION_STOP = "com.example.lywsdbridge.action.STOP"
        const val ACTION_FORGET_DEVICE = "com.example.lywsdbridge.action.FORGET_DEVICE"
        private const val NOTIFICATION_CHANNEL_ID = "lywsd_ble_bridge"
        private const val NOTIFICATION_ID = 38039
        private const val SCAN_TIMEOUT_MS = 60_000L
        private const val DIRECT_CONNECT_TIMEOUT_MS = 20_000L
        private const val FAST_RECONNECT_TIMEOUT_MS = 10_000L
        private const val READ_INTERVAL_MS = 60_000L
        private const val CONNECTION_MODE_REMEMBERED = "remembered-direct"
        private const val CONNECTION_MODE_SCAN = "scan"
        private const val CONNECTION_MODE_CONFIGURED = "configured-direct"
    }
}
