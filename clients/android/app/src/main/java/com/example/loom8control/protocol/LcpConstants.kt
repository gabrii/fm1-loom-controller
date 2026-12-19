package com.example.loom8control.protocol

import java.util.UUID

/**
 * LOOM Control Protocol (LCP v1) wire constants, APC Key 25 MK2 palette/LED definitions,
 * and exact FM-1 theme color tables mirrored from LOOM-8 v0.34 / TouchOSC v0.9.
 */
object LcpConstants {
    // Standard BLE MIDI GATT UUIDs (MMA / Apple BLE-MIDI 1.0 & FM-1 firmware)
    val BLE_MIDI_SERVICE_UUID: UUID = UUID.fromString("03B80E5A-EDE8-4B33-A751-6CE34EC4C700")
    val BLE_MIDI_CHARACTERISTIC_UUID: UUID = UUID.fromString("7772E5DB-3868-4112-A1A9-F2669D106BF3")
    val CCCD_UUID: UUID = UUID.fromString("00002902-0000-1000-8000-00805F9B34FB")

    // LCP v1 SysEx framing (unified USB & BLE): F0 7D 4C 50 01 <msg> [<payload...>] F7 ("LP")
    const val SYSEX_START = 0xF0
    const val SYSEX_END = 0xF7
    const val H0 = 0x7D
    const val H1 = 0x4C // 'L'
    const val H2 = 0x50 // 'P'
    const val VER = 0x01

    // Capabilities (14-bit bitmask)
    const val CAP_STATE = 1 shl 0
    const val CAP_METERS = 1 shl 1
    const val CAP_DRUM_HITS = 1 shl 2
    const val CAP_AUTO_SNAP = 1 shl 3
    const val CAP_PATSONG = 1 shl 4
    const val CAP_SHIFT_PRM = 1 shl 5
    const val CAP_PRESETCAT = 1 shl 6

    // Controller -> Firmware commands (0x01..0x3F)
    const val CMD_HELLO = 0x01
    const val CMD_GET_STATE = 0x02
    const val CMD_SELECT_TRACK = 0x03
    const val CMD_PRESET_STEP = 0x04
    const val CMD_PRESET_LOAD = 0x05
    const val CMD_PARAM_DELTA = 0x07
    const val CMD_PARAM_SET = 0x08
    const val CMD_SCENE_SELECT = 0x09
    const val CMD_SCENE_CREATE = 0x0A
    const val CMD_SCENE_PAGE = 0x0B
    const val CMD_TRANSPORT_SET = 0x0C
    const val CMD_RECORD_SET = 0x0D
    const val CMD_PANIC = 0x0E
    const val CMD_TEMPO_SET = 0x0F
    const val CMD_MUTE_SET = 0x10
    const val CMD_PATTERN_SELECT = 0x11
    const val CMD_SONG_SLOT_SELECT = 0x12
    const val CMD_BYE = 0x13
    const val CMD_DRUM_STEPS_GET = 0x14
    const val CMD_DRUM_STEP_TOGGLE = 0x15
    const val CMD_SCENE_CLEAR = 0x16
    const val CMD_PATTERN_CLEAR = 0x17
    const val CMD_UI_NAV = 0x18
    const val CMD_PATTERN_CLONE = 0x19
    const val CMD_TRACK_STEPS_GET = 0x1A
    const val CMD_STEP_PAD = 0x1B
    const val CMD_BRAIN_KEY = 0x1C

    // 0-based FM-1 aux track IDs (pattern.h: AUX_BRAIN..AUX_MOD)
    const val AUX_BRAIN = 8
    const val AUX_PUNCH = 9
    const val AUX_FX1 = 10
    const val AUX_FX2 = 11
    const val AUX_WEAVE = 12
    const val AUX_MOD = 13

    // LCP_CMD_UI_NAV (0x18) opcodes
    const val UI_NAV_VIEW_NEXT = 1
    const val UI_NAV_VIEW_PREV = 2
    const val UI_NAV_GLOBAL = 4
    const val UI_NAV_ARP = 5
    const val UI_NAV_EDIT = 6
    const val UI_NAV_SEQ = 7
    const val UI_NAV_REC_HOLD_ON = 8
    const val UI_NAV_REC_HOLD_OFF = 9
    const val UI_NAV_STEP_MOVE_LEFT = 10
    const val UI_NAV_STEP_MOVE_RIGHT = 11
    const val UI_NAV_ENGINE_NEXT = 12
    const val UI_NAV_ENGINE_PREV = 13

    // Built-in FM-1 keyboard default velocity (ui.c: engine_key(..., 127)), knob touch hold (900 ms),
    // and APC button tap-vs-hold thresholds (REC settings hold & Shift tap-to-cycle pages)
    const val FM1_DEFAULT_KEY_VEL = 127
    const val KNOB_TOUCH_HOLD_MS = 900L
    const val REC_HOLD_PREVIEW_MS = 220L
    const val TAP_HOLD_THRESHOLD_MS = 350L

    // Firmware -> Controller replies & notifications (0x40..0x7F)
    const val MSG_HELLO_REPLY = 0x40
    const val MSG_ACK = 0x41
    const val MSG_STATE_BOUNDARY = 0x42
    const val MSG_TRACK_SELECTED = 0x43
    const val MSG_TRACK_INFO = 0x44
    const val MSG_PARAM_DESC = 0x45
    const val MSG_PARAM_STATE = 0x46
    const val MSG_SCENE_MASK = 0x47
    const val MSG_SCENE_STATE = 0x48
    const val MSG_TRANSPORT_STATE = 0x49
    const val MSG_MUTE_STATE = 0x4A
    const val MSG_TRACK_METERS = 0x4B
    const val MSG_DRUM_HITS = 0x4C
    const val MSG_PATTERN_STATE = 0x4E
    const val MSG_SONG_STATE = 0x4F
    const val MSG_DRUM_STEPS = 0x50
    const val MSG_PLAYHEAD = 0x51
    const val MSG_TRACK_STEPS = 0x52

    // Param descriptor flags
    const val PF_AVAIL = 1 shl 0
    const val PF_REL_ONLY = 1 shl 1
    const val PF_BIPOLAR = 1 shl 2
    const val PF_LIVE = 1 shl 3
    const val PF_INACTIVE = 1 shl 4
    const val PK_EDITED = 1 shl 3

    // Sentinels & engine types
    const val NONE7 = 0x7F
    const val NONE14 = 0x3FFF
    const val EG_KIT = 8
    const val EG_MIDI = 9

    // APC Key 25 MK2 soft-key LED velocities (never green on soft keys!)
    const val BTN_OFF = 0
    const val BTN_BLINK = 2
    const val BTN_WHITE = 3
    const val BTN_RED = 5

    // APC Key 25 MK2 RGB pad semantic colors
    const val PAD_WHITE = 3
    const val PAD_RED = 5
    const val PAD_GREEN = 21

    val ENG_NAMES: Map<Int, String> = mapOf(
        0 to "knit",
        1 to "rayon",
        2 to "jacquard",
        3 to "bellows",
        4 to "cane",
        5 to "voile",
        6 to "sample",
        7 to "slice",
        8 to "kit",
        9 to "midi",
        10 to "acid",
        11 to "tulle",
        12 to "lace",
        13 to "tartan",
        14 to "multi",
    )

    val AUX_NAMES: Map<Int, String> = mapOf(
        AUX_BRAIN to "COND",
        AUX_PUNCH to "THROW",
        AUX_FX1 to "FX I",
        AUX_FX2 to "FX II",
        AUX_WEAVE to "WEAVE",
        AUX_MOD to "MOD",
    )

    val AUX_FULL_NAMES: Map<Int, String> = mapOf(
        AUX_BRAIN to "Conductor",
        AUX_PUNCH to "Throws",
        AUX_FX1 to "FX I",
        AUX_FX2 to "FX II",
        AUX_WEAVE to "Weave",
        AUX_MOD to "Modulation",
    )

    fun pageNameFor(wirePage: Int, uiTrack1: Int): String = when {
        uiTrack1 == AUX_BRAIN + 1 && wirePage == 4 -> "Conductor"
        uiTrack1 == AUX_BRAIN + 1 && wirePage == 5 -> "Routing"
        uiTrack1 == AUX_BRAIN + 1 && wirePage == 7 -> "Follow"
        uiTrack1 == AUX_WEAVE + 1 && wirePage == 4 -> "Weave"
        else -> PAGE_NAMES[wirePage] ?: "Envelope"
    }

    val PAGE_NAMES: Map<Int, String> = mapOf(
        0 to "Arrange", 1 to "Song", 2 to "Steps", 3 to "Feel",
        4 to "Engine", 5 to "Notes", 6 to "Output", 7 to "Sub", 8 to "Osc 2", 9 to "Mod",
        10 to "Envelope", 11 to "Filter", 12 to "Filter env", 13 to "Kit filter",
        14 to "Mod env 1", 15 to "Mod env 2", 16 to "Insert 1", 17 to "Insert 2",
        18 to "Sends", 19 to "FX I", 20 to "FX II", 21 to "Throws",
        22 to "LFO", 23 to "LFO 2", 24 to "Players", 25 to "Players 2", 26 to "Hold",
        27 to "Weave", 28 to "Mix", 29 to "Master EQ", 30 to "Master FX",
        31 to "Master filter", 32 to "Master out", 33 to "LFO",
        34 to "Setup", 35 to "Voices", 36 to "Debug", 37 to "Lanes", 38 to "Euclid",
        39 to "Record Settings", 40 to "Step Edit",
    )

    val DRUM_COLORS: IntArray = intArrayOf(5, 9, 13, 12, 56, 37, 41, 48, 52, 21, 28)

    val DRUM_RGB: Array<Rgb8> = arrayOf(
        Rgb8(255, 0, 0),     // 1 Kick (5)
        Rgb8(255, 84, 0),    // 2 Snare (9)
        Rgb8(255, 255, 0),   // 3 Closed Hat (13)
        Rgb8(255, 255, 76),  // 4 Open Hat (12)
        Rgb8(255, 76, 135),  // 5 Clap (56)
        Rgb8(0, 169, 255),   // 6 Tom 1 (37)
        Rgb8(0, 85, 255),    // 7 Tom 2 (41)
        Rgb8(135, 76, 255),  // 8 Perc 1 (48)
        Rgb8(255, 76, 255),  // 9 Perc 2 (52)
        Rgb8(0, 255, 0),     // 10 Perc 3 (21)
        Rgb8(76, 255, 136),  // 11 Perc 4 (28)
    )

    val DRUM_NAMES: Array<String> = arrayOf(
        "Kick", "Snare", "Closed Hat", "Open Hat", "Clap",
        "Tom 1", "Tom 2", "Perc 1", "Perc 2", "Perc 3", "Perc 4",
    )

    val DEFAULT_R1_NAMES = listOf("fx I", "fx II", "pan", "level")
    val DEFAULT_R2_NAMES = listOf("attack", "decay", "sustain", "release")

    data class Rgb8(val r: Int, val g: Int, val b: Int) {
        fun toArgb(): Int = (0xFF shl 24) or ((r and 0xFF) shl 16) or ((g and 0xFF) shl 8) or (b and 0xFF)
    }

    data class ApcPaletteEntry(val velocity: Int, val r: Int, val g: Int, val b: Int)

    val APC_PAL: List<ApcPaletteEntry> = listOf(
        ApcPaletteEntry(3, 255, 255, 255), ApcPaletteEntry(4, 255, 76, 76),
        ApcPaletteEntry(5, 255, 0, 0), ApcPaletteEntry(7, 255, 135, 76),
        ApcPaletteEntry(8, 255, 189, 108), ApcPaletteEntry(9, 255, 84, 0),
        ApcPaletteEntry(12, 255, 255, 76), ApcPaletteEntry(13, 255, 255, 0),
        ApcPaletteEntry(16, 136, 255, 76), ApcPaletteEntry(17, 84, 255, 0),
        ApcPaletteEntry(20, 76, 255, 76), ApcPaletteEntry(21, 0, 255, 0),
        ApcPaletteEntry(28, 76, 255, 136), ApcPaletteEntry(32, 76, 255, 183),
        ApcPaletteEntry(33, 0, 255, 153), ApcPaletteEntry(36, 76, 195, 255),
        ApcPaletteEntry(37, 0, 169, 255), ApcPaletteEntry(40, 76, 136, 255),
        ApcPaletteEntry(41, 0, 85, 255), ApcPaletteEntry(45, 0, 0, 255),
        ApcPaletteEntry(48, 135, 76, 255), ApcPaletteEntry(49, 84, 0, 255),
        ApcPaletteEntry(52, 255, 76, 255), ApcPaletteEntry(53, 255, 0, 255),
        ApcPaletteEntry(56, 255, 76, 135), ApcPaletteEntry(57, 255, 0, 84),
        ApcPaletteEntry(60, 255, 21, 0), ApcPaletteEntry(96, 255, 127, 0),
    )

    data class FmThemePalette(
        val id: Int,
        val name: String,
        val bg: Rgb8,
        val panel: Rgb8,
        val panel2: Rgb8,
        val line: Rgb8,
        val faint: Rgb8,
        val dim: Rgb8,
        val text: Rgb8,
        val rec: Rgb8,
        val aux: Rgb8,
        val ink: List<Rgb8>,
        val apc: IntArray,
    )

    val FM_THEMES: List<FmThemePalette> = listOf(
        // 0: tape deck
        FmThemePalette(
            id = 0,
            name = "Tape Deck",
            bg = Rgb8(24, 18, 14),
            panel = Rgb8(44, 34, 26),
            panel2 = Rgb8(70, 56, 42),
            line = Rgb8(74, 60, 46),
            faint = Rgb8(120, 100, 80),
            dim = Rgb8(190, 170, 140),
            text = Rgb8(244, 230, 200),
            rec = Rgb8(230, 70, 40),
            aux = Rgb8(240, 220, 180),
            ink = listOf(
                Rgb8(230, 180, 50), Rgb8(214, 96, 48), Rgb8(160, 170, 70), Rgb8(70, 170, 160),
                Rgb8(110, 150, 200), Rgb8(180, 110, 150), Rgb8(210, 170, 120), Rgb8(150, 190, 150),
            ),
            apc = intArrayOf(13, 9, 16, 36, 40, 56, 8, 20),
        ),
        // 1: blueprint
        FmThemePalette(
            id = 1,
            name = "Blueprint",
            bg = Rgb8(16, 48, 104),
            panel = Rgb8(24, 62, 128),
            panel2 = Rgb8(40, 84, 156),
            line = Rgb8(60, 100, 170),
            faint = Rgb8(110, 140, 200),
            dim = Rgb8(170, 195, 235),
            text = Rgb8(240, 246, 255),
            rec = Rgb8(255, 110, 90),
            aux = Rgb8(255, 255, 255),
            ink = listOf(
                Rgb8(255, 150, 190), Rgb8(120, 240, 230), Rgb8(255, 200, 80), Rgb8(180, 240, 120),
                Rgb8(255, 170, 110), Rgb8(210, 180, 255), Rgb8(240, 120, 120), Rgb8(200, 230, 200),
            ),
            apc = intArrayOf(56, 32, 12, 16, 9, 48, 4, 28),
        ),
        // 2: b/w (default LOOM-8 theme)
        FmThemePalette(
            id = 2,
            name = "B/W",
            bg = Rgb8(0, 0, 0),
            panel = Rgb8(30, 30, 34),
            panel2 = Rgb8(58, 58, 64),
            line = Rgb8(60, 60, 66),
            faint = Rgb8(96, 96, 102),
            dim = Rgb8(150, 150, 156),
            text = Rgb8(235, 235, 238),
            rec = Rgb8(232, 44, 38),
            aux = Rgb8(215, 215, 220),
            ink = listOf(
                Rgb8(255, 92, 170),   // T1 pink
                Rgb8(40, 204, 192),   // T2 teal
                Rgb8(244, 200, 60),   // T3 yellow
                Rgb8(104, 152, 255),  // T4 blue
                Rgb8(255, 136, 64),   // T5 orange
                Rgb8(110, 216, 110),  // T6 green
                Rgb8(178, 136, 255),  // T7 violet
                Rgb8(214, 176, 136),  // T8 tan
            ),
            apc = intArrayOf(56, 36, 13, 41, 9, 21, 48, 8),
        ),
    )

    val STATUS_OK = Rgb8(64, 210, 145)
    val STATUS_WARN = Rgb8(244, 184, 52)
    val STATUS_ERR = Rgb8(232, 44, 38)

    fun themeAt(index: Int): FmThemePalette = FM_THEMES.getOrElse(index) { FM_THEMES[2] }

    fun nearestApcColor(r: Double, g: Double, b: Double): Int {
        var bestC = PAD_WHITE
        var bestD = Double.MAX_VALUE
        for (p in APC_PAL) {
            val dr = r - p.r
            val dg = g - p.g
            val db = b - p.b
            val dist = dr * dr * 2.0 + dg * dg * 4.0 + db * db * 3.0
            if (dist < bestD) {
                bestD = dist
                bestC = p.velocity
            }
        }
        return bestC
    }

    /** Matches TouchOSC v0.9 rgbToApc(r7, g7, b7, trkIdx0) where trkIdx0 is 0..7. */
    fun rgbToApc(r7: Int, g7: Int, b7: Int, trkIdx0: Int, themeIx: Int): Int {
        val th = themeAt(themeIx)
        val r = r7 * 2.0
        val g = g7 * 2.0
        val b = b7 * 2.0
        if (trkIdx0 in th.ink.indices) {
            val ti = th.ink[trkIdx0]
            val dr = r - ti.r
            val dg = g - ti.g
            val db = b - ti.b
            if (dr * dr + dg * dg + db * db < 1200.0) {
                return th.apc[trkIdx0]
            }
        }
        return nearestApcColor(r, g, b)
    }

    fun rgb7ToRgb8(r7: Int, g7: Int, b7: Int): Rgb8 = Rgb8(
        r = ((r7 and 0x7F) * 255 + 63) / 127,
        g = ((g7 and 0x7F) * 255 + 63) / 127,
        b = ((b7 and 0x7F) * 255 + 63) / 127,
    )
}
