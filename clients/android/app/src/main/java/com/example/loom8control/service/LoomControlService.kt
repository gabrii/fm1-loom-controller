package com.example.loom8control.service

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.os.Binder
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.os.Process
import android.os.SystemClock
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.example.loom8control.MainActivity
import com.example.loom8control.R
import com.example.loom8control.engine.ActiveFm1Transport
import com.example.loom8control.engine.BleConnectionState
import com.example.loom8control.engine.ConnectionState
import com.example.loom8control.engine.DiscoveredBleDevice
import com.example.loom8control.engine.Fm1TransportPreference
import com.example.loom8control.engine.LinkStatus
import com.example.loom8control.engine.LoomConfig
import com.example.loom8control.engine.LoomConfigStore
import com.example.loom8control.engine.LoomControlEngine
import com.example.loom8control.engine.LoomDashboardState
import com.example.loom8control.engine.MidiTransportSink
import com.example.loom8control.engine.UsbMidiDeviceSummary
import com.example.loom8control.midi.BleMidiClient
import com.example.loom8control.midi.UsbMidiBridge
import com.example.loom8control.protocol.LcpConstants
import kotlin.random.Random
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

/**
 * Foreground Service keeping the APC Key 25 MK2 (USB MIDI) <-> FM-1 (USB MIDI or BLE MIDI)
 * bridge and TouchOSC v0.9 state machine alive even when the UI is backgrounded or screen is off.
 */
class LoomControlService : Service() {

    inner class LocalBinder : Binder() {
        val service: LoomControlService get() = this@LoomControlService
    }

    private val binder = LocalBinder()

    private lateinit var engineThread: HandlerThread
    private lateinit var engineHandler: Handler
    private lateinit var configStore: LoomConfigStore
    private lateinit var engine: LoomControlEngine
    private lateinit var bleClient: BleMidiClient
    private lateinit var usbBridge: UsbMidiBridge

    private val mainHandler = Handler(Looper.getMainLooper())
    private var wakeLock: PowerManager.WakeLock? = null
    private var isForegroundStarted = false
    private var uiVisible = false
    @Volatile
    private var bridgeStopped = false
    @Volatile
    private var lastNotificationText = ""
    @Volatile
    private var pendingNotificationText: String? = null
    private var lastNotificationPostMs = 0L

    private val notificationPostRunnable = Runnable {
        val text = pendingNotificationText ?: return@Runnable
        pendingNotificationText = null
        if (!isForegroundStarted || bridgeStopped) return@Runnable
        if (text == lastNotificationText) return@Runnable
        lastNotificationText = text
        lastNotificationPostMs = SystemClock.elapsedRealtime()
        val nm = getSystemService(NotificationManager::class.java)
        nm?.notify(NOTIFICATION_ID, buildNotification(text))
    }

    private val _config = MutableStateFlow(LoomConfig())
    val config: StateFlow<LoomConfig> = _config.asStateFlow()

    private val _dashboardState = MutableStateFlow(LoomDashboardState())
    val dashboardState: StateFlow<LoomDashboardState> = _dashboardState.asStateFlow()

    private val _connectionState = MutableStateFlow(ConnectionState())
    val connectionState: StateFlow<ConnectionState> = _connectionState.asStateFlow()

    private val transportSink = object : MidiTransportSink {
        override fun sendToApcControl(message: ByteArray) {
            if (bridgeStopped) return
            usbBridge.sendToApcControl(message)
        }

        override fun sendToApcControlBatch(messages: ByteArray) {
            if (bridgeStopped) return
            usbBridge.sendToApcControl(messages)
        }

        override fun sendToFm1(message: ByteArray) {
            if (bridgeStopped) return
            if (usbBridge.isUsbFm1Connected()) {
                usbBridge.sendToUsbFm1(message)
            } else if (bleClient.isConnectedAndReady()) {
                bleClient.sendMidi(message)
            }
        }

        override fun isFm1TransportReady(): Boolean =
            !bridgeStopped && (usbBridge.isUsbFm1Connected() || bleClient.isConnectedAndReady())
    }

    private val tickRunnable = object : Runnable {
        override fun run() {
            if (bridgeStopped) return
            val nowMs = SystemClock.elapsedRealtime()
            engine.tick(nowMs)
            if (engine.consumeUiDirty()) {
                val snapshot = engine.buildUiState()
                _dashboardState.value = snapshot
                refreshNotificationIfNeeded(snapshot)
            }
            val delayMs = if (uiVisible || engine.isActivelyAnimating()) 16L else 50L
            engineHandler.postDelayed(this, delayMs)
        }
    }

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()

        engineThread = HandlerThread("LoomControlEngine", Process.THREAD_PRIORITY_AUDIO).apply {
            start()
        }
        engineHandler = Handler(engineThread.looper)

        configStore = LoomConfigStore(this)
        val loadedConfig = configStore.load()
        _config.value = loadedConfig

        engine = LoomControlEngine(
            sink = transportSink,
            initialConfig = loadedConfig,
            initialReqId = Random.nextInt(0, 127),
        )
        _dashboardState.value = engine.buildUiState()

        bleClient = BleMidiClient(
            context = this,
            handler = engineHandler,
            listener = object : BleMidiClient.Listener {
                override fun onBleStateChanged(
                    state: BleConnectionState,
                    deviceName: String?,
                    deviceAddress: String?,
                    mtuPayload: Int,
                    error: String?,
                ) {
                    val wasReady = _connectionState.value.bleState == BleConnectionState.CONNECTED
                    _connectionState.update {
                        it.copy(
                            bleState = state,
                            bleDeviceName = deviceName,
                            bleDeviceAddress = deviceAddress,
                            bleMtuPayload = mtuPayload,
                            activeFm1Transport = computeActiveFm1Transport(
                                usbConnected = usbBridge.isUsbFm1Connected(),
                                bleConnected = state == BleConnectionState.CONNECTED,
                            ),
                            lastTransportError = error,
                        )
                    }
                    if (bridgeStopped) return

                    val nowMs = SystemClock.elapsedRealtime()
                    if (state == BleConnectionState.CONNECTED) {
                        if (deviceAddress != null) {
                            persistLastBleDevice(deviceAddress, deviceName)
                        }
                        // If USB FM-1 is not active, bind the LCP session to BLE
                        if (!usbBridge.isUsbFm1Connected()) {
                            engine.onFm1TransportConnected(nowMs)
                            publishDashboardImmediately()
                        }
                        updateWakeLock()
                    } else if (wasReady && !usbBridge.isUsbFm1Connected()) {
                        val reason = error ?: "FM-1 Bluetooth disconnected"
                        engine.onFm1TransportDisconnected(reason)
                        publishDashboardImmediately()
                        updateWakeLock()
                    }
                    refreshNotificationIfNeeded(_dashboardState.value)
                }

                override fun onBleDevicesUpdated(devices: List<DiscoveredBleDevice>, scanning: Boolean) {
                    _connectionState.update {
                        it.copy(
                            discoveredBleDevices = devices,
                            bleScanning = scanning,
                        )
                    }
                }

                override fun onBleMidiMessageReceived(message: ByteArray) {
                    if (bridgeStopped || usbBridge.isUsbFm1Connected()) return
                    engine.onFm1MidiMessage(message, SystemClock.elapsedRealtime())
                    if (engine.consumeUiDirty()) {
                        val snapshot = engine.buildUiState()
                        _dashboardState.value = snapshot
                        refreshNotificationIfNeeded(snapshot)
                    }
                }
            },
        )
        bleClient.setAutoReconnect(shouldAutoReconnectBle(loadedConfig))

        usbBridge = UsbMidiBridge(
            context = this,
            handler = engineHandler,
            listener = object : UsbMidiBridge.Listener {
                override fun onApcControlReceived(message: ByteArray) {
                    if (bridgeStopped) return
                    engine.onApcControlMessage(message, SystemClock.elapsedRealtime())
                    if (engine.consumeUiDirty()) {
                        _dashboardState.value = engine.buildUiState()
                    }
                }

                override fun onApcKeysReceived(message: ByteArray) {
                    if (bridgeStopped) return
                    engine.onApcKeysMessage(message, SystemClock.elapsedRealtime())
                    if (engine.consumeUiDirty()) {
                        _dashboardState.value = engine.buildUiState()
                    }
                }

                override fun onApcConnectionChanged(
                    connected: Boolean,
                    deviceId: Int?,
                    deviceName: String?,
                    controlPortLabel: String?,
                    keysPortLabel: String?,
                ) {
                    _connectionState.update {
                        it.copy(
                            apcConnected = connected,
                            apcDeviceId = deviceId,
                            apcDeviceName = deviceName,
                            apcControlPortLabel = controlPortLabel,
                            apcKeysPortLabel = keysPortLabel,
                        )
                    }
                    if (!bridgeStopped) {
                        if (connected) {
                            ensureForegroundStarted()
                            engine.onApcConnected(SystemClock.elapsedRealtime())
                        } else {
                            engine.onApcDisconnected()
                        }
                        publishDashboardImmediately()
                        updateWakeLock()
                        refreshNotificationIfNeeded(_dashboardState.value)
                    }
                }

                override fun onUsbFm1Received(message: ByteArray) {
                    if (bridgeStopped) return
                    engine.onFm1MidiMessage(message, SystemClock.elapsedRealtime())
                    if (engine.consumeUiDirty()) {
                        val snapshot = engine.buildUiState()
                        _dashboardState.value = snapshot
                        refreshNotificationIfNeeded(snapshot)
                    }
                }

                override fun onUsbFm1ConnectionChanged(
                    connected: Boolean,
                    deviceId: Int?,
                    deviceName: String?,
                    error: String?,
                ) {
                    if (connected && !bridgeStopped && bleClient.isConnectedAndReady()) {
                        // Send BYE over BLE before switching FM-1 over to USB so FM-1 drops TO_BLE_HOST cleanly
                        bleClient.sendMidi(buildByeSysex())
                        bleClient.disconnect(clearTarget = false)
                    }

                    _connectionState.update {
                        it.copy(
                            usbFm1Connected = connected,
                            usbFm1DeviceId = deviceId,
                            usbFm1DeviceName = deviceName,
                            activeFm1Transport = computeActiveFm1Transport(
                                usbConnected = connected,
                                bleConnected = bleClient.isConnectedAndReady(),
                            ),
                            lastTransportError = error ?: if (connected) null else it.lastTransportError,
                        )
                    }
                    if (bridgeStopped) return

                    val nowMs = SystemClock.elapsedRealtime()
                    if (connected) {
                        ensureForegroundStarted()
                        engine.onFm1TransportConnected(nowMs)
                    } else if (!bleClient.isConnectedAndReady()) {
                        engine.onFm1TransportDisconnected("FM-1 USB disconnected")
                        // In Auto mode, gracefully fall back to remembered BLE FM-1 if configured
                        val cfg = _config.value
                        if (cfg.fm1TransportPreference == Fm1TransportPreference.AUTO &&
                            cfg.autoReconnectBle &&
                            !cfg.lastBleAddress.isNullOrBlank()
                        ) {
                            bleClient.connect(
                                address = cfg.lastBleAddress,
                                displayName = cfg.lastBleName ?: "FM-1",
                                isAutoReconnect = true,
                            )
                        }
                    }
                    publishDashboardImmediately()
                    updateWakeLock()
                    refreshNotificationIfNeeded(_dashboardState.value)
                }

                override fun onUsbDevicesListChanged(devices: List<UsbMidiDeviceSummary>) {
                    _connectionState.update { it.copy(usbMidiDevices = devices) }
                }
            },
        )

        engineHandler.post {
            startBridgeInternal(loadedConfig)
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP_BRIDGE -> {
                stopBridgeAndService()
                return START_NOT_STICKY
            }
            ACTION_START_BRIDGE -> {
                startOrRestartBridge()
                return START_STICKY
            }
        }
        if (!bridgeStopped) {
            ensureForegroundStarted()
        }
        return START_STICKY
    }

    override fun onBind(intent: Intent?): IBinder = binder

    override fun onDestroy() {
        bridgeStopped = true
        mainHandler.removeCallbacks(notificationPostRunnable)
        engineHandler.removeCallbacks(tickRunnable)
        val latch = java.util.concurrent.CountDownLatch(1)
        engineHandler.post {
            try {
                engine.shutdownCleanly()
                bleClient.destroy()
                usbBridge.destroy()
            } finally {
                latch.countDown()
            }
        }
        try {
            latch.await(500L, java.util.concurrent.TimeUnit.MILLISECONDS)
        } catch (_: InterruptedException) {
        }
        releaseWakeLock()
        engineThread.quitSafely()
        isForegroundStarted = false
        _connectionState.update {
            it.copy(
                serviceRunningInBackground = false,
                bridgeStopped = true,
            )
        }
        super.onDestroy()
    }

    // -------------------------------------------------------------------------
    // Public API for Activity / Compose UI
    // -------------------------------------------------------------------------

    fun isBridgeStopped(): Boolean = bridgeStopped

    fun setUiVisible(visible: Boolean) {
        engineHandler.post {
            uiVisible = visible
            if (visible) {
                _dashboardState.value = engine.buildUiState()
            }
        }
    }

    fun ensureForegroundStarted() {
        if (bridgeStopped || isForegroundStarted) return
        if (!canStartConnectedDeviceFgs()) {
            Log.i(TAG, "Deferring connectedDevice FGS until Bluetooth permission or USB MIDI device is ready")
            return
        }
        val notification = buildNotification(notificationSummary(_dashboardState.value, _connectionState.value))
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                startForeground(
                    NOTIFICATION_ID,
                    notification,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE,
                )
            } else {
                startForeground(NOTIFICATION_ID, notification)
            }
            isForegroundStarted = true
            _connectionState.update {
                it.copy(
                    serviceRunningInBackground = true,
                    bridgeStopped = false,
                )
            }
        } catch (e: Exception) {
            Log.w(TAG, "Unable to enter foreground service mode", e)
            _connectionState.update {
                it.copy(
                    serviceRunningInBackground = false,
                    lastTransportError = "Background service error: ${e.message}",
                )
            }
        }
    }

    fun startOrRestartBridge() {
        bridgeStopped = false
        _connectionState.update {
            it.copy(
                bridgeStopped = false,
                lastTransportError = null,
            )
        }
        ensureForegroundStarted()
        engineHandler.post {
            startBridgeInternal(_config.value)
        }
    }

    fun startBleScan() {
        if (bridgeStopped) startOrRestartBridge()
        engineHandler.post { bleClient.startScan() }
    }

    fun stopBleScan() {
        engineHandler.post { bleClient.stopScan() }
    }

    fun connectBle(address: String, name: String) {
        if (bridgeStopped) startOrRestartBridge()
        ensureForegroundStarted()
        engineHandler.post {
            // If currently on USB FM-1, send BYE first so FM-1 clears TO_USB cleanly
            if (usbBridge.isUsbFm1Connected()) {
                engine.sendByeIfReady()
                usbBridge.setAutoConnectFm1(false)
                usbBridge.disconnectUsbFm1()
            }
            bleClient.setAutoReconnect(_config.value.autoReconnectBle)
            bleClient.connect(address, name, isAutoReconnect = false)
        }
    }

    fun disconnectBle() {
        engineHandler.post {
            if (bleClient.isConnectedAndReady()) {
                engine.sendByeIfReady()
                engine.onFm1TransportDisconnected("FM-1 Bluetooth disconnected")
            }
            bleClient.disconnect(clearTarget = false)
            publishDashboardImmediately()
        }
    }

    fun connectUsbFm1(deviceId: Int) {
        if (bridgeStopped) startOrRestartBridge()
        ensureForegroundStarted()
        engineHandler.post {
            if (bleClient.isConnectedAndReady()) {
                engine.sendByeIfReady()
                bleClient.disconnect(clearTarget = false)
            }
            usbBridge.connectUsbFm1ById(deviceId)
        }
    }

    fun disconnectUsbFm1() {
        engineHandler.post {
            if (usbBridge.isUsbFm1Connected()) {
                engine.sendByeIfReady()
            }
            usbBridge.disconnectUsbFm1()
        }
    }

    fun selectAuxTrack(trackId0: Int) {
        if (bridgeStopped) return
        engineHandler.post {
            engine.selectAuxTrack(trackId0, SystemClock.elapsedRealtime())
            publishDashboardImmediately()
        }
    }

    fun setFm1TransportPreference(pref: Fm1TransportPreference) {
        if (bridgeStopped) startOrRestartBridge()
        engineHandler.post {
            val prev = _config.value.fm1TransportPreference
            val updated = _config.value.copy(fm1TransportPreference = pref)
            _config.value = updated
            configStore.save(updated)

            when (pref) {
                Fm1TransportPreference.USB -> {
                    if (bleClient.isConnectedAndReady()) {
                        engine.sendByeIfReady()
                    }
                    bleClient.setAutoReconnect(false)
                    bleClient.disconnect(clearTarget = false)
                    usbBridge.setAutoConnectFm1(true)
                    if (!usbBridge.isUsbFm1Connected()) {
                        usbBridge.refreshDevices()
                        if (!usbBridge.isUsbFm1Connected()) {
                            usbBridge.connectFirstDetectedUsbFm1()
                        }
                    }
                }
                Fm1TransportPreference.BLUETOOTH -> {
                    if (usbBridge.isUsbFm1Connected()) {
                        engine.sendByeIfReady()
                    }
                    usbBridge.setAutoConnectFm1(false)
                    usbBridge.disconnectUsbFm1()
                    bleClient.setAutoReconnect(updated.autoReconnectBle)
                    if (!bleClient.isConnectedAndReady() && !updated.lastBleAddress.isNullOrBlank()) {
                        bleClient.connect(
                            address = updated.lastBleAddress,
                            displayName = updated.lastBleName ?: "FM-1",
                            isAutoReconnect = true,
                        )
                    }
                }
                Fm1TransportPreference.AUTO -> {
                    bleClient.setAutoReconnect(updated.autoReconnectBle)
                    usbBridge.setAutoConnectFm1(true)
                    if (prev != Fm1TransportPreference.AUTO && !usbBridge.isUsbFm1Connected()) {
                        usbBridge.refreshDevices()
                    }
                    if (!usbBridge.isUsbFm1Connected() &&
                        !bleClient.isConnectedAndReady() &&
                        updated.autoReconnectBle &&
                        !updated.lastBleAddress.isNullOrBlank()
                    ) {
                        bleClient.connect(
                            address = updated.lastBleAddress,
                            displayName = updated.lastBleName ?: "FM-1",
                            isAutoReconnect = true,
                        )
                    }
                }
            }
            publishDashboardImmediately()
        }
    }

    fun selectUsbApc(deviceId: Int) {
        if (bridgeStopped) startOrRestartBridge()
        engineHandler.post { usbBridge.selectApcDeviceById(deviceId) }
    }

    fun refreshUsbDevices() {
        if (bridgeStopped) startOrRestartBridge()
        engineHandler.post { usbBridge.refreshDevices() }
    }

    fun updateConfig(transform: (LoomConfig) -> LoomConfig) {
        engineHandler.post {
            val prev = _config.value
            val updated = transform(prev)
            _config.value = updated
            configStore.save(updated)
            bleClient.setAutoReconnect(shouldAutoReconnectBle(updated))
            usbBridge.setSwapApcPorts(updated.swapApcPorts)
            usbBridge.setAutoConnectFm1(shouldAutoConnectUsbFm1(updated))
            engine.updateConfig(updated, SystemClock.elapsedRealtime())
            publishDashboardImmediately()
        }
    }

    fun requestResync() {
        if (bridgeStopped) startOrRestartBridge()
        engineHandler.post {
            engine.requestResync(SystemClock.elapsedRealtime())
            publishDashboardImmediately()
        }
    }

    fun refreshApcLeds() {
        if (bridgeStopped) startOrRestartBridge()
        engineHandler.post {
            engine.refreshApcLeds(SystemClock.elapsedRealtime())
        }
    }

    fun stopBridgeAndService() {
        bridgeStopped = true
        engineHandler.removeCallbacks(tickRunnable)
        engineHandler.post {
            bleClient.stopScan()
            engine.shutdownCleanly()
            bleClient.setAutoReconnect(false)
            bleClient.disconnect(clearTarget = false)
            usbBridge.pause()
            engine.onFm1TransportDisconnected("Bridge stopped — open Devices to start")
            publishDashboardImmediately()
        }
        releaseWakeLock()
        try {
            stopForeground(STOP_FOREGROUND_REMOVE)
        } catch (_: Exception) {
        }
        isForegroundStarted = false
        _connectionState.update {
            it.copy(
                serviceRunningInBackground = false,
                bridgeStopped = true,
                activeFm1Transport = ActiveFm1Transport.NONE,
                usbFm1Connected = false,
                usbFm1DeviceId = null,
                usbFm1DeviceName = null,
                apcConnected = false,
                apcDeviceId = null,
                apcDeviceName = null,
                apcControlPortLabel = null,
                apcKeysPortLabel = null,
                bleScanning = false,
            )
        }
        stopSelf()
    }

    // -------------------------------------------------------------------------
    // Internals
    // -------------------------------------------------------------------------

    private fun startBridgeInternal(cfg: LoomConfig) {
        if (bridgeStopped) return
        val allowUsbFm1 = shouldAutoConnectUsbFm1(cfg)
        bleClient.setAutoReconnect(shouldAutoReconnectBle(cfg))
        usbBridge.start(swapPorts = cfg.swapApcPorts, autoConnectFm1 = allowUsbFm1)

        // Start BLE reconnect if allowed and no USB FM-1 was immediately detected
        if (shouldAutoReconnectBle(cfg) && !usbBridge.hasDetectedUsbFm1() && !usbBridge.isUsbFm1Connected()) {
            val lastAddr = cfg.lastBleAddress
            if (!lastAddr.isNullOrBlank()) {
                bleClient.connect(
                    address = lastAddr,
                    displayName = cfg.lastBleName ?: "FM-1",
                    isAutoReconnect = true,
                )
            }
        }

        if (!transportSink.isFm1TransportReady()) {
            engine.onFm1TransportDisconnected("Tap link dot to connect FM-1")
            publishDashboardImmediately()
        }

        engineHandler.removeCallbacks(tickRunnable)
        engineHandler.post(tickRunnable)
        refreshNotificationIfNeeded(_dashboardState.value)
    }

    private fun shouldAutoConnectUsbFm1(cfg: LoomConfig): Boolean =
        cfg.fm1TransportPreference != Fm1TransportPreference.BLUETOOTH

    private fun shouldAutoReconnectBle(cfg: LoomConfig): Boolean =
        cfg.autoReconnectBle && cfg.fm1TransportPreference != Fm1TransportPreference.USB

    private fun computeActiveFm1Transport(
        usbConnected: Boolean,
        bleConnected: Boolean,
    ): ActiveFm1Transport = when {
        usbConnected -> ActiveFm1Transport.USB
        bleConnected -> ActiveFm1Transport.BLUETOOTH
        else -> ActiveFm1Transport.NONE
    }

    private fun buildByeSysex(): ByteArray = byteArrayOf(
        LcpConstants.SYSEX_START.toByte(),
        LcpConstants.H0.toByte(),
        LcpConstants.H1.toByte(),
        LcpConstants.H2.toByte(),
        LcpConstants.VER.toByte(),
        LcpConstants.CMD_BYE.toByte(),
        0x01,
        LcpConstants.SYSEX_END.toByte(),
    )

    private fun publishDashboardImmediately() {
        engine.consumeUiDirty()
        val snap = engine.buildUiState()
        _dashboardState.value = snap
        refreshNotificationIfNeeded(snap)
    }

    private fun persistLastBleDevice(address: String, name: String?) {
        val current = _config.value
        if (current.lastBleAddress == address && current.lastBleName == name) return
        val updated = current.copy(lastBleAddress = address, lastBleName = name)
        _config.value = updated
        configStore.save(updated)
    }

    private fun canStartConnectedDeviceFgs(): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.UPSIDE_DOWN_CAKE) return true
        val hasConnect = ContextCompat.checkSelfPermission(this, Manifest.permission.BLUETOOTH_CONNECT) ==
            PackageManager.PERMISSION_GRANTED
        val hasScan = ContextCompat.checkSelfPermission(this, Manifest.permission.BLUETOOTH_SCAN) ==
            PackageManager.PERMISSION_GRANTED
        val hasUsb = ::usbBridge.isInitialized && usbBridge.hasAnyUsbMidiConnected()
        return hasConnect || hasScan || hasUsb
    }

    private fun updateWakeLock() {
        val needed = !bridgeStopped &&
            (bleClient.isConnectedAndReady() || usbBridge.isUsbFm1Connected() || usbBridge.isApcConnected())
        if (needed) {
            if (wakeLock == null) {
                val pm = getSystemService(POWER_SERVICE) as? PowerManager
                wakeLock = pm?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "LOOM8Control::MidiBridgeWakeLock")?.apply {
                    setReferenceCounted(false)
                }
            }
            if (wakeLock?.isHeld == false) {
                try {
                    wakeLock?.acquire(4 * 60 * 60 * 1000L) // 4h safety cap
                } catch (e: SecurityException) {
                    Log.w(TAG, "WakeLock acquire denied", e)
                }
            }
        } else {
            releaseWakeLock()
        }
    }

    private fun releaseWakeLock() {
        if (wakeLock?.isHeld == true) {
            try {
                wakeLock?.release()
            } catch (_: Exception) {
            }
        }
    }

    private fun createNotificationChannel() {
        val channel = NotificationChannel(
            CHANNEL_ID,
            getString(R.string.bridge_notification_channel_name),
            NotificationManager.IMPORTANCE_LOW,
        ).apply {
            description = getString(R.string.bridge_notification_channel_desc)
            setShowBadge(false)
        }
        val nm = getSystemService(NotificationManager::class.java)
        nm?.createNotificationChannel(channel)
    }

    private fun notificationSummary(dash: LoomDashboardState, conn: ConnectionState): String {
        val via = when (conn.activeFm1Transport) {
            ActiveFm1Transport.USB -> "USB"
            ActiveFm1Transport.BLUETOOTH -> "BLE"
            ActiveFm1Transport.NONE -> ""
        }
        val fm1 = when {
            dash.linkStatus == LinkStatus.LINKED ->
                "FM-1 $via · ${dash.headerTrackText} · ${dash.sceneText} · ${dash.bpmText}"
            conn.activeFm1Transport != ActiveFm1Transport.NONE -> "FM-1 $via syncing..."
            conn.bleState == BleConnectionState.CONNECTING -> "FM-1 BLE connecting..."
            else -> "FM-1 disconnected"
        }
        val apc = if (conn.apcConnected) "APC Key 25" else "No APC USB"
        return "$fm1  ·  $apc"
    }

    private fun refreshNotificationIfNeeded(dash: LoomDashboardState) {
        if (!isForegroundStarted || bridgeStopped) return
        val text = notificationSummary(dash, _connectionState.value)
        if (text == lastNotificationText || text == pendingNotificationText) return
        pendingNotificationText = text
        val elapsed = SystemClock.elapsedRealtime() - lastNotificationPostMs
        val delay = if (elapsed >= 500L) 0L else (500L - elapsed)
        mainHandler.removeCallbacks(notificationPostRunnable)
        mainHandler.postDelayed(notificationPostRunnable, delay)
    }

    private fun buildNotification(contentText: String): Notification {
        val openIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val openPi = PendingIntent.getActivity(
            this,
            0,
            openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )

        val stopIntent = Intent(this, LoomControlService::class.java).apply {
            action = ACTION_STOP_BRIDGE
        }
        val stopPi = PendingIntent.getService(
            this,
            1,
            stopIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_notification_loom)
            .setContentTitle(getString(R.string.bridge_notification_title))
            .setContentText(contentText)
            .setOngoing(true)
            .setSilent(true)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setContentIntent(openPi)
            .addAction(0, "Stop Bridge", stopPi)
            .build()
    }

    companion object {
        private const val TAG = "LoomControlService"
        private const val CHANNEL_ID = "loom8_midi_bridge"
        private const val NOTIFICATION_ID = 8001
        const val ACTION_START_BRIDGE = "com.example.loom8control.ACTION_START_BRIDGE"
        const val ACTION_STOP_BRIDGE = "com.example.loom8control.ACTION_STOP_BRIDGE"

        fun startServiceIntent(context: Context): Intent =
            Intent(context, LoomControlService::class.java)

        fun restartBridgeIntent(context: Context): Intent =
            Intent(context, LoomControlService::class.java).apply {
                action = ACTION_START_BRIDGE
            }
    }
}
