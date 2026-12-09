package com.handsync.nativeapp

import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanFilter
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.Context
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.ParcelUuid
import java.util.UUID

class Esp32BleClient(
    context: Context,
    private val onStatus: (String) -> Unit,
    private val onReady: (Boolean) -> Unit
) {
    companion object {
        val SERVICE_UUID: UUID = UUID.fromString("0000ffe0-0000-1000-8000-00805f9b34fb")
        val CHARACTERISTIC_UUID: UUID = UUID.fromString("0000ffe1-0000-1000-8000-00805f9b34fb")
    }

    private val appContext = context.applicationContext
    private val adapter: BluetoothAdapter? =
        (appContext.getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager).adapter
    private var gatt: BluetoothGatt? = null
    private var characteristic: BluetoothGattCharacteristic? = null
    private var scanning = false
    private var lastPacketAt = 0L
    private val mainHandler = Handler(Looper.getMainLooper())
    private val scanTimeout = Runnable {
        if (scanning) {
            stopScan()
            onStatus("No HANDSYNC-ESP32 found. Check power and retry.")
        }
    }

    private val scanCallback = object : ScanCallback() {
        override fun onScanResult(callbackType: Int, result: ScanResult) {
            val device = result.device ?: return
            stopScan()
            onStatus("Found ${device.name ?: "ESP32"}; connecting…")
            connect(device)
        }

        override fun onScanFailed(errorCode: Int) {
            scanning = false
            onReady(false)
            onStatus("BLE scan failed ($errorCode)")
        }
    }

    private val gattCallback = object : BluetoothGattCallback() {
        override fun onConnectionStateChange(gatt: BluetoothGatt, status: Int, newState: Int) {
            if (status != BluetoothGatt.GATT_SUCCESS) {
                closeGatt(gatt)
                onReady(false)
                onStatus("BLE connection error ($status)")
                return
            }
            when (newState) {
                BluetoothProfile.STATE_CONNECTED -> {
                    onStatus("Connected; discovering ESP32 service…")
                    gatt.discoverServices()
                }
                BluetoothProfile.STATE_DISCONNECTED -> {
                    characteristic = null
                    closeGatt(gatt)
                    onReady(false)
                    onStatus("ESP32 disconnected")
                }
            }
        }

        override fun onServicesDiscovered(gatt: BluetoothGatt, status: Int) {
            val service = gatt.getService(SERVICE_UUID)
            val control = service?.getCharacteristic(CHARACTERISTIC_UUID)
            if (status == BluetoothGatt.GATT_SUCCESS && control != null) {
                characteristic = control
                onReady(true)
                onStatus("Connected to HANDSYNC-ESP32")
            } else {
                onReady(false)
                onStatus("FFE0/FFE1 not found on ESP32")
                gatt.disconnect()
            }
        }

        override fun onCharacteristicWrite(
            gatt: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic,
            status: Int
        ) {
            if (status != BluetoothGatt.GATT_SUCCESS) {
                onReady(false)
                onStatus("BLE write failed ($status)")
            }
        }
    }

    @SuppressLint("MissingPermission")
    fun scanAndConnect() {
        val bluetoothAdapter = adapter
        if (bluetoothAdapter == null || !bluetoothAdapter.isEnabled) {
            onStatus("Turn Bluetooth on, then retry")
            return
        }
        val scanner = bluetoothAdapter.bluetoothLeScanner
        if (scanner == null) {
            onStatus("BLE scanner is unavailable")
            return
        }
        onStatus("Scanning for HANDSYNC-ESP32…")
        onReady(false)
        val filters = listOf(
            ScanFilter.Builder().setServiceUuid(ParcelUuid(SERVICE_UUID)).build()
        )
        val settings = ScanSettings.Builder()
            .setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY)
            .build()
        scanning = true
        scanner.startScan(filters, settings, scanCallback)
        mainHandler.removeCallbacks(scanTimeout)
        mainHandler.postDelayed(scanTimeout, 15_000L)
    }

    @SuppressLint("MissingPermission")
    private fun connect(device: BluetoothDevice) {
        close()
        gatt = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            device.connectGatt(appContext, false, gattCallback, BluetoothDevice.TRANSPORT_LE)
        } else {
            device.connectGatt(appContext, false, gattCallback)
        }
    }

    @SuppressLint("MissingPermission")
    fun sendAngles(values: List<Int>) {
        if (values.size != 5) return
        val now = System.currentTimeMillis()
        if (now - lastPacketAt < 50) return
        lastPacketAt = now
        writePacket(values.joinToString(",") { it.coerceIn(0, 180).toString() })
    }

    fun sendStop() {
        writePacket("{\"command\":\"STOP\"}")
    }

    @SuppressLint("MissingPermission")
    private fun writePacket(text: String) {
        val activeGatt = gatt ?: return
        val activeCharacteristic = characteristic ?: return
        val bytes = text.toByteArray(Charsets.UTF_8)
        try {
            if (Build.VERSION.SDK_INT >= 33) {
                activeGatt.writeCharacteristic(
                    activeCharacteristic,
                    bytes,
                    BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE
                )
            } else {
                @Suppress("DEPRECATION")
                run {
                    activeCharacteristic.writeType =
                        BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE
                    activeCharacteristic.value = bytes
                    activeGatt.writeCharacteristic(activeCharacteristic)
                }
            }
        } catch (e: SecurityException) {
            onReady(false)
            onStatus("Bluetooth permission was revoked")
        }
    }

    @SuppressLint("MissingPermission")
    private fun stopScan() {
        if (!scanning) return
        scanning = false
        mainHandler.removeCallbacks(scanTimeout)
        try {
            adapter?.bluetoothLeScanner?.stopScan(scanCallback)
        } catch (_: SecurityException) {
            onStatus("Bluetooth scan permission was revoked")
        }
    }

    @SuppressLint("MissingPermission")
    private fun closeGatt(target: BluetoothGatt) {
        if (gatt === target) gatt = null
        try {
            target.close()
        } catch (_: SecurityException) {
            // The OS can revoke Nearby devices permission while the app is open.
        }
    }

    @SuppressLint("MissingPermission")
    fun close() {
        stopScan()
        characteristic = null
        val current = gatt
        gatt = null
        if (current != null) {
            try {
                current.disconnect()
                current.close()
            } catch (_: SecurityException) {
                // Keep cleanup safe if permission was revoked.
            }
        }
        onReady(false)
    }
}
