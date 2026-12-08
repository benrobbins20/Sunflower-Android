package com.example.sunflower

import android.Manifest
import android.content.pm.PackageManager
import android.os.Bundle
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.delay
import java.util.Locale

class MainActivity : ComponentActivity() {
    private lateinit var bleManager: BleManager

    private var status by mutableStateOf("Disconnected")
    private var moving by mutableStateOf(false)
    private var commandPending by mutableStateOf(false)
    private var positionsSynced by mutableStateOf(false)

    private var h1Position by mutableStateOf(0)
    private var h2Position by mutableStateOf(0)

    // Null means no valid measurement is currently available.
    // Firmware units: V, A, W; photodiodes are in V.
    private var solarMeasurements by mutableStateOf<FloatArray?>(null)
    private var photodiodeMeasurements by mutableStateOf<FloatArray?>(null)

    private val h1Min = 1100
    private val h1Max = 1900
    private val h2Min = 600
    private val h2Max = 900
    private val stepSize = 50

    private val permissions = arrayOf(
        Manifest.permission.BLUETOOTH_SCAN,
        Manifest.permission.BLUETOOTH_CONNECT
    )

    private val permissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { results ->
        if (permissions.all { results[it] == true }) {
            bleManager.startScan()
        } else {
            status = "Bluetooth permissions denied"
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        bleManager = BleManager(
            context = this,
            onStatusChanged = { newStatus ->
                status = newStatus
                if (newStatus != "Connected - Services discovered") {
                    positionsSynced = false
                    commandPending = false
                    solarMeasurements = null
                    photodiodeMeasurements = null
                }
            },
            onPositionsReceived = { h1, h2 ->
                h1Position = h1
                h2Position = h2
                positionsSynced = true
            },
            onSolarReceived = { values -> solarMeasurements = values },
            onPhotodiodesReceived = { values -> photodiodeMeasurements = values },
            onServoWriteResult = { servoId, pulseUs, success ->
                commandPending = false
                if (success) {
                    when (servoId) {
                        0 -> h1Position = pulseUs
                        1 -> h2Position = pulseUs
                    }
                    // Begin the original movement delay after the write completes.
                    moving = true
                } else {
                    Toast.makeText(this, "Command submission failed", Toast.LENGTH_SHORT).show()
                }
            }
        )

        setContent {
            LaunchedEffect(moving) {
                if (moving) {
                    delay(7000L)
                    moving = false
                }
            }

            val controlsEnabled = status == "Connected - Services discovered" &&
                    positionsSynced && !moving && !commandPending

            MaterialTheme {
                Surface(modifier = Modifier.fillMaxSize()) {
                    Column(
                        modifier = Modifier
                            .fillMaxSize()
                            .verticalScroll(rememberScrollState())
                            .padding(24.dp),
                        horizontalAlignment = Alignment.CenterHorizontally
                    ) {
                        Text("Sunflower", style = MaterialTheme.typography.headlineLarge)
                        Spacer(Modifier.height(16.dp))
                        Text(status)
                        Spacer(Modifier.height(16.dp))

                        Button(
                            onClick = { findSunflower() },
                            enabled = status == "Disconnected" ||
                                    status.contains("failed") || status.contains("denied") ||
                                    status == "Bluetooth unavailable"
                        ) { Text("Find Sunflower") }

                        Button(
                            onClick = {
                                positionsSynced = false
                                bleManager.disconnect()
                            },
                            enabled = status != "Disconnected"
                        ) { Text("Disconnect") }

                        Spacer(Modifier.height(16.dp))
                        HorizontalDivider()
                        Spacer(Modifier.height(16.dp))

                        Text("Manual Control", style = MaterialTheme.typography.titleLarge)
                        Spacer(Modifier.height(12.dp))

                        Button(
                            onClick = { moveServo(1, stepSize) },
                            enabled = controlsEnabled && h2Position < h2Max,
                            modifier = Modifier.size(80.dp, 60.dp)
                        ) { Text("↑") }

                        Spacer(Modifier.height(8.dp))
                        Row(
                            horizontalArrangement = Arrangement.spacedBy(16.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Button(
                                onClick = { moveServo(0, stepSize) },
                                enabled = controlsEnabled && h1Position < h1Max,
                                modifier = Modifier.size(80.dp, 60.dp)
                            ) { Text("←") }
                            Spacer(Modifier.width(48.dp))
                            Button(
                                onClick = { moveServo(0, -stepSize) },
                                enabled = controlsEnabled && h1Position > h1Min,
                                modifier = Modifier.size(80.dp, 60.dp)
                            ) { Text("→") }
                        }
                        Spacer(Modifier.height(8.dp))
                        Button(
                            onClick = { moveServo(1, -stepSize) },
                            enabled = controlsEnabled && h2Position > h2Min,
                            modifier = Modifier.size(80.dp, 60.dp)
                        ) { Text("↓") }

                        Spacer(Modifier.height(12.dp))
                        if (positionsSynced) {
                            Text("H1 Target: $h1Position µs")
                            Text("H2 Target: $h2Position µs")
                        } else {
                            Text("H1 Target: Unknown")
                            Text("H2 Target: Unknown")
                        }
                        if (commandPending) Text("Sending command...")
                        if (moving) Text("Waiting for movement...")

                        Spacer(Modifier.height(20.dp))
                        HorizontalDivider()
                        Spacer(Modifier.height(16.dp))

                        Text("Solar Measurements", style = MaterialTheme.typography.titleLarge)
                        Spacer(Modifier.height(8.dp))
                        MeasurementRow("Voltage", formatValue(solarMeasurements?.getOrNull(0), "V"))
                        MeasurementRow("Current", formatValue(solarMeasurements?.getOrNull(1)?.times(1000f), "mA"))
                        MeasurementRow("Power", formatValue(solarMeasurements?.getOrNull(2)?.times(1000f), "mW"))

                        Spacer(Modifier.height(16.dp))
                        HorizontalDivider()
                        Spacer(Modifier.height(16.dp))
                        Text("Photodiode Measurements", style = MaterialTheme.typography.titleLarge)
                        Spacer(Modifier.height(8.dp))
                        for (i in 0 until 4) {
                            MeasurementRow("Photodiode ${i + 1}",
                                formatValue(photodiodeMeasurements?.getOrNull(i), "V"))
                        }
                        Spacer(Modifier.height(16.dp))
                    }
                }
            }
        }
    }

    @Composable
    private fun MeasurementRow(label: String, value: String) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(label)
            Text(value)
        }
    }

    private fun formatValue(value: Float?, unit: String): String {
        if (value == null || !value.isFinite()) return "-- $unit"
        return String.format(Locale.US, "%.3f %s", value, unit)
    }

    private fun moveServo(servoId: Int, delta: Int) {
        if (moving || commandPending || !positionsSynced ||
            status != "Connected - Services discovered"
        ) return
        val target = when (servoId) {
            0 -> (h1Position + delta).coerceIn(h1Min, h1Max)
            1 -> (h2Position + delta).coerceIn(h2Min, h2Max)
            else -> return
        }
        if (bleManager.sendServoCommand(servoId, target)) {
            commandPending = true
        } else {
            Toast.makeText(this, "Command submission failed", Toast.LENGTH_SHORT).show()
        }
    }

    private fun findSunflower() {
        positionsSynced = false
        val permissionsGranted = permissions.all {
            checkSelfPermission(it) == PackageManager.PERMISSION_GRANTED
        }
        if (permissionsGranted) bleManager.startScan()
        else permissionLauncher.launch(permissions)
    }

    override fun onDestroy() {
        bleManager.close()
        super.onDestroy()
    }
}
