package com.example.loom8control

import android.Manifest
import android.content.ComponentName
import android.content.Intent
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.graphics.Color
import android.os.Build
import android.os.Bundle
import android.os.IBinder
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.core.content.ContextCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import com.example.loom8control.engine.BleConnectionState
import com.example.loom8control.engine.ConnectionState
import com.example.loom8control.engine.Fm1TransportPreference
import com.example.loom8control.engine.LoomConfig
import com.example.loom8control.engine.LoomDashboardState
import com.example.loom8control.service.LoomControlService
import com.example.loom8control.ui.ConnectionSettingsOverlay
import com.example.loom8control.ui.ControlCenterTab
import com.example.loom8control.ui.LoomDashboardScreen
import com.example.loom8control.ui.LoomGuideOverlay
import com.example.loom8control.ui.LoomSplashScreen
import com.example.loom8control.ui.theme.LOOM8ControlTheme
import kotlinx.coroutines.flow.MutableStateFlow

class MainActivity : ComponentActivity() {

    private var boundService by mutableStateOf<LoomControlService?>(null)
    private var isBound = false
    private var activeOverlayTab by mutableStateOf<ControlCenterTab?>(null)
    private var showGuide by mutableStateOf(false)
    private var lastGuideTabIndex by mutableIntStateOf(0)
    private var lastGuideActionIndex by mutableIntStateOf(0)
    private var showSplash by mutableStateOf(true)
    private var hasBtPermissions by mutableStateOf(false)

    private val fallbackDashboard = MutableStateFlow(LoomDashboardState())
    private val fallbackConnection = MutableStateFlow(ConnectionState())
    private val fallbackConfig = MutableStateFlow(LoomConfig())

    private val serviceConnection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
            val local = (service as? LoomControlService.LocalBinder)?.service ?: return
            boundService = local
            isBound = true
            local.setUiVisible(true)
            if (hasBtPermissions && !local.isBridgeStopped()) {
                local.ensureForegroundStarted()
            }
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            boundService = null
            isBound = false
        }
    }

    private val permissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions(),
    ) {
        hasBtPermissions = checkBluetoothPermissions()
        if (hasBtPermissions) {
            if (boundService?.isBridgeStopped() != true) {
                startBridgeService(restart = false)
                boundService?.ensureForegroundStarted()
            }
            if (activeOverlayTab == ControlCenterTab.DEVICES) {
                boundService?.startBleScan()
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.dark(Color.TRANSPARENT),
            navigationBarStyle = SystemBarStyle.dark(Color.TRANSPARENT),
        )
        configureImmersiveBars()

        hasBtPermissions = checkBluetoothPermissions()
        if (!hasBtPermissions) {
            requestRequiredPermissions()
        } else {
            startBridgeService(restart = false)
        }

        setContent {
            LOOM8ControlTheme {
                val svc = boundService
                val dashboard by (svc?.dashboardState ?: fallbackDashboard).collectAsState()
                val connection by (svc?.connectionState ?: fallbackConnection).collectAsState()
                val config by (svc?.config ?: fallbackConfig).collectAsState()

                BackHandler(enabled = showGuide || activeOverlayTab != null) {
                    if (showGuide) {
                        showGuide = false
                    } else if (activeOverlayTab != null) {
                        svc?.stopBleScan()
                        activeOverlayTab = null
                    }
                }

                LaunchedEffect(config.keepScreenOn) {
                    if (config.keepScreenOn) {
                        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                    } else {
                        window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                    }
                }

                Box(modifier = Modifier.fillMaxSize()) {
                    LoomDashboardScreen(
                        state = dashboard,
                        activeTransport = connection.activeFm1Transport,
                        bridgeStopped = connection.bridgeStopped,
                        onSelectAuxTrack = { trackId0 -> svc?.selectAuxTrack(trackId0) },
                        onOpenDevices = {
                            showGuide = false
                            activeOverlayTab = ControlCenterTab.DEVICES
                            if (!connection.bridgeStopped) {
                                svc?.refreshUsbDevices()
                                if (hasBtPermissions &&
                                    config.fm1TransportPreference != Fm1TransportPreference.USB &&
                                    !connection.usbFm1Connected &&
                                    connection.bleState == BleConnectionState.DISCONNECTED
                                ) {
                                    svc?.startBleScan()
                                }
                            }
                        },
                        onOpenSettings = {
                            showGuide = false
                            svc?.stopBleScan()
                            activeOverlayTab = ControlCenterTab.SETTINGS
                        },
                        onOpenGuide = {
                            svc?.stopBleScan()
                            activeOverlayTab = null
                            showGuide = true
                        },
                    )

                    val openTab = activeOverlayTab
                    if (openTab != null) {
                        ConnectionSettingsOverlay(
                            dashboard = dashboard,
                            connection = connection,
                            config = config,
                            hasBluetoothPermissions = hasBtPermissions,
                            initialTab = openTab,
                            onRequestPermissions = { requestRequiredPermissions() },
                            onSetFm1TransportPreference = { pref ->
                                svc?.setFm1TransportPreference(pref)
                            },
                            onStartBleScan = { svc?.startBleScan() },
                            onStopBleScan = { svc?.stopBleScan() },
                            onConnectBle = { addr, name -> svc?.connectBle(addr, name) },
                            onDisconnectBle = { svc?.disconnectBle() },
                            onRefreshUsb = { svc?.refreshUsbDevices() },
                            onSelectUsbApc = { id -> svc?.selectUsbApc(id) },
                            onConnectUsbFm1 = { id -> svc?.connectUsbFm1(id) },
                            onDisconnectUsbFm1 = { svc?.disconnectUsbFm1() },
                            onUpdateConfig = { transform -> svc?.updateConfig(transform) },
                            onResync = { svc?.requestResync() },
                            onRefreshApcLeds = { svc?.refreshApcLeds() },
                            onStartBackgroundService = { startOrRestartBridgeFromUi() },
                            onStopBackgroundService = { svc?.stopBridgeAndService() },
                            onOpenGuide = {
                                svc?.stopBleScan()
                                activeOverlayTab = null
                                showGuide = true
                            },
                            onDismiss = {
                                svc?.stopBleScan()
                                activeOverlayTab = null
                            },
                        )
                    }

                    if (showGuide) {
                        LoomGuideOverlay(
                            themeIx = dashboard.themeIx,
                            initialTabIndex = lastGuideTabIndex,
                            initialActionIndex = lastGuideActionIndex,
                            onSelectionChanged = { tabIdx, actionIdx ->
                                lastGuideTabIndex = tabIdx
                                lastGuideActionIndex = actionIdx
                            },
                            onDismiss = { showGuide = false },
                        )
                    }

                    if (showSplash) {
                        LoomSplashScreen(
                            onFinished = { showSplash = false },
                        )
                    }
                }
            }
        }
    }

    override fun onStart() {
        super.onStart()
        hasBtPermissions = checkBluetoothPermissions()
        bindToBridgeService()
        boundService?.setUiVisible(true)
    }

    override fun onStop() {
        boundService?.setUiVisible(false)
        if (isBound) {
            unbindService(serviceConnection)
            isBound = false
            boundService = null
        }
        super.onStop()
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) {
            configureImmersiveBars()
        }
    }

    private fun configureImmersiveBars() {
        val controller = WindowCompat.getInsetsController(window, window.decorView)
        controller.systemBarsBehavior =
            WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        controller.hide(WindowInsetsCompat.Type.systemBars())
    }

    private fun startOrRestartBridgeFromUi() {
        startBridgeService(restart = true)
        bindToBridgeService()
        boundService?.startOrRestartBridge()
    }

    private fun startBridgeService(restart: Boolean) {
        val intent = if (restart) {
            LoomControlService.restartBridgeIntent(this)
        } else {
            LoomControlService.startServiceIntent(this)
        }
        try {
            ContextCompat.startForegroundService(this, intent)
        } catch (_: Exception) {
            startService(intent)
        }
    }

    private fun bindToBridgeService() {
        if (isBound) return
        val intent = Intent(this, LoomControlService::class.java)
        bindService(intent, serviceConnection, BIND_AUTO_CREATE)
    }

    private fun checkBluetoothPermissions(): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            ContextCompat.checkSelfPermission(this, Manifest.permission.BLUETOOTH_SCAN) ==
                PackageManager.PERMISSION_GRANTED &&
                ContextCompat.checkSelfPermission(this, Manifest.permission.BLUETOOTH_CONNECT) ==
                PackageManager.PERMISSION_GRANTED
        } else {
            ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_FINE_LOCATION) ==
                PackageManager.PERMISSION_GRANTED
        }
    }

    private fun requestRequiredPermissions() {
        val perms = buildList {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                add(Manifest.permission.BLUETOOTH_SCAN)
                add(Manifest.permission.BLUETOOTH_CONNECT)
            } else {
                add(Manifest.permission.ACCESS_FINE_LOCATION)
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                add(Manifest.permission.POST_NOTIFICATIONS)
            }
        }
        permissionLauncher.launch(perms.toTypedArray())
    }
}
