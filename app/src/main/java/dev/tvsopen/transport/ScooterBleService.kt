package dev.tvsopen.transport

import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.bluetooth.le.BluetoothLeScanner
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanFilter
import android.bluetooth.le.ScanResult
import android.content.Context
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.ParcelUuid
import android.os.SystemClock
import dev.tvsopen.log.Log
import dev.tvsopen.protocol.Gatt
import dev.tvsopen.protocol.GattConfig
import java.util.UUID
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

enum class ConnectionState { DISCONNECTED, SCANNING, CONNECTING, CONNECTED, RECONNECTING }

val ConnectionState.label: String
    get() = when (this) {
        ConnectionState.DISCONNECTED -> "Disconnected"
        ConnectionState.SCANNING -> "Scanning"
        ConnectionState.CONNECTING -> "Connecting"
        ConnectionState.CONNECTED -> "Connected"
        ConnectionState.RECONNECTING -> "Reconnecting"
    }

data class BleFrame(val direction: Direction, val bytes: ByteArray, val atMillis: Long) {
    enum class Direction { INBOUND, OUTBOUND }
    val hex: String get() = bytes.joinToString(" ") { "%02X".format(it) }
    override fun equals(other: Any?) =
        this === other || (other is BleFrame && direction == other.direction &&
            bytes.contentEquals(other.bytes) && atMillis == other.atMillis)
    override fun hashCode() = ((direction.ordinal * 31 + bytes.contentHashCode()) * 31 + atMillis.hashCode())
}

class ScooterBleService(private val context: Context) {

    private val _state = MutableStateFlow(ConnectionState.DISCONNECTED)
    val state: StateFlow<ConnectionState> = _state.asStateFlow()

    private val _frames = MutableSharedFlow<BleFrame>(replay = 0, extraBufferCapacity = 256)
    val frames: SharedFlow<BleFrame> = _frames.asSharedFlow()

    private val _lastFrameAt = MutableStateFlow(0L)
    val lastFrameAt: StateFlow<Long> = _lastFrameAt.asStateFlow()

    private val writeLock = Mutex()
    @Volatile
    private var gatt: BluetoothGatt? = null
    @Volatile private var writeChar: BluetoothGattCharacteristic? = null
    @Volatile private var retired = false
    private data class PendingWrite(val client: BluetoothGatt, val characteristic: UUID, val result: CompletableDeferred<Int>)
    @Volatile private var pendingWrite: PendingWrite? = null

    private val mainHandler = Handler(Looper.getMainLooper())

    @Volatile
    private var discoveryStarted = false
    private var discoveryAttempts = 0
    private var discoveryRetryPending = false

    private var dropWarned = false
    private var lastWriteFinishedAt = 0L
    @Volatile private var activeScanner: BluetoothLeScanner? = null
    @Volatile private var activeScanCallback: ScanCallback? = null

    val bluetoothManager: BluetoothManager? =
        context.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
    val adapter: BluetoothAdapter? get() = bluetoothManager?.adapter

    fun isBluetoothEnabled(): Boolean = adapter?.isEnabled == true

    fun isSupported(): Boolean =
        context.packageManager.hasSystemFeature("android.hardware.bluetooth_le")

    @SuppressLint("MissingPermission")
    fun connect(address: String, config: GattConfig = GattConfig.DEFAULT): Boolean {
        if (retired || gatt != null) return false
        val a = adapter ?: return false
        if (!a.isEnabled) {
            Log.i(TAG, "Bluetooth disabled; connection deferred")
            return false
        }
        val device: BluetoothDevice = try {
            a.getRemoteDevice(address)
        } catch (e: IllegalArgumentException) {
            Log.w(TAG, "bad address $address: ${e.message}")
            return false
        }
        discoveryAttempts = 0
        discoveryRetryPending = false
        _state.value = ConnectionState.CONNECTING

        val scanner: BluetoothLeScanner? = if (!config.autoConnect) a.bluetoothLeScanner else null
        lateinit var openGatt: () -> Unit
        val scanCallback = if (scanner != null) {
            object : ScanCallback() {
                override fun onScanResult(callbackType: Int, result: ScanResult?) {
                    if (!retired && result?.device?.address.equals(address, ignoreCase = true)) {
                        Log.i(TAG, "saved scooter advertisement found")
                        runCatching { scanner.stopScan(this) }
                        mainHandler.post { openGatt() }
                    }
                }

                override fun onScanFailed(errorCode: Int) {
                    Log.w(TAG, "pre-connect scan failed: $errorCode; falling back to direct GATT")
                    mainHandler.post { openGatt() }
                }
            }
        } else {
            null
        }

        openGatt = { synchronized(this) {
            mainHandler.removeCallbacks(openGatt)
            if (scanCallback != null && scanner != null) {
                runCatching { scanner.stopScan(scanCallback) }
            }
            activeScanner = null
            activeScanCallback = null
            if (!retired && gatt == null && _state.value == ConnectionState.CONNECTING) {
                gatt = try { if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                    device.connectGatt(
                        context,
                        config.autoConnect,
                        gattCallback,
                        BluetoothDevice.TRANSPORT_LE,
                    )
                } else {
                    @Suppress("DEPRECATION")
                    device.connectGatt(context, config.autoConnect, gattCallback)
                } } catch (e: SecurityException) {
                    Log.w(TAG, "GATT open refused: permission unavailable")
                    null
                } catch (e: IllegalStateException) {
                    Log.w(TAG, "GATT open refused: adapter unavailable")
                    null
                }
                if (gatt == null) {
                    Log.w(TAG, "GATT open returned no client")
                    _state.value = ConnectionState.DISCONNECTED
                }
            }
        } }

        if (scanner != null && scanCallback != null && a.isEnabled) {
            val startedScan = runCatching {
                val filter = ScanFilter.Builder().setDeviceAddress(address).build()
                scanner.startScan(listOf(filter), android.bluetooth.le.ScanSettings.Builder().build(), scanCallback)
                true
            }.getOrDefault(false)
            if (startedScan) {
                activeScanner = scanner
                activeScanCallback = scanCallback
                mainHandler.postDelayed(openGatt, PRE_CONNECT_SCAN_MS)
                return true
            }
        }

        openGatt()
        return gatt != null
    }

    // Superseded transport must not open a delayed GATT client.
    @Synchronized
    fun retire() {
        retired = true
        pendingWrite?.result?.complete(-1)
        mainHandler.removeCallbacksAndMessages(null)
    }

    @SuppressLint("MissingPermission")
    suspend fun disconnect() {
        // This transport is single-use; cancel any delayed GATT open first.
        retire()
        val scan = activeScanner
        val callback = activeScanCallback
        if (scan != null && callback != null) {
            runCatching { scan.stopScan(callback) }
            activeScanner = null
            activeScanCallback = null
        }
        writeLock.withLock {
            gatt?.let { closeGatt(it) }
            writeChar = null
        }
        _state.value = ConnectionState.DISCONNECTED
    }

    @SuppressLint("MissingPermission")
    @Synchronized
    private fun closeGatt(g: BluetoothGatt) {
        if (gatt !== g) {
            runCatching { g.close() }
                .onFailure { Log.w(TAG, "gatt close: ${it.message}") }
            return
        }
        pendingWrite?.takeIf { it.client === g }?.result?.complete(-1)
        writeChar = null
        mainHandler.removeCallbacksAndMessages(null)
        activeScanner?.let { scanner ->
            activeScanCallback?.let { callback -> runCatching { scanner.stopScan(callback) } }
        }
        activeScanner = null
        activeScanCallback = null
        gatt = null
        discoveryStarted = false
        discoveryRetryPending = false
        synchronized(cccdLock) { cccdQueue.clear() }
        runCatching { g.close() }
            .onFailure { Log.w(TAG, "gatt close: ${it.message}") }
    }

    suspend fun write(bytes: ByteArray): Boolean = writeLock.withLock {
        if (_state.value == ConnectionState.CONNECTED && writeChar == null) {
            val deadline = SystemClock.elapsedRealtime() + WRITE_READY_WAIT_MS
            while (writeChar == null && gatt != null &&
                _state.value == ConnectionState.CONNECTED &&
                SystemClock.elapsedRealtime() < deadline) {
                delay(50)
            }
        }
        val g = gatt
        val ch = writeChar
        if (retired || g == null || ch == null || _state.value != ConnectionState.CONNECTED) {
            if (!dropWarned) {
                dropWarned = true
                val why = when {
                    g == null -> "no gatt"
                    ch == null -> "no write characteristic"
                    else -> "state is ${_state.value}"
                }
                Log.w(TAG, "link not ready, dropping writes ($why)")
            }
            return@withLock false
        }

        val sinceLast = SystemClock.elapsedRealtime() - lastWriteFinishedAt
        if (sinceLast in 0 until INTER_WRITE_DELAY_MS) {
            delay(INTER_WRITE_DELAY_MS - sinceLast)
        }
        // The link may have dropped during the pacing delay.
        if (retired || gatt !== g || writeChar !== ch || _state.value != ConnectionState.CONNECTED) {
            return@withLock false
        }

        val mode = GattWritePolicy.mode(ch.properties) ?: return@withLock false
        val type = when (mode) {
            GattWriteMode.RESPONSE -> BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
            GattWriteMode.NO_RESPONSE -> BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE
        }
        // Keep a submitted response write serialized even if its caller (e.g.
        // navigation) is cancelled. A timed-out response cannot be correlated
        // with a later operation on the same characteristic: retire the link.
        withContext(NonCancellable) {
            val pending = if (mode == GattWriteMode.RESPONSE)
                PendingWrite(g, ch.uuid, CompletableDeferred()) else null
            val accepted = synchronized(this@ScooterBleService) {
                if (retired || gatt !== g || writeChar !== ch ||
                    _state.value != ConnectionState.CONNECTED) return@synchronized false
                pendingWrite = pending
                try {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                        g.writeCharacteristic(ch, bytes, type) == BluetoothGatt.GATT_SUCCESS
                    } else {
                        @Suppress("DEPRECATION")
                        ch.value = bytes
                        @Suppress("DEPRECATION")
                        ch.writeType = type
                        @Suppress("DEPRECATION")
                        g.writeCharacteristic(ch)
                    }
                } catch (e: SecurityException) {
                    Log.e(TAG, "write refused (permission)")
                    false
                } catch (e: IllegalStateException) {
                    Log.w(TAG, "write refused (adapter state)")
                    false
                }
            }
            try {
                if (!accepted) {
                    Log.w(TAG, "GATT write submission refused (mode=$mode)")
                    return@withContext false
                }
                val status = if (pending == null) BluetoothGatt.GATT_SUCCESS
                    else withTimeoutOrNull(RESPONSE_TIMEOUT_MS) { pending.result.await() }
                if (status == null) {
                    Log.w(TAG, "GATT response timeout; closing ambiguous link")
                    // Do not retry a possibly delivered packet on this client.
                    failSetup(g, "write response timeout")
                    return@withContext false
                }
                val ok = status == BluetoothGatt.GATT_SUCCESS && !retired && g === gatt &&
                    _state.value == ConnectionState.CONNECTED
                if (pending != null && status != BluetoothGatt.GATT_SUCCESS) {
                    Log.w(TAG, "GATT write response status=$status")
                }
                if (ok) {
                    dropWarned = false
                    emit(BleFrame(BleFrame.Direction.OUTBOUND, bytes, System.currentTimeMillis()))
                }
                ok
            } finally {
                if (pendingWrite === pending) pendingWrite = null
                lastWriteFinishedAt = SystemClock.elapsedRealtime()
            }
        }
    }

    private fun emit(frame: BleFrame) {
        _lastFrameAt.value = frame.atMillis
        _frames.tryEmit(frame)
        Log.frame(
            if (frame.direction == BleFrame.Direction.INBOUND) "IN " else "OUT",
            frame.bytes,
            frame.atMillis,
        )
    }

    private val gattCallback = object : BluetoothGattCallback() {

        @SuppressLint("MissingPermission")
        override fun onConnectionStateChange(g: BluetoothGatt, status: Int, newState: Int) {
            // Wait for connectGatt to publish the client before checking identity.
            if (synchronized(this@ScooterBleService) { retired || g !== gatt }) {
                Log.d(TAG, "ignoring connection callback from a stale GATT client")
                runCatching { g.close() }
                return
            }
            when (newState) {
                BluetoothProfile.STATE_CONNECTED -> {
                    if (status != BluetoothGatt.GATT_SUCCESS) {
                        failSetup(g, "connection status=$status")
                        return
                    }
                    Log.i(TAG, "GATT connected (status=$status); negotiating MTU")
                    _state.value = ConnectionState.CONNECTING
                    try {
                        if (g.requestMtu(Gatt.REQUESTED_MTU)) {
                            mainHandler.postDelayed(
                                { startDiscovery(g) },
                                DISCOVERY_FALLBACK_MS,
                            )
                        } else {
                            startDiscovery(g)
                        }
                    } catch (e: SecurityException) {
                        failSetup(g, "post-connect setup permission refused")
                    }
                }

                BluetoothProfile.STATE_DISCONNECTED -> {
                    Log.w(TAG, "GATT disconnected (status=$status, phase=${_state.value})")
                    closeGatt(g)
                    _state.value = ConnectionState.DISCONNECTED
                }
            }
        }

        @SuppressLint("MissingPermission")
        override fun onServicesDiscovered(g: BluetoothGatt, status: Int) {
            if (retired || g !== gatt) return
            if (status != BluetoothGatt.GATT_SUCCESS) {
                retryDiscovery(g, "status=$status")
                return
            }
            val svc = resolveVerifiedService(g)
            if (svc == null) {
                failSetup(g, "no verified SmartXonnect service")
                return
            }
            val ch = svc.getCharacteristic(UUID.fromString(Gatt.WRITE))
            if (ch == null) {
                failSetup(g, "write characteristic missing")
                return
            }
            val mode = GattWritePolicy.mode(ch.properties)
            if (mode == null) {
                failSetup(g, "write characteristic has no supported write mode")
                return
            }
            writeChar = ch
            Log.i(TAG, "GATT write mode=$mode (transport status is not display acknowledgement)")
            Log.i(
                TAG,
                "service ready (${svc.uuid}), write char props=0x${ch.properties.toString(16)}",
            )
            enableNotifications(g, svc)
        }

        override fun onCharacteristicChanged(
            g: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic,
            value: ByteArray,
        ) {
            if (retired || g !== gatt) return
            emit(BleFrame(BleFrame.Direction.INBOUND, value, System.currentTimeMillis()))
        }

        @Deprecated("Superseded by the ByteArray overload on API 33+")
        @Suppress("DEPRECATION")
        override fun onCharacteristicChanged(
            g: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic,
        ) {
            if (retired || g !== gatt) return
            @Suppress("DEPRECATION")
            val v = characteristic.value ?: return
            emit(BleFrame(BleFrame.Direction.INBOUND, v, System.currentTimeMillis()))
        }

        override fun onCharacteristicWrite(g: BluetoothGatt, characteristic: BluetoothGattCharacteristic, status: Int) {
            if (retired || g !== gatt) return
            pendingWrite?.takeIf { it.client === g && it.characteristic == characteristic.uuid }
                ?.result?.complete(status)
        }

        override fun onMtuChanged(g: BluetoothGatt, mtu: Int, status: Int) {
            if (retired || g !== gatt) return
            Log.i(TAG, "MTU=$mtu status=$status")
            startDiscovery(g)
        }

        override fun onDescriptorWrite(
            g: BluetoothGatt,
            descriptor: BluetoothGattDescriptor,
            status: Int,
        ) {
            if (retired || g !== gatt) {
                Log.d(TAG, "ignoring descriptor write from a closed client")
                return
            }
            Log.d(TAG, "descriptor write status=$status")
            if (status != BluetoothGatt.GATT_SUCCESS) {
                failSetup(g, "notification subscription failed: status=$status")
                return
            }
            writeNextCccd(g)
        }
    }

    private val cccdQueue = ArrayDeque<BluetoothGattDescriptor>()
    private val cccdLock = Any()

    @SuppressLint("MissingPermission")
    private fun writeNextCccd(g: BluetoothGatt) {
        if (retired || g !== gatt) return
        val next = synchronized(cccdLock) {
            if (cccdQueue.isNotEmpty()) cccdQueue.removeFirst() else null
        } ?: run {
            if (!retired && g === gatt && writeChar != null) {
                dropWarned = false
                _state.value = ConnectionState.CONNECTED
                Log.i(TAG, "GATT ready: service, write characteristic and notifications configured")
            }
            return
        }
        val ok = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            try {
                g.writeDescriptor(next, BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE) ==
                    BluetoothGatt.GATT_SUCCESS
            } catch (e: SecurityException) {
                Log.e(TAG, "CCCD write refused: ${e.message}")
                false
            }
        } else {
            @Suppress("DEPRECATION")
            next.value = BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
            try {
                @Suppress("DEPRECATION")
                g.writeDescriptor(next)
            } catch (e: SecurityException) {
                Log.e(TAG, "CCCD write refused: ${e.message}")
                false
            }
        }
        if (!ok) {
            // Do not declare the transport ready after a refused subscription.
            failSetup(g, "CCCD write refused")
        }
    }

    @SuppressLint("MissingPermission")
    private fun discoverServices(g: BluetoothGatt): Boolean {
        val ok = try {
            g.discoverServices()
        } catch (e: SecurityException) {
            Log.e(TAG, "discoverServices refused: ${e.message}")
            return false
        }
        if (!ok) Log.w(TAG, "discoverServices refused")
        return ok
    }

    @SuppressLint("MissingPermission")
    private fun startDiscovery(g: BluetoothGatt) {
        if (retired || g !== gatt || discoveryStarted || discoveryRetryPending) return
        discoveryStarted = true
        discoveryAttempts++
        mainHandler.removeCallbacksAndMessages(null)
        if (!discoverServices(g)) retryDiscovery(g, "request refused")
    }

    private fun retryDiscovery(g: BluetoothGatt, reason: String) {
        if (retired || g !== gatt || discoveryRetryPending) return
        if (!RideConnectionPolicy.canRetryDiscovery(discoveryAttempts)) {
            failSetup(g, "service discovery failed after $discoveryAttempts attempts ($reason)")
            return
        }
        discoveryStarted = false
        discoveryRetryPending = true
        Log.w(TAG, "service discovery retry scheduled ($reason)")
        mainHandler.postDelayed({
            if (!retired && g === gatt && _state.value == ConnectionState.CONNECTING) {
                discoveryRetryPending = false
                startDiscovery(g)
            }
        }, DISCOVERY_RETRY_MS)
    }

    private fun failSetup(g: BluetoothGatt, reason: String) {
        if (retired || g !== gatt) return
        Log.w(TAG, "GATT setup failed: $reason")
        closeGatt(g)
        _state.value = ConnectionState.DISCONNECTED
    }

    @SuppressLint("MissingPermission")
    private fun resolveVerifiedService(g: BluetoothGatt): android.bluetooth.BluetoothGattService? {
        val serviceUuid = UUID.fromString(Gatt.SERVICE)
        val writeUuid = UUID.fromString(Gatt.WRITE)
        val readUuid = UUID.fromString(Gatt.READ)

        val exact = g.getService(serviceUuid)
        if (exact != null) {
            val hasBoth = exact.getCharacteristic(writeUuid) != null &&
                exact.getCharacteristic(readUuid) != null
            if (hasBoth) return exact
            Log.e(
                TAG,
                "service $serviceUuid present but a characteristic is missing; " +
                    "refusing the link (hard failure, no fallback)",
            )
            return null
        }

        val byCharacteristics = g.services?.firstOrNull {
            it.getCharacteristic(writeUuid) != null && it.getCharacteristic(readUuid) != null
        }
        if (byCharacteristics == null) {
            Log.e(TAG, "no service exposes both $writeUuid and $readUuid")
        } else {
            Log.w(
                TAG,
                "service UUID $serviceUuid absent; resolved by characteristics on ${byCharacteristics.uuid}",
            )
        }
        return byCharacteristics
    }

    @SuppressLint("MissingPermission")
    private fun enableNotifications(g: BluetoothGatt, svc: android.bluetooth.BluetoothGattService) {
        val pending = ArrayList<BluetoothGattDescriptor>()
        for (uuid in listOf(Gatt.READ, Gatt.DEVICE_INFO)) {
            val ch = svc.getCharacteristic(UUID.fromString(uuid)) ?: continue
            val cccd = ch.getDescriptor(CCCD)
            val canNotify = (ch.properties and BluetoothGattCharacteristic.PROPERTY_NOTIFY) != 0
            if (cccd != null && canNotify) {
                val enabled = runCatching { g.setCharacteristicNotification(ch, true) }.getOrDefault(false)
                if (!enabled) {
                    if (uuid == Gatt.READ) {
                        failSetup(g, "read notification registration refused")
                        return
                    }
                    Log.w(TAG, "optional device-info notification registration refused")
                } else {
                    pending += cccd
                }
            } else if (uuid == Gatt.READ) {
                failSetup(g, "read characteristic has no notification CCCD")
                return
            } else Log.d(TAG, "no notifiable CCCD for optional device info")
        }
        if (pending.isEmpty()) {
            failSetup(g, "no notification descriptors queued")
            return
        }
        synchronized(cccdLock) {
            cccdQueue.clear()
            cccdQueue.addAll(pending)
        }
        writeNextCccd(g)
    }

    companion object {
        private const val TAG = "ScooterBle"
        private const val DISCOVERY_FALLBACK_MS = 2500L
        private const val DISCOVERY_RETRY_MS = 750L
        private const val WRITE_READY_WAIT_MS = 2_000L
        private const val RESPONSE_TIMEOUT_MS = 2_000L
        private const val INTER_WRITE_DELAY_MS = 120L
        private const val PRE_CONNECT_SCAN_MS = 1200L

        val CCCD: UUID = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")

        fun looksValid(bytes: ByteArray): Boolean {
            if (bytes.size < 3) return false
            val start = bytes[0].toInt() and 0xFF
            return start == 0x5A || start == 0x5B || start == 0x9A || start == 0x9B
        }

        fun parcelUuid(uuid: String): ParcelUuid = ParcelUuid(UUID.fromString(uuid))
    }
}
