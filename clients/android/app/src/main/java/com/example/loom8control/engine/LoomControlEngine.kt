package com.example.loom8control.engine

import com.example.loom8control.protocol.LcpConstants
import com.example.loom8control.protocol.LcpConstants.Rgb8
import java.util.Locale
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Hardware MIDI output ports matching TouchOSC v0.9 Connections 1 (APC Control) & 2 (FM-1 LOOM-8).
 */
interface MidiTransportSink {
    fun sendToApcControl(message: ByteArray)
    fun sendToApcControlBatch(messages: ByteArray) = sendToApcControl(messages)
    fun sendToFm1(message: ByteArray)
    fun isFm1TransportReady(): Boolean
}

/**
 * Pure Kotlin, deterministic port of `tools/loom_control/loom_control_v09.lua`.
 *
 * All timing comes from the caller-supplied monotonic clock (`nowMs`) so the entire controller
 * state machine (LCP v1 sync, APC 5x8 RGB pad matrix & soft buttons, 3s delete / green create
 * guards, 16-step drum sequencer with color averaging + playhead auto-follow, discrete knob
 * quantization, 1-click latching sustain, 24 dB/s meter ballistics, BPM unison blink, keepalive)
 * is 100% unit-testable off-device.
 */
class LoomControlEngine(
    private val sink: MidiTransportSink,
    initialConfig: LoomConfig = LoomConfig(),
    initialReqId: Int = 0,
) {
    private var cfg: LoomConfig = initialConfig

    // --- Link & firmware metadata ---
    private var link: LinkStatus = LinkStatus.OFFLINE
    private var fwMaj: Int = 0
    private var fwMin: Int = 0
    private var caps: Int = 0
    private var kitNote0: Int = 36
    private var projGen: Int = -1
    private var projSlot: Int = 127
    private var rev: Int = 0
    private var reqId: Int = initialReqId.coerceIn(0, 126)
    private var pendingHelloReqId: Int = 0
    private var prevHelloReqId: Int = 0
    private var inSnap: Boolean = false
    private var snapStartMs: Long = 0L
    private var themeIx: Int = 2

    // --- Timers ---
    private var lastRxMs: Long = 0L
    private var lastSyncRxMs: Long = 0L
    private var lastHelloMs: Long = -10_000L
    private var lastTickNowMs: Long = 0L
    private var pingSentMs: Long = 0L
    private var pingCount: Int = 0
    private var rxCount: Long = 0L
    private var playStartMs: Long = 0L
    private var playBeatOn: Boolean = false
    private var susBlinkOn: Boolean = true
    private var susBlinkMs: Long = 0L
    private var pendingMuteReqId: Int = 0
    private var muteHoldoffUntilMs: Long = 0L

    // --- Track & page selection (1-based 1..8 matching Lua semantics) ---
    private var uiTrack: Int = 1
    private var instTrack: Int = 1
    private var dsound: Int = 1
    private var r2Page: Int = 10

    private data class TrackModel(
        var ch: Int,
        var midiOut: Int,
        var eng: Int,
        var kslot: Int,
        var rgb: Rgb8,
        var apc: Int,
        var pkind: Int,
        var pid: Int,
        var name: String,
    )

    private data class ParamModel(
        var trk: Int = 0,
        var avail: Boolean = false,
        var relOnly: Boolean = false,
        var bipolar: Boolean = false,
        var live: Boolean = false,
        var inactive: Boolean = false,
        var lo: Int = 0,
        var hi: Int = 127,
        var valRaw: Int = 0,
        var liveVal: Int = LcpConstants.NONE14,
        var name: String = "—",
        var txt: String = "—",
    )

    private val tracks = Array(8) { idx -> defaultTrack(idx, themeIx) }
    private val pats = IntArray(8)
    private val patCued = arrayOfNulls<Int>(8)
    private val patUsed = IntArray(8)
    private val params = Array(16) { ParamModel() }

    // --- Scenes ---
    private var sceneMask: Long = 0L
    private var sceneCount: Int = 0
    private var sceneActive: Int = 0
    private var sceneCued: Int? = null
    private var scenePolicy: Int = 0
    private var scenePage: Int = 0

    // --- Transport & recording ---
    private var play: Int = 0
    private var rec: Int = 0
    private var rmode: Int = 0
    private var cin: Int = 0
    private var clk: Int = 0
    private var songOn: Boolean = false
    private var bpmX10: Int = 1200

    // --- Mutes ---
    private var noteMute: Int = 0
    private var soloMask: Int = 0
    private val mixMute = IntArray(8)
    private var kitNoteMute: Int = 0
    private var kitAudioMute: Int = 0

    // --- Raw live meters & drum hits (no artificial decay/drag) ---
    private val meters = DoubleArray(8)
    private val drumFlash = HashMap<Int, Long>()

    // --- Drum 16-step sequencer ---
    private data class HeldDrum(val pad: Int, val d: Int)

    private val heldDrumStack = ArrayList<HeldDrum>()
    private var drumPage: Int = 0
    private var drumPatLen: Int = 16
    private val drumMasks = IntArray(11)
    private var drumPlayStep: Int = -1
    private var drumFollowPlayhead: Boolean = true

    // --- Track 16-step sequencer (Rows 3–4 mirror of FM-1 P_STEPS) ---
    private data class HeldStep(val trk0: Int, val page: Int, val stepOfs: Int)

    private var trackSeqPage: Int = 0
    private var trackPatLen: Int = 16
    private var trackStepMask: Int = 0
    private var trackTailMask: Int = 0
    private var trackHeldMask: Int = 0
    private var trackPlayStep: Int = -1
    private var trackFollowPlayhead: Boolean = true
    private val heldStepPads = HashMap<Int, HeldStep>()

    // --- Exclusive Middle-2-Row view (Rows 3-4) & Create/Delete guards ---
    private var middleView: MiddleView = MiddleView.METERS

    private enum class ConfirmKind { CREATE_SCENE, DELETE_SCENE, CREATE_PAT, DELETE_PAT }

    private data class ConfirmAction(val kind: ConfirmKind, val idx: Int, val trk: Int = 0)
    private data class LongHold(
        val pad: Int,
        val isScene: Boolean,
        val idx: Int,
        val trk: Int,
        val downMs: Long,
        var armed: Boolean = false,
        val canDelete: Boolean = true,
    )

    private var confirmAction: ConfirmAction? = null
    private var longHold: LongHold? = null

    // --- Hold-SOLO / Hold-MUTE / Hold-REC modifiers & Shift tap-to-cycle ---
    private var soloHeld: Boolean = false
    private var soloUsed: Boolean = false
    private var muteHeld: Boolean = false
    private var recHoldBtn: Int = 0
    private var recHoldDownMs: Long = 0L
    private var recHoldActive: Boolean = false
    private var recHoldUsed: Boolean = false
    private var shiftDownMs: Long = 0L
    private var shiftUsed: Boolean = false

    // --- Discrete-option knob quantization, USB/BLE delta coalescing, & active touch highlight (0..15) ---
    private val knobAccum = IntArray(8)
    private val knobKey = Array(8) { "" }
    private val pendingParamDelta = IntArray(16)
    private val lastParamDeltaMs = LongArray(16)
    private val pendingParamTrack = IntArray(16)
    private val knobTouchedUntilMs = LongArray(16)

    // --- Local latching sustain & fixed key velocity ---
    private data class HeldNote(val ch: Int, val pitch: Int, val d: Int = 0)

    private var susState: SustainState = SustainState.OFF
    private val sustainedKeys = ArrayList<HeldNote>()
    private var fixedVelocity: Boolean = false

    // --- Local APC state (FREE/Home = 4-row meters & view pagination, SCENES, or DRUMS) ---
    private var padMode: PadMode = PadMode.SCENES
    private var shift: Boolean = false
    private val heldPads = HashMap<Int, HeldNote>()
    private val heldKeys = HashMap<Int, HeldNote>()

    // --- Diff caches, USB MIDI LED batch buffer & dirty flags ---
    private val ledCache = HashMap<Int, Int>()
    private val btnCache = HashMap<Int, Int>()
    private val apcTxBuf = ByteArray(256)
    private var apcTxLen: Int = 0
    private var padsDirty: Boolean = true
    private var uiDirty: Boolean = true
    private var metersDirty: Boolean = false
    private var footer: String = "Tap link dot to connect FM-1"

    init {
        resetStateTables()
    }

    fun updateConfig(newConfig: LoomConfig, nowMs: Long) {
        val kitChanged = cfg.kitTrack != newConfig.kitTrack
        val themeChanged = cfg.themeOverride != newConfig.themeOverride
        val stoppedMetersChanged = cfg.showStoppedMeters != newConfig.showStoppedMeters
        cfg = newConfig
        if (kitChanged || themeChanged || stoppedMetersChanged) {
            padsDirty = true
            uiDirty = true
            if (themeChanged) {
                recomputeTrackApcColors()
            }
            if (padsDirty) {
                padsDirty = false
                drawAllHardware(nowMs)
            }
        }
    }

    fun onFm1TransportConnected(nowMs: Long) {
        invalidateLEDs()
        link = LinkStatus.LINKING
        inSnap = false
        pendingHelloReqId = 0
        prevHelloReqId = 0
        pendingParamDelta.fill(0)
        pingSentMs = 0L
        pingCount = 0
        footer = "Linking with FM-1..."
        sendHello(autoSnap = true, nowMs = nowMs)
        drawAllHardware(nowMs)
        padsDirty = false
        uiDirty = true
    }

    fun onFm1TransportDisconnected(reason: String = "FM-1 offline — tap link dot to connect") {
        markDisconnected(reason)
    }

    fun onApcConnected(nowMs: Long) {
        invalidateLEDs()
        drawAllHardware(nowMs)
        padsDirty = false
        uiDirty = true
    }

    fun onApcDisconnected() {
        releaseAllHeld(alsoSustain = false)
        ledCache.clear()
        btnCache.clear()
        uiDirty = true
    }

    fun requestResync(nowMs: Long) {
        if (!sink.isFm1TransportReady()) {
            markDisconnected("FM-1 not connected")
            return
        }
        link = LinkStatus.LINKING
        inSnap = false
        pendingHelloReqId = 0
        prevHelloReqId = 0
        sendHello(autoSnap = true, nowMs = nowMs)
        uiDirty = true
    }

    fun refreshApcLeds(nowMs: Long) {
        invalidateLEDs()
        drawAllHardware(nowMs)
        padsDirty = false
    }

    /** Select an aux track (COND/THROW/WEAVE/MOD) directly from the companion dashboard. */
    fun selectAuxTrack(trackId0: Int, nowMs: Long) {
        if (trackId0 !in 0..LcpConstants.AUX_MOD) return
        if (!sink.isFm1TransportReady()) return
        disarmConfirm(silent = true)
        pendingParamDelta.fill(0)
        knobTouchedUntilMs.fill(0L)
        if (middleView == MiddleView.TRACK_SEQ) {
            releaseHeldStepPads()
            if (trackId0 in 0..9) {
                trackSeqPage = 0
                trackFollowPlayhead = true
                sendLcp(LcpConstants.CMD_SELECT_TRACK, trackId0)
                sendLcp(LcpConstants.CMD_TRACK_STEPS_GET, trackId0, 0)
            } else {
                exitTrackSeq(MiddleView.METERS)
                sendLcp(LcpConstants.CMD_SELECT_TRACK, trackId0)
            }
        } else {
            sendLcp(LcpConstants.CMD_SELECT_TRACK, trackId0)
        }
        padsDirty = true
        uiDirty = true
        if (padsDirty) {
            padsDirty = false
            drawAllHardware(nowMs)
        }
    }

    fun sendByeIfReady() {
        releaseAllHeld(alsoSustain = false)
        if (sink.isFm1TransportReady()) {
            sendLcp(LcpConstants.CMD_BYE)
        }
    }

    fun shutdownCleanly() {
        releaseAllHeld(alsoSustain = true)
        if (sink.isFm1TransportReady()) {
            sendLcp(LcpConstants.CMD_BYE)
        }
        // Darken all APC pads and soft keys cleanly on exit
        for (p in 0 until 40) {
            sink.sendToApcControl(byteArrayOf(0x90.toByte(), p.toByte(), 0))
        }
        for (b in listOf(64, 65, 66, 67, 68, 69, 70, 71, 81, 82, 83, 84, 85, 86, 91, 93)) {
            sink.sendToApcControl(byteArrayOf(0x90.toByte(), b.toByte(), 0))
        }
        ledCache.clear()
        btnCache.clear()
    }

    /** Returns true if UI state changed since last [buildUiState]. */
    fun consumeUiDirty(): Boolean {
        val dirty = uiDirty || metersDirty
        uiDirty = false
        metersDirty = false
        return dirty
    }

    fun isActivelyAnimating(): Boolean {
        if (play == 1) return true
        if (susState == SustainState.ARMED) return true
        if (longHold != null && !longHold!!.armed) return true
        if (recHoldBtn != 0 && !recHoldActive) return true
        if (drumFlash.isNotEmpty()) return true
        for (pid in 0 until 16) {
            if (pendingParamDelta[pid] != 0 || knobTouchedUntilMs[pid] > 0L) return true
        }
        return false
    }

    /**
     * Periodic tick (intended ~60 Hz when active / ~20 Hz when idle in background).
     * Mirrors TouchOSC `update()`.
     */
    fun tick(nowMs: Long) {
        lastTickNowMs = nowMs

        // 0. Flush any coalesced continuous knob deltas (<= 1 frame / 18 ms per param)
        flushPendingParamDeltas(nowMs)

        // 1. Expire active knob touch highlights (900 ms matching FM-1 firmware ui.c touch())
        for (pid in 0 until 16) {
            val until = knobTouchedUntilMs[pid]
            if (until in 1L..nowMs) {
                knobTouchedUntilMs[pid] = 0L
                uiDirty = true
            }
        }

        // 2. Expire remote drum hit flashes
        if (drumFlash.isNotEmpty()) {
            val it = drumFlash.entries.iterator()
            var expired = false
            while (it.hasNext()) {
                if (nowMs >= it.next().value) {
                    it.remove()
                    expired = true
                }
            }
            if (expired && padMode == PadMode.DRUMS) {
                drawUpperPads(nowMs)
                flushApcBatch()
            }
        }

        // 3. 3-second long hold -> arm solid RED delete confirmation
        val lh = longHold
        if (lh != null && !lh.armed && nowMs - lh.downMs >= cfg.deleteHoldMs) {
            lh.armed = true
            if (lh.isScene) {
                confirmAction = ConfirmAction(ConfirmKind.DELETE_SCENE, lh.idx)
                footer = "Tap S${lh.idx + 1} again to DELETE"
                padsDirty = true
                uiDirty = true
            } else if (lh.canDelete) {
                confirmAction = ConfirmAction(ConfirmKind.DELETE_PAT, lh.idx, lh.trk)
                footer = "Tap P${lh.idx + 1} again to DELETE"
                padsDirty = true
                uiDirty = true
            }
        }

        // 3b. Hold REC / REC ARM >= 220 ms -> mirror FM-1 Record Settings (CLICK/COUNT/QUANT/MODE) onto K5–K8
        if (recHoldBtn != 0 && !recHoldActive && nowMs - recHoldDownMs >= LcpConstants.REC_HOLD_PREVIEW_MS) {
            recHoldActive = true
            sendLcp(LcpConstants.CMD_UI_NAV, LcpConstants.UI_NAV_REC_HOLD_ON)
            footer = "Record Settings (K5–K8)"
            uiDirty = true
        }

        // 4. BPM beat blink: STOP ALL CLIPS (81, white) & REC ARM (85, red) blink in unison at BPM
        if (play == 1 && bpmX10 >= 400) {
            val beatMs = (600_000L / bpmX10).coerceAtLeast(1L)
            val onMs = min(140L, beatMs / 3L)
            val elapsed = (nowMs - playStartMs).coerceAtLeast(0L)
            val phase = elapsed % beatMs
            val on = phase < onMs
            if (on != playBeatOn) {
                playBeatOn = on
                drawHardwareButtons()
                flushApcBatch()
            }
        }

        // 5. Armed Sustain blink in dashboard header (2 Hz)
        if (susState == SustainState.ARMED && nowMs - susBlinkMs >= 260L) {
            susBlinkMs = nowMs
            susBlinkOn = !susBlinkOn
            uiDirty = true
        }

        // 5b. Auto-recover if a BLE snapshot STATE_BOUNDARY(end) packet was dropped
        if (inSnap && nowMs - snapStartMs >= 2500L) {
            inSnap = false
            padsDirty = true
            uiDirty = true
            if (sink.isFm1TransportReady()) {
                sendLcp(LcpConstants.CMD_GET_STATE, 0x7F)
            }
        }

        // 6. Connection handshake & keepalive watchdog (only when transport is up)
        if (sink.isFm1TransportReady()) {
            when (link) {
                LinkStatus.LINKING, LinkStatus.OFFLINE -> {
                    if (nowMs - lastHelloMs >= 2500L) {
                        sendHello(autoSnap = true, nowMs = nowMs)
                    }
                }

                LinkStatus.SYNCING -> {
                    if (nowMs - lastSyncRxMs >= 3000L && nowMs - lastHelloMs >= 3000L) {
                        inSnap = false
                        sendHello(autoSnap = true, nowMs = nowMs)
                    }
                }

                LinkStatus.LINKED -> {
                    if (nowMs - lastRxMs >= 6000L) {
                        if (pingSentMs == 0L) {
                            pingSentMs = nowMs
                            pingCount++
                            sendHello(autoSnap = false, nowMs = nowMs)
                        } else if (nowMs - pingSentMs >= 2500L) {
                            if (pingCount >= 2) {
                                markDisconnected("FM-1 offline — reconnecting...")
                            } else {
                                pingSentMs = nowMs
                                pingCount++
                                sendHello(autoSnap = false, nowMs = nowMs)
                            }
                        }
                    }
                }
            }
        }

        if (padsDirty) {
            padsDirty = false
            drawAllHardware(nowMs)
        }
    }

    /** Inbound complete MIDI message (SysEx or short) from FM-1 (Connection 2). */
    fun onFm1MidiMessage(msg: ByteArray, nowMs: Long) {
        if (msg.isEmpty()) return
        if ((msg[0].toInt() and 0xFF) == LcpConstants.SYSEX_START) {
            handleLcp(msg, nowMs)
        }
    }

    /** Inbound complete MIDI message from APC Key 25 MK2 Keys port (Connection 3). */
    fun onApcKeysMessage(msg: ByteArray, nowMs: Long) {
        if (msg.size < 2) return
        val s = msg[0].toInt() and 0xFF
        if (s >= 0xF0) return
        val n = msg[1].toInt() and 0x7F
        val v = if (msg.size >= 3) msg[2].toInt() and 0x7F else 0
        val kind = s and 0xF0
        val down = (kind == 0x90 && v > 0)
        val up = (kind == 0x80) || (kind == 0x90 && v == 0)

        // Local APC Sustain button (CC 64)
        if (kind == 0xB0 && n == 64) {
            if (v >= 64) {
                if (shift) shiftUsed = true
                handleSustainClick(nowMs)
            }
            return
        }

        val tr = tracks[instTrack - 1]
        val isConductor = uiTrack == LcpConstants.AUX_BRAIN + 1
        val targetCh = if (isConductor) 0 else tr.ch
        if (down) {
            if (shift) shiftUsed = true
            disarmConfirm(silent = false)
            var pitch = n
            if (!isConductor && tr.eng == LcpConstants.EG_KIT) {
                val d = n % 12
                if (d == 11) return
                pitch = (kitNote0 + d) and 0x7F
            }
            if (susState == SustainState.ARMED) {
                susState = SustainState.ON
                footer = "Sustain ON"
                uiDirty = true
            }
            removeSustainedMatch(targetCh, pitch)
            heldKeys[n]?.let { prev -> noteOff(prev.ch, prev.pitch) }
            heldKeys[n] = HeldNote(targetCh, pitch)
            val outVel = if (fixedVelocity) LcpConstants.FM1_DEFAULT_KEY_VEL else v
            noteOn(targetCh, pitch, outVel)
        } else if (up) {
            val prev = heldKeys.remove(n)
            if (prev != null) {
                if (susState == SustainState.ON) {
                    sustainedKeys.add(prev)
                } else {
                    noteOff(prev.ch, prev.pitch)
                }
            }
        } else if (kind == 0xB0 || kind == 0xE0) {
            val ccCh = tr.ch
            sink.sendToFm1(byteArrayOf((kind or ((ccCh - 1) and 0x0F)).toByte(), n.toByte(), v.toByte()))
        } else if (kind == 0xD0) {
            val ccCh = tr.ch
            sink.sendToFm1(byteArrayOf((0xD0 or ((ccCh - 1) and 0x0F)).toByte(), n.toByte()))
        }
    }

    /** Inbound complete MIDI message from APC Key 25 MK2 Control port (Connection 1). */
    fun onApcControlMessage(msg: ByteArray, nowMs: Long) {
        if (msg.size < 2) return
        val s = msg[0].toInt() and 0xFF
        if (s >= 0xF0) return
        val n = msg[1].toInt() and 0x7F
        val v = if (msg.size >= 3) msg[2].toInt() and 0x7F else 0
        val kind = s and 0xF0
        val down = (kind == 0x90 && v > 0)
        val up = (kind == 0x80) || (kind == 0x90 && v == 0)

        // Sustain CC 64 can arrive on Control port on some setups
        if (kind == 0xB0 && n == 64) {
            if (v >= 64) {
                if (shift) shiftUsed = true
                handleSustainClick(nowMs)
            }
            return
        }

        // Eight relative encoders (CC 48..55: K1..K8)
        if (kind == 0xB0 && n in 48..55) {
            actionEncoder(n - 47, decodeDelta(v), nowMs)
            return
        }

        // Momentary Shift modifier (Note 98) + short tap on release cycles FM-1 view/sub-pages
        if (n == 98 && (down || up)) {
            if (down) {
                if (!shift) {
                    shift = true
                    shiftDownMs = nowMs
                    shiftUsed = false
                    uiDirty = true
                }
            } else {
                val wasShift = shift
                shift = false
                if (wasShift && !shiftUsed && nowMs - shiftDownMs < LcpConstants.TAP_HOLD_THRESHOLD_MS) {
                    disarmConfirm(silent = false)
                    sendLcp(LcpConstants.CMD_UI_NAV, LcpConstants.UI_NAV_VIEW_NEXT)
                }
                uiDirty = true
            }
            return
        }

        // Any other control press while Shift is held marks Shift as used (never fires tap-to-cycle on release)
        if (down && shift) shiftUsed = true

        // Record buttons (85 = REC ARM, 93 = REC): hold to mirror & tweak FM-1 Record Settings (K5–K8),
        // short tap on release to arm/toggle recording (never records when held or used to tweak knobs).
        if ((n == 85 || n == 93) && (down || up)) {
            if (down) {
                disarmConfirm(silent = false)
                if (recHoldBtn == 0) {
                    recHoldBtn = n
                    recHoldDownMs = nowMs
                    recHoldActive = false
                    recHoldUsed = false
                }
            } else if (recHoldBtn == n) {
                val wasActive = recHoldActive
                val wasUsed = recHoldUsed
                val heldMs = nowMs - recHoldDownMs
                recHoldBtn = 0
                recHoldActive = false
                recHoldUsed = false
                if (wasActive) {
                    sendLcp(LcpConstants.CMD_UI_NAV, LcpConstants.UI_NAV_REC_HOLD_OFF)
                    if (footer.startsWith("Record Settings")) footer = ""
                }
                if (!wasUsed && heldMs < LcpConstants.TAP_HOLD_THRESHOLD_MS) {
                    if (n == 85) {
                        if (play == 1) {
                            sendLcp(LcpConstants.CMD_RECORD_SET, 3)
                        } else {
                            sendLcp(LcpConstants.CMD_RECORD_SET, if (rec != 0) 0 else 2)
                        }
                    } else {
                        if (play == 1 && rec != 0) {
                            sendLcp(LcpConstants.CMD_RECORD_SET, 0)
                        } else {
                            sendLcp(LcpConstants.CMD_RECORD_SET, 1)
                        }
                    }
                }
                padsDirty = true
                uiDirty = true
            }
            if (padsDirty) {
                padsDirty = false
                drawAllHardware(nowMs)
            }
            return
        }

        // Side 2 / SOLO (83): hold + track pad = solo track via built-in note mute;
        // short tap release = toggle Drums mode <-> Home (FREE).
        if (n == 83 && (down || up)) {
            if (down) {
                disarmConfirm(silent = false)
                soloHeld = true
                soloUsed = false
                padsDirty = true
            } else {
                val used = soloUsed
                soloHeld = false
                soloUsed = false
                if (!used) {
                    actionToggleMode(PadMode.DRUMS)
                }
                padsDirty = true
                uiDirty = true
            }
            if (padsDirty) {
                padsDirty = false
                drawAllHardware(nowMs)
            }
            return
        }

        // Side 3 / MUTE (84): hold + track pad = toggle track note mute
        if (n == 84 && (down || up)) {
            if (down) disarmConfirm(silent = false)
            muteHeld = down
            padsDirty = true
            drawAllHardware(nowMs)
            padsDirty = false
            return
        }

        if (down) {
            handleApcControlDown(n, nowMs)
        } else if (up) {
            handleApcControlUp(n)
        }

        if (padsDirty) {
            padsDirty = false
            drawAllHardware(nowMs)
        }
    }

    private fun handleApcControlDown(n: Int, nowMs: Long) {
        // RGB Pad Grid (Notes 0..39)
        if (n in 0 until 40) {
            val i = padIndex(n)
            when {
                i >= 32 -> {
                    // Row 5: Track selector / Hold-SOLO / Hold-MUTE
                    disarmConfirm(silent = false)
                    val t = i - 31
                    when {
                        soloHeld -> {
                            soloUsed = true
                            actionSoloViaNoteMute(t, nowMs)
                        }

                        muteHeld -> {
                            actionToggleNoteMute(t, nowMs)
                        }

                        else -> {
                            when (middleView) {
                                MiddleView.DRUM_SEQ -> {
                                    middleView = MiddleView.METERS
                                    padsDirty = true
                                    uiDirty = true
                                    actionSelectTrack(t)
                                }

                                MiddleView.TRACK_SEQ -> {
                                    releaseHeldStepPads()
                                    trackSeqPage = 0
                                    trackFollowPlayhead = true
                                    actionSelectTrack(t)
                                    sendLcp(LcpConstants.CMD_TRACK_STEPS_GET, t - 1, 0)
                                    padsDirty = true
                                    uiDirty = true
                                }

                                else -> actionSelectTrack(t)
                            }
                        }
                    }
                }

                i in 24..31 && middleView == MiddleView.PATTERNS -> {
                    handlePatternPadDown(n, i - 24, nowMs)
                }

                i in 16..31 -> {
                    disarmConfirm(silent = false)
                    when (middleView) {
                        MiddleView.DRUM_SEQ -> {
                            if (activeHeldDrum() != null) {
                                actionDrumStepToggle(i - 16)
                            }
                        }

                        MiddleView.TRACK_SEQ -> {
                            handleTrackStepPadDown(n, i - 16)
                        }

                        else -> Unit
                    }
                }

                else -> {
                    when (padMode) {
                        PadMode.FREE -> disarmConfirm(silent = false)
                        PadMode.SCENES -> handleScenePadDown(n, scenePage * 16 + i, nowMs)
                        PadMode.DRUMS -> {
                            disarmConfirm(silent = false)
                            val d = drumIndex(i)
                            if (d != null) {
                                if (isKitReady()) {
                                    if (middleView == MiddleView.TRACK_SEQ) {
                                        exitTrackSeq(MiddleView.DRUM_SEQ)
                                    } else {
                                        middleView = MiddleView.DRUM_SEQ
                                    }
                                    val kch = tracks[cfg.kitTrack - 1].ch
                                    val pitch = (kitNote0 + d - 1) and 0x7F
                                    heldPads[n]?.let { prev -> noteOff(prev.ch, prev.pitch) }
                                    heldPads[n] = HeldNote(kch, pitch, d)
                                    heldDrumStack.add(HeldDrum(n, d))
                                    noteOn(kch, pitch, 100)
                                    requestAllDrumSteps()
                                    padsDirty = true
                                    uiDirty = true
                                } else {
                                    footer = "Drums disabled: T${cfg.kitTrack} is not a kit"
                                    uiDirty = true
                                }
                            }
                        }
                    }
                }
            }
            return
        }

        // Left (66) / Right (67): move held sequencer step (like OCT-/OCT+), else paginate
        // where available (Track Seq / Drum Seq / Scenes); Shift + Left/Right steps FM-1 views.
        when (n) {
            66 -> {
                disarmConfirm(silent = false)
                val am = arrowMode()
                when {
                    shift -> {
                        shiftUsed = true
                        sendLcp(LcpConstants.CMD_UI_NAV, LcpConstants.UI_NAV_VIEW_PREV)
                    }

                    am == ArrowMode.STEP_MOVE -> {
                        trackFollowPlayhead = false
                        sendLcp(LcpConstants.CMD_UI_NAV, LcpConstants.UI_NAV_STEP_MOVE_LEFT)
                    }

                    am == ArrowMode.TRACK_PAGE -> actionTrackSeqPage(-1)
                    am == ArrowMode.DRUM_PAGE -> actionDrumSeqPage(-1)
                    am == ArrowMode.SCENE_PAGE -> actionScenePage(-1)
                    else -> Unit
                }
            }

            67 -> {
                disarmConfirm(silent = false)
                val am = arrowMode()
                when {
                    shift -> {
                        shiftUsed = true
                        sendLcp(LcpConstants.CMD_UI_NAV, LcpConstants.UI_NAV_VIEW_NEXT)
                    }

                    am == ArrowMode.STEP_MOVE -> {
                        trackFollowPlayhead = false
                        sendLcp(LcpConstants.CMD_UI_NAV, LcpConstants.UI_NAV_STEP_MOVE_RIGHT)
                    }

                    am == ArrowMode.TRACK_PAGE -> actionTrackSeqPage(1)
                    am == ArrowMode.DRUM_PAGE -> actionDrumSeqPage(1)
                    am == ArrowMode.SCENE_PAGE -> actionScenePage(1)
                    else -> Unit
                }
            }

            // Bottom row VOLUME (68): toggle Fixed Key Velocity (FM-1 built-in default = 127)
            68 -> {
                disarmConfirm(silent = false)
                fixedVelocity = !fixedVelocity
                footer = if (fixedVelocity) {
                    "Fixed Key Velocity ON (${LcpConstants.FM1_DEFAULT_KEY_VEL})"
                } else {
                    "Fixed Key Velocity OFF"
                }
                padsDirty = true
                uiDirty = true
            }

            // Bottom row PAN (69, under T6): jump FM-1 to Arp / Players view (B_ARP)
            69 -> {
                disarmConfirm(silent = false)
                sendLcp(LcpConstants.CMD_UI_NAV, LcpConstants.UI_NAV_ARP)
                footer = "Arp"
                uiDirty = true
            }

            // Bottom row SEND (70, under T7): jump FM-1 to Global view (B_GLO)
            70 -> {
                disarmConfirm(silent = false)
                sendLcp(LcpConstants.CMD_UI_NAV, LcpConstants.UI_NAV_GLOBAL)
                footer = "Global"
                uiDirty = true
            }

            // Bottom row DEVICE (71, under T8): jump FM-1 to Edit view (B_EDIT)
            71 -> {
                disarmConfirm(silent = false)
                if (middleView == MiddleView.TRACK_SEQ) {
                    exitTrackSeq(MiddleView.METERS)
                }
                sendLcp(LcpConstants.CMD_UI_NAV, LcpConstants.UI_NAV_EDIT)
                footer = "Edit"
                padsDirty = true
                uiDirty = true
            }

            // Up (64) / Down (65): preset / kit step; Shift + Up/Down steps engine (like EDIT + ALGORITHM)
            64 -> if (shift) actionEngineStep(cfg.presetUpDir) else actionPresetStep(cfg.presetUpDir)
            65 -> if (shift) actionEngineStep(-cfg.presetUpDir) else actionPresetStep(-cfg.presetUpDir)

            // Side 1 / CLIP STOP (82): toggle Scenes mode <-> Home (FREE 4-row meters)
            82 -> actionToggleMode(PadMode.SCENES)

            // Side 5 / SELECT (86): exclusive MiddleView toggle (PATTERNS <-> METERS)
            86 -> {
                disarmConfirm(silent = true)
                val next = if (middleView == MiddleView.PATTERNS) MiddleView.METERS else MiddleView.PATTERNS
                if (middleView == MiddleView.TRACK_SEQ) {
                    exitTrackSeq(next)
                } else {
                    middleView = next
                }
                footer = ""
                padsDirty = true
                uiDirty = true
            }

            // Transport: Play (91); Stop All Clips (81 = pure Sequencer view toggle; Shift+81 = Panic)
            91 -> {
                disarmConfirm(silent = false)
                if (shift) shiftUsed = true
                val mode = if (shift) {
                    if (play == 0) 2 else 1
                } else {
                    4
                }
                sendLcp(LcpConstants.CMD_TRANSPORT_SET, mode)
            }

            81 -> {
                disarmConfirm(silent = false)
                if (shift) {
                    shiftUsed = true
                    clearSustainedNotes()
                    susState = SustainState.OFF
                    releaseAllHeld(alsoSustain = true)
                    drumFlash.clear()
                    sendLcp(LcpConstants.CMD_PANIC)
                    footer = "Panic"
                } else if (middleView != MiddleView.TRACK_SEQ) {
                    enterTrackSeq()
                } else {
                    exitTrackSeq(MiddleView.METERS)
                    footer = ""
                }
                padsDirty = true
                uiDirty = true
            }
        }
    }

    private fun handleApcControlUp(n: Int) {
        val lh = longHold
        if (lh != null && lh.pad == n) {
            longHold = null
            if (!lh.armed) {
                if (lh.isScene) {
                    sendLcp(LcpConstants.CMD_SCENE_SELECT, lh.idx, 0)
                    footer = ""
                } else {
                    drumPage = 0
                    drumFollowPlayhead = true
                    sendLcp(LcpConstants.CMD_PATTERN_SELECT, lh.trk - 1, lh.idx)
                    footer = "T${lh.trk} · Pattern P${lh.idx + 1}"
                }
                padsDirty = true
                uiDirty = true
            }
        }

        val heldStep = heldStepPads.remove(n)
        if (heldStep != null) {
            if (heldStepPads.isEmpty()) {
                trackHeldMask = 0
            } else {
                trackHeldMask = trackHeldMask and (1 shl heldStep.stepOfs).inv()
            }
            sendLcp(LcpConstants.CMD_STEP_PAD, heldStep.trk0, heldStep.page, heldStep.stepOfs, 0)
            padsDirty = true
            uiDirty = true
        }

        val held = heldPads.remove(n)
        if (held != null) {
            noteOff(held.ch, held.pitch)
            for (idx in heldDrumStack.indices.reversed()) {
                if (heldDrumStack[idx].pad == n) {
                    heldDrumStack.removeAt(idx)
                }
            }
            padsDirty = true
            uiDirty = true
        }
    }

    // -------------------------------------------------------------------------
    // LCP v1 Inbound Decoder
    // -------------------------------------------------------------------------

    private fun handleLcp(msg: ByteArray, nowMs: Long) {
        val len = msg.size
        if (len < 8) return
        if (b(msg, 0) != LcpConstants.SYSEX_START ||
            b(msg, 1) != LcpConstants.H0 ||
            b(msg, 2) != LcpConstants.H1 ||
            b(msg, 3) != LcpConstants.H2 ||
            b(msg, 4) != LcpConstants.VER
        ) {
            return
        }
        val mtype = b(msg, 5)
        // Before HELLO_REPLY(req) arrives, discard any stale pre-force-close frames draining from FM-1's USB sx_out_q
        if (link == LinkStatus.LINKING || link == LinkStatus.OFFLINE) {
            if (mtype != LcpConstants.MSG_HELLO_REPLY || len < 19) return
            val replyReq = b(msg, 6)
            if (pendingHelloReqId != 0 && replyReq != pendingHelloReqId && replyReq != prevHelloReqId) {
                return
            }
            pendingHelloReqId = 0
            prevHelloReqId = 0
        }
        lastRxMs = nowMs
        pingSentMs = 0L
        pingCount = 0
        rxCount++

        when (mtype) {
            LcpConstants.MSG_HELLO_REPLY -> {
                if (len < 19) return
                fwMaj = b(msg, 8)
                fwMin = b(msg, 9)
                caps = u14(b(msg, 10), b(msg, 11))
                kitNote0 = b(msg, 14)
                val gen = b(msg, 15)
                val slot = b(msg, 16)
                val newRev = b(msg, 17)
                lastSyncRxMs = nowMs
                if (link != LinkStatus.LINKED) {
                    projGen = gen
                    projSlot = slot
                    rev = newRev
                    link = LinkStatus.SYNCING
                    footer = "Syncing with FM-1 v$fwMaj.$fwMin..."
                    uiDirty = true
                } else if (gen != projGen || slot != projSlot || newRev != rev) {
                    projGen = gen
                    projSlot = slot
                    link = LinkStatus.SYNCING
                    sendLcp(LcpConstants.CMD_GET_STATE, 0x7F)
                    uiDirty = true
                }
                return
            }

            LcpConstants.MSG_ACK -> {
                if (len < 11) return
                val ackReq = b(msg, 6)
                val cmd = b(msg, 7)
                val st = b(msg, 8)
                rev = b(msg, 9)
                lastSyncRxMs = nowMs
                if (pendingMuteReqId != 0 && ackReq == pendingMuteReqId) {
                    pendingMuteReqId = 0
                }
                if (st != 0 && cmd == LcpConstants.CMD_PRESET_STEP && st == 2) {
                    footer = "Preset step unavailable on MIDI track"
                    uiDirty = true
                } else if (st != 0 && cmd == LcpConstants.CMD_PATTERN_CLONE) {
                    footer = if (st == 2) {
                        "Pattern clone needs FM-1 firmware update"
                    } else {
                        "Pattern clone failed (err $st)"
                    }
                    uiDirty = true
                } else if (st != 0 && cmd == LcpConstants.CMD_UI_NAV) {
                    footer = "Global / Arp shortcut needs FM-1 firmware update"
                    uiDirty = true
                }
                return
            }

            LcpConstants.MSG_STATE_BOUNDARY -> {
                if (len < 12) return
                val kind = b(msg, 6)
                projGen = b(msg, 8)
                projSlot = b(msg, 9)
                rev = b(msg, 10)
                lastSyncRxMs = nowMs
                if (kind == 0) {
                    inSnap = true
                    snapStartMs = nowMs
                    link = LinkStatus.SYNCING
                } else {
                    inSnap = false
                    link = LinkStatus.LINKED
                    footer = ""
                    invalidateLEDs()
                    drawAllHardware(nowMs)
                    padsDirty = false
                    uiDirty = true
                }
                return
            }

            LcpConstants.MSG_TRACK_METERS -> {
                if (len < 16) return
                var ledUpdated = false
                for (t in 1..8) {
                    val pk = b(msg, 6 + t).toDouble()
                    if (meters[t - 1] != pk) {
                        meters[t - 1] = pk
                        if (middleView == MiddleView.METERS) {
                            drawTrackColumn(t)
                            ledUpdated = true
                        }
                        metersDirty = true
                    }
                }
                if (ledUpdated) {
                    flushApcBatch()
                }
                return
            }

            LcpConstants.MSG_DRUM_HITS -> {
                if (len < 10) return
                val trk1 = b(msg, 6) + 1
                if (trk1 == cfg.kitTrack) {
                    val mask = u14(b(msg, 7), b(msg, 8))
                    for (d in 1..11) {
                        if (bitTest(mask, d - 1)) {
                            drumFlash[d] = nowMs + 95L
                        }
                    }
                    if (padMode == PadMode.DRUMS) {
                        drawUpperPads(nowMs)
                        flushApcBatch()
                    }
                }
                return
            }

            LcpConstants.MSG_PLAYHEAD -> {
                if (len < 10) return
                val trk1 = b(msg, 6) + 1
                val lo = b(msg, 7)
                val hi = b(msg, 8)
                val ph = if (lo == 0x7F && hi == 0x7F) -1 else u14(lo, hi)
                if (trk1 == cfg.kitTrack) {
                    drumPlayStep = ph
                    if (isDrumSeqVisible()) {
                        if (play == 1 && drumFollowPlayhead && drumPlayStep >= 0 && drumPatLen > 16) {
                            val phPg = drumPlayStep / 16
                            if (phPg != drumPage && phPg <= drumMaxPage()) {
                                drumPage = phPg
                                requestAllDrumSteps()
                                drawHardwareButtons()
                                uiDirty = true
                            }
                        }
                        drawDrumSeqRows(activeHeldDrum())
                        flushApcBatch()
                    }
                }
                if (trk1 == activeSeqTrack0() + 1) {
                    trackPlayStep = ph
                    if (middleView == MiddleView.TRACK_SEQ) {
                        if (play == 1 && trackFollowPlayhead && heldStepPads.isEmpty() && trackPlayStep >= 0 && trackPatLen > 16) {
                            val phPg = trackPlayStep / 16
                            if (phPg != trackSeqPage && phPg <= trackMaxPage()) {
                                trackSeqPage = phPg
                                sendLcp(LcpConstants.CMD_TRACK_STEPS_GET, activeSeqTrack0(), trackSeqPage)
                                drawHardwareButtons()
                                uiDirty = true
                            }
                        }
                        drawTrackSeqRows()
                        flushApcBatch()
                    }
                }
                return
            }
        }

        // Remaining notifications carry `rev` at msg[6]
        rev = b(msg, 6)
        lastSyncRxMs = nowMs

        when (mtype) {
            LcpConstants.MSG_TRACK_SELECTED -> {
                if (len < 11) return
                val prevUi = uiTrack
                val prevInst = instTrack
                val prevR2 = r2Page
                uiTrack = b(msg, 7) + 1
                val ni = b(msg, 8) + 1
                if (ni in 1..8) instTrack = ni
                dsound = b(msg, 9) + 1
                if (len >= 12) r2Page = b(msg, 10)
                if (uiTrack != prevUi || instTrack != prevInst || r2Page != prevR2) {
                    knobTouchedUntilMs.fill(0L)
                }
                if (uiTrack != prevUi || instTrack != prevInst) {
                    pendingParamDelta.fill(0)
                    heldStepPads.clear()
                    trackHeldMask = 0
                    trackSeqPage = 0
                    trackPlayStep = -1
                    trackFollowPlayhead = true
                    if (middleView == MiddleView.TRACK_SEQ) {
                        if (uiTrack in 1..10) {
                            sendLcp(LcpConstants.CMD_TRACK_STEPS_GET, uiTrack - 1, 0)
                        } else {
                            exitTrackSeq(MiddleView.METERS)
                        }
                    }
                    if (instTrack != prevInst) {
                        val ca = confirmAction
                        if (ca != null && (ca.kind == ConfirmKind.CREATE_PAT || ca.kind == ConfirmKind.DELETE_PAT)) {
                            confirmAction = null
                            longHold = null
                        }
                    }
                }
                padsDirty = true
                if (!inSnap) uiDirty = true
            }

            LcpConstants.MSG_TRACK_INFO -> {
                if (len < 20) return
                val t = b(msg, 7) + 1
                if (t !in 1..8) return
                val r7 = b(msg, 12)
                val g7 = b(msg, 13)
                val b7 = b(msg, 14)
                val eng = b(msg, 10)
                val (nm, _) = readStr(msg, 18)
                tracks[t - 1] = TrackModel(
                    ch = b(msg, 8) + 1,
                    midiOut = b(msg, 9),
                    eng = eng,
                    kslot = b(msg, 11),
                    rgb = LcpConstants.rgb7ToRgb8(r7, g7, b7),
                    apc = LcpConstants.rgbToApc(r7, g7, b7, t - 1, activeThemeIx()),
                    pkind = b(msg, 15),
                    pid = u14(b(msg, 16), b(msg, 17)),
                    name = nm.ifEmpty { LcpConstants.ENG_NAMES[eng] ?: "T$t" },
                )
                padsDirty = true
                if (!inSnap) uiDirty = true
            }

            LcpConstants.MSG_PARAM_DESC -> {
                if (len < 18) return
                val trk1 = b(msg, 7) + 1
                val pid = b(msg, 8)
                if (pid !in 0..15) return
                if (trk1 != instTrack && !inSnap) return
                val fl = b(msg, 9)
                val lo = u14(b(msg, 10), b(msg, 11))
                val hi = u14(b(msg, 12), b(msg, 13))
                val value = u14(b(msg, 14), b(msg, 15))
                val (name, nextPos) = readStr(msg, 16)
                val (txt, _) = readStr(msg, nextPos)
                params[pid] = ParamModel(
                    trk = trk1,
                    avail = flagHas(fl, LcpConstants.PF_AVAIL),
                    relOnly = flagHas(fl, LcpConstants.PF_REL_ONLY),
                    bipolar = flagHas(fl, LcpConstants.PF_BIPOLAR),
                    live = flagHas(fl, LcpConstants.PF_LIVE),
                    inactive = flagHas(fl, LcpConstants.PF_INACTIVE),
                    lo = lo,
                    hi = hi,
                    valRaw = value,
                    liveVal = LcpConstants.NONE14,
                    name = name,
                    txt = txt,
                )
                if (!inSnap) uiDirty = true
            }

            LcpConstants.MSG_PARAM_STATE -> {
                if (len < 16) return
                val trk1 = b(msg, 7) + 1
                val pid = b(msg, 8)
                if (pid !in 0..15 || trk1 != instTrack) return
                val fl = b(msg, 9)
                val value = u14(b(msg, 10), b(msg, 11))
                val liveVal = u14(b(msg, 12), b(msg, 13))
                val (txt, _) = readStr(msg, 14)
                val pr = params[pid]
                pr.trk = trk1
                pr.avail = flagHas(fl, LcpConstants.PF_AVAIL)
                pr.relOnly = flagHas(fl, LcpConstants.PF_REL_ONLY)
                pr.bipolar = flagHas(fl, LcpConstants.PF_BIPOLAR)
                pr.live = flagHas(fl, LcpConstants.PF_LIVE)
                pr.inactive = flagHas(fl, LcpConstants.PF_INACTIVE)
                pr.valRaw = value
                pr.liveVal = liveVal
                pr.txt = txt
                if (!inSnap) uiDirty = true
            }

            LcpConstants.MSG_SCENE_MASK -> {
                if (len < 13) return
                val m = b(msg, 7).toLong() or
                    (b(msg, 8).toLong() shl 7) or
                    (b(msg, 9).toLong() shl 14) or
                    (b(msg, 10).toLong() shl 21) or
                    ((b(msg, 11) and 0x0F).toLong() shl 28)
                sceneMask = m
                var cnt = 0
                for (s in 0 until 32) {
                    if (bitTestLong(m, s)) cnt++
                }
                sceneCount = cnt
                padsDirty = true
                if (!inSnap) uiDirty = true
            }

            LcpConstants.MSG_SCENE_STATE -> {
                if (len < 12) return
                val prevScene = sceneActive
                sceneActive = b(msg, 7)
                if (sceneActive != prevScene) {
                    pendingMuteReqId = 0
                    muteHoldoffUntilMs = 0L
                }
                val cuedRaw = b(msg, 8)
                sceneCued = if (cuedRaw < 32) cuedRaw else null
                scenePolicy = b(msg, 9)
                scenePage = b(msg, 10) and 1
                if (len >= 13) {
                    val newTheme = b(msg, 11) % 3
                    if (newTheme != themeIx) {
                        themeIx = newTheme
                        recomputeTrackApcColors()
                    }
                }
                padsDirty = true
                if (!inSnap) uiDirty = true
            }

            LcpConstants.MSG_TRANSPORT_STATE -> {
                if (len < 16) return
                val wasPlay = play
                play = b(msg, 7)
                rec = b(msg, 8)
                rmode = b(msg, 9)
                cin = b(msg, 10)
                clk = b(msg, 11)
                songOn = b(msg, 12) != 0
                bpmX10 = u14(b(msg, 13), b(msg, 14))
                if (wasPlay == 0 && play == 1) {
                    playStartMs = nowMs
                    playBeatOn = true
                    drumFollowPlayhead = true
                    trackFollowPlayhead = true
                } else if (wasPlay != 0 && play == 0) {
                    playBeatOn = false
                    drumPlayStep = -1
                    trackPlayStep = -1
                    if (!cfg.showStoppedMeters) {
                        for (t in 0 until 8) {
                            meters[t] = 0.0
                        }
                        metersDirty = true
                    }
                }
                padsDirty = true
                if (!inSnap) uiDirty = true
            }

            LcpConstants.MSG_MUTE_STATE -> {
                if (len < 19) return
                val incomingNoteMute = u14(b(msg, 7), b(msg, 8))
                val incomingSoloMask = u14(b(msg, 9), b(msg, 10))
                val mx0 = b(msg, 11)
                val mx1 = b(msg, 12)
                val mx2 = b(msg, 13)
                kitNoteMute = u14(b(msg, 14), b(msg, 15))
                kitAudioMute = u14(b(msg, 16), b(msg, 17))
                // Hold off intermediate echoes while a multi-track Solo/Mute burst is in flight
                val matchesExpected =
                    (incomingNoteMute and 0xFF) == (noteMute and 0xFF) && incomingSoloMask == 0
                val holdoffActive =
                    pendingMuteReqId != 0 && nowMs < muteHoldoffUntilMs && !matchesExpected
                if (!holdoffActive) {
                    pendingMuteReqId = 0
                    muteHoldoffUntilMs = 0L
                    noteMute = incomingNoteMute
                    soloMask = incomingSoloMask
                    mixMute[0] = mx0 and 3
                    mixMute[1] = (mx0 ushr 2) and 3
                    mixMute[2] = (mx0 ushr 4) and 3
                    mixMute[3] = mx1 and 3
                    mixMute[4] = (mx1 ushr 2) and 3
                    mixMute[5] = (mx1 ushr 4) and 3
                    mixMute[6] = mx2 and 3
                    mixMute[7] = (mx2 ushr 2) and 3
                    for (t in 1..8) {
                        if (isEffectivelyMuted(t)) {
                            meters[t - 1] = 0.0
                        }
                    }
                    padsDirty = true
                    if (!inSnap) uiDirty = true
                }
            }

            LcpConstants.MSG_PATTERN_STATE -> {
                if (len < 24) return
                val prevKitPat = pats[cfg.kitTrack - 1]
                val prevInstPat = pats[instTrack - 1]
                for (t in 0 until 8) {
                    pats[t] = b(msg, 7 + t)
                    val c = b(msg, 15 + t)
                    patCued[t] = if (c < 8) c else null
                }
                if (len >= 34) {
                    for (t in 0 until 8) {
                        var m = 0
                        for (p in 0 until 8) {
                            val bit = t * 8 + p
                            val bVal = b(msg, 23 + bit / 7)
                            if (bitTest(bVal, bit % 7)) m = m or (1 shl p)
                        }
                        patUsed[t] = m
                    }
                }
                if (pats[cfg.kitTrack - 1] != prevKitPat) {
                    drumPage = 0
                    drumFollowPlayhead = true
                    if (isDrumSeqVisible()) requestAllDrumSteps()
                }
                if (pats[instTrack - 1] != prevInstPat) {
                    trackSeqPage = 0
                    trackFollowPlayhead = true
                    if (middleView == MiddleView.TRACK_SEQ) {
                        sendLcp(LcpConstants.CMD_TRACK_STEPS_GET, instTrack - 1, 0)
                    }
                }
                padsDirty = true
                if (!inSnap) uiDirty = true
            }

            LcpConstants.MSG_DRUM_STEPS -> {
                if (len < 16) return
                val trk1 = b(msg, 7) + 1
                val sndRaw = b(msg, 8)
                val pg = b(msg, 9)
                if (trk1 == cfg.kitTrack) {
                    val pl = u14(b(msg, 10), b(msg, 11))
                    drumPatLen = if (pl < 1) 16 else pl
                    drumPage = pg
                    if (sndRaw == LcpConstants.NONE7) {
                        if (len >= 46) {
                            for (s in 0 until 11) {
                                val base = 12 + s * 3
                                drumMasks[s] = b(msg, base) or
                                    (b(msg, base + 1) shl 7) or
                                    ((b(msg, base + 2) and 3) shl 14)
                            }
                        }
                    } else if (sndRaw < 11) {
                        drumMasks[sndRaw] = b(msg, 12) or
                            (b(msg, 13) shl 7) or
                            ((b(msg, 14) and 3) shl 14)
                    }
                    padsDirty = true
                    uiDirty = true
                }
            }

            LcpConstants.MSG_TRACK_STEPS -> {
                if (len < 21) return
                val trk1 = b(msg, 7) + 1
                val pg = b(msg, 8)
                if (trk1 == activeSeqTrack0() + 1) {
                    trackPatLen = u14(b(msg, 9), b(msg, 10))
                    trackSeqPage = pg
                    trackStepMask = b(msg, 11) or (b(msg, 12) shl 7) or ((b(msg, 13) and 3) shl 14)
                    trackTailMask = b(msg, 14) or (b(msg, 15) shl 7) or ((b(msg, 16) and 3) shl 14)
                    trackHeldMask = b(msg, 17) or (b(msg, 18) shl 7) or ((b(msg, 19) and 3) shl 14)
                    padsDirty = true
                    uiDirty = true
                }
            }
        }

        if (padsDirty && !inSnap) {
            padsDirty = false
            drawAllHardware(nowMs)
        }
    }

    // -------------------------------------------------------------------------
    // UI State Builder (mirrors TouchOSC v0.9 refreshUI() verbatim)
    // -------------------------------------------------------------------------

    fun buildUiState(): LoomDashboardState {
        val effThemeIx = activeThemeIx()
        val th = LcpConstants.themeAt(effThemeIx)
        val tr = tracks[instTrack - 1]
        val tRgb = tr.rgb
        val engName = LcpConstants.ENG_NAMES[tr.eng] ?: ""
        val edited = if (flagHas(tr.pkind, LcpConstants.PK_EDITED)) " *" else ""
        val shiftOn = shift && flagHas(caps, LcpConstants.CAP_SHIFT_PRM)
        val hd = activeHeldDrum()

        val isAuxUi = uiTrack > 8
        val hdrTrkBg = if (isAuxUi) th.aux else tRgb
        val hdrTrkTxt = if (isAuxUi) {
            LcpConstants.AUX_NAMES[uiTrack - 1] ?: "AUX"
        } else {
            "T$instTrack"
        }
        val hdrSoundTxt = if (isAuxUi) {
            LcpConstants.AUX_FULL_NAMES[uiTrack - 1] ?: hdrTrkTxt
        } else {
            "${tr.name}$edited"
        }
        val hdrEngTxt = if (isAuxUi) "" else engName

        val pgTitle = when {
            r2Page == 39 -> "Record Settings"
            r2Page == 40 -> "Step Edit"
            hd != null -> "Drum: ${LcpConstants.DRUM_NAMES.getOrElse(hd - 1) { "#$hd" }}"
            middleView == MiddleView.DRUM_SEQ -> "Drum Seq"
            middleView == MiddleView.PATTERNS -> "Patterns"
            shiftOn -> if (tr.eng == LcpConstants.EG_KIT) "Kit Filter" else "Filter"
            else -> LcpConstants.pageNameFor(r2Page, uiTrack)
        }

        val modePill = when {
            middleView == MiddleView.TRACK_SEQ -> HeaderPillUi("SEQ", th.panel2, th.text)
            middleView == MiddleView.PATTERNS -> HeaderPillUi("PAT", th.panel2, th.text)
            padMode == PadMode.DRUMS -> HeaderPillUi("DRMS", th.panel2, if (isKitReady()) th.text else th.rec)
            padMode == PadMode.SCENES -> HeaderPillUi(if (scenePage == 0) "SCNS 1" else "SCNS 2", th.panel, th.dim)
            else -> HeaderPillUi("HOME", th.panel, th.dim)
        }

        val susPill = when (susState) {
            SustainState.ON -> HeaderPillUi("SUS", th.text, th.bg)
            SustainState.ARMED -> HeaderPillUi(
                "SUS",
                if (susBlinkOn) th.panel2 else th.panel,
                if (susBlinkOn) th.text else th.faint,
            )

            SustainState.OFF -> HeaderPillUi("SUS", th.panel, th.faint)
        }

        val recPill = when {
            rec == 3 || rec == 4 -> HeaderPillUi("REC", th.rec, th.text)
            rec == 1 || rec == 2 -> HeaderPillUi(if (rec == 1) "ARM" else "CNT", th.panel2, th.rec)
            else -> HeaderPillUi("REC", th.panel, th.faint)
        }

        val playPill = HeaderPillUi(
            text = if (play == 2) "CLK" else "▶",
            bgRgb = if (play == 1) th.panel2 else th.panel,
            fgRgb = when (play) {
                1 -> th.text
                2 -> LcpConstants.STATUS_WARN
                else -> th.faint
            },
        )

        val (sceneTxt, sceneBright) = when {
            link != LinkStatus.LINKED && link != LinkStatus.SYNCING -> "S—" to false
            sceneCued != null && sceneCued != sceneActive -> "S${sceneActive + 1}→${sceneCued!! + 1}" to true
            else -> "S${sceneActive + 1}" to false
        }

        val bpmTxt = String.format(Locale.US, "%.1f", bpmX10 / 10.0)
        val linkDot = when (link) {
            LinkStatus.LINKED -> LcpConstants.STATUS_OK
            LinkStatus.LINKING, LinkStatus.SYNCING -> LcpConstants.STATUS_WARN
            LinkStatus.OFFLINE -> LcpConstants.STATUS_ERR
        }

        val showLiveMeters =
            (link == LinkStatus.LINKED || link == LinkStatus.SYNCING) && (cfg.showStoppedMeters || play != 0)

        val trackRows = (1..8).map { t ->
            val tt = tracks[t - 1]
            val isSel = uiTrack == t
            val solo = isSoloed(t)
            val wet = mixMute[t - 1] == 2
            val effMuted = isEffectivelyMuted(t)
            val ink = if (effMuted) th.faint else tt.rgb
            val pCur = pats[t - 1]
            val pCue = patCued[t - 1]
            val pCurTag = if (pCur in 0..7) "P${pCur + 1}" else "—"
            val patStr = if (pCue != null && pCue != pCur) "$pCurTag→${pCue + 1}" else pCurTag
            val (stTxt, stKind) = when {
                solo -> "SOLO" to TrackStatusKind.SOLO
                effMuted -> "mute" to TrackStatusKind.MUTE
                wet -> "wet" to TrackStatusKind.WET
                else -> "" to TrackStatusKind.NONE
            }
            val m = if (showLiveMeters && !effMuted) (meters[t - 1] / 127.0).toFloat().coerceIn(0f, 1f) else 0f
            TrackRowUi(
                trackNumber = t,
                isSelected = isSel,
                patternText = patStr,
                name = tt.name.take(12),
                inkRgb = ink,
                isEffectivelyMuted = effMuted,
                meterNormalized = m,
                statusText = stTxt,
                statusKind = stKind,
            )
        }

        val auxRows = listOf(
            AuxTrackButtonUi(LcpConstants.AUX_BRAIN, "COND", uiTrack == LcpConstants.AUX_BRAIN + 1),
            AuxTrackButtonUi(LcpConstants.AUX_PUNCH, "THROW", uiTrack == LcpConstants.AUX_PUNCH + 1),
            AuxTrackButtonUi(LcpConstants.AUX_WEAVE, "WEAVE", uiTrack == LcpConstants.AUX_WEAVE + 1),
            AuxTrackButtonUi(LcpConstants.AUX_MOD, "MOD", uiTrack == LcpConstants.AUX_MOD + 1),
        )

        val r1Title: String
        val r2Title: String
        val r1Crumb: String
        val r2Crumb: String
        val auxInstPrefix = if (isAuxUi) "T$instTrack · " else ""
        if (shiftOn) {
            r1Title = auxInstPrefix + (if (tr.eng == LcpConstants.EG_MIDI) "MIDI" else "LFO")
            r2Title = auxInstPrefix + when {
                tr.eng == LcpConstants.EG_MIDI -> "MIDI"
                tr.eng == LcpConstants.EG_KIT -> "Kit Filter"
                else -> "ENV > Filter"
            }
            r1Crumb = "SHIFT · K1–K4"
            r2Crumb = "SHIFT · K5–K8"
        } else {
            r1Title = auxInstPrefix + (if (tr.eng == LcpConstants.EG_MIDI) "MIDI > CC 1–4" else "FX > Sends")
            val r2nm = LcpConstants.pageNameFor(r2Page, uiTrack)
            r2Title = when {
                r2Page == 39 -> "REC > Record Settings"
                r2Page == 40 -> "SEQ > Step Edit"
                isAuxUi -> "$hdrTrkTxt > $r2nm"
                r2Page == 10 || r2Page == 12 -> "ENV > $r2nm"
                else -> "FM-1 > $r2nm"
            }
            r1Crumb = "K1–K4"
            r2Crumb = "K5–K8"
        }

        val linked = link == LinkStatus.LINKED
        fun buildKnob(k: Int): KnobCellUi {
            val pid = if (shiftOn) k + 7 else k - 1
            val pr = params[pid]
            val accent = if (k >= 5 && !shiftOn && isAuxUi) th.aux else tRgb
            if (!linked) {
                val fallbackName = if (pr.avail) pr.name else if (k <= 4) LcpConstants.DEFAULT_R1_NAMES[k - 1] else LcpConstants.DEFAULT_R2_NAMES[k - 5]
                return KnobCellUi(
                    index = k,
                    name = fallbackName,
                    valueText = if (link == LinkStatus.SYNCING) "…" else "—",
                    available = false,
                    isLinked = false,
                    isLiveLocked = false,
                    isBipolar = false,
                    showBar = false,
                    normalizedValue = 0f,
                    liveNormalizedValue = null,
                    accentRgb = accent,
                )
            }
            if (!pr.avail) {
                return KnobCellUi(
                    index = k,
                    name = "—",
                    valueText = "",
                    available = false,
                    isLinked = true,
                    isLiveLocked = false,
                    isBipolar = false,
                    showBar = false,
                    normalizedValue = 0f,
                    liveNormalizedValue = null,
                    accentRgb = accent,
                )
            }
            val span = pr.hi - pr.lo
            val showBar = span > 0
            val norm = if (showBar) ((pr.valRaw - pr.lo).toFloat() / span.toFloat()).coerceIn(0f, 1f) else 0f
            val liveNorm = if (pr.live && pr.liveVal < LcpConstants.NONE14 && showBar) {
                ((pr.liveVal - pr.lo).toFloat() / span.toFloat()).coerceIn(0f, 1f)
            } else {
                null
            }
            return KnobCellUi(
                index = k,
                name = pr.name,
                valueText = pr.txt,
                available = true,
                isLinked = true,
                isLiveLocked = pr.live,
                isBipolar = pr.bipolar,
                showBar = showBar,
                normalizedValue = norm,
                liveNormalizedValue = liveNorm,
                accentRgb = accent,
                isTouched = knobTouchedUntilMs[pid] > lastTickNowMs,
            )
        }

        val row1Knobs = (1..4).map(::buildKnob)
        val row2Knobs = (5..8).map(::buildKnob)

        val resolvedFooter = when {
            confirmAction != null && footer.isNotEmpty() -> footer
            middleView == MiddleView.TRACK_SEQ -> {
                val seqT0 = activeSeqTrack0()
                if (!hasActiveSeqPattern() || trackPatLen <= 0) {
                    "SEQ  ·  $hdrTrkTxt  ·  No pattern in scene"
                } else {
                    val s0 = trackSeqPage * 16 + 1
                    val s1 = min(trackPatLen, s0 + 15)
                    val mp = trackMaxPage() + 1
                    val pgHint = if (mp > 1) "  ·  ◀ ▶ page" else ""
                    val tag = if (seqT0 < 8) "T${seqT0 + 1} P${pats[seqT0] + 1}" else hdrTrkTxt
                    "SEQ  ·  $tag  ·  Steps $s0–$s1 (Pg ${trackSeqPage + 1}/$mp)$pgHint"
                }
            }

            isDrumSeqVisible() -> {
                val s0 = drumPage * 16 + 1
                val s1 = min(drumPatLen, s0 + 15)
                val mp = drumMaxPage() + 1
                val label = if (hd != null) LcpConstants.DRUM_NAMES.getOrElse(hd - 1) { "#$hd" } else "ALL DRUMS"
                val pgHint = if (mp > 1) "  ·  ◀ ▶ page" else ""
                "DRUM SEQ  ·  $label  ·  Steps $s0–$s1 (Pg ${drumPage + 1}/$mp)$pgHint"
            }

            footer.isNotEmpty() -> footer
            middleView == MiddleView.PATTERNS -> {
                val pTag = pats[instTrack - 1].let { if (it in 0..7) "P${it + 1}" else "—" }
                "PATTERNS  ·  T$instTrack $pTag  ·  Hold+tap empty clone  ·  Hold 3s delete"
            }

            link == LinkStatus.LINKED -> {
                val velHint = if (fixedVelocity) "  ·  VEL ${LcpConstants.FM1_DEFAULT_KEY_VEL}" else ""
                if (isAuxUi) {
                    val keyHint = if (uiTrack == LcpConstants.AUX_BRAIN + 1) "  ·  Keys set chord" else ""
                    "$hdrTrkTxt  >  S${sceneActive + 1}$keyHint  ·  Tap Shift views$velHint"
                } else {
                    val pTag = pats[instTrack - 1].let { if (it in 0..7) "P${it + 1}" else "—" }
                    "T$instTrack $engName  >  $pTag  >  S${sceneActive + 1}  ·  Tap Shift views$velHint"
                }
            }

            else -> if (link == LinkStatus.OFFLINE) "FM-1 offline — tap status dot to connect" else "Linking with FM-1..."
        }

        val fwStr = if (fwMaj > 0 || fwMin > 0) "v$fwMaj.$fwMin" else ""

        return LoomDashboardState(
            themeIx = effThemeIx,
            linkStatus = link,
            fwVersion = fwStr,
            rxCount = rxCount,
            headerTrackText = hdrTrkTxt,
            headerTrackBgRgb = hdrTrkBg,
            headerPageText = pgTitle,
            headerSoundText = hdrSoundTxt,
            headerEngineText = hdrEngTxt,
            modePill = modePill,
            susPill = susPill,
            recPill = recPill,
            playPill = playPill,
            sceneText = sceneTxt,
            sceneActiveHighlight = sceneBright,
            bpmText = bpmTxt,
            linkDotRgb = linkDot,
            tracks = trackRows,
            auxTracks = auxRows,
            row1Title = r1Title,
            row1Crumb = r1Crumb,
            row2Title = r2Title,
            row2Crumb = r2Crumb,
            shiftActive = shiftOn,
            fixedVelocity = fixedVelocity,
            row1Knobs = row1Knobs,
            row2Knobs = row2Knobs,
            footerText = resolvedFooter,
        )
    }

    // -------------------------------------------------------------------------
    // APC Hardware LED Rendering (incremental diff-cached + USB MIDI batched)
    // -------------------------------------------------------------------------

    private fun enqueueApc3(status: Int, data1: Int, data2: Int) {
        if (apcTxLen + 3 > 48) {
            flushApcBatch()
        }
        apcTxBuf[apcTxLen++] = status.toByte()
        apcTxBuf[apcTxLen++] = data1.toByte()
        apcTxBuf[apcTxLen++] = data2.toByte()
    }

    private fun flushApcBatch() {
        if (apcTxLen <= 0) return
        val payload = apcTxBuf.copyOf(apcTxLen)
        apcTxLen = 0
        sink.sendToApcControlBatch(payload)
    }

    private fun setPadLed(p: Int, color: Int, mode: Int) {
        val c = color and 0x7F
        val m = if (c == 0) 0 else (mode and 0x0F)
        val packed = (m shl 8) or c
        if (ledCache[p] != packed) {
            ledCache[p] = packed
            enqueueApc3(0x90 + m, p and 0x7F, c)
        }
    }

    private fun setBtnLed(note: Int, value: Int) {
        val v = value and 0x7F
        if (btnCache[note] != v) {
            btnCache[note] = v
            enqueueApc3(0x90, note and 0x7F, v)
        }
    }

    private fun invalidateLEDs() {
        ledCache.clear()
        btnCache.clear()
        padsDirty = true
    }

    private fun drawTrackSelectorPad(t: Int) {
        val pLow = indexToPad(32 + t - 1)
        val col = tracks[t - 1].apc
        val isSel = uiTrack == t
        val muted = isEffectivelyMuted(t)
        var m = meters[t - 1]
        if (link != LinkStatus.LINKED && link != LinkStatus.SYNCING) m = 0.0
        else if (!cfg.showStoppedMeters && play == 0) m = 0.0

        // When holding Mute/Solo outside the Meter view, highlight muted track pads red directly on Row 5
        if (muted && (muteHeld || soloHeld) && middleView != MiddleView.METERS) {
            setPadLed(pLow, LcpConstants.PAD_RED, if (isSel) 5 else 2)
            return
        }

        if (muted || m <= 0.0 || middleView != MiddleView.METERS) {
            val idleMode = if (isSel) (if (muted) 2 else 6) else (if (muted) 0 else 2)
            setPadLed(pLow, col, idleMode)
        } else {
            val lowMode = when {
                m < 14.0 -> if (isSel) 5 else 2
                m < 28.0 -> if (isSel) 6 else 4
                else -> 6
            }
            setPadLed(pLow, col, lowMode)
        }
    }

    private fun drawPatternSelectView() {
        // Exclusive Rows 3–4 view: Row 3 is cleanly off (no partial meter overlay), Row 4 shows P1–P8
        for (c in 0 until 8) {
            setPadLed(indexToPad(16 + c), 0, 0)
        }
        val t = instTrack
        val col = tracks[t - 1].apc
        val curP = pats[t - 1]
        val cuedP = patCued[t - 1]
        val ca = confirmAction
        for (p in 0 until 8) {
            val pad = indexToPad(24 + p)
            when {
                link != LinkStatus.LINKED && link != LinkStatus.SYNCING -> setPadLed(pad, 0, 0)
                ca != null && ca.kind == ConfirmKind.DELETE_PAT && ca.trk == t && ca.idx == p ->
                    setPadLed(pad, LcpConstants.PAD_RED, 6)

                ca != null && ca.kind == ConfirmKind.CREATE_PAT && ca.trk == t && ca.idx == p ->
                    setPadLed(pad, LcpConstants.PAD_GREEN, 6)

                cuedP != null && cuedP == p && p != curP -> setPadLed(pad, col, 9)
                p == curP -> setPadLed(pad, col, 6)
                isPatUsed(t, p) -> setPadLed(pad, col, 1)
                else -> setPadLed(pad, LcpConstants.PAD_WHITE, 0)
            }
        }
    }

    private fun drawTrackColumn(t: Int) {
        drawTrackSelectorPad(t)
        if (middleView != MiddleView.METERS) return

        val c = t - 1
        val col = tracks[t - 1].apc
        val muted = isEffectivelyMuted(t)
        var m = meters[t - 1]
        if (link != LinkStatus.LINKED && link != LinkStatus.SYNCING) m = 0.0
        else if (!cfg.showStoppedMeters && play == 0) m = 0.0

        if (padMode == PadMode.FREE) {
            // Home (FREE) view: full 4-row meters & mutes across Rows 1–4 above Track Row 5
            val p1 = indexToPad(c)
            val p2 = indexToPad(8 + c)
            val p3 = indexToPad(16 + c)
            val p4 = indexToPad(24 + c)

            if (muted) {
                setPadLed(p1, LcpConstants.PAD_RED, 2)
                setPadLed(p2, LcpConstants.PAD_RED, 2)
                setPadLed(p3, LcpConstants.PAD_RED, 2)
                setPadLed(p4, LcpConstants.PAD_RED, 2)
                return
            }
            if (m <= 0.0) {
                setPadLed(p1, 0, 0)
                setPadLed(p2, 0, 0)
                setPadLed(p3, 0, 0)
                setPadLed(p4, 0, 0)
                return
            }

            when {
                m < 16.0 -> setPadLed(p4, 0, 0)
                m < 28.0 -> setPadLed(p4, col, 1)
                m < 40.0 -> setPadLed(p4, col, 3)
                m < 52.0 -> setPadLed(p4, col, 5)
                else -> setPadLed(p4, col, 6)
            }
            when {
                m < 52.0 -> setPadLed(p3, 0, 0)
                m < 62.0 -> setPadLed(p3, col, 1)
                m < 72.0 -> setPadLed(p3, col, 3)
                m < 81.0 -> setPadLed(p3, col, 5)
                else -> setPadLed(p3, col, 6)
            }
            when {
                m < 81.0 -> setPadLed(p2, 0, 0)
                m < 89.0 -> setPadLed(p2, col, 2)
                m < 97.0 -> setPadLed(p2, col, 4)
                else -> setPadLed(p2, col, 6)
            }
            when {
                m < 98.0 -> setPadLed(p1, 0, 0)
                m < 107.0 -> setPadLed(p1, col, 2)
                m < 116.0 -> setPadLed(p1, col, 4)
                else -> setPadLed(p1, col, 6)
            }
            return
        }

        val pHi = indexToPad(16 + c)
        val pMid = indexToPad(24 + c)

        if (muted) {
            setPadLed(pHi, LcpConstants.PAD_RED, 2)
            setPadLed(pMid, LcpConstants.PAD_RED, 2)
            return
        }
        if (m <= 0.0) {
            setPadLed(pHi, 0, 0)
            setPadLed(pMid, 0, 0)
            return
        }

        when {
            m < 46.0 -> setPadLed(pMid, 0, 0)
            m < 58.0 -> setPadLed(pMid, col, 1)
            m < 70.0 -> setPadLed(pMid, col, 3)
            m < 82.0 -> setPadLed(pMid, col, 5)
            else -> setPadLed(pMid, col, 6)
        }

        when {
            m < 89.0 -> setPadLed(pHi, 0, 0)
            m < 100.0 -> setPadLed(pHi, col, 2)
            m < 112.0 -> setPadLed(pHi, col, 4)
            else -> setPadLed(pHi, col, 6)
        }
    }

    private fun activeSeqTrack0(): Int = if (uiTrack in 1..10) uiTrack - 1 else instTrack - 1

    private fun hasActiveSeqPattern(): Boolean =
        if (uiTrack in 1..8) pats[uiTrack - 1] in 0..7 else uiTrack in 9..10

    private fun drawTrackSeqRows() {
        val base = trackSeqPage * 16
        val patLen = trackPatLen
        val seqT0 = activeSeqTrack0()
        val noPat = !hasActiveSeqPattern() || patLen <= 0
        val col = if (seqT0 < 8) tracks[seqT0].apc else LcpConstants.PAD_WHITE
        val playing = play == 1 && trackPlayStep >= 0
        for (stepOfs in 0 until 16) {
            val p = indexToPad(16 + stepOfs)
            val absStep = base + stepOfs
            if (noPat || absStep >= patLen) {
                setPadLed(p, 0, 0)
            } else if (bitTest(trackHeldMask, stepOfs)) {
                setPadLed(p, LcpConstants.PAD_WHITE, 6)
            } else {
                val isOnset = bitTest(trackStepMask, stepOfs)
                val isTail = bitTest(trackTailMask, stepOfs)
                val isPH = playing && trackPlayStep == absStep
                when {
                    isPH -> setPadLed(p, LcpConstants.PAD_WHITE, if (isTail && !isOnset) 4 else 6)
                    isOnset -> setPadLed(p, col, 6)
                    isTail -> setPadLed(p, col, 1)
                    else -> setPadLed(p, LcpConstants.PAD_WHITE, 0)
                }
            }
        }
    }

    private fun drawDrumSeqRows(hd: Int?) {
        val base = drumPage * 16
        val patLen = drumPatLen
        val playing = play == 1 && drumPlayStep >= 0
        val activeMode = if (playing) 2 else 6
        for (stepOfs in 0 until 16) {
            val p = indexToPad(16 + stepOfs)
            val absStep = base + stepOfs
            if (absStep >= patLen) {
                setPadLed(p, 0, 0)
            } else {
                val isPH = playing && drumPlayStep == absStep
                val cellCol = if (hd != null) {
                    if (bitTest(drumMasks[hd - 1], stepOfs)) LcpConstants.DRUM_COLORS[hd - 1] else null
                } else {
                    avgStepDrumColor(stepOfs)
                }
                if (cellCol != null) {
                    setPadLed(p, cellCol, if (isPH) 6 else activeMode)
                } else {
                    setPadLed(p, LcpConstants.PAD_WHITE, if (isPH) 6 else 0)
                }
            }
        }
    }

    private fun drawUpperPads(nowMs: Long) {
        when (padMode) {
            PadMode.FREE -> {
                // In Home + METERS, Rows 1–2 are driven by drawTrackColumn(); clear cleanly in PATTERNS/DRUM_SEQ.
                if (middleView != MiddleView.METERS) {
                    for (i in 0 until 16) setPadLed(indexToPad(i), 0, 0)
                }
            }

            PadMode.SCENES -> {
                val base = scenePage * 16
                val ca = confirmAction
                for (i in 0 until 16) {
                    val p = indexToPad(i)
                    val sc = base + i
                    when {
                        link != LinkStatus.LINKED && link != LinkStatus.SYNCING -> setPadLed(p, 0, 0)
                        ca != null && ca.kind == ConfirmKind.DELETE_SCENE && ca.idx == sc ->
                            setPadLed(p, LcpConstants.PAD_RED, 6)

                        ca != null && ca.kind == ConfirmKind.CREATE_SCENE && ca.idx == sc ->
                            setPadLed(p, LcpConstants.PAD_GREEN, 6)

                        !bitTestLong(sceneMask, sc) -> setPadLed(p, LcpConstants.PAD_WHITE, 0)
                        sceneCued != null && sc == sceneCued && sc != sceneActive ->
                            setPadLed(p, LcpConstants.PAD_WHITE, 9)

                        sc == sceneActive -> setPadLed(p, LcpConstants.PAD_WHITE, 6)
                        else -> setPadLed(p, LcpConstants.PAD_WHITE, 2)
                    }
                }
            }

            PadMode.DRUMS -> {
                val kitOk = isKitReady()
                for (i in 0 until 16) {
                    val p = indexToPad(i)
                    val d = drumIndex(i)
                    if (d != null && kitOk) {
                        val flash = heldPads.containsKey(p) || (drumFlash[d] ?: 0L) > nowMs
                        val dMuted = bitTest(kitNoteMute, d - 1) || bitTest(kitAudioMute, d - 1)
                        if (flash) {
                            setPadLed(p, LcpConstants.PAD_WHITE, 6)
                        } else {
                            setPadLed(p, LcpConstants.DRUM_COLORS[d - 1], if (dMuted) 1 else 5)
                        }
                    } else {
                        setPadLed(p, 0, 0)
                    }
                }
            }
        }
    }

    private fun drawHardwareButtons() {
        setBtnLed(82, if (padMode == PadMode.SCENES) LcpConstants.BTN_WHITE else LcpConstants.BTN_OFF)
        setBtnLed(83, if (padMode == PadMode.DRUMS || soloHeld) LcpConstants.BTN_WHITE else LcpConstants.BTN_OFF)
        setBtnLed(84, if (muteHeld) LcpConstants.BTN_WHITE else LcpConstants.BTN_OFF)
        setBtnLed(86, if (middleView == MiddleView.PATTERNS) LcpConstants.BTN_WHITE else LcpConstants.BTN_OFF)
        setBtnLed(64, LcpConstants.BTN_OFF)
        setBtnLed(65, LcpConstants.BTN_OFF)
        setBtnLed(68, if (fixedVelocity) LcpConstants.BTN_WHITE else LcpConstants.BTN_OFF)
        val onArpPage = link == LinkStatus.LINKED && r2Page in 24..27
        val onGlobalPage = link == LinkStatus.LINKED && (r2Page == 19 || r2Page == 20 || r2Page in 28..36)
        val onEditPage = link == LinkStatus.LINKED && r2Page in 4..9
        setBtnLed(69, if (onArpPage) LcpConstants.BTN_WHITE else LcpConstants.BTN_OFF)
        setBtnLed(70, if (onGlobalPage) LcpConstants.BTN_WHITE else LcpConstants.BTN_OFF)
        setBtnLed(71, if (onEditPage) LcpConstants.BTN_WHITE else LcpConstants.BTN_OFF)

        when (arrowMode()) {
            ArrowMode.STEP_MOVE -> {
                setBtnLed(66, LcpConstants.BTN_WHITE)
                setBtnLed(67, LcpConstants.BTN_WHITE)
            }

            ArrowMode.TRACK_PAGE -> {
                val mp = trackMaxPage()
                setBtnLed(66, if (trackSeqPage > 0) LcpConstants.BTN_BLINK else LcpConstants.BTN_OFF)
                setBtnLed(67, if (trackSeqPage < mp) LcpConstants.BTN_BLINK else LcpConstants.BTN_OFF)
            }

            ArrowMode.DRUM_PAGE -> {
                val mp = drumMaxPage()
                setBtnLed(66, if (drumPage > 0) LcpConstants.BTN_BLINK else LcpConstants.BTN_OFF)
                setBtnLed(67, if (drumPage < mp) LcpConstants.BTN_BLINK else LcpConstants.BTN_OFF)
            }

            ArrowMode.SCENE_PAGE -> {
                setBtnLed(66, if (scenePage > 0) LcpConstants.BTN_BLINK else LcpConstants.BTN_OFF)
                setBtnLed(67, if (scenePage < 1) LcpConstants.BTN_BLINK else LcpConstants.BTN_OFF)
            }

            ArrowMode.NONE -> {
                setBtnLed(66, LcpConstants.BTN_OFF)
                setBtnLed(67, LcpConstants.BTN_OFF)
            }
        }

        val playLed = when (play) {
            2 -> LcpConstants.BTN_BLINK
            1 -> if (playBeatOn) LcpConstants.BTN_WHITE else LcpConstants.BTN_OFF
            else -> LcpConstants.BTN_OFF
        }
        val stopAllLed = if (play == 0 && middleView == MiddleView.TRACK_SEQ) LcpConstants.BTN_WHITE else playLed
        setBtnLed(81, stopAllLed)
        setBtnLed(91, playLed)

        val recLed = when {
            play == 1 && rec >= 2 -> if (playBeatOn) LcpConstants.BTN_RED else LcpConstants.BTN_OFF
            rec == 1 || rec == 2 -> LcpConstants.BTN_RED
            rec >= 3 -> LcpConstants.BTN_BLINK
            else -> LcpConstants.BTN_OFF
        }
        setBtnLed(85, recLed)
        setBtnLed(93, recLed)
    }

    private fun drawAllHardware(nowMs: Long) {
        drawUpperPads(nowMs)
        when (middleView) {
            MiddleView.METERS -> {
                for (t in 1..8) drawTrackColumn(t)
            }

            MiddleView.PATTERNS -> {
                for (t in 1..8) drawTrackSelectorPad(t)
                drawPatternSelectView()
            }

            MiddleView.DRUM_SEQ -> {
                for (t in 1..8) drawTrackSelectorPad(t)
                drawDrumSeqRows(activeHeldDrum())
            }

            MiddleView.TRACK_SEQ -> {
                for (t in 1..8) drawTrackSelectorPad(t)
                drawTrackSeqRows()
            }
        }
        drawHardwareButtons()
        flushApcBatch()
    }

    // -------------------------------------------------------------------------
    // Action helpers (knobs, scenes, patterns, sustain, drum seq)
    // -------------------------------------------------------------------------

    private fun sendLcp(cmd: Int, vararg payload: Int): Int {
        reqId = (reqId % 127) + 1
        val out = ByteArray(8 + payload.size)
        out[0] = LcpConstants.SYSEX_START.toByte()
        out[1] = LcpConstants.H0.toByte()
        out[2] = LcpConstants.H1.toByte()
        out[3] = LcpConstants.H2.toByte()
        out[4] = LcpConstants.VER.toByte()
        out[5] = (cmd and 0x7F).toByte()
        out[6] = (reqId and 0x7F).toByte()
        for (i in payload.indices) {
            out[7 + i] = (payload[i] and 0x7F).toByte()
        }
        out[out.lastIndex] = LcpConstants.SYSEX_END.toByte()
        sink.sendToFm1(out)
        return reqId
    }

    private fun sendHello(autoSnap: Boolean, nowMs: Long) {
        var reqCaps = LcpConstants.CAP_STATE or
            LcpConstants.CAP_METERS or
            LcpConstants.CAP_DRUM_HITS or
            LcpConstants.CAP_SHIFT_PRM or
            LcpConstants.CAP_PATSONG
        if (autoSnap) reqCaps = reqCaps or LcpConstants.CAP_AUTO_SNAP
        lastHelloMs = nowMs
        val sentReq = sendLcp(
            LcpConstants.CMD_HELLO,
            reqCaps and 0x7F,
            (reqCaps ushr 7) and 0x7F,
            cfg.meterMs and 0x7F,
        )
        if (link == LinkStatus.LINKING || link == LinkStatus.OFFLINE) {
            prevHelloReqId = pendingHelloReqId
            pendingHelloReqId = sentReq
        }
    }

    private fun noteOn(ch: Int, pitch: Int, vel: Int) {
        if (ch == 0) {
            sendLcp(LcpConstants.CMD_BRAIN_KEY, pitch and 0x7F, 1)
            return
        }
        sink.sendToFm1(
            byteArrayOf(
                (0x90 or ((ch - 1) and 0x0F)).toByte(),
                (pitch and 0x7F).toByte(),
                (vel and 0x7F).toByte(),
            ),
        )
    }

    private fun noteOff(ch: Int, pitch: Int) {
        if (ch == 0) {
            sendLcp(LcpConstants.CMD_BRAIN_KEY, pitch and 0x7F, 0)
            return
        }
        sink.sendToFm1(
            byteArrayOf(
                (0x80 or ((ch - 1) and 0x0F)).toByte(),
                (pitch and 0x7F).toByte(),
                0,
            ),
        )
    }

    private fun disarmConfirm(silent: Boolean) {
        val changed = confirmAction != null || longHold != null
        confirmAction = null
        longHold = null
        if (changed && !silent) {
            footer = ""
            padsDirty = true
            uiDirty = true
        }
    }

    private fun clearSustainedNotes() {
        for (sk in sustainedKeys) {
            noteOff(sk.ch, sk.pitch)
        }
        sustainedKeys.clear()
    }

    private fun removeSustainedMatch(ch: Int, pitch: Int) {
        for (i in sustainedKeys.indices.reversed()) {
            val sk = sustainedKeys[i]
            if (sk.ch == ch && sk.pitch == pitch) {
                noteOff(sk.ch, sk.pitch)
                sustainedKeys.removeAt(i)
            }
        }
    }

    private fun handleSustainClick(nowMs: Long) {
        disarmConfirm(silent = true)
        if (susState == SustainState.OFF) {
            if (heldKeys.isNotEmpty()) {
                susState = SustainState.ON
                footer = "Sustain ON"
            } else {
                susState = SustainState.ARMED
                susBlinkOn = true
                susBlinkMs = nowMs
                footer = "Sustain ARMED"
            }
        } else {
            clearSustainedNotes()
            susState = SustainState.OFF
            footer = "Sustain OFF"
        }
        padsDirty = true
        uiDirty = true
    }

    private fun releaseHeldStepPads() {
        if (heldStepPads.isNotEmpty() && sink.isFm1TransportReady()) {
            for (hs in heldStepPads.values) {
                sendLcp(LcpConstants.CMD_STEP_PAD, hs.trk0, hs.page, hs.stepOfs, 0)
            }
        }
        heldStepPads.clear()
        trackHeldMask = 0
    }

    private fun releaseAllHeld(alsoSustain: Boolean) {
        for (k in heldKeys.values) noteOff(k.ch, k.pitch)
        heldKeys.clear()
        for (h in heldPads.values) noteOff(h.ch, h.pitch)
        heldPads.clear()
        heldDrumStack.clear()
        releaseHeldStepPads()
        if (recHoldActive && sink.isFm1TransportReady()) {
            sendLcp(LcpConstants.CMD_UI_NAV, LcpConstants.UI_NAV_REC_HOLD_OFF)
        }
        recHoldBtn = 0
        recHoldActive = false
        recHoldUsed = false
        longHold = null
        soloHeld = false
        soloUsed = false
        muteHeld = false
        if (alsoSustain) {
            clearSustainedNotes()
            susState = SustainState.OFF
        }
    }

    private fun releaseDrumPads() {
        for (h in heldPads.values) noteOff(h.ch, h.pitch)
        heldPads.clear()
        heldDrumStack.clear()
    }

    private fun markDisconnected(reason: String) {
        val wasLinked = link == LinkStatus.LINKED || link == LinkStatus.SYNCING
        link = LinkStatus.OFFLINE
        inSnap = false
        pendingHelloReqId = 0
        prevHelloReqId = 0
        pendingMuteReqId = 0
        muteHoldoffUntilMs = 0L
        pendingParamDelta.fill(0)
        knobTouchedUntilMs.fill(0L)
        apcTxLen = 0
        sceneCued = null
        play = 0
        rec = 0
        drumPlayStep = -1
        trackPlayStep = -1
        trackHeldMask = 0
        heldStepPads.clear()
        recHoldBtn = 0
        recHoldActive = false
        recHoldUsed = false
        confirmAction = null
        longHold = null
        for (t in 0 until 8) {
            meters[t] = 0.0
        }
        drumFlash.clear()
        if (wasLinked) releaseAllHeld(alsoSustain = false)
        for (p in params) p.txt = "—"
        footer = reason
        padsDirty = true
        uiDirty = true
    }

    private fun decodeDelta(v: Int): Int {
        val raw = when (cfg.encoderFormat) {
            EncoderFormat.OFFSET -> v - 64
            EncoderFormat.SIGNED -> {
                if (v == 64) return 0
                if (v < 64) v else v - 128
            }
        }
        val clamped = raw.coerceIn(-8, 8) * cfg.sensitivity
        return clamped.coerceIn(-16, 16)
    }

    private fun isNumericText(txt: String): Boolean {
        if (txt.isEmpty()) return false
        val c = txt[0]
        return c in '0'..'9' || c == '+' || c == '-' || c == '.'
    }

    private fun knobTicksPerStep(pr: ParamModel): Int {
        if (!pr.avail) return 1
        val span = pr.hi - pr.lo
        return when {
            span <= 0 -> 4
            span <= 1 -> 6
            span <= 4 -> 5
            span <= 10 -> 4
            span <= 20 -> 3
            span <= 36 && !isNumericText(pr.txt) -> 2
            else -> 1
        }
    }

    private fun actionSelectTrack(t: Int) {
        val clamped = ((t - 1) % 8) + 1
        pendingParamDelta.fill(0)
        knobTouchedUntilMs.fill(0L)
        sendLcp(LcpConstants.CMD_SELECT_TRACK, clamped - 1)
    }

    private fun actionPresetStep(dir: Int) {
        disarmConfirm(silent = false)
        sendLcp(LcpConstants.CMD_PRESET_STEP, LcpConstants.NONE7, s7(dir))
    }

    private fun actionEngineStep(dir: Int) {
        disarmConfirm(silent = false)
        if (uiTrack > 8) return
        val op = if (dir > 0) LcpConstants.UI_NAV_ENGINE_NEXT else LcpConstants.UI_NAV_ENGINE_PREV
        sendLcp(LcpConstants.CMD_UI_NAV, op)
    }

    private fun actionToggleNoteMute(t: Int, nowMs: Long) {
        val idx = (t - 1).coerceIn(0, 7)
        val bit = 1 shl idx
        val newMuted = !isEffectivelyMuted(t)

        if (soloMask != 0) {
            sendLcp(LcpConstants.CMD_MUTE_SET, 2, 0, 0, 0)
            soloMask = 0
        }
        if (!newMuted && mixMute[idx] == 1) {
            sendLcp(LcpConstants.CMD_MUTE_SET, 1, idx, 0, 0)
            mixMute[idx] = 0
        }

        noteMute = if (newMuted) (noteMute or bit) else (noteMute and bit.inv())
        if (newMuted) {
            meters[idx] = 0.0
        }
        val req = sendLcp(LcpConstants.CMD_MUTE_SET, 0, idx, 0, if (newMuted) 1 else 0)
        pendingMuteReqId = req
        muteHoldoffUntilMs = nowMs + 400L
        footer = if (newMuted) "Mute T$t" else "Unmute T$t"
        padsDirty = true
        uiDirty = true
    }

    private fun actionSoloViaNoteMute(t: Int, nowMs: Long) {
        val idx = (t - 1).coerceIn(0, 7)
        val soloOtherMask = 0xFF xor (1 shl idx)
        val alreadySoleUnmuted = (noteMute and 0xFF) == soloOtherMask && soloMask == 0 && !isAudioMuted(t)
        val targetMask = if (alreadySoleUnmuted) 0x00 else soloOtherMask

        var lastReq = 0
        if (soloMask != 0) {
            lastReq = sendLcp(LcpConstants.CMD_MUTE_SET, 2, 0, 0, 0)
            soloMask = 0
        }

        for (trk in 0 until 8) {
            val wantMuted = ((targetMask ushr trk) and 1) != 0
            val hadNoteMute = ((noteMute ushr trk) and 1) != 0
            if (!wantMuted && mixMute[trk] == 1) {
                lastReq = sendLcp(LcpConstants.CMD_MUTE_SET, 1, trk, 0, 0)
                mixMute[trk] = 0
            }
            if (wantMuted != hadNoteMute) {
                lastReq = sendLcp(LcpConstants.CMD_MUTE_SET, 0, trk, 0, if (wantMuted) 1 else 0)
            }
            if (wantMuted) {
                meters[trk] = 0.0
            }
        }

        noteMute = (noteMute and 0xFF.inv()) or targetMask
        if (lastReq != 0) {
            pendingMuteReqId = lastReq
            muteHoldoffUntilMs = nowMs + 450L
        }
        footer = if (targetMask == 0) "Unmute All" else "Solo T$t"
        padsDirty = true
        uiDirty = true
    }

    private fun actionToggleMode(m: PadMode) {
        disarmConfirm(silent = true)
        releaseDrumPads()
        val nextMode = if (padMode == m) PadMode.FREE else m
        padMode = nextMode
        if (nextMode != PadMode.DRUMS && middleView == MiddleView.DRUM_SEQ) {
            middleView = MiddleView.METERS
        }
        footer = if (nextMode == PadMode.DRUMS && !isKitReady()) {
            "Drums disabled: T${cfg.kitTrack} is not a kit"
        } else {
            ""
        }
        padsDirty = true
        uiDirty = true
    }

    private fun actionEncoder(k: Int, d: Int, nowMs: Long) {
        if (d == 0) return
        disarmConfirm(silent = false)
        if (shift) shiftUsed = true
        if (recHoldBtn != 0) {
            recHoldUsed = true
            if (!recHoldActive) {
                recHoldActive = true
                sendLcp(LcpConstants.CMD_UI_NAV, LcpConstants.UI_NAV_REC_HOLD_ON)
                footer = "Record Settings (K5–K8)"
            }
        }
        val pid = if (shift && flagHas(caps, LcpConstants.CAP_SHIFT_PRM)) k + 7 else k - 1
        val pr = params[pid]
        if (link == LinkStatus.LINKED && !pr.avail && recHoldBtn == 0) return

        lastTickNowMs = nowMs
        knobTouchedUntilMs[pid] = nowMs + LcpConstants.KNOB_TOUCH_HOLD_MS
        uiDirty = true

        val key = "$uiTrack:$instTrack:$r2Page:$pid:${pr.name}"
        val kIdx = k - 1
        if (knobKey[kIdx] != key) {
            knobKey[kIdx] = key
            knobAccum[kIdx] = 0
        }

        val tps = knobTicksPerStep(pr)
        if (tps <= 1) {
            emitOrCoalesceParamDelta(pid, d, nowMs)
            return
        }

        var acc = knobAccum[kIdx]
        if (acc * d < 0) acc = 0
        acc += d
        var steps = 0
        while (acc >= tps) {
            steps++
            acc -= tps
        }
        while (acc <= -tps) {
            steps--
            acc += tps
        }
        knobAccum[kIdx] = acc
        if (steps != 0) {
            emitOrCoalesceParamDelta(pid, steps, nowMs)
        }
    }

    private fun emitOrCoalesceParamDelta(pid: Int, steps: Int, nowMs: Long) {
        if (steps == 0 || pid !in 0..15) return
        if (pendingParamDelta[pid] == 0 &&
            (lastParamDeltaMs[pid] == 0L || nowMs - lastParamDeltaMs[pid] >= PARAM_DELTA_MIN_INTERVAL_MS)
        ) {
            lastParamDeltaMs[pid] = nowMs
            sendLcp(LcpConstants.CMD_PARAM_DELTA, LcpConstants.NONE7, pid, s7(steps))
        } else {
            pendingParamDelta[pid] = (pendingParamDelta[pid] + steps).coerceIn(-63, 63)
            pendingParamTrack[pid] = uiTrack
        }
    }

    private fun flushPendingParamDeltas(nowMs: Long) {
        for (pid in 0 until 16) {
            val d = pendingParamDelta[pid]
            if (d != 0 && nowMs - lastParamDeltaMs[pid] >= PARAM_DELTA_MIN_INTERVAL_MS) {
                pendingParamDelta[pid] = 0
                if (pendingParamTrack[pid] == uiTrack) {
                    lastParamDeltaMs[pid] = nowMs
                    sendLcp(LcpConstants.CMD_PARAM_DELTA, LcpConstants.NONE7, pid, s7(d))
                }
            }
        }
    }

    private fun enterTrackSeq() {
        disarmConfirm(silent = true)
        releaseDrumPads()
        sendLcp(LcpConstants.CMD_UI_NAV, LcpConstants.UI_NAV_SEQ)
        if (uiTrack in 1..10) {
            middleView = MiddleView.TRACK_SEQ
            trackFollowPlayhead = true
            sendLcp(LcpConstants.CMD_TRACK_STEPS_GET, activeSeqTrack0(), trackSeqPage)
        }
        footer = ""
    }

    private fun exitTrackSeq(nextView: MiddleView) {
        releaseHeldStepPads()
        if (middleView == MiddleView.TRACK_SEQ && sink.isFm1TransportReady()) {
            sendLcp(LcpConstants.CMD_TRACK_STEPS_GET, LcpConstants.NONE7, 0x7E)
        }
        middleView = nextView
        trackHeldMask = 0
    }

    private fun handleTrackStepPadDown(padNote: Int, stepOfs: Int) {
        if (!hasActiveSeqPattern()) return
        val absStep = trackSeqPage * 16 + stepOfs
        if (absStep >= trackPatLen) return
        val seqT0 = activeSeqTrack0()
        heldStepPads[padNote] = HeldStep(seqT0, trackSeqPage, stepOfs)
        trackHeldMask = trackHeldMask or (1 shl stepOfs)
        sendLcp(LcpConstants.CMD_STEP_PAD, seqT0, trackSeqPage, stepOfs, 1)
        padsDirty = true
        uiDirty = true
    }

    private fun actionTrackSeqPage(dir: Int) {
        disarmConfirm(silent = true)
        if (middleView != MiddleView.TRACK_SEQ) return
        val mp = trackMaxPage()
        val np = (trackSeqPage + dir).coerceIn(0, mp)
        if (np != trackSeqPage) {
            releaseHeldStepPads()
            trackSeqPage = np
            if (play == 1 && trackPlayStep >= 0) {
                trackFollowPlayhead = np == trackPlayStep / 16
            }
            sendLcp(LcpConstants.CMD_TRACK_STEPS_GET, activeSeqTrack0(), trackSeqPage)
            padsDirty = true
            uiDirty = true
        }
    }

    private fun actionDrumSeqPage(dir: Int) {
        disarmConfirm(silent = true)
        if (!isDrumSeqVisible()) return
        val mp = drumMaxPage()
        val np = (drumPage + dir).coerceIn(0, mp)
        if (np != drumPage) {
            drumPage = np
            if (play == 1 && drumPlayStep >= 0) {
                drumFollowPlayhead = np == drumPlayStep / 16
            }
            requestAllDrumSteps()
            padsDirty = true
            uiDirty = true
        }
    }

    private fun actionScenePage(dir: Int) {
        disarmConfirm(silent = true)
        val np = (scenePage + dir).coerceIn(0, 1)
        if (np != scenePage) {
            scenePage = np
            sendLcp(LcpConstants.CMD_SCENE_PAGE, np)
            padsDirty = true
            uiDirty = true
        }
    }

    private fun actionDrumStepToggle(stepOfs: Int) {
        val hd = activeHeldDrum() ?: return
        val step = drumPage * 16 + stepOfs
        if (step >= drumPatLen) return
        val mask = drumMasks[hd - 1]
        drumMasks[hd - 1] = mask xor (1 shl stepOfs)
        sendLcp(
            LcpConstants.CMD_DRUM_STEP_TOGGLE,
            cfg.kitTrack - 1,
            hd - 1,
            step and 0x7F,
            (step ushr 7) and 0x7F,
        )
        padsDirty = true
    }

    private fun handleScenePadDown(padNote: Int, sc: Int, nowMs: Long) {
        val ca = confirmAction
        if (ca != null && ca.kind == ConfirmKind.CREATE_SCENE && ca.idx == sc) {
            confirmAction = null
            longHold = null
            sendLcp(LcpConstants.CMD_SCENE_CREATE, sc, 1)
            footer = "Created Scene S${sc + 1}"
            padsDirty = true
            uiDirty = true
            return
        }
        if (ca != null && ca.kind == ConfirmKind.DELETE_SCENE && ca.idx == sc) {
            confirmAction = null
            longHold = null
            sendLcp(LcpConstants.CMD_SCENE_CLEAR, sc)
            footer = "Deleted Scene S${sc + 1}"
            padsDirty = true
            uiDirty = true
            return
        }
        confirmAction = null
        longHold = null

        val exists = bitTestLong(sceneMask, sc)
        if (!exists) {
            confirmAction = ConfirmAction(ConfirmKind.CREATE_SCENE, sc)
            footer = "Tap S${sc + 1} again to CREATE"
        } else {
            longHold = LongHold(pad = padNote, isScene = true, idx = sc, trk = 0, downMs = nowMs)
        }
        padsDirty = true
        uiDirty = true
    }

    private fun handlePatternPadDown(padNote: Int, p: Int, nowMs: Long) {
        val t = instTrack
        val lh = longHold
        if (lh != null && !lh.isScene && lh.trk == t && lh.canDelete && lh.idx != p && !isPatUsed(t, p)) {
            // Hold existing filled pattern + tap empty slot -> clone pattern (src -> dst)
            longHold = null
            confirmAction = null
            drumPage = 0
            drumFollowPlayhead = true
            sendLcp(LcpConstants.CMD_PATTERN_CLONE, t - 1, lh.idx, p, 1)
            footer = "Cloned T$t P${lh.idx + 1} → P${p + 1}"
            padsDirty = true
            uiDirty = true
            return
        }
        val ca = confirmAction
        if (ca != null && ca.kind == ConfirmKind.CREATE_PAT && ca.trk == t && ca.idx == p) {
            confirmAction = null
            longHold = null
            drumPage = 0
            drumFollowPlayhead = true
            sendLcp(LcpConstants.CMD_PATTERN_SELECT, t - 1, p)
            footer = "Created T$t P${p + 1}"
            padsDirty = true
            uiDirty = true
            return
        }
        if (ca != null && ca.kind == ConfirmKind.DELETE_PAT && ca.trk == t && ca.idx == p) {
            confirmAction = null
            longHold = null
            sendLcp(LcpConstants.CMD_PATTERN_CLEAR, t - 1, p)
            footer = "Deleted T$t P${p + 1}"
            padsDirty = true
            uiDirty = true
            return
        }
        confirmAction = null
        longHold = null

        val filled = isPatUsed(t, p)
        val isCur = p == pats[t - 1]
        if (!filled && !isCur) {
            confirmAction = ConfirmAction(ConfirmKind.CREATE_PAT, p, t)
            footer = "Tap P${p + 1} again to CREATE"
        } else {
            longHold = LongHold(
                pad = padNote,
                isScene = false,
                idx = p,
                trk = t,
                downMs = nowMs,
                canDelete = filled,
            )
        }
        padsDirty = true
        uiDirty = true
    }

    private fun requestAllDrumSteps() {
        if (isKitReady()) {
            sendLcp(LcpConstants.CMD_DRUM_STEPS_GET, cfg.kitTrack - 1, LcpConstants.NONE7, drumPage)
        }
    }

    // -------------------------------------------------------------------------
    // Geometry & State Predicates
    // -------------------------------------------------------------------------

    private enum class ArrowMode { STEP_MOVE, TRACK_PAGE, DRUM_PAGE, SCENE_PAGE, NONE }

    private fun arrowMode(): ArrowMode = when {
        middleView == MiddleView.TRACK_SEQ && heldStepPads.isNotEmpty() -> ArrowMode.STEP_MOVE
        middleView == MiddleView.TRACK_SEQ && trackMaxPage() > 0 -> ArrowMode.TRACK_PAGE
        padMode == PadMode.DRUMS && (activeHeldDrum() != null || (middleView == MiddleView.DRUM_SEQ && drumMaxPage() > 0)) ->
            ArrowMode.DRUM_PAGE

        padMode == PadMode.SCENES -> ArrowMode.SCENE_PAGE
        else -> ArrowMode.NONE
    }

    private fun trackMaxPage(): Int = (max(1, trackPatLen) - 1) / 16

    private fun isKitReady(): Boolean = tracks[cfg.kitTrack - 1].eng == LcpConstants.EG_KIT

    private fun activeHeldDrum(): Int? =
        if (padMode != PadMode.DRUMS || heldDrumStack.isEmpty()) null else heldDrumStack.last().d

    private fun isDrumSeqVisible(): Boolean =
        padMode == PadMode.DRUMS && middleView == MiddleView.DRUM_SEQ

    private fun drumMaxPage(): Int = (max(1, drumPatLen) - 1) / 16

    private fun isPatUsed(t: Int, p: Int): Boolean = bitTest(patUsed[t - 1], p)

    private fun isNoteMuted(t: Int): Boolean = bitTest(noteMute, t - 1)
    private fun isSoloed(t: Int): Boolean = bitTest(soloMask, t - 1)
    private fun isAudioMuted(t: Int): Boolean = mixMute[t - 1] == 1

    private fun isEffectivelyMuted(t: Int): Boolean {
        if (soloMask != 0) return !isSoloed(t)
        return isNoteMuted(t) || isAudioMuted(t)
    }

    private fun avgStepDrumColor(stepOfs: Int): Int? {
        var count = 0
        var single = 0
        var sr = 0.0
        var sg = 0.0
        var sb = 0.0
        for (d in 1..11) {
            if (bitTest(drumMasks[d - 1], stepOfs)) {
                count++
                single = d
                val rgb = LcpConstants.DRUM_RGB[d - 1]
                sr += rgb.r
                sg += rgb.g
                sb += rgb.b
            }
        }
        return when (count) {
            0 -> null
            1 -> LcpConstants.DRUM_COLORS[single - 1]
            else -> LcpConstants.nearestApcColor(sr / count, sg / count, sb / count)
        }
    }

    private fun activeThemeIx(): Int =
        if (cfg.themeOverride == ThemeOverride.FOLLOW_FM1) themeIx else cfg.themeOverride.id

    private fun recomputeTrackApcColors() {
        val ti = activeThemeIx()
        for (t in 0 until 8) {
            val c = tracks[t].rgb
            val r7 = ((c.r * 127) / 255.0).roundToInt().coerceIn(0, 127)
            val g7 = ((c.g * 127) / 255.0).roundToInt().coerceIn(0, 127)
            val b7 = ((c.b * 127) / 255.0).roundToInt().coerceIn(0, 127)
            tracks[t].apc = LcpConstants.rgbToApc(r7, g7, b7, t, ti)
        }
    }

    private fun resetStateTables() {
        val ti = activeThemeIx()
        for (idx in 0 until 8) {
            tracks[idx] = defaultTrack(idx, ti)
            mixMute[idx] = 0
            meters[idx] = 0.0
            pats[idx] = 0
            patCued[idx] = null
            patUsed[idx] = 0
            knobAccum[idx] = 0
            knobKey[idx] = ""
        }
        knobTouchedUntilMs.fill(0L)
        for (p in 0 until 16) params[p] = ParamModel()
        for (d in 0 until 11) drumMasks[d] = 0
    }

    private fun defaultTrack(idx0: Int, themeIndex: Int): TrackModel {
        val th = LcpConstants.themeAt(themeIndex)
        val t = idx0 + 1
        return TrackModel(
            ch = t,
            midiOut = 1,
            eng = if (t == 1) LcpConstants.EG_KIT else 0,
            kslot = if (t == 1) 0 else 127,
            rgb = th.ink[idx0],
            apc = th.apc[idx0],
            pkind = 0,
            pid = LcpConstants.NONE14,
            name = if (t == 1) "kit" else "T$t",
        )
    }

    companion object {
        private const val PARAM_DELTA_MIN_INTERVAL_MS = 18L

        fun padIndex(p: Int): Int = (4 - p / 8) * 8 + (p % 8)
        fun indexToPad(i: Int): Int = (4 - i / 8) * 8 + (i % 8)

        fun drumIndex(i: Int): Int? {
            val r = i / 8
            val c = i % 8
            val d = r * 6 + c + 1
            return if (r < 2 && c < 6 && d <= 11) d else null
        }

        private fun b(msg: ByteArray, index: Int): Int =
            if (index in msg.indices) msg[index].toInt() and 0xFF else 0

        private fun u14(lo: Int, hi: Int): Int = (lo and 0x7F) or ((hi and 0x7F) shl 7)

        private fun s7(d: Int): Int = if (d < 0) (128 + d) and 0x7F else d and 0x7F

        private fun bitTest(mask: Int, bit: Int): Boolean = ((mask ushr bit) and 1) == 1

        private fun bitTestLong(mask: Long, bit: Int): Boolean = ((mask ushr bit) and 1L) == 1L

        private fun flagHas(flags: Int, bitVal: Int): Boolean = (flags and bitVal) != 0

        private fun readStr(msg: ByteArray, pos: Int): Pair<String, Int> {
            val len = b(msg, pos)
            val sb = StringBuilder(len)
            for (i in 1..len) {
                val c = b(msg, pos + i)
                sb.append(if (c in 32..126) c.toChar() else ' ')
            }
            return sb.toString() to (pos + 1 + len)
        }
    }
}
