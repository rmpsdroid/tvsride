package dev.tvsopen.transport

import android.Manifest
import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Intent
import android.content.pm.PackageManager
import android.location.Location
import android.location.LocationManager
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import dev.tvsopen.log.Log
import dev.tvsopen.nav.MapsNotificationListener
import dev.tvsopen.nav.NavInstruction
import dev.tvsopen.nav.NavigationBridge
import dev.tvsopen.nav.MessageTextFormatter
import dev.tvsopen.prefs.RidePrefs
import dev.tvsopen.protocol.ClusterFrames
import dev.tvsopen.protocol.DashState
import dev.tvsopen.protocol.DriverRegistry
import dev.tvsopen.protocol.NtorqDriver
import dev.tvsopen.protocol.OutboundId
import dev.tvsopen.protocol.PacketBuilder
import dev.tvsopen.protocol.ProtocolDriver
import dev.tvsopen.protocol.VehicleModel
import dev.tvsopen.session.ClusterAlert
import dev.tvsopen.session.ParkedInfo
import dev.tvsopen.session.Session
import android.telephony.TelephonyManager
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.withTimeoutOrNull
import java.util.Locale
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.withContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * Keeps the BLE link and the HUD alive for as long as the session runs.
 */
class RideService : android.app.Service() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var bridge: NavigationBridge? = null
    @Volatile private var ble: ScooterBleService? = null
    private var linkJob: Job? = null
    private var transportCloseJob: Job? = null
    private var transportStart: CompletableDeferred<Boolean>? = null
    private var lastModel: VehicleModel = VehicleModel.NTORQ
    private var lastAddress: String? = null
    private var driver: ProtocolDriver? = null
    private var mediaKeys: MediaKeys? = null
    private var callButtons: CallButtons? = null
    private var lastCallSwitch = 0
    private var reconnectJob: Job? = null
    private var reconnectAttempt = 0
    @Volatile private var tearingDown = false
    private var linkWakeLock: android.os.PowerManager.WakeLock? = null
    private var reconnectWakeLock: android.os.PowerManager.WakeLock? = null
    private var hadLiveLink = false
    private var telephonyCallMonitor: TelephonyCallMonitor? = null
    private var callFallbackJob: Job? = null
    @Volatile private var pendingMessageAlert: ClusterAlert? = null
    private var pendingMessageAtMs: Long = 0L
    private var lastSentMessageSignature: String? = null
    private var disconnectFinalizeJob: Job? = null
    @Volatile private var diagnosticJob: Job? = null
    @Volatile private var simState: Int? = null

    private fun holdWakeLock() {
        if (linkWakeLock?.isHeld == true) return
        val pm = getSystemService(android.os.PowerManager::class.java) ?: return
        linkWakeLock = pm.newWakeLock(
            android.os.PowerManager.PARTIAL_WAKE_LOCK, "TVSRide:link",
        ).apply {
            setReferenceCounted(false)
            acquire()
        }
        Log.i(TAG, "wake lock held for link lifetime")
    }

    private fun releaseWakeLock() {
        runCatching { if (linkWakeLock?.isHeld == true) linkWakeLock?.release() }
        linkWakeLock = null
    }

    /**
     * Keep the CPU awake for the first few short reconnect windows. Without
     * this, Android can defer the coroutine delay while the screen is off:
     * the log showed a 5-second retry not running for ~96 seconds. The timeout
     * is bounded and later long-backoff attempts rely on companion presence.
     */
    private fun holdReconnectWakeLock(timeoutMs: Long) {
        val pm = getSystemService(android.os.PowerManager::class.java) ?: return
        val lock = reconnectWakeLock ?: pm.newWakeLock(
            android.os.PowerManager.PARTIAL_WAKE_LOCK,
            "TVSRide:reconnect",
        ).apply {
            setReferenceCounted(false)
        }.also { reconnectWakeLock = it }
        if (!lock.isHeld) {
            lock.acquire(timeoutMs.coerceAtLeast(1_000L))
            Log.i(TAG, "reconnect wake lock held for ${timeoutMs}ms")
        }
    }

    private fun releaseReconnectWakeLock() {
        runCatching {
            if (reconnectWakeLock?.isHeld == true) reconnectWakeLock?.release()
        }
        reconnectWakeLock = null
    }

    override fun onCreate() {
        super.onCreate()
        Log.enableFileSink(java.io.File(filesDir, "logs"))
        Session.attachRideLog(applicationContext)
        telephonyCallMonitor = TelephonyCallMonitor(applicationContext) { callState ->
            simState = callState
            if (callState != TelephonyManager.CALL_STATE_IDLE) diagnosticJob?.cancel()
            when (callState) {
                TelephonyManager.CALL_STATE_RINGING -> {
                    val mirrorCalls = RidePrefs.load(applicationContext).mirrorPhoneCalls
                    Session.setSimCallRinging(mirrorCalls)
                    callFallbackJob?.cancel()
                    callFallbackJob = if (mirrorCalls) scope.launch {
                        delay(CALL_NOTIFICATION_GRACE_MS)
                        if (Session.onSimIncomingAlert(
                                ClusterAlert(
                                    kind = ClusterAlert.Kind.CALL,
                                    title = "Incoming call",
                                    key = "telephony-sim-call",
                                ),
                                fallbackOnly = true,
                            )
                        ) Log.i(TAG, "SIM ringing fallback published after notification wait")
                    } else null
                }
                TelephonyManager.CALL_STATE_IDLE, TelephonyManager.CALL_STATE_OFFHOOK -> {
                    callFallbackJob?.cancel()
                    callFallbackJob = null
                    Session.setSimCallRinging(false)
                    Log.i(TAG, "SIM incoming banner closed (state=$callState)")
                }
            }
        }.also { it.start() }
        Log.i(TAG, "service created (v${dev.tvsopen.BuildConfig.VERSION_NAME}, sdk ${android.os.Build.VERSION.SDK_INT})")

        try {
            startForeground(NOTIF_ID, buildNotification("Starting…"))
        } catch (e: SecurityException) {
            Log.e(TAG, "cannot enter foreground: ${e.message}")
            Log.e(TAG, "BLUETOOTH_CONNECT/SCAN not granted; stopping rather than idling")
            stopSelf()
            return
        }
    }

    private fun enterForeground() {
        runCatching { startForeground(NOTIF_ID, buildNotification("Connecting…")) }
            .onFailure { Log.w(TAG, "foreground still refused: ${it.message}") }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_CONNECT -> {
                val address = intent.getStringExtra(EXTRA_ADDRESS)
                if (address.isNullOrBlank()) {
                    Log.w(TAG, "connect requested without an address; ignoring")
                } else {
                    val model = intent.getStringExtra(EXTRA_MODEL)
                        ?.let { runCatching { VehicleModel.valueOf(it) }.getOrNull() }
                        ?: VehicleModel.NTORQ
                    connect(address, model)
                }
            }
            ACTION_FIND_MY -> {
                Log.i(TAG, "Find My Vehicle requested (connected=${ble?.state?.value == ConnectionState.CONNECTED})")
                bridge?.setFindMyScooter(true)
            }
            ACTION_STOP_FIND_MY -> {
                Log.i(TAG, "Find My Vehicle stop requested")
                bridge?.setFindMyScooter(false)
            }
            ACTION_START_NAV -> { diagnosticJob?.cancel(); bridge?.startNavigation() }
            ACTION_CLUSTER_TEST -> startClusterTest(intent.getStringExtra(EXTRA_TEST))
            ACTION_CLEAR_CLUSTER_TEST -> diagnosticJob?.cancel()
            ACTION_STOP_NAV -> bridge?.stopNavigation()
            ACTION_UPDATE_RIDER_NAME -> sendRiderNameIfConnected()
            ACTION_SET_BRIGHTNESS -> {
                val level = intent.getIntExtra(EXTRA_VALUE, 3)
                sendBrightnessIfConnected(level)
            }
            ACTION_SET_CALIBRATION -> {
                val cmd = intent.getIntExtra(EXTRA_CAL_CMD, -1)
                val seconds = intent.getIntExtra(EXTRA_VALUE, 0)
                if (cmd >= 0) sendCalibrationIfConnected(cmd, seconds)
            }
            ACTION_DISCONNECT -> {
                teardown()
                stopSelf()
                return START_NOT_STICKY
            }
            null -> Unit
            else -> resumeLastConnection()
        }
        return START_STICKY
    }

    private fun resumeLastConnection() {
        val prefs = RidePrefs.load(this)
        val address = prefs.lastAddress
        if (address.isNullOrBlank()) {
            Log.i(TAG, "sticky restart with no remembered cluster; idling")
            return
        }
        if (!prefs.resumeOnBoot && ble?.let { it.state.value == ConnectionState.CONNECTED } != true) {
            Log.i(TAG, "sticky restart; not resuming (resume-on-boot is off)")
            return
        }
        val model = prefs.lastModelId
            ?.let { runCatching { VehicleModel.valueOf(it) }.getOrNull() }
            ?: VehicleModel.NTORQ
        Log.i(TAG, "sticky restart; resuming $address")
        connect(address, model)
    }

    @Synchronized
    fun connect(address: String, model: VehicleModel, fromReconnect: Boolean = false): Boolean {
        val currentState = effectiveConnectionState()
        if (RideConnectionPolicy.isDuplicateActiveConnection(
                currentAddress = lastAddress,
                currentModel = lastModel,
                currentState = currentState,
                requestedAddress = address,
                requestedModel = model,
            )
        ) {
            Log.d(TAG, "duplicate connect ignored (same vehicle; state=$currentState)")
            return true
        }

        diagnosticJob?.cancel()
        transportStart?.cancel()
        linkJob?.cancel()
        linkJob = null
        if (!fromReconnect) {
            reconnectJob?.cancel()
            reconnectJob = null
            releaseReconnectWakeLock()
            reconnectAttempt = 0
        }
        tearingDown = false
        bridge?.stopKeepalive()
        bridge?.stopNavigation()

        enterForeground()
        ble?.let { old ->
            old.retire()
            // Chain physical closes across rapid selections. The replacement
            // transport may exist in memory, but must not open GATT yet.
            val priorClose = transportCloseJob
            transportCloseJob = scope.launch(NonCancellable) {
                priorClose?.join()
                runCatching { old.disconnect() }
                    .onFailure { Log.w(TAG, "previous transport close failed: ${it.message}") }
            }
        }
        ble = null
        val transport = ScooterBleService(applicationContext).also { ble = it }
        val driver = if (model.sharesNtorqProtocol()) {
            NtorqDriver()
        } else {
            DriverRegistry.forModel(model)
        }
        val b = NavigationBridge(transport, scope, driver)
        bridge = b
        this.driver = driver
        mediaKeys = mediaKeys ?: MediaKeys(applicationContext)
        callButtons = callButtons ?: CallButtons(applicationContext)
        lastCallSwitch = 0
        lastModel = model
        lastAddress = address
        RidePrefs.load(this).updateLastConnection(address, model.name)

        Session.onConnection(ConnectionState.CONNECTING, model, address)
        Log.i(TAG, "connecting to ${model.displayName} at $address")
        notify("Connecting to ${model.displayName}…")

        val previousClose = transportCloseJob
        val startGate = CompletableDeferred<Boolean>()
        transportStart = startGate
        linkJob = scope.launch {
            previousClose?.join()
            val started = synchronized(this@RideService) {
                if (ble !== transport || tearingDown) return@launch
                try {
                    transport.connect(address)
                } catch (e: SecurityException) {
                    Log.e(TAG, "connect refused (permission?): ${e.message}")
                    false
                }
            }
            if (!started) {
                runCatching { transport.disconnect() }
                synchronized(this@RideService) {
                    if (ble !== transport || tearingDown) return@launch
                    val reason = if (transport.adapter == null) "no Bluetooth adapter" else "retrying BLE link"
                    Log.w(TAG, "connect not started: $reason")
                    notify("Waiting for scooter ($reason)…")
                    Session.onConnection(ConnectionState.DISCONNECTED, model, address)
                    startGate.complete(false)
                    if (transport.adapter != null) scheduleReconnect(address, model, transport)
                }
                return@launch
            }
            startGate.complete(true)

            // Link state collection begins only after the old client closed.
            launch {
                delay(CONNECT_ATTEMPT_TIMEOUT_MS)
                if (transport.state.value == ConnectionState.CONNECTING ||
                    transport.state.value == ConnectionState.SCANNING
                ) {
                    Log.w(TAG, "GATT setup timed out before service/notification readiness")
                    runCatching { transport.disconnect() }
                }
            }
            launch {
                Session.hud.collect { hud ->
                    b.onInstruction(
                        NavInstruction(
                            title = hud.instructionTitle.orEmpty(),
                            street = hud.street.orEmpty(),
                            distanceMeters = hud.distanceMeters,
                            etaMinutes = hud.etaMinutes,
                            pictogram = hud.pictogramId,
                            provider = hud.provider.orEmpty(),
                        ).takeIf { hud.active },
                    )
                }
            }
            launch {
                transport.frames.collect { frame ->
                    if (ble !== transport || tearingDown || frame.direction != BleFrame.Direction.INBOUND) return@collect
                    val response = driver.buildChallengeResponse(frame.bytes)
                    if (response != null) {
                        Log.i(TAG, "answering cluster challenge")
                        transport.write(response)
                    } else {
                        val decoded = driver.decode(frame.bytes)
                        if (decoded != null) {
                            Session.onFrame(decoded)
                            handleClusterButton(driver, decoded)
                        }
                    }
                }
            }
            launch {
                transport.state.collect { st ->
                    synchronized(this@RideService) {
                    if (ble !== transport || tearingDown) return@collect
                    Session.onConnection(st, model, address)
                    Log.d(TAG, "state -> $st")
                    when (st) {
                        ConnectionState.CONNECTED -> {
                            disconnectFinalizeJob?.cancel()
                            disconnectFinalizeJob = null
                            reconnectJob?.cancel()
                            reconnectJob = null
                            releaseReconnectWakeLock()
                            reconnectAttempt = 0
                            hadLiveLink = true
                            notify("Connected to ${model.displayName}")
                            holdWakeLock()
                            if (RidePrefs.load(this@RideService).navigationMirroring) {
                                b.startNavigation()
                                MapsNotificationListener.replayActiveOnConnect()
                            }
                            applySavedClusterSettings()
                            if (driver.capabilities.keepalive) {
                                b.startKeepalive {
                                    DashState(
                                        timeMillis = System.currentTimeMillis(),
                                        batteryBars = batteryBars(),
                                        signalBars = 4,
                                    )
                                }
                            }
                        }
                        ConnectionState.DISCONNECTED -> {
                            diagnosticJob?.cancel()
                            b.stopKeepalive()
                            b.stopNavigation()
                            releaseWakeLock()
                            notify("Disconnected")
                            disconnectFinalizeJob?.cancel()
                            disconnectFinalizeJob = scope.launch {
                                delay(RIDE_DISCONNECT_GRACE_MS)
                                if (Session.finalizePendingRide()) {
                                    recordParkedIfPossible()
                                }
                            }
                            scheduleReconnect(address, model, transport)
                        }
                        else -> Unit
                    }
                    }
                }
            }
            launch {
                var lastConnectedAlert: ClusterAlert? = null
                var messageReplayJob: Job? = null

                fun startMessageReplay() {
                    if (messageReplayJob?.isActive == true) return
                    messageReplayJob = launch {
                        while (transport.state.value == ConnectionState.CONNECTED) {
                            // Coalesce Samsung/WhatsApp notification updates
                            // before sending. Updates no longer cancel the
                            // previous message's repeat sequence.
                            delay(MESSAGE_ALERT_DEBOUNCE_MS)
                            val next = pendingMessageIfFresh() ?: break
                            val signature = messageSignature(next)
                            if (signature == lastSentMessageSignature) {
                                if (pendingMessageAlert?.let(::messageSignature) == signature) {
                                    pendingMessageAlert = null
                                    break
                                }
                                // A newer message may have arrived while the
                                // previous alert was finishing; do not drop it.
                                continue
                            }

                            val frames = buildMessageFrames(driver, next)
                            if (frames.isEmpty()) break
                            var complete = true
                            repeat(MESSAGE_ALERT_REPEAT_COUNT) { index ->
                                for ((row, frame) in frames.withIndex()) {
                                    val accepted = transport.state.value == ConnectionState.CONNECTED && transport.write(frame)
                                    Log.i(TAG, "message TX repeat=${index + 1} row=${row + 1} header=${frameHeader(frame)} bytes=${frame.size} accepted=$accepted")
                                    if (!accepted) {
                                        complete = false
                                        break
                                    }
                                }
                                if (!complete) return@launch
                                if (index < MESSAGE_ALERT_REPEAT_COUNT - 1) {
                                    delay(MESSAGE_ALERT_REPEAT_INTERVAL_MS)
                                }
                            }

                            lastSentMessageSignature = signature
                            if (pendingMessageAlert?.let(::messageSignature) == signature) {
                                pendingMessageAlert = null
                            }
                            // Submission is finished, not a hardware display ACK.
                            // Release only this exact message; a newer notification
                            // with the same Android key or a ringing call must survive.
                            Session.completeMessage(next)
                            Log.i(
                                TAG,
                                "cluster message alert replayed " +
                                    "($MESSAGE_ALERT_REPEAT_COUNT sends, ${frames.size} rows)",
                            )
                        }
                    }
                }

                // Observe both values together. Keep a pending message while
                // BLE is disconnected so a short reconnect gap does not lose it.
                combine(Session.alert, transport.state) { alert, state ->
                    alert to state
                }.collect { (alert, state) ->
                    if (state != ConnectionState.CONNECTED) {
                        if (alert?.callSummary == true) Session.clearAlert(alert.key)
                        else if (alert?.kind == ClusterAlert.Kind.MESSAGE) rememberPendingMessage(alert)
                        messageReplayJob?.cancel()
                        messageReplayJob = null
                        return@collect
                    }

                    if (alert != null) diagnosticJob?.cancelAndJoin()

                    if (lastConnectedAlert?.kind == ClusterAlert.Kind.CALL &&
                        alert?.kind != ClusterAlert.Kind.CALL
                    ) {
                        sendCallEnded(driver, transport)
                    }

                    when (alert?.kind) {
                        ClusterAlert.Kind.CALL -> {
                            messageReplayJob?.cancelAndJoin()
                            messageReplayJob = null
                            // Session owns any message that arrived during the
                            // call and will restore it when the call ends.
                            pendingMessageAlert = null
                            sendAlert(driver, transport, alert)
                        }
                        ClusterAlert.Kind.MESSAGE -> {
                            if (alert.callSummary) {
                                // Optional summaries are text, never native incoming caller frames.
                                // Send once on this link only; never add to reconnect queue.
                                if (System.currentTimeMillis() - alert.messagePostedAtMs in 0..5_000L) {
                                    messageReplayJob?.cancelAndJoin()
                                    messageReplayJob = null
                                    for (frame in buildMessageFrames(driver, alert)) {
                                        if (Session.alert.value != alert || transport.state.value != ConnectionState.CONNECTED) break
                                        val accepted = transport.write(frame)
                                        Log.i(TAG, "call summary TX header=${frameHeader(frame)} accepted=$accepted")
                                    }
                                }
                            } else {
                                rememberPendingMessage(alert)
                                startMessageReplay()
                            }
                        }
                        null -> {
                            if (pendingMessageIfFresh() != null &&
                                lastConnectedAlert?.kind != ClusterAlert.Kind.CALL
                            ) {
                                startMessageReplay()
                            }
                        }
                    }
                    lastConnectedAlert = alert
                }
            }
            launch {
                b.hud.collect { h ->
                    Session.onHud { it.copy(framesSent = h.framesSent, lastError = h.lastError) }
                }
            }
        }
        return true
    }

    private fun batteryBars(): Int {
        val pct = android.os.BatteryManager.BATTERY_PROPERTY_CAPACITY
        val level = getSystemService(android.os.BatteryManager::class.java)
            ?.getIntProperty(pct) ?: -1
        if (level < 0) return 0
        return (level / 20).coerceIn(0, 5)
    }

    /**
     * Pushes saved rider greeting, backlight brightness, and calibration timers
     * sequentially right after connection so user settings persist across ignition cycles.
     */
    private fun applySavedClusterSettings() {
        val prefs = RidePrefs.load(this)
        val transport = ble ?: return
        val drv = driver ?: return
        if (transport.state.value != ConnectionState.CONNECTED) return

        scope.launch {
            val name = prefs.riderName
            if (!name.isNullOrBlank()) {
                drv.buildRiderName(name)?.let { frame ->
                    if (transport.write(frame)) Log.i(TAG, "rider name sent (${name.length} chars)")
                    delay(150)
                }
            }

            if (drv.capabilities.brightness) {
                val lvl = prefs.clusterBrightness
                drv.buildBrightness(lvl)?.let { frame ->
                    if (transport.write(frame)) Log.i(TAG, "auto-applied cluster brightness=$lvl")
                    delay(150)
                }
            }

            if (drv.capabilities.calibration) {
                prefs.followMeTimerSec?.let { sec ->
                    val frame = drv.buildCalibration(
                        ClusterFrames.CalibrationCommand.FOLLOW_ME_HEADLAMP_TIMER,
                        sec,
                    ) ?: ClusterFrames.calibration(
                        ClusterFrames.CalibrationCommand.FOLLOW_ME_HEADLAMP_TIMER,
                        sec,
                    )
                    if (transport.write(frame)) Log.i(TAG, "auto-applied follow-me headlamp=${sec}s")
                    delay(150)
                }

                prefs.idleStopTimerSec?.let { sec ->
                    val frame = drv.buildCalibration(
                        ClusterFrames.CalibrationCommand.IDLE_START_STOP_TIMER,
                        sec,
                    ) ?: ClusterFrames.calibration(
                        ClusterFrames.CalibrationCommand.IDLE_START_STOP_TIMER,
                        sec,
                    )
                    if (transport.write(frame)) Log.i(TAG, "auto-applied idle start-stop=${sec}s")
                }
            }
        }
    }

    private fun sendRiderNameIfConnected() {
        val name = RidePrefs.load(this).riderName
        val transport = ble
        val drv = driver
        if (name.isNullOrBlank() || transport == null || drv == null) return
        if (transport.state.value != ConnectionState.CONNECTED) {
            Log.i(TAG, "rider name saved; will send on next connection")
            return
        }
        val frame = drv.buildRiderName(name) ?: return
        scope.launch {
            if (transport.write(frame)) Log.i(TAG, "rider name sent (${name.length} chars)")
        }
    }

    private fun sendBrightnessIfConnected(level: Int) {
        val transport = ble ?: return
        val drv = driver ?: return
        if (transport.state.value != ConnectionState.CONNECTED) return
        val frame = drv.buildBrightness(level) ?: return
        scope.launch {
            if (transport.write(frame)) Log.i(TAG, "cluster brightness set to $level")
        }
    }

    private fun sendCalibrationIfConnected(command: Int, value: Int) {
        val transport = ble ?: return
        val drv = driver ?: return
        if (transport.state.value != ConnectionState.CONNECTED) return
        val frame = drv.buildCalibration(command, value)
            ?: ClusterFrames.calibration(command, value)
        scope.launch {
            if (transport.write(frame)) Log.i(TAG, "calibration cmd=$command val=$value sent")
        }
    }

    private fun rememberPendingMessage(alert: ClusterAlert) {
        if (alert.callSummary) return
        val signature = messageSignature(alert)
        if (signature == lastSentMessageSignature) return
        pendingMessageAlert = alert
        pendingMessageAtMs = System.currentTimeMillis()
    }

    private fun pendingMessageIfFresh(): ClusterAlert? {
        val pending = pendingMessageAlert ?: return null
        if (System.currentTimeMillis() - pendingMessageAtMs > MAX_PENDING_MESSAGE_AGE_MS) {
            pendingMessageAlert = null
            return null
        }
        return pending
    }

    private fun messageSignature(alert: ClusterAlert): String = listOf(
        alert.key,
        alert.messageSender.orEmpty(),
        alert.messageBody.orEmpty(),
        alert.title,
        alert.messagePostedAtMs.toString(),
    ).joinToString("|")

    private fun buildMessageFrames(
        driver: ProtocolDriver,
        alert: ClusterAlert,
    ): List<ByteArray> {
        if (driver.capabilities.textMessages) {
            val sender = MessageTextFormatter.senderForCluster(alert.messageSender)
            val body = alert.messageBody?.trim()?.takeIf { it.isNotBlank() }
            val frames = mutableListOf<ByteArray>()
            val senderFrame = sender?.let { driver.buildTextRow(0, it) }
            if (senderFrame != null) frames += senderFrame
            val bodyRow = if (senderFrame != null) 1 else 0
            body?.let { driver.buildTextRow(bodyRow, it) }?.let(frames::add)
            if (frames.isNotEmpty()) return frames
        }

        val text = alert.title.take(17)
        val frame = driver.buildSms(text) ?: PacketBuilder.textRow(OutboundId.SMS, text)
        return listOf(frame)
    }

    private fun frameHeader(frame: ByteArray): String =
        frame.take(2).joinToString("") { "%02X".format(it.toInt() and 0xFF) }

    private fun clusterTestBlockReason(transport: ScooterBleService): String? {
        val telemetry = Session.telemetry.value
        val age = System.currentTimeMillis() - telemetry.lastSpeedAt
        return when {
            ble !== transport || tearingDown -> "link changing"
            lastModel != VehicleModel.JUPITER_110 -> "Jupiter 110 required"
            transport.state.value != ConnectionState.CONNECTED ||
                Session.connection.value.state != ConnectionState.CONNECTED -> "not connected"
            telemetry.speedKmh != 0 -> "zero speed required"
            age !in 0..5_000L -> "speed telemetry stale"
            RidePrefs.load(applicationContext).navigationMirroring -> "turn navigation mirroring off"
            Session.hud.value.active -> "active navigation route"
            simState != TelephonyManager.CALL_STATE_IDLE -> "SIM not confirmed idle"
            Session.alert.value != null -> "active phone alert"
            pendingMessageIfFresh() != null -> "pending message replay"
            else -> null
        }
    }

    private fun testAllowed(transport: ScooterBleService): Boolean {
        val reason = clusterTestBlockReason(transport) ?: return true
        Log.i(TAG, "cluster test interrupted: $reason")
        return false
    }

    @Synchronized
    private fun startClusterTest(raw: String?) {
        val test = ClusterDisplayTest.values().firstOrNull { it.name == raw } ?: return
        if (diagnosticJob?.isCompleted == false) {
            Log.i(TAG, "cluster test ignored: another test running")
            return
        }
        val transport = ble
        val activeDriver = driver
        if (transport == null || activeDriver == null) {
            Session.setClusterTestStatus("Blocked: no active transport")
            Log.i(TAG, "cluster test blocked: no active transport")
            return
        }
        val reason = clusterTestBlockReason(transport)
        if (reason != null) {
            Session.setClusterTestStatus("Blocked: $reason")
            Log.i(TAG, "cluster test blocked: $reason")
            return
        }
        val rounds = ClusterDisplayTest.rounds(test, activeDriver)
        val totalFrames = rounds.sumOf { it.size }
        if (rounds.isEmpty() || rounds.any { it.isEmpty() }) {
            Session.setClusterTestStatus("Blocked: no supported frames")
            return
        }
        Session.setClusterTestStatus("Running: ${test.label}")
        val job = scope.launch(start = CoroutineStart.LAZY) {
            var accepted = 0
            var completed = false
            try {
                for ((round, frames) in rounds.withIndex()) {
                    for ((index, frame) in frames.withIndex()) {
                        if (!testAllowed(transport)) return@launch
                        val ok = transport.write(frame)
                        if (ok) accepted++
                        val sub = if (frameHeader(frame) == "5B43") frame[2].toInt() and 0xFF else -1
                        Log.i(TAG, "cluster test ${test.name} repeat=${round + 1} frame=${index + 1} header=${frameHeader(frame)} sub=$sub bytes=${frame.size} accepted=$ok")
                        if (!ok) return@launch
                    }
                    if (round < rounds.lastIndex) {
                        repeat(test.intervalMs / 250) {
                            delay(250L)
                            if (!testAllowed(transport)) return@launch
                        }
                    }
                }
                // Keep the usual connection keepalive running. Stop testing if
                // the scooter moves, data becomes stale, a call or nav starts.
                repeat(test.observationMs / 250) {
                    delay(250L)
                    if (!testAllowed(transport)) return@launch
                }
                completed = true
            } finally {
                // Only clear on the same connected link; never replay test data.
                // Cancellation is bounded by transport.write's own pacing.
                withContext(NonCancellable) {
                    if (ble === transport && transport.state.value == ConnectionState.CONNECTED) {
                        val clears = ClusterDisplayTest.clearFrames(test, activeDriver)
                        for (frame in clears) {
                            if (ble !== transport || transport.state.value != ConnectionState.CONNECTED) break
                            val ok = transport.write(frame)
                            Log.i(TAG, "cluster test clear header=${frameHeader(frame)} accepted=$ok")
                        }
                    }
                    Session.setClusterTestStatus(
                        "${test.label}: ${if (completed) "finished" else "stopped"}; $accepted/$totalFrames accepted. Check cluster visually."
                    )
                    Log.i(TAG, "cluster test ${test.name} finished=$completed accepted=$accepted")
                }
            }
        }
        diagnosticJob = job
        job.invokeOnCompletion {
            if (diagnosticJob === job && Session.clusterTestStatus.value.startsWith("Running:")) {
                Session.setClusterTestStatus("Test stopped; no display confirmation")
            }
        }
        job.start()
    }

    private fun isGenericCallerLabel(value: String): Boolean =
        value.trim().lowercase(Locale.ROOT) in setOf(
            "incoming call",
            "call",
            "unknown",
            "unknown caller",
            "private number",
            "unknown number",
        )

    private suspend fun sendAlert(
        driver: ProtocolDriver,
        transport: ScooterBleService,
        alert: ClusterAlert,
    ) {
        when (alert.kind) {
            ClusterAlert.Kind.CALL -> {
                val number = alert.callerNumber.orEmpty()
                val name = alert.callerName?.takeUnless(::isGenericCallerLabel)
                if (number.isBlank() && name.isNullOrBlank()) {
                    val text = alert.title.takeIf { it.isNotBlank() } ?: "Incoming call"
                    val frame = driver.buildTextRow(0, text)
                        ?: PacketBuilder.textRow(OutboundId.TEXT_ROW1, text)
                    if (transport.write(frame)) {
                        Log.i(TAG, "cluster generic call text written")
                    } else {
                        Log.w(TAG, "cluster generic call text write failed")
                    }
                    return
                }

                val frames = driver.buildCallerFrames(number, alert.callerCountryCode, name)
                if (frames.isNotEmpty()) {
                    var written = 0
                    val startedAt = android.os.SystemClock.elapsedRealtime()
                    for ((index, frame) in frames.withIndex()) {
                        val accepted = transport.write(frame)
                        if (accepted) written++
                        // Header metadata only; never log caller bytes or text.
                        val header = frame.take(2).joinToString("") { "%02X".format(it.toInt() and 0xFF) }
                        val subId = if (header == "5B43" && frame.size == 21) {
                            "%02X".format(frame[2].toInt() and 0xFF)
                        } else "n/a"
                        Log.i(TAG, "caller TX ${index + 1}/${frames.size} header=$header sub=$subId bytes=${frame.size} accepted=$accepted")
                    }
                    Log.i(TAG, "caller TX elapsed=${android.os.SystemClock.elapsedRealtime() - startedAt}ms; cluster rendering unverified")
                    if (written == frames.size) {
                        Log.i(TAG, "cluster call alert written ($written caller frames; details redacted)")
                    } else {
                        Log.w(TAG, "cluster call alert write incomplete ($written/${frames.size} frames)")
                    }
                } else {
                    val text = listOfNotNull(
                        name?.takeIf { it.isNotBlank() },
                        number.takeIf { it.isNotBlank() },
                    ).joinToString(" ").ifBlank { alert.title }
                    val frame = driver.buildTextRow(0, text)
                        ?: PacketBuilder.textRow(OutboundId.TEXT_ROW1, text)
                    if (transport.write(frame)) {
                        Log.i(TAG, "cluster generic call text written")
                    } else {
                        Log.w(TAG, "cluster generic call text write failed")
                    }
                }
            }
            ClusterAlert.Kind.MESSAGE -> {
                val frames = buildMessageFrames(driver, alert)
                for (frame in frames) transport.write(frame)
                Log.i(TAG, "cluster message alert sent (${frames.size} text rows)")
            }
        }
    }

    private suspend fun sendCallEnded(driver: ProtocolDriver, transport: ScooterBleService) {
        val frames = driver.buildCallEndedFrames()
        if (frames.isEmpty()) {
            Log.d(TAG, "driver has no caller-clear frame")
            return
        }
        var written = 0
        for (frame in frames) {
            if (transport.write(frame)) written++
        }
        if (written == frames.size) {
            Log.i(TAG, "cluster call alert cleared ($written caller-clear frames)")
        } else {
            Log.w(TAG, "cluster call clear incomplete ($written/${frames.size} frames)")
        }
    }

    private fun recordParkedIfPossible() {
        if (!hadLiveLink) return
        hadLiveLink = false
        val fine = ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_FINE_LOCATION) ==
            PackageManager.PERMISSION_GRANTED
        val coarse = ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_COARSE_LOCATION) ==
            PackageManager.PERMISSION_GRANTED
        if (!fine && !coarse) {
            Log.i(TAG, "parked spot not recorded: no location permission")
            return
        }
        val lm = getSystemService(LocationManager::class.java) ?: return
        val loc = bestLastLocation(lm) ?: run {
            Log.i(TAG, "parked spot not recorded: no recent location fix")
            return
        }
        val label = String.format(Locale.US, "%.5f, %.5f", loc.latitude, loc.longitude)
        val info = ParkedInfo(System.currentTimeMillis(), label, null)
        RidePrefs.load(this).saveParked(info.atMillis, info.label)
        Session.onParked(info)
        Log.i(TAG, "parked spot saved: $label")
    }

    @SuppressLint("MissingPermission")
    private fun bestLastLocation(lm: LocationManager): Location? {
        val providers = listOf(
            LocationManager.GPS_PROVIDER,
            LocationManager.NETWORK_PROVIDER,
            LocationManager.PASSIVE_PROVIDER,
        )
        var best: Location? = null
        for (provider in providers) {
            val loc = runCatching {
                val enabled = provider == LocationManager.PASSIVE_PROVIDER || lm.isProviderEnabled(provider)
                if (enabled) lm.getLastKnownLocation(provider) else null
            }.getOrNull() ?: continue
            if (best == null || loc.time > best!!.time) best = loc
        }
        return best
    }

    private fun handleClusterButton(driver: ProtocolDriver, frame: dev.tvsopen.protocol.DecodedFrame) {
        if (frame.dataId == 0x6B && driver.capabilities.musicKeys) {
            val cmd = frame.field(dev.tvsopen.protocol.Field.MUSIC_COMMAND)?.toInt() ?: return
            mediaKeys?.handle(cmd)
            return
        }
        if (frame.dataId == 0x10 && driver.capabilities.callButtons) {
            val sw = frame.field(dev.tvsopen.protocol.Field.SWITCH_STATUS)?.toInt() ?: 0
            if (sw in 1..4 && sw != lastCallSwitch) {
                callButtons?.handle(sw)
            }
            lastCallSwitch = sw
        }
    }

    private fun effectiveConnectionState(): ConnectionState? {
        val transport = ble ?: return null
        return RideConnectionPolicy.effectiveState(
            transport.state.value,
            transportStart?.isCompleted == false && linkJob?.isActive == true &&
                Session.connection.value.state == ConnectionState.CONNECTING,
        )
    }

    @Synchronized
    private fun scheduleReconnect(address: String, model: VehicleModel, expectedTransport: ScooterBleService? = ble) {
        if (tearingDown || ble !== expectedTransport) return
        val currentState = effectiveConnectionState()
        if (currentState == ConnectionState.CONNECTED ||
            currentState == ConnectionState.CONNECTING ||
            currentState == ConnectionState.SCANNING
        ) return
        if (reconnectJob?.isActive == true) return

        val attempt = reconnectAttempt
        val wait = RideConnectionPolicy.reconnectDelayMs(attempt)
        reconnectAttempt = (attempt + 1).coerceAtMost(1000)

        // Protect the initial 5/10/20-second retries from Doze deferring their
        // coroutine timers. Keep this deliberately bounded; after three
        // attempts, Companion Device presence is the background wake-up path.
        val protectRetry = attempt < SHORT_RECONNECT_WAKE_LOCK_ATTEMPTS
        if (protectRetry) {
            holdReconnectWakeLock(wait + CONNECT_ATTEMPT_TIMEOUT_MS + 5_000L)
        }
        Log.i(
            TAG,
            "reconnect #${attempt + 1} scheduled in ${wait}ms" +
                if (protectRetry) " (bounded wake lock)" else "",
        )

        val job = scope.launch(start = CoroutineStart.LAZY) {
            val owner = coroutineContext[Job]
            var retryAgain = false
            try {
                delay(wait)
                val transport = synchronized(this@RideService) {
                    if (tearingDown || reconnectJob !== owner) return@launch
                    val active = effectiveConnectionState()
                    if (active == ConnectionState.CONNECTED ||
                        active == ConnectionState.CONNECTING ||
                        active == ConnectionState.SCANNING
                    ) return@launch
                    if (!connect(address, model, fromReconnect = true)) {
                        Log.w(TAG, "reconnect attempt #${attempt + 1} could not start")
                        retryAgain = true
                        return@launch
                    }
                    ble to transportStart
                }
                val terminal = withTimeoutOrNull(CONNECT_ATTEMPT_TIMEOUT_MS) {
                    val (client, gate) = transport
                    if (client == null || gate == null || !gate.await()) return@withTimeoutOrNull ConnectionState.DISCONNECTED
                    client.state.first {
                        it == ConnectionState.CONNECTED || it == ConnectionState.DISCONNECTED
                    }
                }
                if (terminal != ConnectionState.CONNECTED) {
                    Log.w(TAG, "reconnect attempt #${attempt + 1} timed out or disconnected")
                    synchronized(this@RideService) {
                        if (reconnectJob !== owner || ble !== transport.first || tearingDown) return@launch
                        transport.first?.retire()
                        // A timeout waiting for an old client to close must not
                        // leave a pending start gate or permit a later GATT open.
                        if (transport.second?.complete(false) == true) {
                            linkJob?.cancel()
                            Session.onConnection(ConnectionState.DISCONNECTED, model, address)
                        }
                    }
                    runCatching { transport.first?.disconnect() }
                    retryAgain = true
                } else {
                    Log.i(TAG, "reconnect attempt #${attempt + 1} connected")
                }
            } finally {
                synchronized(this@RideService) {
                    // A cancelled retry must not release a newer retry's wake
                    // lock, clear its job or schedule work for an old vehicle.
                    if (reconnectJob === owner) {
                        reconnectJob = null
                        releaseReconnectWakeLock()
                        if (retryAgain && !tearingDown) {
                            scheduleReconnect(address, model)
                        }
                    }
                }
            }
        }
        reconnectJob = job
        job.start()
    }

    @Synchronized
    private fun teardown() {
        tearingDown = true
        transportStart?.cancel()
        transportStart = null
        diagnosticJob?.cancel()
        reconnectJob?.cancel()
        reconnectJob = null
        releaseReconnectWakeLock()
        disconnectFinalizeJob?.cancel()
        disconnectFinalizeJob = null
        callFallbackJob?.cancel()
        callFallbackJob = null
        telephonyCallMonitor?.stop()
        telephonyCallMonitor = null
        Session.clearActiveCall()
        recordParkedIfPossible()
        linkJob?.cancel()
        linkJob = null
        bridge?.stopKeepalive()
        bridge?.stopNavigation()
        releaseWakeLock()
        driver = null
        Session.onConnection(ConnectionState.DISCONNECTED, lastModel, lastAddress)
        val transport = ble
        transport?.retire()
        ble = null
        if (transport != null) {
            val priorClose = transportCloseJob
            transportCloseJob = scope.launch(NonCancellable) {
                priorClose?.join()
                runCatching { transport.disconnect() }
                    .onFailure { Log.w(TAG, "disconnect failed: ${it.message}") }
            }
        }
        bridge = null
    }

    override fun onDestroy() {
        teardown()
        scope.cancel()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?) = null

    private fun ensureChannel() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val nm = getSystemService(NotificationManager::class.java)
        if (nm.getNotificationChannel(CHANNEL) != null) return
        nm.createNotificationChannel(
            NotificationChannel(CHANNEL, "Ride", NotificationManager.IMPORTANCE_LOW),
        )
    }

    private fun notify(text: String) {
        val nm = getSystemService(NotificationManager::class.java)
        nm.notify(NOTIF_ID, buildNotification(text))
    }

    private fun buildNotification(text: String): Notification {
        ensureChannel()
        val pending = PendingIntent.getActivity(
            this,
            0,
            Intent(this, dev.tvsopen.ui.MainActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        return NotificationCompat.Builder(this, CHANNEL)
            .setContentTitle("TVSRide")
            .setContentText(text)
            .setSmallIcon(android.R.drawable.ic_menu_compass)
            .setContentIntent(pending)
            .setOngoing(true)
            .build()
    }

    companion object {
        private const val TAG = "RideService"
        private const val RIDE_DISCONNECT_GRACE_MS = 15_000L
        private const val CONNECT_ATTEMPT_TIMEOUT_MS = 20_000L
        private const val SHORT_RECONNECT_WAKE_LOCK_ATTEMPTS = 3
        private const val MESSAGE_ALERT_REPEAT_COUNT = 3
        private const val MESSAGE_ALERT_REPEAT_INTERVAL_MS = 1_500L
        private const val MESSAGE_ALERT_DEBOUNCE_MS = 250L
        private const val MAX_PENDING_MESSAGE_AGE_MS = 120_000L
        private const val CALL_NOTIFICATION_GRACE_MS = 1_200L
        const val CHANNEL = "ride"
        const val NOTIF_ID = 1
        const val ACTION_CLUSTER_TEST = "dev.tvsopen.CLUSTER_TEST"
        const val ACTION_CLEAR_CLUSTER_TEST = "dev.tvsopen.CLEAR_CLUSTER_TEST"
        const val EXTRA_TEST = "cluster_test"
        const val ACTION_CONNECT = "dev.tvsopen.CONNECT"
        const val ACTION_FIND_MY = "dev.tvsopen.FIND_MY"
        const val ACTION_STOP_FIND_MY = "dev.tvsopen.STOP_FIND_MY"
        const val ACTION_START_NAV = "dev.tvsopen.START_NAV"
        const val ACTION_STOP_NAV = "dev.tvsopen.STOP_NAV"
        const val ACTION_UPDATE_RIDER_NAME = "dev.tvsopen.UPDATE_RIDER_NAME"
        const val ACTION_SET_BRIGHTNESS = "dev.tvsopen.SET_BRIGHTNESS"
        const val ACTION_SET_CALIBRATION = "dev.tvsopen.SET_CALIBRATION"
        const val EXTRA_CAL_CMD = "cal_cmd"
        const val EXTRA_VALUE = "value"
        const val ACTION_DISCONNECT = "dev.tvsopen.DISCONNECT"

        const val EXTRA_ADDRESS = "address"
        const val EXTRA_MODEL = "model"

        // Retry timing is shared with the JVM policy tests.
    }
}
