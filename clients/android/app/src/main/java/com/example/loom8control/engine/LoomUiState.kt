package com.example.loom8control.engine

import com.example.loom8control.protocol.LcpConstants
import com.example.loom8control.protocol.LcpConstants.Rgb8

enum class LinkStatus {
    LINKING,
    SYNCING,
    LINKED,
    OFFLINE,
}

enum class PadMode {
    FREE,
    SCENES,
    DRUMS,
}

enum class MiddleView {
    METERS,
    PATTERNS,
    DRUM_SEQ,
    TRACK_SEQ,
}

enum class SustainState {
    OFF,
    ARMED,
    ON,
}

enum class TrackStatusKind {
    NONE,
    SOLO,
    MUTE,
    WET,
}

data class TrackRowUi(
    val trackNumber: Int,
    val isSelected: Boolean,
    val patternText: String,
    val name: String,
    val inkRgb: Rgb8,
    val isEffectivelyMuted: Boolean,
    val meterNormalized: Float,
    val statusText: String,
    val statusKind: TrackStatusKind,
)

data class AuxTrackButtonUi(
    val trackId0: Int,
    val label: String,
    val isSelected: Boolean,
)

data class KnobCellUi(
    val index: Int,
    val name: String,
    val valueText: String,
    val available: Boolean,
    val isLinked: Boolean,
    val isLiveLocked: Boolean,
    val isBipolar: Boolean,
    val showBar: Boolean,
    val normalizedValue: Float,
    val liveNormalizedValue: Float?,
    val accentRgb: Rgb8,
    val isTouched: Boolean = false,
)

data class HeaderPillUi(
    val text: String,
    val bgRgb: Rgb8,
    val fgRgb: Rgb8,
)

data class LoomDashboardState(
    val themeIx: Int = 2,
    val linkStatus: LinkStatus = LinkStatus.OFFLINE,
    val fwVersion: String = "",
    val rxCount: Long = 0L,
    val headerTrackText: String = "T1",
    val headerTrackBgRgb: Rgb8 = LcpConstants.FM_THEMES[2].ink[0],
    val headerPageText: String = "Envelope",
    val headerSoundText: String = "kit",
    val headerEngineText: String = "kit",
    val modePill: HeaderPillUi = HeaderPillUi("SCNS 1", LcpConstants.FM_THEMES[2].panel, LcpConstants.FM_THEMES[2].dim),
    val susPill: HeaderPillUi = HeaderPillUi("SUS", LcpConstants.FM_THEMES[2].panel, LcpConstants.FM_THEMES[2].faint),
    val recPill: HeaderPillUi = HeaderPillUi("REC", LcpConstants.FM_THEMES[2].panel, LcpConstants.FM_THEMES[2].faint),
    val playPill: HeaderPillUi = HeaderPillUi("▶", LcpConstants.FM_THEMES[2].panel, LcpConstants.FM_THEMES[2].faint),
    val sceneText: String = "S—",
    val sceneActiveHighlight: Boolean = false,
    val bpmText: String = "120.0",
    val linkDotRgb: Rgb8 = LcpConstants.STATUS_WARN,
    val tracks: List<TrackRowUi> = defaultTracks(),
    val auxTracks: List<AuxTrackButtonUi> = defaultAuxTracks(),
    val row1Title: String = "FX > Sends",
    val row1Crumb: String = "K1–K4",
    val row2Title: String = "ENV > Envelope",
    val row2Crumb: String = "K5–K8",
    val shiftActive: Boolean = false,
    val fixedVelocity: Boolean = false,
    val row1Knobs: List<KnobCellUi> = defaultKnobs(0, LcpConstants.DEFAULT_R1_NAMES),
    val row2Knobs: List<KnobCellUi> = defaultKnobs(4, LcpConstants.DEFAULT_R2_NAMES),
    val footerText: String = "Linking with FM-1...",
) {
    companion object {
        private fun defaultTracks(): List<TrackRowUi> {
            val th = LcpConstants.FM_THEMES[2]
            return (1..8).map { t ->
                TrackRowUi(
                    trackNumber = t,
                    isSelected = t == 1,
                    patternText = "P1",
                    name = if (t == 1) "kit" else "T$t",
                    inkRgb = th.ink[t - 1],
                    isEffectivelyMuted = false,
                    meterNormalized = 0f,
                    statusText = "",
                    statusKind = TrackStatusKind.NONE,
                )
            }
        }

        private fun defaultAuxTracks(): List<AuxTrackButtonUi> = listOf(
            AuxTrackButtonUi(LcpConstants.AUX_BRAIN, "COND", false),
            AuxTrackButtonUi(LcpConstants.AUX_PUNCH, "THROW", false),
            AuxTrackButtonUi(LcpConstants.AUX_WEAVE, "WEAVE", false),
            AuxTrackButtonUi(LcpConstants.AUX_MOD, "MOD", false),
        )

        private fun defaultKnobs(offset: Int, names: List<String>): List<KnobCellUi> {
            val ink = LcpConstants.FM_THEMES[2].ink[0]
            return names.mapIndexed { i, nm ->
                KnobCellUi(
                    index = offset + i + 1,
                    name = nm,
                    valueText = "—",
                    available = false,
                    isLinked = false,
                    isLiveLocked = false,
                    isBipolar = false,
                    showBar = false,
                    normalizedValue = 0f,
                    liveNormalizedValue = null,
                    accentRgb = ink,
                )
            }
        }
    }
}

enum class BleConnectionState {
    DISCONNECTED,
    SCANNING,
    CONNECTING,
    CONNECTED,
}

enum class ActiveFm1Transport {
    NONE,
    USB,
    BLUETOOTH,
}

data class DiscoveredBleDevice(
    val address: String,
    val name: String,
    val rssi: Int,
    val advertisesMidiService: Boolean,
)

data class UsbMidiDeviceSummary(
    val id: Int,
    val name: String,
    val manufacturer: String,
    val inputPortCount: Int,
    val outputPortCount: Int,
    val portNames: List<String>,
    val isApcCandidate: Boolean,
    val isFm1Candidate: Boolean = false,
)

data class ConnectionState(
    val activeFm1Transport: ActiveFm1Transport = ActiveFm1Transport.NONE,
    val bleState: BleConnectionState = BleConnectionState.DISCONNECTED,
    val bleDeviceName: String? = null,
    val bleDeviceAddress: String? = null,
    val bleMtuPayload: Int = 20,
    val bleScanning: Boolean = false,
    val discoveredBleDevices: List<DiscoveredBleDevice> = emptyList(),
    val usbFm1Connected: Boolean = false,
    val usbFm1DeviceId: Int? = null,
    val usbFm1DeviceName: String? = null,
    val apcConnected: Boolean = false,
    val apcDeviceId: Int? = null,
    val apcDeviceName: String? = null,
    val apcControlPortLabel: String? = null,
    val apcKeysPortLabel: String? = null,
    val usbMidiDevices: List<UsbMidiDeviceSummary> = emptyList(),
    val serviceRunningInBackground: Boolean = false,
    val bridgeStopped: Boolean = false,
    val lastTransportError: String? = null,
)
