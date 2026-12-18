package com.ftp240.kkulvis.ble

import android.annotation.SuppressLint
import android.bluetooth.*
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanFilter
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.Context
import android.os.ParcelUuid
import java.util.UUID

@SuppressLint("MissingPermission")
class BleSensorManager(
    private val context: Context,
    private val onHeartRate: (Int) -> Unit,
    private val onPower: (Int) -> Unit
) {
    private val bluetoothManager = context.getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager
    private val scanner get() = bluetoothManager.adapter?.bluetoothLeScanner

    companion object {
        val UUID_HR_SERVICE: UUID = UUID.fromString("0000180d-0000-1000-8000-00805f9b34fb")
        val UUID_HR_CHAR: UUID = UUID.fromString("00002a37-0000-1000-8000-00805f9b34fb")
        val UUID_PWR_SERVICE: UUID = UUID.fromString("00001818-0000-1000-8000-00805f9b34fb")
        val UUID_PWR_CHAR: UUID = UUID.fromString("00002a63-0000-1000-8000-00805f9b34fb")
        val UUID_CCCD: UUID = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")
    }

    private val scanCallback = object : ScanCallback() {
        override fun onScanResult(callbackType: Int, result: ScanResult) {
            scanner?.stopScan(this)
            result.device.connectGatt(context, true, gattCallback)
        }
    }

    private val gattCallback = object : BluetoothGattCallback() {
        override fun onConnectionStateChange(gatt: BluetoothGatt, status: Int, newState: Int) {
            if (newState == BluetoothProfile.STATE_CONNECTED) {
                gatt.discoverServices()
            }
        }

        override fun onServicesDiscovered(gatt: BluetoothGatt, status: Int) {
            listOf(UUID_HR_SERVICE to UUID_HR_CHAR, UUID_PWR_SERVICE to UUID_PWR_CHAR).forEach { (svcId, chId) ->
                val ch = gatt.getService(svcId)?.getCharacteristic(chId) ?: return@forEach
                gatt.setCharacteristicNotification(ch, true)
                ch.getDescriptor(UUID_CCCD)?.let { desc ->
                    desc.value = BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
                    gatt.writeDescriptor(desc)
                }
            }
        }

        override fun onCharacteristicChanged(gatt: BluetoothGatt, characteristic: BluetoothGattCharacteristic) {
            val data = characteristic.value ?: return
            when (characteristic.uuid) {
                UUID_HR_CHAR -> {
                    val hr = if ((data[0].toInt() and 0x01) == 0) data[1].toInt() and 0xFF
                    else ((data[2].toInt() and 0xFF) shl 8) or (data[1].toInt() and 0xFF)
                    onHeartRate(hr)
                }
                UUID_PWR_CHAR -> {
                    val pwr = ((data[3].toInt() and 0xFF) shl 8) or (data[2].toInt() and 0xFF)
                    onPower(pwr.coerceAtLeast(0))
                }
            }
        }
    }

    fun startScanForSensors() {
        val filters = listOf(
            ScanFilter.Builder().setServiceUuid(ParcelUuid(UUID_HR_SERVICE)).build(),
            ScanFilter.Builder().setServiceUuid(ParcelUuid(UUID_PWR_SERVICE)).build()
        )
        val settings = ScanSettings.Builder().setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY).build()
        scanner?.startScan(filters, settings, scanCallback)
    }
}
