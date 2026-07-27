package com.example.lywsdbridge

import android.Manifest
import android.app.Activity
import android.bluetooth.BluetoothManager
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.view.Gravity
import android.view.View
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

class MainActivity : Activity() {
    private val handler = Handler(Looper.getMainLooper())

    private lateinit var statusText: TextView
    private lateinit var connectionText: TextView
    private lateinit var rememberedText: TextView
    private lateinit var temperatureText: TextView
    private lateinit var humidityText: TextView
    private lateinit var batteryText: TextView
    private lateinit var updatedText: TextView
    private lateinit var rawText: TextView

    private val refreshRunnable = object : Runnable {
        override fun run() {
            renderState()
            handler.postDelayed(this, 1_000L)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        SensorState.setRememberedDevice(DeviceMemory.load(this))
        setContentView(createContentView())
        renderState()
    }

    override fun onResume() {
        super.onResume()
        handler.removeCallbacks(refreshRunnable)
        handler.post(refreshRunnable)
    }

    override fun onPause() {
        handler.removeCallbacks(refreshRunnable)
        super.onPause()
    }

    private fun createContentView(): View {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(18), dp(20), dp(18), dp(28))
            setBackgroundColor(Color.rgb(244, 247, 251))
        }

        root.addView(TextView(this).apply {
            text = "LYWSD BLE Bridge"
            textSize = 28f
            setTextColor(Color.rgb(24, 38, 56))
            setTypeface(typeface, Typeface.BOLD)
        })

        root.addView(TextView(this).apply {
            text = "${AppConfig.TARGET_NAME} · ${AppConfig.TARGET_MAC}"
            textSize = 14f
            setTextColor(Color.rgb(86, 103, 123))
            setPadding(0, dp(4), 0, dp(18))
        })

        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(18), dp(18), dp(18), dp(18))
            background = roundedBackground(Color.WHITE, 16f)
            elevation = dp(3).toFloat()
        }

        statusText = valueText("Сервіс не запущено", 17f, true)
        connectionText = valueText("Від'єднано", 14f, false)
        card.addView(labelText("СТАН"))
        card.addView(statusText)
        card.addView(connectionText)
        rememberedText = valueText("Збережений датчик: —", 12f, false).apply {
            setTextIsSelectable(true)
        }
        card.addView(rememberedText)
        card.addView(space(14))

        val measurementRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
        }

        temperatureText = measurementBlock(measurementRow, "Температура", "—")
        humidityText = measurementBlock(measurementRow, "Вологість", "—")
        batteryText = measurementBlock(measurementRow, "Батарея", "—")
        card.addView(measurementRow)
        card.addView(space(14))

        updatedText = valueText("Оновлення: —", 13f, false)
        rawText = valueText("RAW: —", 12f, false).apply {
            typeface = Typeface.MONOSPACE
            setTextIsSelectable(true)
        }
        card.addView(updatedText)
        card.addView(rawText)

        root.addView(card, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT,
        ))

        root.addView(space(16))

        val startButton = actionButton("Запустити BLE-сервіс") {
            requestPermissionsAndStart()
        }
        val stopButton = actionButton("Зупинити сервіс") {
            getSharedPreferences(BootReceiver.PREFERENCES, Context.MODE_PRIVATE)
                .edit()
                .putBoolean(BootReceiver.KEY_AUTO_START, false)
                .apply()

            stopService(Intent(this, BleBridgeService::class.java))
            Toast.makeText(this, "Сервіс зупиняється", Toast.LENGTH_SHORT).show()
        }
        val copyButton = actionButton("Скопіювати адресу API") {
            val url = NetworkUtils.latestApiUrl()
            val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            clipboard.setPrimaryClip(ClipData.newPlainText("LYWSD API", url))
            Toast.makeText(this, "Адресу API скопійовано", Toast.LENGTH_SHORT).show()
        }
        val forgetButton = actionButton("Забути збережений датчик") {
            DeviceMemory.clear(this)
            SensorState.clearRememberedDevice()

            if (SensorState.snapshot().serviceRunning) {
                val intent = Intent(this, BleBridgeService::class.java).apply {
                    action = BleBridgeService.ACTION_FORGET_DEVICE
                }
                runCatching { startService(intent) }
            }

            toast("Збережені дані датчика видалено")
            renderState()
        }
        val settingsButton = actionButton("Відкрити налаштування застосунку") {
            startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
                data = Uri.parse("package:$packageName")
            })
        }

        root.addView(startButton)
        root.addView(space(8))
        root.addView(stopButton)
        root.addView(space(8))
        root.addView(copyButton)
        root.addView(space(8))
        root.addView(forgetButton)
        root.addView(space(8))
        root.addView(settingsButton)

        root.addView(TextView(this).apply {
            text = "На цьому телефоні: curl http://127.0.0.1:${AppConfig.HTTP_PORT}/api/latest\nЛокальна мережа: ${NetworkUtils.latestApiUrl()}"
            textSize = 12f
            typeface = Typeface.MONOSPACE
            setTextColor(Color.rgb(86, 103, 123))
            setTextIsSelectable(true)
            setPadding(0, dp(18), 0, 0)
        })

        return ScrollView(this).apply {
            isFillViewport = true
            addView(root)
        }
    }

    private fun requestPermissionsAndStart() {
        val missing = PermissionUtils.requiredRuntimePermissions().filter {
            checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED
        }

        if (missing.isNotEmpty()) {
            requestPermissions(missing.toTypedArray(), REQUEST_PERMISSIONS)
        } else {
            ensureBluetoothAndStart()
        }
    }

    private fun ensureBluetoothAndStart() {
        val manager = getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager
        val adapter = manager.adapter

        if (adapter == null) {
            toast("На телефоні немає Bluetooth")
            return
        }

        val enabled = try {
            adapter.isEnabled
        } catch (_: SecurityException) {
            toast("Надайте дозвіл Nearby devices")
            return
        }

        if (!enabled) {
            try {
                startActivity(Intent(android.bluetooth.BluetoothAdapter.ACTION_REQUEST_ENABLE))
                toast("Увімкніть Bluetooth і натисніть запуск повторно")
            } catch (_: Exception) {
                toast("Увімкніть Bluetooth у налаштуваннях Android")
            }
            return
        }

        startBridgeService()
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray,
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode != REQUEST_PERMISSIONS) return

        if (PermissionUtils.hasBlePermissions(this)) {
            ensureBluetoothAndStart()
        } else {
            toast("Без дозволу Nearby devices застосунок не зможе читати датчик")
        }
    }

    private fun startBridgeService() {
        getSharedPreferences(BootReceiver.PREFERENCES, Context.MODE_PRIVATE)
            .edit()
            .putBoolean(BootReceiver.KEY_AUTO_START, true)
            .apply()

        val intent = Intent(this, BleBridgeService::class.java).apply {
            action = BleBridgeService.ACTION_START
        }

        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                startForegroundService(intent)
            } else {
                startService(intent)
            }
            toast("BLE-сервіс запущено")
        } catch (error: Exception) {
            toast("Помилка запуску: ${error.message}")
        }
    }

    private fun renderState() {
        val state = SensorState.snapshot()
        statusText.text = state.status
        connectionText.text = buildString {
            append(if (state.connected) "Підключено" else "Не підключено")
            state.rssi?.let { append(" · RSSI $it dBm") }
            state.error?.let { append("\n$it") }
        }

        rememberedText.text = if (state.rememberedDeviceAddress != null) {
            buildString {
                append("Збережено: ")
                append(state.rememberedDeviceName ?: AppConfig.TARGET_NAME)
                append(" · ")
                append(state.rememberedDeviceAddress)
                state.rememberedLastConnectedAt?.let {
                    append("\nОстаннє успішне підключення: ")
                    append(formatTimestamp(it))
                }
            }
        } else {
            "Збережений датчик: —"
        }

        temperatureText.text = state.temperature?.let { "%.2f °C".format(it) } ?: "—"
        humidityText.text = state.humidity?.let { "$it %" } ?: "—"
        batteryText.text = state.batteryMillivolts?.let { "$it мВ" } ?: "—"
        updatedText.text = "Оновлення: ${formatTimestamp(state.updatedAt)}"
        rawText.text = "RAW: ${state.rawHex ?: "—"}"
    }

    private fun formatTimestamp(value: String?): String {
        if (value == null) return "—"
        return runCatching {
            DateTimeFormatter.ofPattern("dd.MM.yyyy HH:mm:ss")
                .withZone(ZoneId.systemDefault())
                .format(Instant.parse(value))
        }.getOrDefault(value)
    }

    private fun measurementBlock(parent: LinearLayout, label: String, initial: String): TextView {
        val wrapper = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setPadding(dp(4), dp(10), dp(4), dp(10))
        }

        wrapper.addView(TextView(this).apply {
            text = label
            textSize = 12f
            gravity = Gravity.CENTER
            setTextColor(Color.rgb(98, 112, 130))
        })

        val value = valueText(initial, 19f, true).apply {
            gravity = Gravity.CENTER
            setPadding(0, dp(5), 0, 0)
        }
        wrapper.addView(value)

        parent.addView(wrapper, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        return value
    }

    private fun labelText(value: String): TextView = TextView(this).apply {
        text = value
        textSize = 11f
        setTextColor(Color.rgb(98, 112, 130))
        setTypeface(typeface, Typeface.BOLD)
    }

    private fun valueText(value: String, size: Float, bold: Boolean): TextView = TextView(this).apply {
        text = value
        textSize = size
        setTextColor(Color.rgb(24, 38, 56))
        if (bold) setTypeface(typeface, Typeface.BOLD)
    }

    private fun actionButton(label: String, action: () -> Unit): Button = Button(this).apply {
        text = label
        textSize = 15f
        isAllCaps = false
        minHeight = dp(52)
        setTextColor(Color.WHITE)
        background = roundedBackground(Color.rgb(49, 92, 140), 12f)
        setOnClickListener { action() }
    }

    private fun roundedBackground(color: Int, radiusDp: Float): GradientDrawable = GradientDrawable().apply {
        setColor(color)
        cornerRadius = dp(radiusDp.toInt()).toFloat()
    }

    private fun space(heightDp: Int): View = View(this).apply {
        layoutParams = LinearLayout.LayoutParams(1, dp(heightDp))
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

    private fun toast(message: String) {
        Toast.makeText(this, message, Toast.LENGTH_LONG).show()
    }

    companion object {
        private const val REQUEST_PERMISSIONS = 1001
    }
}
