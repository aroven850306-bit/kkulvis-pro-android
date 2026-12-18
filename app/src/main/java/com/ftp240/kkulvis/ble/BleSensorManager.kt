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

/**
 * 검색된 BLE 센서 정보 데이터 모델
 */
data class ScannedBleDevice(
    val address: String,
    val name: String,
    val rssi: Int,
    val device: BluetoothDevice
)

/**
 * 아씨오마(0x1818) / 심박계(0x180D) / 단독 케이던스(0x1816) 통합 BLE 센서 매니저
 */
@SuppressLint("MissingPermission")
class BleSensorManager(
    private val context: Context,
    private val onHeartRate: (Int) -> Unit,
    private val onPower: (Int) -> Unit,
    private val onCadence: (Int) -> Unit = {},
    private val onBalanceLeft: (Double) -> Unit = {},
    private val onDeviceFound: (ScannedBleDevice) -> Unit = {}
) {
    private val bluetoothManager = context.getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager
    private val scanner get() = bluetoothManager.adapter?.bluetoothLeScanner

    private val connectedGatts = mutableMapOf<String, BluetoothGatt>()
    private val discoveredDevices = mutableMapOf<String, ScannedBleDevice>()

    // 크랭크 회전수 기반 케이던스 계산용 이전 패킷 캐시
    private var prevPowerCrankRev: Int? = null
    private var prevPowerCrankTime: Int? = null
    private var prevCscCrankRev: Int? = null
    private var prevCscCrankTime: Int? = null
    private var lastCrankEventMs: Long = 0L

    companion object {
        // 표준 Heart Rate Service (0x180D)
        val UUID_HR_SERVICE: UUID = UUID.fromString("0000180d-0000-1000-8000-00805f9b34fb")
        val UUID_HR_CHAR: UUID = UUID.fromString("00002a37-0000-1000-8000-00805f9b34fb")

        // 표준 Cycling Power Service (0x1818) - Favero Assioma DUO / UNO
        val UUID_PWR_SERVICE: UUID = UUID.fromString("00001818-0000-1000-8000-00805f9b34fb")
        val UUID_PWR_CHAR: UUID = UUID.fromString("00002a63-0000-1000-8000-00805f9b34fb")

        // 표준 Cycling Speed and Cadence Service (0x1816) - 단독 케이던스 센서
        val UUID_CSC_SERVICE: UUID = UUID.fromString("00001816-0000-1000-8000-00805f9b34fb")
        val UUID_CSC_CHAR: UUID = UUID.fromString("00002a5b-0000-1000-8000-00805f9b34fb")

        // Client Characteristic Configuration Descriptor (CCCD)
        val UUID_CCCD: UUID = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")
    }

    private val scanCallback = object : ScanCallback() {
        override fun onScanResult(callbackType: Int, result: ScanResult) {
            val dev = result.device ?: return
            val addr = dev.address ?: return
            val devName = dev.name ?: result.scanRecord?.deviceName ?: "BLE 센서 ($addr)"
            val info = ScannedBleDevice(addr, devName, result.rssi, dev)
            discoveredDevices[addr] = info
            onDeviceFound(info)
        }
    }

    /**
     * 사용자가 팝업에서 직접 선택한 BLE 기기에 연결 시도
     */
    fun connectToDevice(device: BluetoothDevice) {
        val addr = device.address ?: return
        if (connectedGatts.containsKey(addr)) return
        try {
            val gatt = device.connectGatt(context, true, gattCallback)
            if (gatt != null) {
                connectedGatts[addr] = gatt
            }
        } catch (_: Exception) {
        }
    }

    private val gattCallback = object : BluetoothGattCallback() {
        override fun onConnectionStateChange(gatt: BluetoothGatt, status: Int, newState: Int) {
            if (newState == BluetoothProfile.STATE_CONNECTED) {
                gatt.discoverServices()
            } else if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                connectedGatts.remove(gatt.device.address)
                try {
                    gatt.close()
                } catch (_: Exception) {
                }
            }
        }

        override fun onServicesDiscovered(gatt: BluetoothGatt, status: Int) {
            if (status != BluetoothGatt.GATT_SUCCESS) return
            val targets = listOf(
                UUID_HR_SERVICE to UUID_HR_CHAR,
                UUID_PWR_SERVICE to UUID_PWR_CHAR,
                UUID_CSC_SERVICE to UUID_CSC_CHAR
            )
            targets.forEach { (svcId, chId) ->
                val ch = gatt.getService(svcId)?.getCharacteristic(chId) ?: return@forEach
                gatt.setCharacteristicNotification(ch, true)
                ch.getDescriptor(UUID_CCCD)?.let { desc ->
                    desc.value = BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
                    gatt.writeDescriptor(desc)
                }
            }
        }

        override fun onCharacteristicChanged(
            gatt: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic
        ) {
            val data = characteristic.value ?: return
            if (data.isEmpty()) return

            when (characteristic.uuid) {
                UUID_HR_CHAR -> parseHeartRate(data)
                UUID_PWR_CHAR -> parseCyclingPower(data)
                UUID_CSC_CHAR -> parseCscCadence(data)
            }
        }
    }

    /**
     * 0x2A37 Heart Rate Measurement 파싱
     */
    private fun parseHeartRate(data: ByteArray) {
        if (data.size < 2) return
        val flags = data[0].toInt() and 0xFF
        val hr = if ((flags and 0x01) == 0) {
            data[1].toInt() and 0xFF
        } else {
            if (data.size < 3) return
            ((data[2].toInt() and 0xFF) shl 8) or (data[1].toInt() and 0xFF)
        }
        onHeartRate(hr.coerceAtLeast(0))
    }

    /**
     * 0x2A63 Cycling Power Measurement 파싱
     * - 순간 파워(W)
     * - 좌우 페달링 밸런스(%) (지원 시)
     * - 크랭크 회전수 기반 케이던스(rpm) (아씨오마 동시 송출)
     */
    private fun parseCyclingPower(data: ByteArray) {
        if (data.size < 4) return
        val flags = ((data[1].toInt() and 0xFF) shl 8) or (data[0].toInt() and 0xFF)
        val rawPwr = ((data[3].toInt() and 0xFF) shl 8) or (data[2].toInt() and 0xFF)
        val pwr = rawPwr.toShort().toInt().coerceAtLeast(0)
        onPower(pwr)

        var offset = 4

        // Pedal Power Balance Present (bit 0)
        if ((flags and 0x0001) != 0 && offset < data.size) {
            val balRaw = data[offset].toInt() and 0xFF
            val isReferenceLeft = (flags and 0x0002) != 0
            val pct = balRaw * 0.5
            val leftPct = if (isReferenceLeft) pct else (100.0 - pct)
            if (leftPct in 20.0..80.0) {
                onBalanceLeft(leftPct)
            }
            offset += 1
        }

        // Accumulated Torque Present (bit 2)
        if ((flags and 0x0004) != 0) offset += 2

        // Wheel Revolution Data Present (bit 4)
        if ((flags and 0x0010) != 0) offset += 6

        // Crank Revolution Data Present (bit 5) -> 케이던스 계산
        if ((flags and 0x0020) != 0 && offset + 3 < data.size) {
            val crankRev = ((data[offset + 1].toInt() and 0xFF) shl 8) or (data[offset].toInt() and 0xFF)
            val crankTime = ((data[offset + 3].toInt() and 0xFF) shl 8) or (data[offset + 2].toInt() and 0xFF)

            val prevRev = prevPowerCrankRev
            val prevTime = prevPowerCrankTime
            val nowMs = System.currentTimeMillis()
            if (prevRev != null && prevTime != null) {
                val revDiff = (crankRev - prevRev + 65536) % 65536
                val timeDiff = (crankTime - prevTime + 65536) % 65536
                if (timeDiff > 0 && revDiff in 1..20) {
                    val rpm = ((revDiff * 1024.0 * 60.0) / timeDiff).toInt()
                    if (rpm in 20..180) {
                        lastCrankEventMs = nowMs
                        onCadence(rpm)
                    }
                } else if (revDiff == 0 && (nowMs - lastCrankEventMs) > 3000L) {
                    // 3초 이상 크랭크 회전 변화가 없으면 실시간 정지(0rpm) 반영
                    onCadence(0)
                }
            }
            prevPowerCrankRev = crankRev
            prevPowerCrankTime = crankTime
        }
    }

    /**
     * 0x2A5B CSC Measurement 파싱 (단독 케이던스 센서)
     */
    private fun parseCscCadence(data: ByteArray) {
        if (data.size < 5) return
        val flags = data[0].toInt() and 0xFF
        var offset = 1
        if ((flags and 0x01) != 0) offset += 6 // Wheel rev skip
        if ((flags and 0x02) != 0 && offset + 3 < data.size) {
            val crankRev = ((data[offset + 1].toInt() and 0xFF) shl 8) or (data[offset].toInt() and 0xFF)
            val crankTime = ((data[offset + 3].toInt() and 0xFF) shl 8) or (data[offset + 2].toInt() and 0xFF)

            val prevRev = prevCscCrankRev
            val prevTime = prevCscCrankTime
            val nowMs = System.currentTimeMillis()
            if (prevRev != null && prevTime != null) {
                val revDiff = (crankRev - prevRev + 65536) % 65536
                val timeDiff = (crankTime - prevTime + 65536) % 65536
                if (timeDiff > 0 && revDiff in 1..20) {
                    val rpm = ((revDiff * 1024.0 * 60.0) / timeDiff).toInt()
                    if (rpm in 20..180) {
                        lastCrankEventMs = nowMs
                        onCadence(rpm)
                    }
                } else if (revDiff == 0 && (nowMs - lastCrankEventMs) > 3000L) {
                    onCadence(0)
                }
            }
            prevCscCrankRev = crankRev
            prevCscCrankTime = crankTime
        }
    }

    /**
     * 심박(0x180D) · 파워(0x1818) · 케이던스(0x1816) 센서 통합 스캔 시작
     */
    fun startScanForSensors() {
        try {
            scanner?.stopScan(scanCallback)
        } catch (_: Exception) {
        }
        val filters = listOf(
            ScanFilter.Builder().setServiceUuid(ParcelUuid(UUID_HR_SERVICE)).build(),
            ScanFilter.Builder().setServiceUuid(ParcelUuid(UUID_PWR_SERVICE)).build(),
            ScanFilter.Builder().setServiceUuid(ParcelUuid(UUID_CSC_SERVICE)).build()
        )
        val settings = ScanSettings.Builder()
            .setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY)
            .build()
        scanner?.startScan(filters, settings, scanCallback)
    }

    fun stopScan() {
        try {
            scanner?.stopScan(scanCallback)
        } catch (_: Exception) {
        }
    }

    fun release() {
        stopScan()
        connectedGatts.values.forEach { gatt ->
            try {
                gatt.disconnect()
                gatt.close()
            } catch (_: Exception) {
            }
        }
        connectedGatts.clear()
    }
}
