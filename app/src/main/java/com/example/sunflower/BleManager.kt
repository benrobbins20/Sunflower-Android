package com.example.sunflower

import android.annotation.SuppressLint
import android.bluetooth.*
import android.bluetooth.le.*
import android.content.Context
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.Log
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.UUID

@SuppressLint("MissingPermission")
class BleManager(
    private val context: Context,
    private val onStatusChanged: (String) -> Unit,
    private val onPositionsReceived: (Int, Int) -> Unit,
    private val onSolarReceived: (FloatArray?) -> Unit,
    private val onPhotodiodesReceived: (FloatArray?) -> Unit,
    private val onBatteryReceived: (Float?) -> Unit,
    private val onServoWriteResult: (Int, Int, Boolean) -> Unit
) {
    companion object {
        const val SERVO_CMD_STOP = 0
        const val SERVO_CMD_NEGATIVE = 1
        const val SERVO_CMD_POSITIVE = 2
        private const val JOG_INTERVAL_MS = 100L
    }

    private val bluetoothManager =
        context.getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager
    private val bluetoothAdapter = bluetoothManager.adapter
    private val handler = Handler(Looper.getMainLooper())

    private var bluetoothGatt: BluetoothGatt? = null
    private var scanning = false
    private var positionsSynced = false

    private val serviceUuid = UUID.fromString("6613e550-491e-4304-9ac1-fa356724003f")
    private val servoUuid = UUID.fromString("b8c57cdf-9e5a-45df-89bd-5c24b039c2ce")
    private val positionsUuid = UUID.fromString("a6f9c324-7b8e-4d51-923f-60c18e2ab745")
    private val solarUuid = UUID.fromString("5c6dbda8-3fa5-437c-9f24-132d3069e5d9")
    private val photodiodesUuid = UUID.fromString("dde2068c-516c-4580-8ec3-2fb67929e372")

    private val batteryUuid = UUID.fromString("bde22a76-7e14-4ed8-9ba9-53c8184a7851")

    private data class ServoCommand(val id: Int, val pulseUs: Int)

    // All scheduling runs on the main thread; only one GATT operation at a time.
    private var activeRead: UUID? = null
    private var activeWrite: ServoCommand? = null
    private var pendingWrite: ServoCommand? = null
    private var nextTelemetryRead: UUID? = null
    private var heldJog: ServoCommand? = null

    private val telemetryTask = Runnable {
        if (positionsSynced && bluetoothGatt != null) {
            nextTelemetryRead = positionsUuid
            processNextOperation()
        }
    }

    // Keep at most one unsent jog command; never build up a write backlog.
    private val jogTask = object : Runnable {
        override fun run() {
            val command = heldJog ?: return
            if (!positionsSynced || bluetoothGatt == null) return
            if (pendingWrite == null && activeWrite == null) {
                pendingWrite = command
                processNextOperation()
            }
            if (heldJog == command) handler.postDelayed(this, JOG_INTERVAL_MS)
        }
    }

    private val operationTimeout = Runnable {
        if (bluetoothGatt != null) {
            Log.e("SunflowerBLE", "GATT operation timed out")
            releaseConnection("GATT operation failed: timeout")
        }
    }

    private fun updateStatus(status: String) = onStatusChanged(status)

    private val scanCallback = object : ScanCallback() {
        override fun onScanResult(callbackType: Int, result: ScanResult) {
            val deviceName = result.scanRecord?.deviceName ?: result.device.name
            handler.post {
                if (scanning && deviceName == "Sunflower") {
                    stopScan()
                    connect(result.device)
                }
            }
        }

        override fun onScanFailed(errorCode: Int) {
            handler.post {
                if (!scanning) return@post
                scanning = false
                updateStatus("Scan failed: $errorCode")
            }
        }
    }

    fun startScan() {
        if (scanning || bluetoothGatt != null) return
        val scanner = bluetoothAdapter?.bluetoothLeScanner
        if (scanner == null) {
            updateStatus("Bluetooth unavailable")
            return
        }
        positionsSynced = false
        scanning = true
        updateStatus("Searching for Sunflower...")
        scanner.startScan(scanCallback)
    }

    fun stopScan() {
        if (scanning) {
            scanning = false
            bluetoothAdapter?.bluetoothLeScanner?.stopScan(scanCallback)
        }
    }

    private fun connect(device: BluetoothDevice) {
        positionsSynced = false
        updateStatus("Connecting to Sunflower...")
        bluetoothGatt = device.connectGatt(context, false, gattCallback, BluetoothDevice.TRANSPORT_LE)
        if (bluetoothGatt == null) updateStatus("Connection failed")
    }

    private val gattCallback = object : BluetoothGattCallback() {
        override fun onConnectionStateChange(gatt: BluetoothGatt, status: Int, newState: Int) {
            handler.post {
                if (gatt !== bluetoothGatt) return@post
                Log.d("SunflowerBLE", "Connection status: $status, state: $newState")
                if (status == BluetoothGatt.GATT_SUCCESS && newState == BluetoothProfile.STATE_CONNECTED) {
                    updateStatus("Connected - Discovering services")
                    if (!gatt.discoverServices()) releaseConnection("Service discovery failed")
                    else startTimeout()
                } else if (newState == BluetoothProfile.STATE_DISCONNECTED || status != BluetoothGatt.GATT_SUCCESS) {
                    releaseConnection("Disconnected")
                }
            }
        }

        override fun onServicesDiscovered(gatt: BluetoothGatt, status: Int) {
            handler.post {
                if (gatt !== bluetoothGatt) return@post
                handler.removeCallbacks(operationTimeout)
                if (status != BluetoothGatt.GATT_SUCCESS) {
                    releaseConnection("Service discovery failed")
                    return@post
                }
                for (service in gatt.services) {
                    Log.d("SunflowerBLE", "Service: ${service.uuid}")
                    for (characteristic in service.characteristics) {
                        Log.d("SunflowerBLE", "Characteristic: ${characteristic.uuid}")
                    }
                }
                updateStatus("Connected - Synchronizing positions")
                if (!startRead(gatt, positionsUuid)) releaseConnection("Position sync failed")
            }
        }

        override fun onCharacteristicRead(gatt: BluetoothGatt, characteristic: BluetoothGattCharacteristic,
                                          value: ByteArray, status: Int) {
            handleRead(gatt, characteristic.uuid, value.copyOf(), status)
        }

        @Suppress("DEPRECATION")
        override fun onCharacteristicRead(gatt: BluetoothGatt, characteristic: BluetoothGattCharacteristic,
                                          status: Int) {
            if (Build.VERSION.SDK_INT >= 33) return
            handleRead(gatt, characteristic.uuid, characteristic.value?.copyOf() ?: byteArrayOf(), status)
        }

        override fun onCharacteristicWrite(gatt: BluetoothGatt, characteristic: BluetoothGattCharacteristic,
                                           status: Int) {
            handler.post {
                if (gatt !== bluetoothGatt || characteristic.uuid != servoUuid) return@post
                val command = activeWrite ?: return@post
                handler.removeCallbacks(operationTimeout)
                activeWrite = null
                val success = status == BluetoothGatt.GATT_SUCCESS
                onServoWriteResult(command.id, command.pulseUs, success)
                if (!success && command.pulseUs in SERVO_CMD_STOP..SERVO_CMD_POSITIVE) {
                    // Disconnect on failed directional/STOP writes; firmware also has a watchdog.
                    releaseConnection("Servo command failed")
                    return@post
                }
                if (command.pulseUs == SERVO_CMD_STOP) {
                    // The firmware stores positions only after settling. Regular polling
                    // will pick up the saved position without guessing the servo angle.
                    nextTelemetryRead = positionsUuid
                }
                processNextOperation()
            }
        }
    }

    private fun startTimeout() {
        handler.removeCallbacks(operationTimeout)
        handler.postDelayed(operationTimeout, 10000L)
    }

    private fun startRead(gatt: BluetoothGatt, uuid: UUID): Boolean {
        Log.d("SunflowerBLE", "Reading characteristic: $uuid")

        val service = gatt.getService(serviceUuid)
        if (service == null) {
            Log.e("SunflowerBLE", "Service not found: $serviceUuid")
            return false
        }

        val characteristic = service.getCharacteristic(uuid)
        if (characteristic == null) {
            Log.e("SunflowerBLE", "Characteristic not found: $uuid")
            return false
        }

        activeRead = uuid
        if (!gatt.readCharacteristic(characteristic)) {
            activeRead = null
            Log.e("SunflowerBLE", "Read request failed: $uuid")
            return false
        }
        startTimeout()
        return true
    }

    private fun handleRead(gatt: BluetoothGatt, uuid: UUID, value: ByteArray, status: Int) {
        handler.post {
            if (gatt !== bluetoothGatt || activeRead != uuid) return@post
            handler.removeCallbacks(operationTimeout)
            activeRead = null
            Log.d("SunflowerBLE", "Read result: $uuid status=$status bytes=${value.size}")
            when (uuid) {
                positionsUuid -> {
                    val valid = status == BluetoothGatt.GATT_SUCCESS && value.size == 4
                    val h1 = if (valid) (value[0].toInt() and 0xFF) or
                            ((value[1].toInt() and 0xFF) shl 8) else 0
                    val h2 = if (valid) (value[2].toInt() and 0xFF) or
                            ((value[3].toInt() and 0xFF) shl 8) else 0
                    if (h1 !in 1100..1900 || h2 !in 600..900) {
                        if (!positionsSynced) {
                            releaseConnection("Position sync failed")
                            return@post
                        }
                        Log.w("SunflowerBLE", "Position refresh failed")
                    } else {
                        val firstSync = !positionsSynced
                        positionsSynced = true
                        onPositionsReceived(h1, h2)
                        if (firstSync) updateStatus("Connected - Services discovered")
                    }
                    // Also used by the initial position synchronization.
                    nextTelemetryRead = solarUuid
                }
                solarUuid -> onSolarReceived(decodeFloats(value, status, 3))
                photodiodesUuid -> {
                    onPhotodiodesReceived(decodeFloats(value, status, 4))
                }
                batteryUuid -> {
                    val voltage = decodeFloats(value, status, 1)?.getOrNull(0)
                    Log.d("SunflowerBLE", "Battery voltage: $voltage V (status=$status, bytes=${value.size})")
                    onBatteryReceived(voltage)
                    scheduleTelemetry()
                }
            }
            processNextOperation()
        }
    }

    private fun decodeFloats(value: ByteArray, status: Int, count: Int): FloatArray? {
        if (status != BluetoothGatt.GATT_SUCCESS || value.size != count * 4) return null
        val buffer = ByteBuffer.wrap(value).order(ByteOrder.LITTLE_ENDIAN)
        val result = FloatArray(count) { buffer.float }
        return if (result.all { it.isFinite() }) result else null
    }

    private fun scheduleTelemetry() {
        handler.removeCallbacks(telemetryTask)
        handler.postDelayed(telemetryTask, 1000L)
    }

    // STOP and jog writes take priority; do not start new reads during a hold.
    private fun processNextOperation() {
        val gatt = bluetoothGatt ?: return
        if (!positionsSynced || activeRead != null || activeWrite != null) return
        val command = pendingWrite
        if (command != null) {
            pendingWrite = null
            activeWrite = command
            if (startServoWrite(gatt, command)) {
                startTimeout()
                return
            }
            activeWrite = null
            onServoWriteResult(command.id, command.pulseUs, false)
            if (command.pulseUs in SERVO_CMD_STOP..SERVO_CMD_POSITIVE) {
                releaseConnection("Servo command failed")
                return
            }
        }
        if (heldJog != null) return

        while (nextTelemetryRead != null) {
            val uuid = nextTelemetryRead ?: break
            nextTelemetryRead = when (uuid) {
                positionsUuid -> solarUuid
                solarUuid -> photodiodesUuid
                photodiodesUuid -> batteryUuid
                else -> null
            }
            if (startRead(gatt, uuid)) return
            when (uuid) {
                solarUuid -> onSolarReceived(null)
                photodiodesUuid -> onPhotodiodesReceived(null)
                batteryUuid -> {
                    onBatteryReceived(null)
                    scheduleTelemetry()
                }
            }
        }
    }

    fun startJog(servoId: Int, positive: Boolean): Boolean {
        if (!positionsSynced || bluetoothGatt == null || servoId !in 0..1 ||
            heldJog != null || pendingWrite != null || activeWrite != null) return false
        val command = ServoCommand(servoId, if (positive) SERVO_CMD_POSITIVE else SERVO_CMD_NEGATIVE)
        heldJog = command
        pendingWrite = command
        handler.post { processNextOperation() }
        handler.removeCallbacks(jogTask)
        handler.postDelayed(jogTask, JOG_INTERVAL_MS)
        return true
    }

    fun stopJog(servoId: Int): Boolean {
        if (heldJog?.id != servoId) return false
        heldJog = null
        handler.removeCallbacks(jogTask)
        if (!positionsSynced || bluetoothGatt == null) return false
        // Replace any unsent keepalive with STOP. An in-flight write finishes first.
        pendingWrite = ServoCommand(servoId, SERVO_CMD_STOP)
        handler.post { processNextOperation() }
        return true
    }

    // Keep compatibility with existing absolute-position commands.
    fun sendServoCommand(servoId: Int, pulseUs: Int): Boolean {
        if (!positionsSynced || bluetoothGatt == null || heldJog != null ||
            pendingWrite != null || activeWrite != null) return false
        val valid = when (servoId) {
            0 -> pulseUs in 1100..1900
            1 -> pulseUs in 600..900
            else -> false
        }
        if (!valid) return false
        pendingWrite = ServoCommand(servoId, pulseUs)
        handler.post { processNextOperation() }
        return true
    }

    @Suppress("DEPRECATION")
    private fun startServoWrite(gatt: BluetoothGatt, command: ServoCommand): Boolean {
        val characteristic = gatt.getService(serviceUuid)?.getCharacteristic(servoUuid) ?: return false
        val data = byteArrayOf(command.id.toByte(), (command.pulseUs and 0xFF).toByte(),
            ((command.pulseUs shr 8) and 0xFF).toByte())
        return if (Build.VERSION.SDK_INT >= 33) {
            gatt.writeCharacteristic(characteristic, data,
                BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT) == BluetoothStatusCodes.SUCCESS
        } else {
            characteristic.value = data
            characteristic.writeType = BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
            gatt.writeCharacteristic(characteristic)
        }
    }

    private fun releaseConnection(status: String) {
        handler.removeCallbacks(jogTask)
        handler.removeCallbacks(telemetryTask)
        handler.removeCallbacks(operationTimeout)
        heldJog = null
        positionsSynced = false
        activeRead = null
        activeWrite = null
        pendingWrite = null
        nextTelemetryRead = null
        val gatt = bluetoothGatt
        bluetoothGatt = null
        gatt?.disconnect()
        gatt?.close()
        onSolarReceived(null)
        onPhotodiodesReceived(null)
        onBatteryReceived(null)
        updateStatus(status)
    }

    fun disconnect() {
        stopScan()
        releaseConnection("Disconnected")
    }

    fun close() {
        disconnect()
        handler.removeCallbacksAndMessages(null)
    }
}
