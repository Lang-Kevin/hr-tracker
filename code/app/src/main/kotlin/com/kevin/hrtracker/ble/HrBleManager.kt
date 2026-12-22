package com.kevin.hrtracker.ble

import android.annotation.SuppressLint
import android.bluetooth.*
import android.bluetooth.le.*
import android.content.Context
import android.os.Build
import android.os.ParcelUuid
import android.util.Log
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import com.kevin.shared.ble.BleConstants
import com.kevin.shared.ble.ConnectionState
import java.util.UUID
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.math.PI
import kotlin.math.sin

@Singleton
class HrBleManager @Inject constructor(
    @ApplicationContext private val context: Context
) {
    companion object {
        private const val TAG = "HRTracker"
        val HR_SERVICE_UUID: UUID = UUID.fromString("0000180D-0000-1000-8000-00805F9B34FB")
        val HR_MEASUREMENT_UUID: UUID = UUID.fromString("00002A37-0000-1000-8000-00805F9B34FB")
        val BATTERY_SERVICE_UUID: UUID = UUID.fromString("0000180f-0000-1000-8000-00805f9b34fb")
        val BATTERY_LEVEL_UUID: UUID = UUID.fromString("00002a19-0000-1000-8000-00805f9b34fb")
        // Backoff delays between reconnect attempts: 3s, 5s, 10s, 30s (cap).
        // For attempts beyond the list, use the last value (30s) indefinitely.
        private val RECONNECT_DELAYS_MS = listOf(3_000L, 5_000L, 10_000L, 30_000L)
        const val FAKE_DEVICE_NAME = "Pseudo-Sensor [Test]"

        internal fun reconnectDelayMs(attempt: Int): Long =
            RECONNECT_DELAYS_MS.getOrElse(attempt) { RECONNECT_DELAYS_MS.last() }
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val _scanResults = MutableStateFlow<List<ScanResult>>(emptyList())
    val scanResults: StateFlow<List<ScanResult>> = _scanResults.asStateFlow()

    private val _connectionState = MutableStateFlow<ConnectionState>(ConnectionState.Disconnected)
    val connectionState: StateFlow<ConnectionState> = _connectionState.asStateFlow()

    private val _batteryLevel = MutableStateFlow<Int?>(null)
    /** Last Battery Level read (0..100); null = unknown or no Battery Service (UI shows the name only). */
    val batteryLevel: StateFlow<Int?> = _batteryLevel.asStateFlow()

    private val _deviceAddress = MutableStateFlow<String?>(null)
    /** Address of the device being connected or connected; null after an explicit disconnect. */
    val deviceAddress: StateFlow<String?> = _deviceAddress.asStateFlow()

    private val _hrSamples = MutableSharedFlow<ParsedHr>(replay = 0, extraBufferCapacity = 256)
    val hrSamples: SharedFlow<ParsedHr> = _hrSamples.asSharedFlow()

    private val _connectionEvents = MutableSharedFlow<BleConnectionEvent>(replay = 0, extraBufferCapacity = 64)
    /** Verbindungsereignisse für die Session-Diagnose; ohne Collector (keine aktive Session) verworfen. */
    val connectionEvents: SharedFlow<BleConnectionEvent> = _connectionEvents.asSharedFlow()

    /** Name des verbundenen/zu verbindenden Geräts laut BLE-Stack; null = unbekannt oder nach disconnect(). */
    @Volatile var deviceName: String? = null
        private set

    private fun emitEvent(type: ConnectionEventType, gattStatus: Int? = null) {
        if (!_connectionEvents.tryEmit(BleConnectionEvent(type, System.currentTimeMillis(), gattStatus))) {
            Log.w(TAG, "Connection event dropped, buffer full: $type")
        }
    }

    // ponytail: replay=0 bleibt — SessionRepository.launchSampleJob würde sonst
    // bei jedem startSession/resume den gecachten Vorgänger als Duplikat in Room schreiben.
    val lastHr: StateFlow<ParsedHr?> = _hrSamples.stateIn(scope, SharingStarted.Eagerly, null)

    @Volatile private var bluetoothGatt: BluetoothGatt? = null
    private var scanCallback: ScanCallback? = null
    private var lastDevice: BluetoothDevice? = null
    @Volatile private var reconnectEnabled = false
    private var reconnectJob: Job? = null
    private val gattLock = Any()

    @Volatile private var isFakeActive = false
    @Volatile private var fakeJob: Job? = null
    @Volatile private var fakeDropoutUntilMs = 0L

    @SuppressLint("MissingPermission")
    fun startScan() {
        _scanResults.value = emptyList()
        val adapter = (context.getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager).adapter
        val scanner = adapter.bluetoothLeScanner ?: run {
            Log.e(TAG, "BLE scanner not available — Bluetooth off?")
            return
        }
        // No BLE-API filter: moofit HR8 only includes 0x180D in the scan response,
        // not the primary advertisement — an API-level filter would miss it.
        // We filter client-side via scanRecord, which combines both advertisement frames.
        val settings = ScanSettings.Builder()
            .setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY)
            .build()
        val cb = object : ScanCallback() {
            override fun onScanResult(callbackType: Int, result: ScanResult) {
                val hasHrService = result.scanRecord?.serviceUuids
                    ?.any { it.uuid == HR_SERVICE_UUID } == true
                if (!hasHrService) return
                val current = _scanResults.value
                if (current.none { it.device.address == result.device.address }) {
                    _scanResults.value = current + result
                }
            }
            override fun onScanFailed(errorCode: Int) {
                Log.e(TAG, "Scan failed: errorCode=$errorCode")
            }
        }
        scanCallback = cb
        scanner.startScan(emptyList(), settings, cb)
        Log.d(TAG, "BLE scan started (client-side HR-Service 0x180D filter)")
    }

    @SuppressLint("MissingPermission")
    fun stopScan() {
        val adapter = (context.getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager).adapter
        scanCallback?.let { adapter.bluetoothLeScanner?.stopScan(it) }
        scanCallback = null
    }

    @SuppressLint("MissingPermission")
    fun connectToAddress(address: String) {
        if (address == BleConstants.FAKE_DEVICE_ADDRESS) {
            connectFake()
            return
        }
        val adapter = (context.getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager).adapter
        connect(adapter.getRemoteDevice(address))
    }

    fun connectFake() {
        synchronized(gattLock) {
            fakeDropoutUntilMs = 0L
            reconnectJob?.cancel()
            closeGatt()
            _batteryLevel.value = null
            _deviceAddress.value = BleConstants.FAKE_DEVICE_ADDRESS
            deviceName = FAKE_DEVICE_NAME
            reconnectEnabled = true
            startConnectionLoop { fakeAttempt() }
        }
    }

    private fun startFakeEmission() {
        fakeJob = scope.launch {
            // Sine wave: period 120s, center 130 BPM, amplitude 40 → sweeps Z1(~90) to Z5(~170)
            var t = 0
            // Phasen-Akkumulator: 1 Hz Tick, RR-Intervalle passend zur BPM (0..2 pro Tick)
            var carryMs = 0.0
            var nextRr = 0
            while (isFakeActive) {
                val base = (130 + 40 * sin(t * 2 * PI / 120)).toInt()
                val bpm = (base + (-2..2).random()).coerceIn(55, 185)
                if (nextRr == 0) nextRr = (60_000.0 / bpm).toInt() + (-20..20).random()
                carryMs += 1_000.0
                val rrs = mutableListOf<Int>()
                while (carryMs >= nextRr) {
                    rrs += nextRr
                    carryMs -= nextRr
                    nextRr = (60_000.0 / bpm).toInt() + (-20..20).random()
                }
                _hrSamples.emit(ParsedHr(bpm, rrs))
                delay(1_000L)
                t++
            }
        }
    }

    @SuppressLint("MissingPermission")
    fun connect(device: BluetoothDevice) {
        // Stop the old loop before closing its GATT, then close it —
        // leaving it open causes duplicate onCharacteristicChanged callbacks.
        synchronized(gattLock) {
            isFakeActive = false
            fakeJob?.cancel()
            fakeJob = null
            fakeDropoutUntilMs = 0L
            reconnectJob?.cancel()
            closeGatt()
            lastDevice = device
            _batteryLevel.value = null
            _deviceAddress.value = device.address
            deviceName = runCatching { device.name }.getOrNull()
            reconnectEnabled = true
            startConnectionLoop { device.connectGatt(context, false, gattCallback, BluetoothDevice.TRANSPORT_LE) }
        }
        Log.d(TAG, "Connecting")
    }

    @SuppressLint("MissingPermission")
    fun disconnect() {
        reconnectEnabled = false
        synchronized(gattLock) {
            isFakeActive = false
            fakeJob?.cancel()
            fakeJob = null
            fakeDropoutUntilMs = 0L
            reconnectJob?.cancel()
            reconnectJob = null
            closeGatt()
        }
        _batteryLevel.value = null
        _deviceAddress.value = null
        deviceName = null
        emitEvent(ConnectionEventType.DISCONNECTED)
        _connectionState.value = ConnectionState.Disconnected
        Log.d(TAG, "Disconnected (user-initiated)")
    }

    @SuppressLint("MissingPermission")
    private fun closeGatt() {
        bluetoothGatt?.let { it.disconnect(); it.close() }
        bluetoothGatt = null
    }

    @SuppressLint("MissingPermission")
    private fun startConnectionLoop(connectAttempt: () -> BluetoothGatt?) {
        reconnectJob?.cancel()
        reconnectJob = scope.launch {
            var failures = 0
            while (reconnectEnabled) {
                synchronized(gattLock) {
                    // Checked under the lock: connect()/disconnect() cancel + close under the same lock,
                    // so a cancelled loop can never assign an orphan GATT.
                    if (!isActive) return@launch
                    emitEvent(ConnectionEventType.RECONNECT_ATTEMPT)
                    _connectionState.value = ConnectionState.Connecting
                    bluetoothGatt = try {
                        connectAttempt()
                    } catch (e: SecurityException) {
                        reconnectEnabled = false
                        _connectionState.value = ConnectionState.Error("Bluetooth-Berechtigung fehlt")
                        return@launch
                    } catch (e: Exception) {
                        // ponytail: transient stack error — attempt times out and retries via backoff
                        Log.w(TAG, "connectGatt failed", e)
                        null
                    }
                }
                val result = withTimeoutOrNull(10_000) {
                    _connectionState.first { it is ConnectionState.Ready || it is ConnectionState.Error || it is ConnectionState.Reconnecting }
                }
                if (result is ConnectionState.Ready) {
                    failures = 0
                    // Stay here while the link is healthy; any drop/error falls through to retry.
                    _connectionState.first { it !is ConnectionState.Ready }
                }
                val delayMs = synchronized(gattLock) {
                    // Cancelled while running (not suspended)? Don't touch the successor loop's GATT/state.
                    if (!isActive) return@launch
                    closeGatt()
                    if (!reconnectEnabled) return@launch
                    _connectionState.value = ConnectionState.Reconnecting
                    reconnectDelayMs(failures++)
                }
                Log.d(TAG, "Reconnect attempt $failures in ${delayMs}ms")
                delay(delayMs)
            }
        }
    }

    private fun fakeAttempt(): BluetoothGatt? {
        if (System.currentTimeMillis() < fakeDropoutUntilMs) {
            return null // simulated out of range → loop times out, backoff
        }
        fakeJob?.cancel()
        isFakeActive = true
        startFakeEmission()
        _connectionState.value = ConnectionState.Ready
        emitEvent(ConnectionEventType.CONNECTED)
        Log.d(TAG, "Fake HR device connected")
        return null
    }

    fun simulateFakeDropout(durationMs: Long) {
        synchronized(gattLock) {
            if (!isFakeActive) {
                Log.w(TAG, "Dropout sim ignored: fake not connected")
                return
            }
            fakeDropoutUntilMs = System.currentTimeMillis() + durationMs
            isFakeActive = false
            fakeJob?.cancel()
            fakeJob = null
            emitEvent(ConnectionEventType.DISCONNECTED)
            if (reconnectEnabled) _connectionState.value = ConnectionState.Reconnecting
            Log.d(TAG, "Dropout sim ${durationMs}ms")
        }
    }

    @SuppressLint("MissingPermission")
    private val gattCallback = object : BluetoothGattCallback() {

        override fun onConnectionStateChange(gatt: BluetoothGatt, status: Int, newState: Int) {
            if (gatt != bluetoothGatt) { if (newState == BluetoothProfile.STATE_DISCONNECTED) gatt.close(); return }
            when (newState) {
                BluetoothProfile.STATE_CONNECTED -> {
                    Log.d(TAG, "GATT connected — discovering services")
                    _connectionState.value = ConnectionState.Connected
                    gatt.discoverServices()
                }
                BluetoothProfile.STATE_DISCONNECTED -> {
                    emitEvent(ConnectionEventType.DISCONNECTED, status)
                    Log.d(TAG, "GATT disconnected (status=$status)")
                    gatt.close()
                    bluetoothGatt = null
                    _batteryLevel.value = null
                    if (reconnectEnabled) _connectionState.value = ConnectionState.Reconnecting
                }
            }
        }

        override fun onServicesDiscovered(gatt: BluetoothGatt, status: Int) {
            if (gatt != bluetoothGatt) return
            if (status != BluetoothGatt.GATT_SUCCESS) {
                Log.e(TAG, "Service discovery failed: $status")
                _connectionState.value = ConnectionState.Error("Dienste konnten nicht gelesen werden (Status $status)")
                gatt.disconnect()
                return
            }
            val allServices = gatt.services.map { it.uuid.toString().uppercase().take(8) }
            Log.d(TAG, "Services discovered: $allServices")
            val hrChar = gatt.getService(HR_SERVICE_UUID)
                ?.getCharacteristic(HR_MEASUREMENT_UUID)
            if (hrChar == null) {
                Log.e(TAG, "HR Measurement characteristic (0x2A37) not found")
                reconnectEnabled = false
                _connectionState.value = ConnectionState.Error("HR-Messwert-Merkmal nicht gefunden. Falsches Gerät?")
                gatt.disconnect()
                return
            }
            gatt.setCharacteristicNotification(hrChar, true)

            val cccd = hrChar.getDescriptor(BleConstants.CCCD_UUID)
            if (cccd == null) {
                Log.e(TAG, "CCCD descriptor (0x2902) not found")
                reconnectEnabled = false
                _connectionState.value = ConnectionState.Error("CCCD-Deskriptor nicht gefunden. Falsches Gerät?")
                gatt.disconnect()
                return
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                gatt.writeDescriptor(cccd, BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE)
            } else {
                @Suppress("DEPRECATION")
                cccd.value = BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
                @Suppress("DEPRECATION")
                gatt.writeDescriptor(cccd)
            }
            Log.d(TAG, "CCCD write requested — awaiting onDescriptorWrite confirmation")
        }

        override fun onDescriptorWrite(
            gatt: BluetoothGatt, descriptor: BluetoothGattDescriptor, status: Int
        ) {
            if (gatt != bluetoothGatt) return
            if (descriptor.uuid != BleConstants.CCCD_UUID) return
            if (descriptor.characteristic.uuid != HR_MEASUREMENT_UUID) return // battery CCCD: best effort
            if (status == BluetoothGatt.GATT_SUCCESS) {
                Log.d(TAG, "CCCD write confirmed — HR notifications active")
                _connectionState.value = ConnectionState.Ready
                emitEvent(ConnectionEventType.CONNECTED)
                requestBatteryLevel(gatt)
            } else {
                Log.e(TAG, "CCCD write failed: status=$status")
                _connectionState.value = ConnectionState.Error("HR-Benachrichtigungen konnten nicht aktiviert werden (CCCD-Fehler $status)")
                gatt.disconnect()
            }
        }

        // API 33+
        override fun onCharacteristicRead(
            gatt: BluetoothGatt, characteristic: BluetoothGattCharacteristic, value: ByteArray, status: Int
        ) = handleBatteryRead(gatt, characteristic.uuid, value, status)

        // API < 33
        @Suppress("DEPRECATION", "OVERRIDE_DEPRECATION")
        override fun onCharacteristicRead(
            gatt: BluetoothGatt, characteristic: BluetoothGattCharacteristic, status: Int
        ) {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
                handleBatteryRead(gatt, characteristic.uuid, characteristic.value, status)
            }
        }

        // API 33+
        override fun onCharacteristicChanged(
            gatt: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic,
            value: ByteArray
        ) {
            // Samsung BLE stack bug: GPS's BLE connection to Galaxy Watch (which also advertises
            // HR Service 0x2A37) can cross-deliver notifications to this callback. Reject any
            // notification that did not come from the device we explicitly connected to.
            if (gatt.device.address != lastDevice?.address) {
                Log.w(TAG, "Dropped HR notification from unexpected device ${gatt.device.address}")
                return
            }
            if (characteristic.uuid == HR_MEASUREMENT_UUID) handleHrData(value)
            else if (characteristic.uuid == BATTERY_LEVEL_UUID) _batteryLevel.value = BatteryLevelParser.parse(value)
        }

        // API < 33
        @Suppress("DEPRECATION")
        override fun onCharacteristicChanged(
            gatt: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic
        ) {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
                if (gatt.device.address != lastDevice?.address) {
                    Log.w(TAG, "Dropped HR notification from unexpected device ${gatt.device.address}")
                    return
                }
                if (characteristic.uuid == HR_MEASUREMENT_UUID) {
                    handleHrData(characteristic.value ?: return)
                } else if (characteristic.uuid == BATTERY_LEVEL_UUID) {
                    _batteryLevel.value = BatteryLevelParser.parse(characteristic.value)
                }
            }
        }
    }

    @SuppressLint("MissingPermission")
    private fun requestBatteryLevel(gatt: BluetoothGatt) {
        // Runs after the CCCD write completed, so no other GATT operation is in flight.
        val ch = gatt.getService(BATTERY_SERVICE_UUID)?.getCharacteristic(BATTERY_LEVEL_UUID) ?: return
        if (!gatt.readCharacteristic(ch)) Log.w(TAG, "Battery level read not started")
    }

    private fun handleBatteryRead(gatt: BluetoothGatt, uuid: UUID, value: ByteArray?, status: Int) {
        if (gatt != bluetoothGatt) return
        if (gatt.device.address != lastDevice?.address) return
        if (uuid != BATTERY_LEVEL_UUID) return
        if (status != BluetoothGatt.GATT_SUCCESS) {
            Log.w(TAG, "Battery level read failed: status=$status")
            return
        }
        _batteryLevel.value = BatteryLevelParser.parse(value)
        enableBatteryNotify(gatt) // read finished, so no GATT operation is in flight
    }

    @SuppressLint("MissingPermission")
    private fun enableBatteryNotify(gatt: BluetoothGatt) {
        val ch = gatt.getService(BATTERY_SERVICE_UUID)?.getCharacteristic(BATTERY_LEVEL_UUID) ?: return
        if (ch.properties and BluetoothGattCharacteristic.PROPERTY_NOTIFY == 0) return
        val cccd = ch.getDescriptor(BleConstants.CCCD_UUID) ?: return
        gatt.setCharacteristicNotification(ch, true)
        val started = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            gatt.writeDescriptor(cccd, BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE) == BluetoothStatusCodes.SUCCESS
        } else {
            @Suppress("DEPRECATION")
            cccd.value = BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
            @Suppress("DEPRECATION")
            gatt.writeDescriptor(cccd)
        }
        if (!started) Log.w(TAG, "Battery level notify enable not started")
    }

    private fun handleHrData(value: ByteArray) {
        val parsed = HeartRateParser.parse(value) ?: return
        Log.d(TAG, "BPM=${parsed.bpm}  RR=${parsed.rrIntervalsMs}")
        if (!_hrSamples.tryEmit(parsed)) {
            Log.w(TAG, "HR sample dropped, buffer full")
        }
    }
}
