package com.example.loom8control.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.text.TextMeasurer
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.loom8control.protocol.LcpConstants
import com.example.loom8control.ui.theme.LOOM8ControlTheme
import com.example.loom8control.ui.theme.LoomFontFamily
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.min
import kotlin.math.sin

private const val LOOP_PAUSE_MS = 2_600L

private enum class GuideTab(val title: String) {
    OVERVIEW("Overview"),
    SCENES("Scenes"),
    PATTERNS("Patterns"),
    SEQUENCER("Sequencer"),
    DRUMS("Drums"),
    SOLO_MUTE("Solo / Mute"),
    KNOBS("Knobs & Nav"),
    TRANSPORT("Transport"),
}

private enum class OverviewZone(
    val title: String,
    val subtitle: String,
    val jumpTo: GuideTab?,
) {
    PADS("8×5 RGB Pads", "Scenes, Patterns, Track & Drum Sequencers, live meters & Track Select", GuideTab.SEQUENCER),
    SOFT_KEYS("Soft Keys Strip", "Clip Stop, Solo, Mute, Rec Arm (hold settings), Select & Stop All (Seq)", GuideTab.SOLO_MUTE),
    BOTTOM("Arrows & Knob Ctrl", "▲ ▼ presets · ◀ ▶ paginate · Vol vel · Pan Arp · Send Global · Dev Edit", GuideTab.KNOBS),
    KNOBS("8 Encoders (K1–K8)", "2×4 knobs: FX Sends & Live FM-1 Page · hold Shift for LFO & Filter", GuideTab.KNOBS),
    RIGHT_CTRL("Sustain, Shift & Transport", "Sustain, Oct −/+, Play/Pause, Rec (hold settings) & Shift (tap views)", GuideTab.TRANSPORT),
}

private sealed class ApcTarget {
    data class Pad(val row: Int, val col: Int) : ApcTarget()
    data class SoftKey(val row: Int) : ApcTarget() // 0=ClipStop, 1=Solo, 2=Mute, 3=RecArm, 4=Select
    data object StopAll : ApcTarget()
    data class Bottom(val col: Int) : ApcTarget() // 0=Up, 1=Down, 2=Left, 3=Right, 4=Vol, 5=Pan, 6=Send, 7=Dev
    data class Knob(val idx: Int) : ApcTarget() // 0..7 = K1..K8 (2 rows x 4 cols)
    data class RightCtrl(val idx: Int) : ApcTarget() // 0=Sustain, 1=Oct-, 2=Oct+, 3=Play, 4=Rec, 5=Shift
}

private enum class FingerPhase {
    HOVER,
    PRESS,
    HOLD_TIMER,
}

private data class FingerPose(
    val x: Float,
    val y: Float,
    val phase: FingerPhase = FingerPhase.HOVER,
    val tapPulse: Float = 0f, // 0..1 expanding tap ripple
    val holdTickIndex: Int = 0, // 1, 2, or 3
    val holdTickFraction: Float = 0f, // 0..1 within current second
    val holdTargetRect: Rect? = null, // for perimeter countdown ring without obscuring text
    val badge: String? = null,
    val alpha: Float = 1f,
)

private data class HoldAnchor(
    val target: ApcTarget,
    val label: String = "HOLD",
)

private data class PadVisual(
    val color: Color,
    val label: String = "",
    val borderColor: Color? = null,
    val textColor: Color = Color(0xFF0A0A0D),
)

private data class ButtonVisual(
    val bg: Color,
    val fg: Color,
    val border: Color,
    val label: String,
    val activeGlow: Color? = null,
)

private data class GuideActionInfo(
    val id: String,
    val title: String,
    val detail: String,
    val durationMs: Long,
)

private data class ApcFrameState(
    val pads: Array<Array<PadVisual>>,
    val softKeys: List<ButtonVisual>, // 5: ClipStop, Solo, Mute, RecArm, Select
    val stopAllBtn: ButtonVisual,
    val bottomBtns: List<ButtonVisual>, // 8: Up, Down, Left, Right, Vol, Pan, Send, Dev
    val rightCtrlBtns: List<ButtonVisual>, // 6: Sustain, Oct-, Oct+, Play, Rec, Shift
    val knobValues: List<Float>, // 8 values 0..1
    val knobLabels: List<String>, // 8 labels
    val knobHighlightMask: Int = 0,
    val shiftKnobsActive: Boolean = false,
    val primaryFinger: ((ApcLayoutMetrics) -> FingerPose)? = null,
    val holdAnchor: HoldAnchor? = null,
    val statusCaption: String = "",
)

/**
 * Interactive hardware Visual Guide matching the real Akai APC Key 25 MK2 upper faceplate
 * (8×5 RGB pads + bottom row on left, Soft Keys strip in middle, 2×4 Knobs + Sustain/Oct/Play/Rec/Shift on right),
 * with a horizontal bottom Action Slider that loops ONLY the selected action with a clean pause between loops.
 * Zero MIDI note/CC numbers anywhere.
 */
@Composable
fun LoomGuideOverlay(
    themeIx: Int,
    initialTabIndex: Int = 0,
    initialActionIndex: Int = 0,
    onSelectionChanged: (tabIndex: Int, actionIndex: Int) -> Unit = { _, _ -> },
    onDismiss: () -> Unit,
) {
    val palette = remember(themeIx) { loomPaletteFor(themeIx) }
    val theme = remember(themeIx) { LcpConstants.themeAt(themeIx) }
    val accent = theme.ink[1].toComposeColor()

    var activeTab by remember {
        mutableStateOf(GuideTab.entries.getOrElse(initialTabIndex) { GuideTab.OVERVIEW })
    }
    var selectedZone by remember { mutableStateOf(OverviewZone.PADS) }
    var selectedActionIdx by remember {
        val initialActions = actionsFor(GuideTab.entries.getOrElse(initialTabIndex) { GuideTab.OVERVIEW })
        mutableIntStateOf(initialActionIndex.coerceIn(0, (initialActions.size - 1).coerceAtLeast(0)))
    }
    var isPlaying by remember { mutableStateOf(true) }
    var singleStepPlay by remember { mutableStateOf(false) }
    var actionTimeMs by remember { mutableLongStateOf(0L) }

    val actions = remember(activeTab) { actionsFor(activeTab) }
    val currentAction = actions.getOrNull(selectedActionIdx) ?: actions.firstOrNull()
    val cycleMs = (currentAction?.durationMs ?: 3_000L) + LOOP_PAUSE_MS

    fun selectTab(tab: GuideTab) {
        activeTab = tab
        selectedActionIdx = 0
        actionTimeMs = 0L
        singleStepPlay = false
        isPlaying = true
        onSelectionChanged(tab.ordinal, 0)
    }

    fun selectAction(idx: Int, oneShot: Boolean) {
        if (actions.isEmpty()) return
        val clamped = idx.coerceIn(0, actions.lastIndex)
        selectedActionIdx = clamped
        actionTimeMs = 0L
        singleStepPlay = oneShot
        isPlaying = true
        onSelectionChanged(activeTab.ordinal, clamped)
    }

    // Single-action clock: loops with generous LOOP_PAUSE_MS pause, or plays ONE single cycle when stepped while paused
    LaunchedEffect(activeTab, selectedActionIdx, isPlaying, singleStepPlay) {
        if (activeTab == GuideTab.OVERVIEW || !isPlaying || currentAction == null) return@LaunchedEffect
        var prevNanos = 0L
        while (true) {
            withFrameNanos { nowNanos ->
                if (prevNanos != 0L) {
                    val deltaMs = ((nowNanos - prevNanos) / 1_000_000L).coerceIn(0L, 100L)
                    if (singleStepPlay) {
                        val next = actionTimeMs + deltaMs
                        if (next >= currentAction.durationMs) {
                            actionTimeMs = currentAction.durationMs
                            singleStepPlay = false
                            isPlaying = false
                        } else {
                            actionTimeMs = next
                        }
                    } else {
                        actionTimeMs = (actionTimeMs + deltaMs) % cycleMs
                    }
                }
                prevNanos = nowNanos
            }
        }
    }

    val clampedTimeMs = if (currentAction != null) {
        actionTimeMs.coerceAtMost(currentAction.durationMs)
    } else {
        0L
    }
    val inPause = currentAction != null && isPlaying && !singleStepPlay && actionTimeMs >= currentAction.durationMs

    val frame = buildFrame(
        tab = activeTab,
        actionId = currentAction?.id ?: "",
        timeMs = clampedTimeMs,
        inLoopPause = inPause,
        palette = palette,
        theme = theme,
    )

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(palette.bg)
            .safeDrawingPadding(),
    ) {
        Row(
            modifier = Modifier
                .fillMaxSize()
                .padding(horizontal = 10.dp, vertical = 6.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            // Left Vertical Sidebar: Title + Close + Section Navigation (frees top vertical height for larger APC mockup)
            Column(
                modifier = Modifier
                    .width(114.dp)
                    .fillMaxHeight()
                    .clip(RoundedCornerShape(10.dp))
                    .background(palette.panel)
                    .border(1.dp, palette.line, RoundedCornerShape(10.dp))
                    .padding(horizontal = 7.dp, vertical = 7.dp),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = "GUIDE",
                        color = palette.text,
                        fontSize = 13.sp,
                        fontWeight = FontWeight.Bold,
                        letterSpacing = 0.8.sp,
                        modifier = Modifier.padding(start = 2.dp),
                    )
                    Box(
                        modifier = Modifier
                            .size(24.dp)
                            .clip(CircleShape)
                            .background(palette.panel2)
                            .border(1.dp, palette.line, CircleShape)
                            .clickable(onClick = onDismiss),
                        contentAlignment = Alignment.Center,
                    ) {
                        Text(
                            text = "✕",
                            color = palette.text,
                            fontSize = 11.sp,
                            fontWeight = FontWeight.Bold,
                        )
                    }
                }

                Spacer(modifier = Modifier.height(6.dp))
                HorizontalDivider(color = palette.line, thickness = 1.dp)
                Spacer(modifier = Modifier.height(6.dp))

                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .weight(1f)
                        .verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(5.dp),
                ) {
                    GuideTab.entries.forEach { tab ->
                        val selected = tab == activeTab
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(6.dp))
                                .background(if (selected) accent else palette.bg)
                                .border(
                                    1.dp,
                                    if (selected) accent else palette.line,
                                    RoundedCornerShape(6.dp),
                                )
                                .clickable { selectTab(tab) }
                                .padding(horizontal = 9.dp, vertical = 6.dp),
                        ) {
                            Text(
                                text = tab.title,
                                color = if (selected) palette.bg else palette.dim,
                                fontSize = 11.5.sp,
                                fontWeight = if (selected) FontWeight.Bold else FontWeight.SemiBold,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                }
            }

            // Right Workspace: Large True-to-Hardware APC Mockup + Bottom Horizontal Action Slider
            Column(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxHeight(),
            ) {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .weight(1f)
                        .clip(RoundedCornerShape(10.dp))
                        .background(palette.panel)
                        .border(1.dp, palette.line, RoundedCornerShape(10.dp))
                        .padding(horizontal = 7.dp, vertical = 5.dp),
                ) {
                    Column(modifier = Modifier.fillMaxSize()) {
                        ApcHardwareCanvas(
                            frame = frame,
                            highlightZone = if (activeTab == GuideTab.OVERVIEW) selectedZone else null,
                            palette = palette,
                            accent = accent,
                            modifier = Modifier
                                .fillMaxWidth()
                                .weight(1f)
                                .clickable(
                                    enabled = activeTab != GuideTab.OVERVIEW && actions.isNotEmpty(),
                                    interactionSource = remember { MutableInteractionSource() },
                                    indication = null,
                                ) {
                                    if (!isPlaying || singleStepPlay) {
                                        // Paused (or stepping): play ONE single cycle of the next instruction
                                        val nextIdx = (selectedActionIdx + 1) % actions.size
                                        selectAction(nextIdx, oneShot = true)
                                    } else {
                                        // Actively looping: pause so user can inspect or tap to step one-by-one
                                        isPlaying = false
                                        singleStepPlay = false
                                    }
                                },
                        )

                        Spacer(modifier = Modifier.height(4.dp))

                        // Live caption bar + Step/Loop status + Play/Pause toggle
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(6.dp))
                                .background(palette.bg)
                                .border(1.dp, palette.line, RoundedCornerShape(6.dp))
                                .padding(horizontal = 9.dp, vertical = 4.dp),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text(
                                text = frame.statusCaption,
                                color = palette.text,
                                fontSize = 11.5.sp,
                                fontWeight = FontWeight.SemiBold,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.weight(1f),
                            )

                            if (activeTab != GuideTab.OVERVIEW) {
                                val badgeText = when {
                                    singleStepPlay -> "STEPPING…"
                                    !isPlaying -> "PAUSED · TAP APC FOR NEXT"
                                    inPause -> "NEXT LOOP…"
                                    else -> "LOOPING"
                                }
                                Text(
                                    text = badgeText,
                                    color = if (!isPlaying || inPause) palette.dim else accent,
                                    fontSize = 9.5.sp,
                                    fontWeight = FontWeight.Bold,
                                    letterSpacing = 0.4.sp,
                                    maxLines = 1,
                                )
                                Box(
                                    modifier = Modifier
                                        .clip(RoundedCornerShape(4.dp))
                                        .background(palette.panel2)
                                        .border(1.dp, palette.line, RoundedCornerShape(4.dp))
                                        .clickable {
                                            if (isPlaying) {
                                                isPlaying = false
                                                singleStepPlay = false
                                            } else {
                                                singleStepPlay = false
                                                if (currentAction != null && actionTimeMs >= currentAction.durationMs) {
                                                    actionTimeMs = 0L
                                                }
                                                isPlaying = true
                                            }
                                        }
                                        .padding(horizontal = 7.dp, vertical = 2.dp),
                                ) {
                                    Text(
                                        text = if (isPlaying) "PAUSE ❚❚" else "PLAY ▶",
                                        color = palette.text,
                                        fontSize = 9.5.sp,
                                        fontWeight = FontWeight.Bold,
                                    )
                                }
                            } else {
                                Text(
                                    text = "APC KEY 25 MK2",
                                    color = palette.faint,
                                    fontSize = 10.sp,
                                    fontWeight = FontWeight.Bold,
                                    letterSpacing = 0.5.sp,
                                )
                            }
                        }
                    }
                }

                Spacer(modifier = Modifier.height(6.dp))

                // Bottom Horizontal Slider: Zone Cards (Overview) OR Action Cards
                if (activeTab == GuideTab.OVERVIEW) {
                    OverviewZonesSlider(
                        selectedZone = selectedZone,
                        palette = palette,
                        accent = accent,
                        onSelectZone = { selectedZone = it },
                        onJumpTab = { target -> selectTab(target) },
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(80.dp),
                    )
                } else {
                    ActionCardsSlider(
                        actions = actions,
                        selectedIdx = selectedActionIdx,
                        currentTimeMs = actionTimeMs,
                        cycleMs = cycleMs,
                        palette = palette,
                        accent = accent,
                        onSelectAction = { idx -> selectAction(idx, oneShot = false) },
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(84.dp),
                    )
                }
            }
        }
    }
}

@Composable
private fun OverviewZonesSlider(
    selectedZone: OverviewZone,
    palette: LoomUiPalette,
    accent: Color,
    onSelectZone: (OverviewZone) -> Unit,
    onJumpTab: (GuideTab) -> Unit,
    modifier: Modifier = Modifier,
) {
    Row(
        modifier = modifier.horizontalScroll(rememberScrollState()),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        OverviewZone.entries.forEach { zone ->
            val selected = zone == selectedZone
            Column(
                modifier = Modifier
                    .width(210.dp)
                    .fillMaxHeight()
                    .clip(RoundedCornerShape(8.dp))
                    .background(if (selected) palette.panel2 else palette.panel)
                    .border(
                        1.dp,
                        if (selected) accent else palette.line,
                        RoundedCornerShape(8.dp),
                    )
                    .clickable { onSelectZone(zone) }
                    .padding(horizontal = 10.dp, vertical = 7.dp),
                verticalArrangement = Arrangement.SpaceBetween,
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Text(
                        text = zone.title,
                        color = if (selected) palette.text else palette.dim,
                        fontSize = 12.sp,
                        fontWeight = FontWeight.Bold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f),
                    )
                    if (zone.jumpTo != null && selected) {
                        Spacer(modifier = Modifier.width(6.dp))
                        Box(
                            modifier = Modifier
                                .clip(RoundedCornerShape(4.dp))
                                .background(accent)
                                .clickable { onJumpTab(zone.jumpTo) }
                                .padding(horizontal = 6.dp, vertical = 2.dp),
                        ) {
                            Text(
                                text = "DEMO ▶",
                                color = palette.bg,
                                fontSize = 9.5.sp,
                                fontWeight = FontWeight.Bold,
                            )
                        }
                    }
                }
                Text(
                    text = zone.subtitle,
                    color = if (selected) palette.text.copy(alpha = 0.88f) else palette.dim,
                    fontSize = 10.5.sp,
                    lineHeight = 13.5.sp,
                    maxLines = 3,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}

@Composable
private fun ActionCardsSlider(
    actions: List<GuideActionInfo>,
    selectedIdx: Int,
    currentTimeMs: Long,
    cycleMs: Long,
    palette: LoomUiPalette,
    accent: Color,
    onSelectAction: (Int) -> Unit,
    modifier: Modifier = Modifier,
) {
    Row(
        modifier = modifier.horizontalScroll(rememberScrollState()),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        actions.forEachIndexed { idx, action ->
            val selected = idx == selectedIdx
            val progress = if (selected && cycleMs > 0L) {
                (currentTimeMs.toFloat() / action.durationMs.toFloat()).coerceIn(0f, 1f)
            } else {
                0f
            }

            Column(
                modifier = Modifier
                    .width(236.dp)
                    .fillMaxHeight()
                    .clip(RoundedCornerShape(8.dp))
                    .background(if (selected) palette.panel2 else palette.panel)
                    .border(
                        if (selected) 1.5.dp else 1.dp,
                        if (selected) accent else palette.line,
                        RoundedCornerShape(8.dp),
                    )
                    .clickable { onSelectAction(idx) }
                    .padding(horizontal = 10.dp, vertical = 7.dp),
                verticalArrangement = Arrangement.SpaceBetween,
            ) {
                Column {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        Box(
                            modifier = Modifier
                                .size(17.dp)
                                .clip(CircleShape)
                                .background(if (selected) accent else palette.bg)
                                .border(1.dp, if (selected) accent else palette.line, CircleShape),
                            contentAlignment = Alignment.Center,
                        ) {
                            Text(
                                text = (idx + 1).toString(),
                                color = if (selected) palette.bg else palette.dim,
                                fontSize = 9.5.sp,
                                fontWeight = FontWeight.Bold,
                            )
                        }
                        Text(
                            text = action.title,
                            color = if (selected) palette.text else palette.dim,
                            fontSize = 11.5.sp,
                            fontWeight = FontWeight.Bold,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f),
                        )
                    }

                    Spacer(modifier = Modifier.height(3.dp))
                    Text(
                        text = action.detail,
                        color = if (selected) palette.text.copy(alpha = 0.90f) else palette.dim,
                        fontSize = 10.5.sp,
                        lineHeight = 13.5.sp,
                        maxLines = 3,
                        overflow = TextOverflow.Ellipsis,
                    )
                }

                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(3.dp)
                        .clip(RoundedCornerShape(2.dp))
                        .background(if (selected) palette.bg else Color.Transparent),
                ) {
                    if (selected) {
                        Box(
                            modifier = Modifier
                                .fillMaxWidth(progress)
                                .fillMaxHeight()
                                .clip(RoundedCornerShape(2.dp))
                                .background(accent),
                        )
                    }
                }
            }
        }
    }
}

// =============================================================================
// True-to-Hardware Akai APC Key 25 MK2 Upper Faceplate Metrics & Renderer
// Layout matches the physical hardware exactly (left -> right):
//   [ 8x5 RGB Pads + 8 Bottom Red Soft Buttons ] | [ Soft Keys Strip + Stop All ] | [ 2x4 Knobs / Sustain..Rec / Shift ]
// =============================================================================

private class ApcLayoutMetrics(canvasW: Float, canvasH: Float) {
    // Fill the entire outer container directly (no nested chassis border or side bars)
    private val padX = canvasW * 0.010f
    private val padY = canvasH * 0.024f
    private val innerX = padX
    private val innerY = padY
    private val innerW = (canvasW - padX * 2f).coerceAtLeast(1f)
    private val innerH = (canvasH - padY * 2f).coerceAtLeast(1f)

    // Horizontal zones matching physical APC Key 25 MK2 photo
    private val sectionGap = innerW * 0.024f
    private val gridW = innerW * 0.565f
    private val softW = innerW * 0.072f
    private val rightW = innerW - gridW - softW - sectionGap * 2f

    private val gridX = innerX
    private val softX = gridX + gridW + sectionGap
    private val rightX = softX + softW + sectionGap

    // Vertical division: 5 pad rows + 1 bottom soft-button row (row 5 = index 4, bottom = row 6)
    private val rowGap = innerH * 0.036f
    private val bottomRowH = innerH * 0.135f
    private val padAreaH = innerH - bottomRowH - rowGap * 1.45f
    private val padH = (padAreaH - rowGap * 4f) / 5f
    private val padGapX = gridW * 0.018f
    private val padW = (gridW - padGapX * 7f) / 8f
    private val bottomRowY = innerY + padAreaH + rowGap * 1.45f

    // Right side vertical alignment (matches photo!):
    // - Top 4 pad rows height -> 2 rows x 4 cols of rotary knobs (K1..K4, K5..K8)
    // - Pad row 5 height -> 5 rectangular buttons (Sustain, Oct-, Oct+, Play, Rec)
    // - Bottom row height -> Shift (under Sustain) + Akai APC Key 25 branding on right
    private val knobsTopY = innerY
    private val knobsAreaH = padH * 4f + rowGap * 3f
    private val rightRow5Y = innerY + 4f * (padH + rowGap)

    val padsZoneRect = Rect(gridX - 4f, innerY - 4f, gridX + gridW + 4f, innerY + padAreaH + 4f)
    val bottomZoneRect = Rect(gridX - 4f, bottomRowY - 4f, gridX + gridW + 4f, bottomRowY + bottomRowH + 4f)
    val softKeysZoneRect = Rect(softX - 4f, innerY - 4f, softX + softW + 4f, bottomRowY + bottomRowH + 4f)
    val knobsZoneRect = Rect(rightX - 4f, knobsTopY - 4f, rightX + rightW + 4f, knobsTopY + knobsAreaH + 4f)
    val rightCtrlZoneRect = Rect(rightX - 4f, rightRow5Y - 4f, rightX + rightW + 4f, bottomRowY + bottomRowH + 4f)

    fun padRect(row: Int, col: Int): Rect {
        val x = gridX + col * (padW + padGapX)
        val y = innerY + row * (padH + rowGap)
        return Rect(x, y, x + padW, y + padH)
    }

    fun softKeyRect(row: Int): Rect {
        val y = innerY + row * (padH + rowGap)
        val w = softW * 0.78f
        val x = softX + (softW - w) / 2f
        return Rect(x, y + padH * 0.06f, x + w, y + padH * 0.94f)
    }

    val stopAllRect: Rect
        get() {
            val w = softW * 0.78f
            val x = softX + (softW - w) / 2f
            return Rect(x, bottomRowY, x + w, bottomRowY + bottomRowH)
        }

    fun bottomRect(col: Int): Rect {
        // Centered square-ish red soft button directly under pad column `col`
        val padLeft = gridX + col * (padW + padGapX)
        val bw = min(padW * 0.74f, bottomRowH * 1.15f)
        val x = padLeft + (padW - bw) / 2f
        return Rect(x, bottomRowY, x + bw, bottomRowY + bottomRowH)
    }

    fun knobCenter(idx: Int): Offset {
        val row = idx / 4
        val col = idx % 4
        val cellW = rightW / 4f
        val cellH = knobsAreaH / 2f
        return Offset(
            x = rightX + col * cellW + cellW / 2f,
            y = knobsTopY + row * cellH + cellH * 0.43f,
        )
    }

    val knobRadius: Float
        get() = min(rightW / 4f, knobsAreaH / 2f) * 0.31f

    fun rightCtrlRect(idx: Int): Rect {
        val gap = rightW * 0.032f
        val btnW = (rightW - gap * 4f) / 5f
        return if (idx < 5) {
            // 0=Sustain, 1=Oct-, 2=Oct+, 3=Play, 4=Rec aligned with Pad Row 5
            val x = rightX + idx * (btnW + gap)
            val bh = padH * 0.86f
            val y = rightRow5Y + (padH - bh) / 2f
            Rect(x, y, x + btnW, y + bh)
        } else {
            // 5=Shift directly underneath Sustain, aligned with Stop All / Bottom row
            Rect(rightX, bottomRowY, rightX + btnW, bottomRowY + bottomRowH)
        }
    }

    val brandingRect: Rect
        get() {
            val gap = rightW * 0.032f
            val btnW = (rightW - gap * 4f) / 5f
            return Rect(rightX + btnW + gap * 2f, bottomRowY, rightX + rightW, bottomRowY + bottomRowH)
        }

    fun rectOf(target: ApcTarget): Rect = when (target) {
        is ApcTarget.Pad -> padRect(target.row, target.col)
        is ApcTarget.SoftKey -> softKeyRect(target.row)
        ApcTarget.StopAll -> stopAllRect
        is ApcTarget.Bottom -> bottomRect(target.col)
        is ApcTarget.RightCtrl -> rightCtrlRect(target.idx)
        is ApcTarget.Knob -> {
            val c = knobCenter(target.idx)
            val r = knobRadius
            Rect(c.x - r, c.y - r, c.x + r, c.y + r)
        }
    }

    /**
     * Touch point offset toward the lower-right corner of pads/buttons so the finger capsule
     * never blocks the centered pad/button label text (`S3`, `NEW?`, `DEL?`, `P6`, `BD`, etc.).
     */
    fun touchPointOf(target: ApcTarget): Offset {
        val r = rectOf(target)
        return when (target) {
            is ApcTarget.Knob -> Offset(r.center.x + knobRadius * 0.45f, r.center.y + knobRadius * 0.45f)
            is ApcTarget.Pad -> Offset(r.right - r.width * 0.16f, r.bottom - r.height * 0.14f)
            else -> Offset(r.right - r.width * 0.18f, r.bottom - r.height * 0.18f)
        }
    }
}

@Composable
private fun ApcHardwareCanvas(
    frame: ApcFrameState,
    highlightZone: OverviewZone?,
    palette: LoomUiPalette,
    accent: Color,
    modifier: Modifier = Modifier,
) {
    val textMeasurer = rememberTextMeasurer()

    Canvas(modifier = modifier) {
        val m = ApcLayoutMetrics(size.width, size.height)

        // Optional Overview Zone highlight frame
        if (highlightZone != null) {
            val zoneRect = when (highlightZone) {
                OverviewZone.PADS -> m.padsZoneRect
                OverviewZone.SOFT_KEYS -> m.softKeysZoneRect
                OverviewZone.BOTTOM -> m.bottomZoneRect
                OverviewZone.KNOBS -> m.knobsZoneRect
                OverviewZone.RIGHT_CTRL -> m.rightCtrlZoneRect
            }
            drawRoundRect(
                color = accent.copy(alpha = 0.13f),
                topLeft = zoneRect.topLeft,
                size = zoneRect.size,
                cornerRadius = CornerRadius(7.dp.toPx(), 7.dp.toPx()),
            )
            drawRoundRect(
                color = accent,
                topLeft = zoneRect.topLeft,
                size = zoneRect.size,
                cornerRadius = CornerRadius(7.dp.toPx(), 7.dp.toPx()),
                style = Stroke(width = 1.8.dp.toPx()),
            )
        }

        // 1. 8×5 RGB Pad Matrix (left side)
        for (r in 0 until 5) {
            for (c in 0 until 8) {
                val rect = m.padRect(r, c)
                val vis = frame.pads[r][c]
                drawRoundRect(
                    color = vis.color,
                    topLeft = rect.topLeft,
                    size = rect.size,
                    cornerRadius = CornerRadius(4.dp.toPx(), 4.dp.toPx()),
                )
                if (vis.borderColor != null) {
                    drawRoundRect(
                        color = vis.borderColor,
                        topLeft = rect.topLeft,
                        size = rect.size,
                        cornerRadius = CornerRadius(4.dp.toPx(), 4.dp.toPx()),
                        style = Stroke(width = 1.6.dp.toPx()),
                    )
                }
                if (vis.label.isNotEmpty()) {
                    drawCenteredLabel(
                        textMeasurer = textMeasurer,
                        text = vis.label,
                        rect = rect,
                        color = vis.textColor,
                        fontSizeSp = if (vis.label.length >= 4) 7.6f else 8.8f,
                        weight = FontWeight.Bold,
                    )
                }
            }
        }

        // 2. Bottom Row (8 red-lit soft buttons: ▲ ▼ ◀ ▶ | VOL PAN SND DEV)
        // Subtle "KNOB CTRL" bracket line connecting cols 4..7 just like real hardware
        val volR = m.bottomRect(4)
        val devR = m.bottomRect(7)
        val bracketY = volR.center.y
        drawLine(
            color = palette.faint.copy(alpha = 0.55f),
            start = Offset(volR.right, bracketY),
            end = Offset(devR.left, bracketY),
            strokeWidth = 1.dp.toPx(),
        )
        for (c in 0 until 8) {
            drawSoftButton(
                rect = m.bottomRect(c),
                visual = frame.bottomBtns[c],
                textMeasurer = textMeasurer,
                fontSizeSp = if (c < 4) 9.5f else 6.8f,
                cornerDp = 3f,
            )
        }

        // 3. Center Soft Keys Strip (Clip Stop, Solo, Mute, Rec Arm, Select + Stop All Clips)
        for (r in 0 until 5) {
            drawSoftButton(
                rect = m.softKeyRect(r),
                visual = frame.softKeys[r],
                textMeasurer = textMeasurer,
                fontSizeSp = 6.6f,
                cornerDp = 3f,
            )
        }
        drawSoftButton(
            rect = m.stopAllRect,
            visual = frame.stopAllBtn,
            textMeasurer = textMeasurer,
            fontSizeSp = 6.3f,
            cornerDp = 3f,
        )

        // 4. Right Side Upper: 2×4 Rotary Encoders (K1–K4 top row, K5–K8 bottom row)
        val knobR = m.knobRadius
        for (k in 0 until 8) {
            val center = m.knobCenter(k)
            val isHi = ((frame.knobHighlightMask ushr k) and 1) == 1
            val v = frame.knobValues[k].coerceIn(0f, 1f)

            // Outer knurled encoder body
            drawCircle(
                color = if (isHi) accent.copy(alpha = 0.24f) else Color(0xFF0A0B0E),
                radius = knobR + 2.5.dp.toPx(),
                center = center,
            )
            drawCircle(
                color = Color(0xFF1F222A),
                radius = knobR,
                center = center,
            )
            drawCircle(
                color = if (isHi) Color.White else if (frame.shiftKnobsActive) accent.copy(alpha = 0.7f) else palette.line,
                radius = knobR,
                center = center,
                style = Stroke(width = if (isHi) 1.7.dp.toPx() else 1.1.dp.toPx()),
            )

            // Inner metallic cap
            drawCircle(
                color = Color(0xFF15171D),
                radius = knobR * 0.62f,
                center = center,
            )

            // Sweep arc
            val startDeg = 135f
            val sweepDeg = 270f * v
            drawArc(
                color = if (isHi) Color.White else accent,
                startAngle = startDeg,
                sweepAngle = sweepDeg,
                useCenter = false,
                topLeft = Offset(center.x - knobR * 0.80f, center.y - knobR * 0.80f),
                size = Size(knobR * 1.60f, knobR * 1.60f),
                style = Stroke(width = 2.dp.toPx(), cap = StrokeCap.Round),
            )

            // Pointer line
            val rad = ((startDeg + sweepDeg) * PI / 180.0)
            drawLine(
                color = Color.White,
                start = center,
                end = Offset(
                    center.x + (cos(rad) * knobR * 0.72f).toFloat(),
                    center.y + (sin(rad) * knobR * 0.72f).toFloat(),
                ),
                strokeWidth = 1.6.dp.toPx(),
                cap = StrokeCap.Round,
            )

            // Knob label underneath
            val lblRect = Rect(
                left = center.x - knobR * 1.55f,
                top = center.y + knobR + 1.5.dp.toPx(),
                right = center.x + knobR * 1.55f,
                bottom = center.y + knobR + 12.dp.toPx(),
            )
            drawCenteredLabel(
                textMeasurer = textMeasurer,
                text = frame.knobLabels[k],
                rect = lblRect,
                color = if (isHi) Color.White else if (frame.shiftKnobsActive) accent else palette.dim,
                fontSizeSp = 7.0f,
                weight = if (isHi || frame.shiftKnobsActive) FontWeight.Bold else FontWeight.SemiBold,
            )
        }

        // 5. Right Side Lower: Row 5 (Sustain, Oct-, Oct+, Play/Pause, Rec) + Row 6 (Shift + Branding)
        for (i in 0 until 6) {
            val rect = m.rightCtrlRect(i)
            val vis = frame.rightCtrlBtns[i]
            when (i) {
                3 -> drawPlayPauseButton(rect = rect, visual = vis, cornerDp = 3.5f)
                4 -> drawRecordButton(rect = rect, visual = vis, cornerDp = 3.5f)
                else -> drawSoftButton(
                    rect = rect,
                    visual = vis,
                    textMeasurer = textMeasurer,
                    fontSizeSp = 6.8f,
                    cornerDp = 3.5f,
                )
            }
        }
        drawCenteredLabel(
            textMeasurer = textMeasurer,
            text = "AKAI  APC KEY 25",
            rect = m.brandingRect,
            color = palette.faint.copy(alpha = 0.65f),
            fontSizeSp = 8.2f,
            weight = FontWeight.Bold,
        )

        // 6. Secondary Hold Finger Anchor (for 2-finger combos: Hold Solo, Hold Mute, Hold Shift, Hold BD, Hold P1)
        val anchor = frame.holdAnchor
        if (anchor != null) {
            val anchorPos = m.touchPointOf(anchor.target)
            drawFingerCapsule(
                contactPos = anchorPos,
                isDown = true,
                accent = accent,
                palette = palette,
                textMeasurer = textMeasurer,
                badge = anchor.label,
                badgeColor = accent,
                alpha = 0.96f,
            )
        }

        // 7. Primary Animated Finger Cursor (Non-obscuring translucent hover vs solid white+black-outline press)
        val fingerBuilder = frame.primaryFinger
        if (fingerBuilder != null) {
            val pose = fingerBuilder(m)
            drawAnimatedFinger(
                pose = pose,
                palette = palette,
                accent = accent,
                textMeasurer = textMeasurer,
            )
        }
    }
}

private fun DrawScope.drawSoftButtonChrome(
    rect: Rect,
    visual: ButtonVisual,
    cornerDp: Float,
) {
    val rad = CornerRadius(cornerDp.dp.toPx(), cornerDp.dp.toPx())
    visual.activeGlow?.let { glow ->
        drawRoundRect(
            color = glow.copy(alpha = 0.25f),
            topLeft = Offset(rect.left - 2.dp.toPx(), rect.top - 2.dp.toPx()),
            size = Size(rect.width + 4.dp.toPx(), rect.height + 4.dp.toPx()),
            cornerRadius = CornerRadius((cornerDp + 2f).dp.toPx(), (cornerDp + 2f).dp.toPx()),
        )
    }
    drawRoundRect(
        color = visual.bg,
        topLeft = rect.topLeft,
        size = rect.size,
        cornerRadius = rad,
    )
    drawRoundRect(
        color = visual.border,
        topLeft = rect.topLeft,
        size = rect.size,
        cornerRadius = rad,
        style = Stroke(width = 1.dp.toPx()),
    )
}

private fun DrawScope.drawSoftButton(
    rect: Rect,
    visual: ButtonVisual,
    textMeasurer: TextMeasurer,
    fontSizeSp: Float,
    cornerDp: Float,
) {
    drawSoftButtonChrome(rect = rect, visual = visual, cornerDp = cornerDp)
    drawCenteredLabel(
        textMeasurer = textMeasurer,
        text = visual.label,
        rect = rect,
        color = visual.fg,
        fontSizeSp = fontSizeSp,
        weight = FontWeight.Bold,
    )
}

/** Crisp balanced Play/Pause vector icon (proportionate to the Record button circle). */
private fun DrawScope.drawPlayPauseButton(
    rect: Rect,
    visual: ButtonVisual,
    cornerDp: Float,
) {
    drawSoftButtonChrome(rect = rect, visual = visual, cornerDp = cornerDp)
    val iconH = min(rect.height * 0.36f, rect.width * 0.26f)
    val triW = iconH * 0.82f
    val barW = iconH * 0.24f
    val barGap = iconH * 0.22f
    val midGap = iconH * 0.38f
    val totalW = triW + midGap + barW * 2f + barGap
    val startX = rect.center.x - totalW / 2f
    val topY = rect.center.y - iconH / 2f
    val botY = rect.center.y + iconH / 2f

    val triPath = Path().apply {
        moveTo(startX, topY)
        lineTo(startX + triW, rect.center.y)
        lineTo(startX, botY)
        close()
    }
    drawPath(path = triPath, color = visual.fg)

    val bar1X = startX + triW + midGap
    val bar2X = bar1X + barW + barGap
    val barCorner = CornerRadius(barW * 0.35f, barW * 0.35f)
    drawRoundRect(
        color = visual.fg,
        topLeft = Offset(bar1X, topY),
        size = Size(barW, iconH),
        cornerRadius = barCorner,
    )
    drawRoundRect(
        color = visual.fg,
        topLeft = Offset(bar2X, topY),
        size = Size(barW, iconH),
        cornerRadius = barCorner,
    )
}

/** Crisp, clearly visible Record button filled circle (optically matched to Play/Pause height). */
private fun DrawScope.drawRecordButton(
    rect: Rect,
    visual: ButtonVisual,
    cornerDp: Float,
) {
    drawSoftButtonChrome(rect = rect, visual = visual, cornerDp = cornerDp)
    val radius = min(rect.height, rect.width) * 0.24f
    drawCircle(
        color = visual.fg,
        radius = radius,
        center = rect.center,
    )
}

private fun DrawScope.drawAnimatedFinger(
    pose: FingerPose,
    palette: LoomUiPalette,
    accent: Color,
    textMeasurer: TextMeasurer,
) {
    val contact = Offset(pose.x, pose.y)

    // Expanding subtle tap ripple around contact point
    if (pose.phase == FingerPhase.PRESS && pose.tapPulse > 0f) {
        val rippleR = (7f + pose.tapPulse * 15f).dp.toPx()
        val alpha = (1f - pose.tapPulse).coerceIn(0f, 1f) * 0.72f * pose.alpha
        drawCircle(
            color = Color.White.copy(alpha = alpha),
            radius = rippleR,
            center = contact,
            style = Stroke(width = 1.8.dp.toPx()),
        )
    }

    // 3-Second Delete Hold Countdown Ring (drawn cleanly around target perimeter so pad text stays legible!)
    if (pose.phase == FingerPhase.HOLD_TIMER && pose.holdTickIndex in 1..3) {
        val ringCenter = pose.holdTargetRect?.center ?: contact
        val ringR = if (pose.holdTargetRect != null) {
            min(pose.holdTargetRect.width, pose.holdTargetRect.height) * 0.62f
        } else {
            16.dp.toPx()
        }
        val sweepColor = when (pose.holdTickIndex) {
            1 -> Color(0xFFFFD166)
            2 -> Color(0xFFFF8833)
            else -> palette.rec
        }
        drawCircle(
            color = palette.bg.copy(alpha = 0.78f),
            radius = ringR,
            center = ringCenter,
            style = Stroke(width = 4.5.dp.toPx()),
        )
        drawArc(
            color = sweepColor,
            startAngle = -90f,
            sweepAngle = 360f * pose.holdTickFraction,
            useCenter = false,
            topLeft = Offset(ringCenter.x - ringR, ringCenter.y - ringR),
            size = Size(ringR * 2f, ringR * 2f),
            style = Stroke(width = 3.2.dp.toPx(), cap = StrokeCap.Round),
        )

        val badgeW = 48.dp.toPx()
        val badgeH = 14.dp.toPx()
        val aboveTop = ringCenter.y - ringR - badgeH - 3.dp.toPx()
        val badgeTop = if (aboveTop >= 3.dp.toPx()) aboveTop else ringCenter.y + ringR + 3.dp.toPx()
        val badgeLeft = (ringCenter.x - badgeW / 2f).coerceIn(3.dp.toPx(), size.width - badgeW - 3.dp.toPx())
        val badgeRect = Rect(badgeLeft, badgeTop, badgeLeft + badgeW, badgeTop + badgeH)
        drawRoundRect(
            color = palette.bg.copy(alpha = 0.94f),
            topLeft = badgeRect.topLeft,
            size = badgeRect.size,
            cornerRadius = CornerRadius(4.dp.toPx(), 4.dp.toPx()),
        )
        drawRoundRect(
            color = sweepColor,
            topLeft = badgeRect.topLeft,
            size = badgeRect.size,
            cornerRadius = CornerRadius(4.dp.toPx(), 4.dp.toPx()),
            style = Stroke(width = 1.2.dp.toPx()),
        )
        drawCenteredLabel(
            textMeasurer = textMeasurer,
            text = "HOLD ${pose.holdTickIndex}s",
            rect = badgeRect,
            color = sweepColor,
            fontSizeSp = 8.2f,
            weight = FontWeight.Bold,
        )
    }

    drawFingerCapsule(
        contactPos = contact,
        isDown = pose.phase != FingerPhase.HOVER,
        accent = accent,
        palette = palette,
        textMeasurer = textMeasurer,
        badge = if (pose.phase == FingerPhase.HOLD_TIMER) null else pose.badge,
        badgeColor = if (pose.phase == FingerPhase.HOLD_TIMER) palette.rec else accent,
        alpha = pose.alpha,
    )
}

/**
 * Tactile fingertip capsule angled downward-right from [contactPos] so the pad/button's
 * centered label text is never obscured:
 * - Hovering: translucent fill + crisp white outline + delicate nail arc (lifted slightly).
 * - Pressing / Holding: solid white fill + bold black outline + dark nail arc (seated on target).
 */
private fun DrawScope.drawFingerCapsule(
    contactPos: Offset,
    isDown: Boolean,
    accent: Color,
    palette: LoomUiPalette,
    textMeasurer: TextMeasurer,
    badge: String?,
    badgeColor: Color,
    alpha: Float,
) {
    val lift = if (isDown) Offset.Zero else Offset(3.5.dp.toPx(), -5.5.dp.toPx())
    val tipPos = contactPos + lift

    // Subtle target contact dot/ring at the actual corner being aimed at
    if (!isDown) {
        drawCircle(
            color = Color.White.copy(alpha = 0.78f * alpha),
            radius = 2.6.dp.toPx(),
            center = contactPos,
            style = Stroke(width = 1.2.dp.toPx()),
        )
    } else {
        drawCircle(
            color = accent.copy(alpha = 0.45f * alpha),
            radius = 5.5.dp.toPx(),
            center = contactPos,
        )
    }

    val capW = if (isDown) 11.5.dp.toPx() else 12.2.dp.toPx()
    val capH = if (isDown) 21.dp.toPx() else 22.dp.toPx()
    val capR = capW / 2f

    // Rotate capsule -30° around tipPos so fingertip sits cleanly at tipPos and extends down-right
    rotate(degrees = -30f, pivot = tipPos) {
        val topLeft = Offset(tipPos.x - capW / 2f, tipPos.y - capR * 0.55f)
        val capSize = Size(capW, capH)
        val corner = CornerRadius(capR, capR)

        // Soft cast shadow under finger
        drawRoundRect(
            color = Color.Black.copy(alpha = (if (isDown) 0.48f else 0.28f) * alpha),
            topLeft = topLeft + Offset(1.5.dp.toPx(), 2.2.dp.toPx()),
            size = capSize,
            cornerRadius = corner,
        )

        if (isDown) {
            // PRESSING / HOLDING: solid white fill + crisp black outline
            drawRoundRect(
                color = Color.White.copy(alpha = alpha),
                topLeft = topLeft,
                size = capSize,
                cornerRadius = corner,
            )
            drawRoundRect(
                color = Color(0xFF0A0A0E).copy(alpha = alpha),
                topLeft = topLeft,
                size = capSize,
                cornerRadius = corner,
                style = Stroke(width = 1.9.dp.toPx()),
            )
            // Fingernail highlight detail (dark subtle outline at fingertip)
            val nailW = capW * 0.56f
            val nailH = capW * 0.50f
            drawRoundRect(
                color = Color(0xFF14161D).copy(alpha = 0.35f * alpha),
                topLeft = Offset(tipPos.x - nailW / 2f, topLeft.y + 2.4.dp.toPx()),
                size = Size(nailW, nailH),
                cornerRadius = CornerRadius(nailW / 2f, nailW / 2f),
                style = Stroke(width = 1.1.dp.toPx()),
            )
        } else {
            // HOVERING: translucent glass capsule + crisp white outline (keeps underlying text legible!)
            drawRoundRect(
                color = Color.White.copy(alpha = 0.16f * alpha),
                topLeft = topLeft,
                size = capSize,
                cornerRadius = corner,
            )
            drawRoundRect(
                color = Color.White.copy(alpha = 0.92f * alpha),
                topLeft = topLeft,
                size = capSize,
                cornerRadius = corner,
                style = Stroke(width = 1.5.dp.toPx()),
            )
            val nailW = capW * 0.52f
            val nailH = capW * 0.44f
            drawRoundRect(
                color = Color.White.copy(alpha = 0.55f * alpha),
                topLeft = Offset(tipPos.x - nailW / 2f, topLeft.y + 2.6.dp.toPx()),
                size = Size(nailW, nailH),
                cornerRadius = CornerRadius(nailW / 2f, nailW / 2f),
                style = Stroke(width = 1.0.dp.toPx()),
            )
        }
    }

    // Optional compact tag positioned clearly beside the finger stem without covering the pad label
    if (!badge.isNullOrEmpty()) {
        val bw = (badge.length * 5.6f + 10f).dp.toPx()
        val bh = 13.5.dp.toPx()
        val preferBelow = tipPos.y + 17.dp.toPx()
        val top = if (preferBelow + bh <= size.height - 3.dp.toPx()) {
            preferBelow
        } else {
            (tipPos.y - bh - 12.dp.toPx()).coerceAtLeast(3.dp.toPx())
        }
        val left = (tipPos.x + 6.dp.toPx()).coerceIn(3.dp.toPx(), size.width - bw - 3.dp.toPx())
        val rect = Rect(left, top, left + bw, top + bh)
        drawRoundRect(
            color = palette.bg.copy(alpha = 0.93f * alpha),
            topLeft = rect.topLeft,
            size = rect.size,
            cornerRadius = CornerRadius(4.dp.toPx(), 4.dp.toPx()),
        )
        drawRoundRect(
            color = badgeColor.copy(alpha = alpha),
            topLeft = rect.topLeft,
            size = rect.size,
            cornerRadius = CornerRadius(4.dp.toPx(), 4.dp.toPx()),
            style = Stroke(width = 1.dp.toPx()),
        )
        drawCenteredLabel(
            textMeasurer = textMeasurer,
            text = badge,
            rect = rect,
            color = Color.White.copy(alpha = alpha),
            fontSizeSp = 7.6f,
            weight = FontWeight.Bold,
        )
    }
}

private fun DrawScope.drawCenteredLabel(
    textMeasurer: TextMeasurer,
    text: String,
    rect: Rect,
    color: Color,
    fontSizeSp: Float,
    weight: FontWeight,
) {
    val result = textMeasurer.measure(
        text = text,
        style = TextStyle(
            fontFamily = LoomFontFamily,
            fontWeight = weight,
            fontSize = fontSizeSp.sp,
            color = color,
        ),
        maxLines = 1,
    )
    val x = rect.center.x - result.size.width / 2f
    val y = rect.center.y - result.size.height / 2f
    drawText(result, topLeft = Offset(x, y))
}

// =============================================================================
// Independent Single-Action Storyboards (Zero MIDI Numbers!)
// =============================================================================

private fun actionsFor(tab: GuideTab): List<GuideActionInfo> = when (tab) {
    GuideTab.OVERVIEW -> emptyList()

    GuideTab.SCENES -> listOf(
        GuideActionInfo(
            id = "sc_cue",
            title = "Cue Existing Scene",
            detail = "Tap any dim filled scene pad on Rows 1–2. It blinks white while cued, then turns bright white when active.",
            durationMs = 3_400L,
        ),
        GuideActionInfo(
            id = "sc_create",
            title = "Create Scene (Green)",
            detail = "Tap an empty dark pad — it arms solid GREEN. Tap it a second time to create and switch to the new scene.",
            durationMs = 4_200L,
        ),
        GuideActionInfo(
            id = "sc_delete",
            title = "Delete Scene (3s Hold)",
            detail = "Hold a filled scene pad for 3 seconds until it turns solid RED. Lift safely, then tap once more to delete.",
            durationMs = 6_400L,
        ),
        GuideActionInfo(
            id = "sc_page",
            title = "Pages (◀/▶) & Home",
            detail = "Tap blinking ▶ on the bottom row for Scenes 17–32, or tap Clip Stop again to return to Home 4-row meters.",
            durationMs = 4_400L,
        ),
    )

    GuideTab.PATTERNS -> listOf(
        GuideActionInfo(
            id = "pat_cue",
            title = "Open & Cue Pattern",
            detail = "Tap Select on the Soft Keys strip. Rows 1–3 clear cleanly and Row 4 lights Patterns 1–8 in track color — tap to cue.",
            durationMs = 4_800L,
        ),
        GuideActionInfo(
            id = "pat_clone",
            title = "Clone Pattern (Hold + Tap)",
            detail = "Hold an existing filled pattern pad on Row 4 and tap any empty slot — copies all notes & automation straight over.",
            durationMs = 4_200L,
        ),
        GuideActionInfo(
            id = "pat_create",
            title = "Create Pattern (Green)",
            detail = "Tap an empty slot on Row 4 to arm solid GREEN, then tap it again to create and switch to the new pattern.",
            durationMs = 4_000L,
        ),
        GuideActionInfo(
            id = "pat_delete",
            title = "Delete Pattern (3s Hold)",
            detail = "Hold a filled pattern pad for 3 seconds until solid RED arms. Release, then tap once more to clear it.",
            durationMs = 6_200L,
        ),
    )

    GuideTab.SEQUENCER -> listOf(
        GuideActionInfo(
            id = "seq_open",
            title = "Open Sequencer & Toggle Steps",
            detail = "Tap Stop All to jump FM-1 to Steps and light the 16-step grid on Rows 3–4 (works on T1–T8, COND & THROW). Play keys to remember notes, then tap pads to add or remove steps.",
            durationMs = 5_000L,
        ),
        GuideActionInfo(
            id = "seq_length",
            title = "Step Length (Hold + Tap)",
            detail = "Hold a step pad and tap a later step to set its length — sustained steps light in dimmer track color just like FM-1's length bar.",
            durationMs = 4_600L,
        ),
        GuideActionInfo(
            id = "seq_knobs",
            title = "Hold Step → Knobs & Move (◀/▶)",
            detail = "Hold any step pad to edit VELOCITY, LENGTH & CHANCE on K5–K8 (tap Shift for NUDGE), or tap ◀/▶ to slide the step across beats & pages.",
            durationMs = 4_600L,
        ),
        GuideActionInfo(
            id = "seq_page",
            title = "16-Step Pages (◀/▶) & Exit",
            detail = "When a pattern exceeds 16 steps, blinking ◀/▶ flip 16-step pages in sync with FM-1. Tap Stop All again (or Device for Edit) to exit.",
            durationMs = 4_400L,
        ),
    )

    GuideTab.DRUMS -> listOf(
        GuideActionInfo(
            id = "drm_open",
            title = "Toggle Drum Pads",
            detail = "Short-tap Solo on the Soft Keys strip to show 11 kit sounds on Rows 1–2. Short-tap Solo again for Home 4-row meters.",
            durationMs = 3_600L,
        ),
        GuideActionInfo(
            id = "drm_steps",
            title = "Hold Drum + Toggle Steps",
            detail = "Hold any drum pad (e.g. BD Kick) to open its 16-step grid on Rows 3–4, then tap steps to add or remove hits.",
            durationMs = 5_800L,
        ),
        GuideActionInfo(
            id = "drm_playhead",
            title = "All-Drums Playhead & Exit",
            detail = "Release the drum pad to watch all hits blended by color with a live playhead. Tap any Row 5 Track pad to exit.",
            durationMs = 4_600L,
        ),
    )

    GuideTab.SOLO_MUTE -> listOf(
        GuideActionInfo(
            id = "sm_solo",
            title = "Hold Solo + Switch Track",
            detail = "Hold Solo and tap any Row 5 Track pad — all other 7 tracks mute red immediately. Tap another track to switch solo.",
            durationMs = 5_200L,
        ),
        GuideActionInfo(
            id = "sm_mute",
            title = "Unmute After Solo",
            detail = "Solo uses LOOM-8's built-in mute: hold Mute + tap any red track to bring it back in, or Solo the active track again for all.",
            durationMs = 5_400L,
        ),
        GuideActionInfo(
            id = "sm_home4",
            title = "Home 4-Row Meters",
            detail = "Toggle Scenes/Drums off (Clip Stop) to expand live raw level meters and red mute columns across all 4 rows.",
            durationMs = 4_000L,
        ),
    )

    GuideTab.KNOBS -> listOf(
        GuideActionInfo(
            id = "kn_direct",
            title = "Direct Knobs (K1–K8)",
            detail = "K1–K4 adjust FX Sends (FX I, FX II, Pan, Level). K5–K8 mirror your current FM-1 page — tweaked knobs glow white on screen.",
            durationMs = 4_400L,
        ),
        GuideActionInfo(
            id = "kn_shift",
            title = "Tap Shift → Views · Hold → LFO/Filter",
            detail = "Quick-tap Shift below Sustain to cycle FM-1 pages (like Select). Hold Shift to switch K1–K4 to LFO and K5–K8 to Filter.",
            durationMs = 4_800L,
        ),
        GuideActionInfo(
            id = "kn_arrows",
            title = "Presets (▲/▼), Engine (Shift+▲/▼) & ◀/▶",
            detail = "Tap ▲/▼ to step presets or kits; hold Shift + ▲/▼ to step engines. ◀/▶ slide a held Sequencer step or paginate multi-page Scenes & Sequencers.",
            durationMs = 4_600L,
        ),
        GuideActionInfo(
            id = "kn_shortcuts",
            title = "Arp (Pan), Global (Send), Edit (Dev) & Aux",
            detail = "Bottom row under T6–T8: Pan → Arp/Players, Send → Global, Device → Edit. Use the COND/THROW/WEAVE/MOD row under T8 in the app to jump to aux tracks (keys play Conductor natively on COND).",
            durationMs = 4_400L,
        ),
    )

    GuideTab.TRANSPORT -> listOf(
        GuideActionInfo(
            id = "tr_playrec",
            title = "Play ▶/❚❚ & Tap Rec ●",
            detail = "Tap ▶/❚❚ below the knobs to start playback, or quick-tap ● (fires on release) to record & play immediately in tempo unison.",
            durationMs = 4_800L,
        ),
        GuideActionInfo(
            id = "tr_rec_hold",
            title = "Hold Rec / Rec Arm → Settings",
            detail = "Hold ● or Rec Arm to mirror FM-1's Record Settings (CLICK, COUNT, QUANT, MODE) onto K5–K8 — tweak freely and release without recording.",
            durationMs = 4_600L,
        ),
        GuideActionInfo(
            id = "tr_sustain",
            title = "1-Click Latching Sustain",
            detail = "Tap Sustain under K5 to arm it, then play keys — Sustain latches ON holding your chord hands-free until tapped again.",
            durationMs = 4_400L,
        ),
        GuideActionInfo(
            id = "tr_vel",
            title = "Fixed Velocity (Volume)",
            detail = "Tap Volume on the bottom row right of ▶ to disable key velocity and send every key at FM-1's full built-in velocity.",
            durationMs = 3_800L,
        ),
        GuideActionInfo(
            id = "tr_stop",
            title = "Stop All → Sequencer & Shift Panic",
            detail = "Tap Stop All anytime (even while playing) to open or close the 16-step Sequencer on Rows 3–4. Shift + Stop All = Panic.",
            durationMs = 4_400L,
        ),
    )
}

private fun buildFrame(
    tab: GuideTab,
    actionId: String,
    timeMs: Long,
    inLoopPause: Boolean,
    palette: LoomUiPalette,
    theme: LcpConstants.FmThemePalette,
): ApcFrameState {
    val offPad = Color(0xFF1D1F27)
    val dimWhite = Color(0xFF6B7080)
    val brightWhite = Color(0xFFF6F7FB)
    val dimRed = Color(0xFF9E2626)
    val greenConfirm = Color(0xFF2ED573)
    val redConfirm = Color(0xFFFF3B30)
    val redBtnDim = Color(0xFF3A1E22)
    val redBtnLit = Color(0xFFE04848)
    val inks = theme.ink.map { it.toComposeColor() }

    val pads = Array(5) { Array(8) { PadVisual(offPad) } }

    val softLabels = listOf("CLIP", "SOLO", "MUTE", "REC", "SEL")
    val softBg = MutableList(5) { Color(0xFF23252E) }
    val softFg = MutableList(5) { palette.dim }
    val softGlow = MutableList<Color?>(5) { null }

    var stopAllBg = Color(0xFF23252E)
    var stopAllFg = palette.dim
    var stopAllGlow: Color? = null

    val bottomLabels = listOf("▲", "▼", "◀", "▶", "VOL", "PAN", "SND", "DEV")
    val bottomBg = MutableList(8) { redBtnDim }
    val bottomFg = MutableList(8) { Color(0xFFD6A4A8) }
    val bottomGlow = MutableList<Color?>(8) { null }

    // Real right-side layout below K5..K8: Sustain, Oct-, Oct+, Play, Rec, and Shift below Sustain
    val rightLabels = listOf("SUS", "OCT-", "OCT+", "▶/❚❚", "●", "SHIFT")
    val rightBg = MutableList(6) { Color(0xFF282B34) }
    val rightFg = MutableList(6) { palette.dim }
    val rightGlow = MutableList<Color?>(6) { null }

    val knobValues = MutableList(8) { i -> 0.25f + (i % 4) * 0.18f }
    var knobLabels = listOf("K1 FX1", "K2 FX2", "K3 PAN", "K4 LVL", "K5 A", "K6 D", "K7 S", "K8 R")
    var knobHighlightMask = 0
    var shiftKnobsActive = false
    var primaryFinger: ((ApcLayoutMetrics) -> FingerPose)? = null
    var holdAnchor: HoldAnchor? = null
    var caption = ""

    val fingerAlpha = if (inLoopPause) 0.45f else 1f

    fun fillTracksAnd2RowMeters(
        selectedTrackCol: Int = 1,
        mutedCols: Set<Int> = emptySet(),
        showMeters: Boolean = true,
    ) {
        for (c in 0 until 8) {
            val isMuted = mutedCols.contains(c)
            val isSel = c == selectedTrackCol
            pads[4][c] = PadVisual(
                color = if (isMuted) inks[c].copy(alpha = 0.24f) else if (isSel) inks[c] else inks[c].copy(alpha = 0.55f),
                label = "T${c + 1}",
                borderColor = if (isSel) brightWhite else null,
                textColor = if (isSel && !isMuted) palette.bg else Color(0xFF0A0A0D),
            )
            if (showMeters) {
                if (isMuted) {
                    pads[2][c] = PadVisual(dimRed)
                    pads[3][c] = PadVisual(dimRed)
                } else {
                    val lvl = ((sin(timeMs / 210.0 + c * 1.15) * 0.5 + 0.5)).toFloat()
                    pads[3][c] = PadVisual(if (lvl > 0.30f) inks[c].copy(alpha = 0.85f) else offPad)
                    pads[2][c] = PadVisual(if (lvl > 0.72f) inks[c] else offPad)
                }
            }
        }
    }

    fun fillTracksAnd4RowMeters(
        selectedTrackCol: Int = 1,
        mutedCols: Set<Int> = emptySet(),
    ) {
        for (c in 0 until 8) {
            val isMuted = mutedCols.contains(c)
            val isSel = c == selectedTrackCol
            pads[4][c] = PadVisual(
                color = if (isMuted) inks[c].copy(alpha = 0.24f) else if (isSel) inks[c] else inks[c].copy(alpha = 0.55f),
                label = "T${c + 1}",
                borderColor = if (isSel) brightWhite else null,
                textColor = if (isSel && !isMuted) palette.bg else Color(0xFF0A0A0D),
            )
            if (isMuted) {
                for (r in 0 until 4) pads[r][c] = PadVisual(dimRed)
            } else {
                val lvl = ((sin(timeMs / 190.0 + c * 1.1) * 0.5 + 0.5)).toFloat()
                pads[3][c] = PadVisual(if (lvl > 0.16f) inks[c].copy(alpha = 0.75f) else offPad)
                pads[2][c] = PadVisual(if (lvl > 0.42f) inks[c].copy(alpha = 0.88f) else offPad)
                pads[1][c] = PadVisual(if (lvl > 0.68f) inks[c] else offPad)
                pads[0][c] = PadVisual(if (lvl > 0.86f) inks[c] else offPad)
            }
        }
    }

    fun fillScenes(activeIdx: Int, filled: Set<Int>, cuedIdx: Int? = null, page2: Boolean = false) {
        val base = if (page2) 16 else 0
        val blinkOn = ((timeMs / 240L) % 2L) == 0L
        for (i in 0 until 16) {
            val r = i / 8
            val c = i % 8
            val sNum = base + i + 1
            val isActive = sNum == activeIdx
            val isCued = cuedIdx == sNum
            val isFilled = filled.contains(sNum)
            pads[r][c] = when {
                isCued -> PadVisual(
                    color = if (blinkOn) brightWhite else dimWhite,
                    label = "S$sNum",
                    borderColor = brightWhite,
                    textColor = if (blinkOn) palette.bg else brightWhite,
                )
                isActive -> PadVisual(brightWhite, "S$sNum", brightWhite, palette.bg)
                isFilled -> PadVisual(dimWhite, "S$sNum", null, palette.text)
                else -> PadVisual(offPad)
            }
        }
    }

    val drumColors = listOf(
        Color(0xFFFF7A2F), Color(0xFF4CC9F0), Color(0xFFF72585), Color(0xFFFFD166),
        Color(0xFF06D6A0), Color(0xFF9B5DE5), Color(0xFFFF9F1C), Color(0xFF4EA8DE),
        Color(0xFFE76F51), Color(0xFF80ED99), Color(0xFFC77DFF),
    )
    val drumNames = listOf("BD", "SD", "CP", "CH", "OH", "LT", "MT", "HT", "RS", "CB", "CY")

    fun drawDrumPads(heldIdx: Int? = null) {
        for (i in 0 until 11) {
            val r = i / 6
            val c = i % 6
            val isHeld = heldIdx == i
            pads[r][c] = PadVisual(
                color = if (isHeld) brightWhite else drumColors[i].copy(alpha = 0.78f),
                label = drumNames[i],
                borderColor = if (isHeld) brightWhite else null,
                textColor = if (isHeld) palette.bg else Color(0xFF0B0B10),
            )
        }
    }

    fun drawPatRow(
        trkCol: Int = 1,
        activePat: Int,
        filledPats: Set<Int>,
        cuedPat: Int? = null,
        greenIdx: Int? = null,
        redIdx: Int? = null,
        cloneHighlightSrc: Int? = null,
        cloneHighlightDst: Int? = null,
    ) {
        val trkInk = inks[trkCol]
        val blinkOn = ((timeMs / 240L) % 2L) == 0L
        for (c in 0 until 8) pads[2][c] = PadVisual(offPad)
        for (c in 0 until 8) {
            val pNum = c + 1
            pads[3][c] = when {
                greenIdx == pNum -> PadVisual(greenConfirm, "NEW?", brightWhite, palette.bg)
                redIdx == pNum -> PadVisual(redConfirm, "DEL?", brightWhite, Color.White)
                cloneHighlightDst == pNum -> PadVisual(trkInk, "P$pNum", brightWhite, palette.bg)
                cuedPat == pNum -> PadVisual(
                    if (blinkOn) trkInk else trkInk.copy(alpha = 0.35f),
                    "P$pNum",
                    brightWhite,
                    if (blinkOn) palette.bg else palette.text,
                )
                activePat == pNum -> PadVisual(trkInk, "P$pNum", brightWhite, palette.bg)
                filledPats.contains(pNum) -> PadVisual(
                    trkInk.copy(alpha = if (cloneHighlightSrc == pNum) 0.85f else 0.38f),
                    "P$pNum",
                    if (cloneHighlightSrc == pNum) brightWhite else null,
                    if (cloneHighlightSrc == pNum) palette.bg else palette.text,
                )
                else -> PadVisual(offPad)
            }
        }
    }

    val arrowBlinkOn = ((timeMs / 320L) % 2L) == 0L

    when (tab) {
        GuideTab.OVERVIEW -> {
            fillTracksAnd2RowMeters(selectedTrackCol = 1)
            fillScenes(activeIdx = 1, filled = setOf(1, 2, 3, 4, 9, 10))
            softBg[0] = brightWhite; softFg[0] = palette.bg; softGlow[0] = brightWhite
            bottomBg[3] = redBtnLit; bottomFg[3] = brightWhite
            caption = "Tap any card below to highlight that zone · tap DEMO ▶ for looping animations"
        }

        GuideTab.SCENES -> when (actionId) {
            "sc_cue" -> {
                fillTracksAnd2RowMeters(selectedTrackCol = 1)
                softBg[0] = brightWhite; softFg[0] = palette.bg; softGlow[0] = brightWhite
                val tapped = timeMs >= 1_200L
                val landed = timeMs >= 2_550L
                fillScenes(
                    activeIdx = if (landed) 3 else 1,
                    filled = setOf(1, 2, 3, 4),
                    cuedIdx = if (tapped && !landed) 3 else null,
                )
                primaryFinger = { m ->
                    val pStart = m.touchPointOf(ApcTarget.Pad(0, 0))
                    val p3 = m.touchPointOf(ApcTarget.Pad(0, 2))
                    when {
                        timeMs < 950L -> {
                            val t = easeInOut(timeMs / 950f)
                            FingerPose(lerp(pStart.x, p3.x, t), lerp(pStart.y, p3.y, t), FingerPhase.HOVER, alpha = fingerAlpha)
                        }
                        timeMs < 1_500L -> {
                            val p = ((timeMs - 950L) / 550f).coerceIn(0f, 1f)
                            FingerPose(p3.x, p3.y, FingerPhase.PRESS, tapPulse = p, badge = "CUE", alpha = fingerAlpha)
                        }
                        else -> FingerPose(p3.x, p3.y, FingerPhase.HOVER, alpha = fingerAlpha)
                    }
                }
                caption = when {
                    landed -> "Scene 3 is now active (solid bright white)"
                    tapped -> "Scene 3 cued — blinking white until switch"
                    else -> "Hovering existing Scene 3 on Row 1…"
                }
            }

            "sc_create" -> {
                fillTracksAnd2RowMeters(selectedTrackCol = 1)
                softBg[0] = brightWhite; softFg[0] = palette.bg; softGlow[0] = brightWhite
                val armedGreen = timeMs in 1_200L until 2_800L
                val created = timeMs >= 2_800L
                fillScenes(
                    activeIdx = if (created) 6 else 1,
                    filled = if (created) setOf(1, 2, 3, 4, 6) else setOf(1, 2, 3, 4),
                )
                if (armedGreen) {
                    pads[0][5] = PadVisual(greenConfirm, "NEW?", brightWhite, palette.bg)
                }
                primaryFinger = { m ->
                    val pStart = m.touchPointOf(ApcTarget.Pad(0, 2))
                    val p6 = m.touchPointOf(ApcTarget.Pad(0, 5))
                    when {
                        timeMs < 950L -> {
                            val t = easeInOut(timeMs / 950f)
                            FingerPose(lerp(pStart.x, p6.x, t), lerp(pStart.y, p6.y, t), FingerPhase.HOVER, alpha = fingerAlpha)
                        }
                        timeMs < 1_500L -> {
                            val p = ((timeMs - 950L) / 550f).coerceIn(0f, 1f)
                            FingerPose(p6.x, p6.y, FingerPhase.PRESS, tapPulse = p, badge = "TAP 1", alpha = fingerAlpha)
                        }
                        timeMs < 2_550L -> FingerPose(p6.x, p6.y, FingerPhase.HOVER, alpha = fingerAlpha)
                        timeMs < 3_150L -> {
                            val p = ((timeMs - 2_550L) / 600f).coerceIn(0f, 1f)
                            FingerPose(p6.x, p6.y, FingerPhase.PRESS, tapPulse = p, badge = "CREATE!", alpha = fingerAlpha)
                        }
                        else -> FingerPose(p6.x, p6.y, FingerPhase.HOVER, alpha = fingerAlpha)
                    }
                }
                caption = when {
                    created -> "Second tap creates & switches to Scene 6"
                    armedGreen -> "Empty pad arms solid GREEN — tap again to confirm"
                    else -> "Tap any dark empty slot on Rows 1–2…"
                }
            }

            "sc_delete" -> {
                fillTracksAnd2RowMeters(selectedTrackCol = 1)
                softBg[0] = brightWhite; softFg[0] = palette.bg; softGlow[0] = brightWhite
                val holding = timeMs in 700L until 3_700L
                val armedRed = timeMs in 3_700L until 5_250L
                val deleted = timeMs >= 5_250L
                fillScenes(
                    activeIdx = if (deleted) 1 else 6,
                    filled = if (deleted) setOf(1, 2, 3, 4) else setOf(1, 2, 3, 4, 6),
                )
                if (armedRed) {
                    pads[0][5] = PadVisual(redConfirm, "DEL?", brightWhite, Color.White)
                }
                primaryFinger = { m ->
                    val p6 = m.touchPointOf(ApcTarget.Pad(0, 5))
                    val r6 = m.padRect(0, 5)
                    when {
                        timeMs < 700L -> FingerPose(p6.x, p6.y, FingerPhase.HOVER, alpha = fingerAlpha)
                        holding -> {
                            val h = timeMs - 700L
                            FingerPose(
                                x = p6.x,
                                y = p6.y,
                                phase = FingerPhase.HOLD_TIMER,
                                holdTickIndex = (h / 1_000L).toInt().coerceIn(0, 2) + 1,
                                holdTickFraction = ((h % 1_000L) / 1_000f).coerceIn(0f, 1f),
                                holdTargetRect = r6,
                                alpha = fingerAlpha,
                            )
                        }
                        timeMs < 4_950L -> FingerPose(p6.x, p6.y, FingerPhase.HOVER, alpha = fingerAlpha)
                        timeMs < 5_600L -> {
                            val p = ((timeMs - 4_950L) / 650f).coerceIn(0f, 1f)
                            FingerPose(p6.x, p6.y, FingerPhase.PRESS, tapPulse = p, badge = "DELETE", alpha = fingerAlpha)
                        }
                        else -> FingerPose(p6.x, p6.y, FingerPhase.HOVER, alpha = fingerAlpha)
                    }
                }
                caption = when {
                    deleted -> "Scene 6 cleared back to empty"
                    armedRed -> "Solid RED armed — lift safely, then tap once to delete"
                    holding -> "Holding Scene 6 for 3 seconds (1s · 2s · 3s)…"
                    else -> "Hold any filled Scene pad for 3 seconds to arm delete"
                }
            }

            else -> { // sc_page
                val flippedPage2 = timeMs in 1_150L until 3_000L
                val inHome = timeMs >= 3_000L
                if (inHome) {
                    fillTracksAnd4RowMeters(selectedTrackCol = 1)
                    bottomBg[2] = redBtnLit; bottomFg[2] = brightWhite
                    bottomBg[3] = redBtnLit; bottomFg[3] = brightWhite
                } else {
                    fillTracksAnd2RowMeters(selectedTrackCol = 1)
                    softBg[0] = brightWhite; softFg[0] = palette.bg; softGlow[0] = brightWhite
                    if (!flippedPage2) {
                        fillScenes(activeIdx = 1, filled = setOf(1, 2, 3, 4), page2 = false)
                        if (arrowBlinkOn) {
                            bottomBg[3] = redBtnLit; bottomFg[3] = brightWhite; bottomGlow[3] = redBtnLit
                        }
                    } else {
                        fillScenes(activeIdx = 17, filled = setOf(17, 18), page2 = true)
                        if (arrowBlinkOn) {
                            bottomBg[2] = redBtnLit; bottomFg[2] = brightWhite; bottomGlow[2] = redBtnLit
                        }
                    }
                }
                primaryFinger = { m ->
                    val pRight = m.touchPointOf(ApcTarget.Bottom(3))
                    val pClip = m.touchPointOf(ApcTarget.SoftKey(0))
                    when {
                        timeMs < 850L -> {
                            val k = easeInOut(timeMs / 850f)
                            val pStart = m.touchPointOf(ApcTarget.Pad(1, 3))
                            FingerPose(lerp(pStart.x, pRight.x, k), lerp(pStart.y, pRight.y, k), FingerPhase.HOVER, alpha = fingerAlpha)
                        }
                        timeMs < 1_450L -> {
                            val p = ((timeMs - 850L) / 600f).coerceIn(0f, 1f)
                            FingerPose(pRight.x, pRight.y, FingerPhase.PRESS, tapPulse = p, badge = "PAGE 2", alpha = fingerAlpha)
                        }
                        timeMs < 2_750L -> {
                            val k = easeInOut(((timeMs - 1_650L) / 1_100f).coerceIn(0f, 1f))
                            FingerPose(lerp(pRight.x, pClip.x, k), lerp(pRight.y, pClip.y, k), FingerPhase.HOVER, alpha = fingerAlpha)
                        }
                        timeMs < 3_350L -> {
                            val p = ((timeMs - 2_750L) / 600f).coerceIn(0f, 1f)
                            FingerPose(pClip.x, pClip.y, FingerPhase.PRESS, tapPulse = p, badge = "HOME", alpha = fingerAlpha)
                        }
                        else -> FingerPose(pClip.x, pClip.y, FingerPhase.HOVER, alpha = fingerAlpha)
                    }
                }
                caption = when {
                    inHome -> "Clip Stop toggled off → Home view (4-row meters · tap Shift for pages)"
                    flippedPage2 -> "Scenes Page 2 (S17–S32) — blinking ◀ returns to Page 1"
                    else -> "Tap blinking ▶ on bottom row to flip to Scenes 17–32"
                }
            }
        }

        GuideTab.PATTERNS -> {
            fillScenes(activeIdx = 1, filled = setOf(1, 2, 3, 4))
            softBg[0] = brightWhite; softFg[0] = palette.bg

            when (actionId) {
                "pat_cue" -> {
                    val open = timeMs >= 1_150L
                    val tappedP3 = timeMs >= 2_900L
                    val landed = timeMs >= 4_100L
                    fillTracksAnd2RowMeters(selectedTrackCol = 1, showMeters = !open)
                    if (open) {
                        softBg[4] = brightWhite; softFg[4] = palette.bg; softGlow[4] = brightWhite
                        drawPatRow(
                            activePat = if (landed) 3 else 1,
                            filledPats = setOf(1, 2, 3, 4),
                            cuedPat = if (tappedP3 && !landed) 3 else null,
                        )
                    }
                    primaryFinger = { m ->
                        val pStart = m.touchPointOf(ApcTarget.Pad(4, 1))
                        val pSel = m.touchPointOf(ApcTarget.SoftKey(4))
                        val p3 = m.touchPointOf(ApcTarget.Pad(3, 2))
                        when {
                            timeMs < 900L -> {
                                val k = easeInOut(timeMs / 900f)
                                FingerPose(lerp(pStart.x, pSel.x, k), lerp(pStart.y, pSel.y, k), FingerPhase.HOVER, alpha = fingerAlpha)
                            }
                            timeMs < 1_450L -> {
                                val p = ((timeMs - 900L) / 550f).coerceIn(0f, 1f)
                                FingerPose(pSel.x, pSel.y, FingerPhase.PRESS, tapPulse = p, badge = "SELECT", alpha = fingerAlpha)
                            }
                            timeMs < 2_650L -> {
                                val k = easeInOut((timeMs - 1_450L) / 1_200f)
                                FingerPose(lerp(pSel.x, p3.x, k), lerp(pSel.y, p3.y, k), FingerPhase.HOVER, alpha = fingerAlpha)
                            }
                            timeMs < 3_250L -> {
                                val p = ((timeMs - 2_650L) / 600f).coerceIn(0f, 1f)
                                FingerPose(p3.x, p3.y, FingerPhase.PRESS, tapPulse = p, badge = "CUE P3", alpha = fingerAlpha)
                            }
                            else -> FingerPose(p3.x, p3.y, FingerPhase.HOVER, alpha = fingerAlpha)
                        }
                    }
                    caption = when {
                        landed -> "Pattern P3 active on T2"
                        tappedP3 -> "Pattern P3 cued (blinking in track color)"
                        open -> "Row 3 clears cleanly · Row 4 shows T2 Patterns 1–8"
                        else -> "Tap Select on the Soft Keys strip to open Patterns"
                    }
                }

                "pat_clone" -> {
                    fillTracksAnd2RowMeters(selectedTrackCol = 1, showMeters = false)
                    softBg[4] = brightWhite; softFg[4] = palette.bg; softGlow[4] = brightWhite
                    val holdingSrc = timeMs >= 500L && timeMs < 3_400L
                    val cloned = timeMs >= 2_250L
                    drawPatRow(
                        activePat = if (cloned) 5 else 1,
                        filledPats = if (cloned) setOf(1, 2, 3, 5) else setOf(1, 2, 3),
                        cloneHighlightSrc = if (holdingSrc && !cloned) 1 else null,
                        cloneHighlightDst = if (cloned) 5 else null,
                    )
                    if (holdingSrc) {
                        holdAnchor = HoldAnchor(ApcTarget.Pad(3, 0), "HOLD P1")
                    }
                    primaryFinger = { m ->
                        val pStart = m.touchPointOf(ApcTarget.Pad(3, 2))
                        val p5 = m.touchPointOf(ApcTarget.Pad(3, 4))
                        when {
                            timeMs < 1_900L -> {
                                val k = easeInOut(((timeMs - 600L) / 1_300f).coerceIn(0f, 1f))
                                FingerPose(lerp(pStart.x, p5.x, k), lerp(pStart.y, p5.y, k), FingerPhase.HOVER, alpha = fingerAlpha)
                            }
                            timeMs < 2_600L -> {
                                val p = ((timeMs - 1_900L) / 700f).coerceIn(0f, 1f)
                                FingerPose(p5.x, p5.y, FingerPhase.PRESS, tapPulse = p, badge = "CLONE → P5", alpha = fingerAlpha)
                            }
                            else -> FingerPose(p5.x, p5.y, FingerPhase.HOVER, alpha = fingerAlpha)
                        }
                    }
                    caption = when {
                        cloned -> "Cloned P1 → P5! All steps, locks & motion copied over"
                        holdingSrc -> "Holding filled P1 — now tap empty slot P5 to clone"
                        else -> "Hold any filled pattern pad on Row 4…"
                    }
                }

                "pat_create" -> {
                    fillTracksAnd2RowMeters(selectedTrackCol = 1, showMeters = false)
                    softBg[4] = brightWhite; softFg[4] = palette.bg; softGlow[4] = brightWhite
                    val green = timeMs in 1_100L until 2_600L
                    val created = timeMs >= 2_600L
                    drawPatRow(
                        activePat = if (created) 6 else 1,
                        filledPats = if (created) setOf(1, 2, 3, 6) else setOf(1, 2, 3),
                        greenIdx = if (green) 6 else null,
                    )
                    primaryFinger = { m ->
                        val pStart = m.touchPointOf(ApcTarget.Pad(3, 2))
                        val p6 = m.touchPointOf(ApcTarget.Pad(3, 5))
                        when {
                            timeMs < 900L -> {
                                val k = easeInOut(timeMs / 900f)
                                FingerPose(lerp(pStart.x, p6.x, k), lerp(pStart.y, p6.y, k), FingerPhase.HOVER, alpha = fingerAlpha)
                            }
                            timeMs < 1_450L -> {
                                val p = ((timeMs - 900L) / 550f).coerceIn(0f, 1f)
                                FingerPose(p6.x, p6.y, FingerPhase.PRESS, tapPulse = p, badge = "TAP 1", alpha = fingerAlpha)
                            }
                            timeMs < 2_350L -> FingerPose(p6.x, p6.y, FingerPhase.HOVER, alpha = fingerAlpha)
                            timeMs < 2_950L -> {
                                val p = ((timeMs - 2_350L) / 600f).coerceIn(0f, 1f)
                                FingerPose(p6.x, p6.y, FingerPhase.PRESS, tapPulse = p, badge = "CREATE!", alpha = fingerAlpha)
                            }
                            else -> FingerPose(p6.x, p6.y, FingerPhase.HOVER, alpha = fingerAlpha)
                        }
                    }
                    caption = when {
                        created -> "Pattern P6 created & active"
                        green -> "Solid GREEN armed — tap P6 again to create"
                        else -> "Tap empty slot P6 on Row 4…"
                    }
                }

                else -> { // pat_delete
                    fillTracksAnd2RowMeters(selectedTrackCol = 1, showMeters = false)
                    softBg[4] = brightWhite; softFg[4] = palette.bg; softGlow[4] = brightWhite
                    val holding = timeMs in 650L until 3_650L
                    val armedRed = timeMs in 3_650L until 5_100L
                    val deleted = timeMs >= 5_100L
                    drawPatRow(
                        activePat = if (deleted) 1 else 6,
                        filledPats = if (deleted) setOf(1, 2, 3) else setOf(1, 2, 3, 6),
                        redIdx = if (armedRed) 6 else null,
                    )
                    primaryFinger = { m ->
                        val p6 = m.touchPointOf(ApcTarget.Pad(3, 5))
                        val r6 = m.padRect(3, 5)
                        when {
                            timeMs < 650L -> FingerPose(p6.x, p6.y, FingerPhase.HOVER, alpha = fingerAlpha)
                            holding -> {
                                val h = timeMs - 650L
                                FingerPose(
                                    x = p6.x,
                                    y = p6.y,
                                    phase = FingerPhase.HOLD_TIMER,
                                    holdTickIndex = (h / 1_000L).toInt().coerceIn(0, 2) + 1,
                                    holdTickFraction = ((h % 1_000L) / 1_000f).coerceIn(0f, 1f),
                                    holdTargetRect = r6,
                                    alpha = fingerAlpha,
                                )
                            }
                            timeMs < 4_800L -> FingerPose(p6.x, p6.y, FingerPhase.HOVER, alpha = fingerAlpha)
                            timeMs < 5_450L -> {
                                val p = ((timeMs - 4_800L) / 650f).coerceIn(0f, 1f)
                                FingerPose(p6.x, p6.y, FingerPhase.PRESS, tapPulse = p, badge = "DELETE", alpha = fingerAlpha)
                            }
                            else -> FingerPose(p6.x, p6.y, FingerPhase.HOVER, alpha = fingerAlpha)
                        }
                    }
                    caption = when {
                        deleted -> "Pattern P6 cleared"
                        armedRed -> "Solid RED armed — lift safely, then tap once to delete"
                        holding -> "Holding P6 for 3 seconds (1s · 2s · 3s)…"
                        else -> "Hold filled pattern pad for 3 seconds to delete"
                    }
                }
            }
        }

        GuideTab.SEQUENCER -> {
            fillScenes(activeIdx = 1, filled = setOf(1, 2, 3, 4))
            softBg[0] = brightWhite; softFg[0] = palette.bg
            val trkCol = 1
            val trkInk = inks[trkCol]

            fun drawSeqGrid(
                onsets: Set<Int>,
                tails: Set<Int> = emptySet(),
                held: Set<Int> = emptySet(),
                pageOffset: Int = 0,
            ) {
                for (s in 0 until 16) {
                    val r = 2 + (s / 8)
                    val c = s % 8
                    val lbl = (pageOffset + s + 1).toString()
                    pads[r][c] = when {
                        held.contains(s) -> PadVisual(brightWhite, lbl, brightWhite, palette.bg)
                        onsets.contains(s) -> PadVisual(trkInk, lbl, brightWhite, palette.bg)
                        tails.contains(s) -> PadVisual(trkInk.copy(alpha = 0.36f), lbl, null, palette.text)
                        else -> PadVisual(dimWhite.copy(alpha = 0.38f), lbl, null, palette.dim)
                    }
                }
            }

            when (actionId) {
                "seq_open" -> {
                    val open = timeMs >= 1_100L
                    val added = timeMs in 2_600L until 3_950L
                    fillTracksAnd2RowMeters(selectedTrackCol = trkCol, showMeters = !open)
                    if (open) {
                        stopAllBg = brightWhite; stopAllFg = palette.bg; stopAllGlow = brightWhite
                        drawSeqGrid(onsets = if (added) setOf(0, 4, 8) else setOf(0, 8))
                        knobLabels = listOf("K1 FX1", "K2 FX2", "K3 PAN", "K4 LVL", "K5 PAT", "K6 LEN", "K7 SCL", "K8 DIR")
                    }
                    primaryFinger = { m ->
                        val pStart = m.touchPointOf(ApcTarget.SoftKey(4))
                        val pStop = m.touchPointOf(ApcTarget.StopAll)
                        val pStep5 = m.touchPointOf(ApcTarget.Pad(2, 4))
                        when {
                            timeMs < 850L -> {
                                val k = easeInOut(timeMs / 850f)
                                FingerPose(lerp(pStart.x, pStop.x, k), lerp(pStart.y, pStop.y, k), FingerPhase.HOVER, alpha = fingerAlpha)
                            }
                            timeMs < 1_450L -> FingerPose(pStop.x, pStop.y, FingerPhase.PRESS, tapPulse = (timeMs - 850L) / 600f, badge = "SEQ", alpha = fingerAlpha)
                            timeMs < 2_350L -> {
                                val k = easeInOut((timeMs - 1_450L) / 900f)
                                FingerPose(lerp(pStop.x, pStep5.x, k), lerp(pStop.y, pStep5.y, k), FingerPhase.HOVER, alpha = fingerAlpha)
                            }
                            timeMs < 2_950L -> FingerPose(pStep5.x, pStep5.y, FingerPhase.PRESS, tapPulse = (timeMs - 2_350L) / 600f, badge = "ADD", alpha = fingerAlpha)
                            timeMs < 3_700L -> FingerPose(pStep5.x, pStep5.y, FingerPhase.HOVER, alpha = fingerAlpha)
                            timeMs < 4_300L -> FingerPose(pStep5.x, pStep5.y, FingerPhase.PRESS, tapPulse = (timeMs - 3_700L) / 600f, badge = "DEL", alpha = fingerAlpha)
                            else -> FingerPose(pStep5.x, pStep5.y, FingerPhase.HOVER, alpha = fingerAlpha)
                        }
                    }
                    caption = when {
                        timeMs >= 3_950L -> "Tap a bright step again to delete it — just like FM-1's sequencer"
                        added -> "Step 5 placed with last-played keyboard notes (bright track color)"
                        open -> "Rows 3–4 show 16 steps (dim white = empty) · play keys & tap a pad"
                        else -> "Tap Stop All Clips to enter FM-1 Sequencer mode on Rows 3–4"
                    }
                }

                "seq_length" -> {
                    fillTracksAnd2RowMeters(selectedTrackCol = trkCol, showMeters = false)
                    stopAllBg = brightWhite; stopAllFg = palette.bg; stopAllGlow = brightWhite
                    val holding = timeMs in 500L until 3_400L
                    val stretched = timeMs >= 2_250L
                    drawSeqGrid(
                        onsets = setOf(0, 8),
                        tails = if (stretched) setOf(1, 2, 3) else emptySet(),
                        held = if (holding && !stretched) setOf(0) else emptySet(),
                    )
                    if (holding) {
                        holdAnchor = HoldAnchor(ApcTarget.Pad(2, 0), "HOLD 1")
                    }
                    primaryFinger = { m ->
                        val pStart = m.touchPointOf(ApcTarget.Pad(2, 1))
                        val p4 = m.touchPointOf(ApcTarget.Pad(2, 3))
                        when {
                            timeMs < 1_900L -> {
                                val k = easeInOut(((timeMs - 600L) / 1_300f).coerceIn(0f, 1f))
                                FingerPose(lerp(pStart.x, p4.x, k), lerp(pStart.y, p4.y, k), FingerPhase.HOVER, alpha = fingerAlpha)
                            }
                            timeMs < 2_600L -> FingerPose(p4.x, p4.y, FingerPhase.PRESS, tapPulse = (timeMs - 1_900L) / 700f, badge = "LEN 4", alpha = fingerAlpha)
                            else -> FingerPose(p4.x, p4.y, FingerPhase.HOVER, alpha = fingerAlpha)
                        }
                    }
                    caption = when {
                        stretched -> "Steps 2–4 light dimmer track color showing Step 1's sustained length"
                        holding -> "Holding Step 1 — tap Step 4 to stretch its length across 4 steps"
                        else -> "Hold any step pad, then tap a later step to set note length"
                    }
                }

                "seq_knobs" -> {
                    fillTracksAnd2RowMeters(selectedTrackCol = trkCol, showMeters = false)
                    stopAllBg = brightWhite; stopAllFg = palette.bg; stopAllGlow = brightWhite
                    val sweep = (sin(timeMs / 430.0) * 0.35 + 0.52).toFloat()
                    val tailCount = ((sweep * 4f).toInt()).coerceIn(1, 4)
                    val tails = (1..tailCount).toSet()
                    drawSeqGrid(onsets = setOf(0, 8), tails = tails, held = setOf(0))
                    holdAnchor = HoldAnchor(ApcTarget.Pad(2, 0), "HOLD 1")
                    knobLabels = listOf("K1 FX1", "K2 FX2", "K3 PAN", "K4 LVL", "K5 VEL", "K6 LEN", "K7 CHNC", "K8 —")
                    knobValues[5] = sweep
                    knobHighlightMask = 1 shl 5
                    primaryFinger = { m ->
                        val kLen = m.touchPointOf(ApcTarget.Knob(5))
                        FingerPose(kLen.x, kLen.y, FingerPhase.PRESS, badge = "LENGTH", alpha = fingerAlpha)
                    }
                    caption = "Hold Step 1 → K5–K8 mirror VEL, LEN & CHANCE (tap Shift for NUDGE)"
                }

                else -> { // seq_page
                    fillTracksAnd2RowMeters(selectedTrackCol = trkCol, showMeters = false)
                    stopAllBg = brightWhite; stopAllFg = palette.bg; stopAllGlow = brightWhite
                    val onPage2 = timeMs >= 1_450L
                    drawSeqGrid(
                        onsets = if (onPage2) setOf(2, 6, 12) else setOf(0, 4, 8),
                        tails = if (onPage2) setOf(3) else setOf(1, 2),
                        pageOffset = if (onPage2) 16 else 0,
                    )
                    if (!onPage2 && arrowBlinkOn) {
                        bottomBg[3] = redBtnLit; bottomFg[3] = brightWhite; bottomGlow[3] = redBtnLit
                    } else if (onPage2 && arrowBlinkOn) {
                        bottomBg[2] = redBtnLit; bottomFg[2] = brightWhite; bottomGlow[2] = redBtnLit
                    }
                    primaryFinger = { m ->
                        val pStart = m.touchPointOf(ApcTarget.Pad(3, 3))
                        val pRight = m.touchPointOf(ApcTarget.Bottom(3))
                        when {
                            timeMs < 1_100L -> {
                                val k = easeInOut(timeMs / 1_100f)
                                FingerPose(lerp(pStart.x, pRight.x, k), lerp(pStart.y, pRight.y, k), FingerPhase.HOVER, alpha = fingerAlpha)
                            }
                            timeMs < 1_750L -> FingerPose(pRight.x, pRight.y, FingerPhase.PRESS, tapPulse = (timeMs - 1_100L) / 650f, badge = "STEPS 17–32", alpha = fingerAlpha)
                            else -> FingerPose(pRight.x, pRight.y, FingerPhase.HOVER, alpha = fingerAlpha)
                        }
                    }
                    caption = if (onPage2) "Page 2 (Steps 17–32) synced with FM-1 — blinking ◀ returns to Page 1" else "Blinking ▶ paginates 16-step bars when pattern length > 16"
                }
            }
        }

        GuideTab.DRUMS -> when (actionId) {
            "drm_open" -> {
                val opened = timeMs >= 1_200L
                if (opened) {
                    fillTracksAnd2RowMeters(selectedTrackCol = 0)
                    drawDrumPads()
                    softBg[1] = brightWhite; softFg[1] = palette.bg; softGlow[1] = brightWhite
                } else {
                    fillTracksAnd4RowMeters(selectedTrackCol = 0)
                }
                primaryFinger = { m ->
                    val pStart = m.touchPointOf(ApcTarget.Pad(1, 5))
                    val pSolo = m.touchPointOf(ApcTarget.SoftKey(1))
                    when {
                        timeMs < 950L -> {
                            val k = easeInOut(timeMs / 950f)
                            FingerPose(lerp(pStart.x, pSolo.x, k), lerp(pStart.y, pSolo.y, k), FingerPhase.HOVER, alpha = fingerAlpha)
                        }
                        timeMs < 1_550L -> {
                            val p = ((timeMs - 950L) / 600f).coerceIn(0f, 1f)
                            FingerPose(pSolo.x, pSolo.y, FingerPhase.PRESS, tapPulse = p, badge = "DRUMS", alpha = fingerAlpha)
                        }
                        else -> FingerPose(pSolo.x, pSolo.y, FingerPhase.HOVER, alpha = fingerAlpha)
                    }
                }
                caption = if (opened) "Rows 1–2 show 11 drum sounds — tap any to play, or hold to sequence" else "Short-tap Solo on Soft Keys strip to enter Drum Pads"
            }

            "drm_steps" -> {
                softBg[1] = brightWhite; softFg[1] = palette.bg; softGlow[1] = brightWhite
                fillTracksAnd2RowMeters(selectedTrackCol = 0, showMeters = false)
                drawDrumPads(heldIdx = 0)
                holdAnchor = HoldAnchor(ApcTarget.Pad(0, 0), "HOLD BD")

                val targets = listOf(
                    ApcTarget.Pad(2, 0), ApcTarget.Pad(2, 4), ApcTarget.Pad(3, 0), ApcTarget.Pad(3, 4),
                )
                val activeSteps = mutableSetOf<Int>()
                if (timeMs >= 850L) activeSteps.add(0)
                if (timeMs >= 2_200L) activeSteps.add(4)
                if (timeMs >= 3_550L) activeSteps.add(8)
                if (timeMs >= 4_900L) activeSteps.add(12)

                for (s in 0 until 16) {
                    val r = 2 + (s / 8)
                    val c = s % 8
                    val on = activeSteps.contains(s)
                    pads[r][c] = PadVisual(
                        color = if (on) drumColors[0] else offPad,
                        label = (s + 1).toString(),
                        borderColor = if (on) brightWhite else null,
                        textColor = if (on) palette.bg else palette.dim,
                    )
                }

                primaryFinger = { m ->
                    val slot = (timeMs / 1_350L).toInt().coerceIn(0, 3)
                    val slotT = timeMs - slot * 1_350L
                    val from = if (slot == 0) m.touchPointOf(ApcTarget.Pad(2, 2)) else m.touchPointOf(targets[slot - 1])
                    val to = m.touchPointOf(targets[slot])
                    when {
                        slotT < 650L -> {
                            val k = easeInOut(slotT / 650f)
                            FingerPose(lerp(from.x, to.x, k), lerp(from.y, to.y, k), FingerPhase.HOVER, alpha = fingerAlpha)
                        }
                        slotT < 1_120L -> {
                            val p = ((slotT - 650L) / 470f).coerceIn(0f, 1f)
                            FingerPose(to.x, to.y, FingerPhase.PRESS, tapPulse = p, badge = "STEP", alpha = fingerAlpha)
                        }
                        else -> FingerPose(to.x, to.y, FingerPhase.HOVER, alpha = fingerAlpha)
                    }
                }
                caption = "Hold BD Kick → Rows 3–4 isolate its 16 steps · tap pads to toggle hits"
            }

            else -> { // drm_playhead
                val exited = timeMs >= 3_550L
                if (exited) {
                    fillTracksAnd2RowMeters(selectedTrackCol = 1)
                    drawDrumPads()
                    softBg[1] = brightWhite; softFg[1] = palette.bg; softGlow[1] = brightWhite
                } else {
                    softBg[1] = brightWhite; softFg[1] = palette.bg; softGlow[1] = brightWhite
                    fillTracksAnd2RowMeters(selectedTrackCol = 0, showMeters = false)
                    drawDrumPads()
                    val playhead = ((timeMs / 210L) % 16L).toInt()
                    val kickSteps = setOf(0, 4, 8, 12)
                    val snareSteps = setOf(4, 12)
                    val hatSteps = setOf(2, 6, 10, 14)
                    for (s in 0 until 16) {
                        val r = 2 + (s / 8)
                        val c = s % 8
                        val isPh = s == playhead
                        val baseCol = when {
                            kickSteps.contains(s) && snareSteps.contains(s) -> Color(0xFFA8A390)
                            kickSteps.contains(s) -> drumColors[0]
                            hatSteps.contains(s) -> drumColors[3]
                            else -> offPad
                        }
                        pads[r][c] = PadVisual(
                            color = if (isPh) brightWhite else baseCol,
                            label = (s + 1).toString(),
                            borderColor = if (isPh) brightWhite else null,
                            textColor = if (isPh || baseCol != offPad) palette.bg else palette.dim,
                        )
                    }
                }
                primaryFinger = { m ->
                    val pFrom = m.touchPointOf(ApcTarget.Pad(3, 4))
                    val pTrack = m.touchPointOf(ApcTarget.Pad(4, 1))
                    when {
                        timeMs < 2_550L -> FingerPose(pFrom.x, pFrom.y, FingerPhase.HOVER, alpha = 0f)
                        timeMs < 3_300L -> {
                            val k = easeInOut((timeMs - 2_550L) / 750f)
                            FingerPose(lerp(pFrom.x, pTrack.x, k), lerp(pFrom.y, pTrack.y, k), FingerPhase.HOVER, alpha = fingerAlpha)
                        }
                        timeMs < 3_950L -> {
                            val p = ((timeMs - 3_300L) / 650f).coerceIn(0f, 1f)
                            FingerPose(pTrack.x, pTrack.y, FingerPhase.PRESS, tapPulse = p, badge = "EXIT", alpha = fingerAlpha)
                        }
                        else -> FingerPose(pTrack.x, pTrack.y, FingerPhase.HOVER, alpha = fingerAlpha)
                    }
                }
                caption = if (exited) "Row 5 Track tap closes Drum Seq back to live meters" else "All-Drums view with live sweeping playhead — tap Row 5 to exit"
            }
        }

        GuideTab.SOLO_MUTE -> when (actionId) {
            "sm_solo" -> {
                fillScenes(activeIdx = 1, filled = setOf(1, 2, 3, 4))
                softBg[0] = brightWhite; softFg[0] = palette.bg
                softBg[1] = brightWhite; softFg[1] = palette.bg; softGlow[1] = brightWhite
                holdAnchor = HoldAnchor(ApcTarget.SoftKey(1), "HOLD SOLO")
                val solo2 = timeMs >= 1_250L
                val solo6 = timeMs >= 3_300L
                val muted = when {
                    solo6 -> setOf(0, 1, 2, 3, 4, 6, 7)
                    solo2 -> setOf(0, 2, 3, 4, 5, 6, 7)
                    else -> emptySet()
                }
                fillTracksAnd2RowMeters(selectedTrackCol = 1, mutedCols = muted)
                primaryFinger = { m ->
                    val pStart = m.touchPointOf(ApcTarget.Pad(4, 3))
                    val pT2 = m.touchPointOf(ApcTarget.Pad(4, 1))
                    val pT6 = m.touchPointOf(ApcTarget.Pad(4, 5))
                    when {
                        timeMs < 1_000L -> {
                            val k = easeInOut(timeMs / 1_000f)
                            FingerPose(lerp(pStart.x, pT2.x, k), lerp(pStart.y, pT2.y, k), FingerPhase.HOVER, alpha = fingerAlpha)
                        }
                        timeMs < 1_650L -> {
                            val p = ((timeMs - 1_000L) / 650f).coerceIn(0f, 1f)
                            FingerPose(pT2.x, pT2.y, FingerPhase.PRESS, tapPulse = p, badge = "SOLO T2", alpha = fingerAlpha)
                        }
                        timeMs < 3_050L -> {
                            val k = easeInOut((timeMs - 1_650L) / 1_400f)
                            FingerPose(lerp(pT2.x, pT6.x, k), lerp(pT2.y, pT6.y, k), FingerPhase.HOVER, alpha = fingerAlpha)
                        }
                        timeMs < 3_750L -> {
                            val p = ((timeMs - 3_050L) / 700f).coerceIn(0f, 1f)
                            FingerPose(pT6.x, pT6.y, FingerPhase.PRESS, tapPulse = p, badge = "SOLO T6", alpha = fingerAlpha)
                        }
                        else -> FingerPose(pT6.x, pT6.y, FingerPhase.HOVER, alpha = fingerAlpha)
                    }
                }
                caption = when {
                    solo6 -> "Switched solo to T6 — T2 turns red, only T6 plays"
                    solo2 -> "T2 soloed — other 7 columns mute red right away"
                    else -> "Hold Solo + tap any Row 5 Track pad to isolate it"
                }
            }

            "sm_mute" -> {
                fillScenes(activeIdx = 1, filled = setOf(1, 2, 3, 4))
                softBg[0] = brightWhite; softFg[0] = palette.bg
                softBg[2] = brightWhite; softFg[2] = palette.bg; softGlow[2] = brightWhite
                holdAnchor = HoldAnchor(ApcTarget.SoftKey(2), "HOLD MUTE")
                val unmutedT4 = timeMs >= 1_450L
                val unmutedT2 = timeMs >= 3_550L
                val muted = when {
                    unmutedT2 -> setOf(0, 2, 4, 6, 7)
                    unmutedT4 -> setOf(0, 1, 2, 4, 6, 7)
                    else -> setOf(0, 1, 2, 3, 4, 6, 7)
                }
                fillTracksAnd2RowMeters(selectedTrackCol = 5, mutedCols = muted)
                primaryFinger = { m ->
                    val pStart = m.touchPointOf(ApcTarget.Pad(4, 5))
                    val pT4 = m.touchPointOf(ApcTarget.Pad(4, 3))
                    val pT2 = m.touchPointOf(ApcTarget.Pad(4, 1))
                    when {
                        timeMs < 1_150L -> {
                            val k = easeInOut(timeMs / 1_150f)
                            FingerPose(lerp(pStart.x, pT4.x, k), lerp(pStart.y, pT4.y, k), FingerPhase.HOVER, alpha = fingerAlpha)
                        }
                        timeMs < 1_800L -> {
                            val p = ((timeMs - 1_150L) / 650f).coerceIn(0f, 1f)
                            FingerPose(pT4.x, pT4.y, FingerPhase.PRESS, tapPulse = p, badge = "UNMUTE T4", alpha = fingerAlpha)
                        }
                        timeMs < 3_250L -> {
                            val k = easeInOut((timeMs - 1_800L) / 1_450f)
                            FingerPose(lerp(pT4.x, pT2.x, k), lerp(pT4.y, pT2.y, k), FingerPhase.HOVER, alpha = fingerAlpha)
                        }
                        timeMs < 3_950L -> {
                            val p = ((timeMs - 3_250L) / 700f).coerceIn(0f, 1f)
                            FingerPose(pT2.x, pT2.y, FingerPhase.PRESS, tapPulse = p, badge = "UNMUTE T2", alpha = fingerAlpha)
                        }
                        else -> FingerPose(pT2.x, pT2.y, FingerPhase.HOVER, alpha = fingerAlpha)
                    }
                }
                caption = when {
                    unmutedT2 -> "T6 + T4 + T2 now active — Solo & Mute share LOOM-8's built-in mute"
                    unmutedT4 -> "T4 brought back in alongside T6 right away"
                    else -> "Starting from T6 soloed: hold Mute + tap tracks to bring them back in"
                }
            }

            else -> { // sm_home4
                val isHome = timeMs >= 1_250L
                if (isHome) {
                    fillTracksAnd4RowMeters(selectedTrackCol = 1, mutedCols = setOf(3, 6))
                    bottomBg[2] = redBtnLit; bottomFg[2] = brightWhite
                    bottomBg[3] = redBtnLit; bottomFg[3] = brightWhite
                } else {
                    fillScenes(activeIdx = 1, filled = setOf(1, 2, 3, 4))
                    fillTracksAnd2RowMeters(selectedTrackCol = 1, mutedCols = setOf(3, 6))
                    softBg[0] = brightWhite; softFg[0] = palette.bg; softGlow[0] = brightWhite
                }
                primaryFinger = { m ->
                    val pStart = m.touchPointOf(ApcTarget.Pad(0, 6))
                    val pClip = m.touchPointOf(ApcTarget.SoftKey(0))
                    when {
                        timeMs < 950L -> {
                            val k = easeInOut(timeMs / 950f)
                            FingerPose(lerp(pStart.x, pClip.x, k), lerp(pStart.y, pClip.y, k), FingerPhase.HOVER, alpha = fingerAlpha)
                        }
                        timeMs < 1_600L -> {
                            val p = ((timeMs - 950L) / 650f).coerceIn(0f, 1f)
                            FingerPose(pClip.x, pClip.y, FingerPhase.PRESS, tapPulse = p, badge = "HOME", alpha = fingerAlpha)
                        }
                        else -> FingerPose(pClip.x, pClip.y, FingerPhase.HOVER, alpha = fingerAlpha)
                    }
                }
                caption = if (isHome) "Home view: live raw meters & red mutes fill all 4 rows above Track Row 5" else "Tap active Clip Stop (or Solo) to enter Home 4-row meter view"
            }
        }

        GuideTab.KNOBS -> when (actionId) {
            "kn_direct" -> {
                fillTracksAnd4RowMeters(selectedTrackCol = 1)
                val sweep = (sin(timeMs / 460.0) * 0.35 + 0.5).toFloat()
                val onK6 = timeMs >= 2_200L
                knobValues[0] = if (!onK6) sweep else 0.72f
                knobValues[5] = if (onK6) 1f - sweep else 0.38f
                knobHighlightMask = if (!onK6) (1 shl 0) else (1 shl 5)
                primaryFinger = { m ->
                    val k1 = m.touchPointOf(ApcTarget.Knob(0))
                    val k6 = m.touchPointOf(ApcTarget.Knob(5))
                    when {
                        timeMs < 1_800L -> FingerPose(k1.x, k1.y, FingerPhase.PRESS, badge = "FX I", alpha = fingerAlpha)
                        timeMs < 2_500L -> {
                            val k = easeInOut((timeMs - 1_800L) / 700f)
                            FingerPose(lerp(k1.x, k6.x, k), lerp(k1.y, k6.y, k), FingerPhase.HOVER, alpha = fingerAlpha)
                        }
                        else -> FingerPose(k6.x, k6.y, FingerPhase.PRESS, badge = "DECAY", alpha = fingerAlpha)
                    }
                }
                caption = "2×4 knobs on right: K1–K4 = FX Sends · K5–K8 = Live FM-1 Page (glows white while tweaked)"
            }

            "kn_shift" -> {
                fillTracksAnd4RowMeters(selectedTrackCol = 1)
                val inHoldPhase = timeMs >= 2_200L
                val tapShift = timeMs in 800L until 1_350L
                if (inHoldPhase) {
                    shiftKnobsActive = true
                    rightBg[5] = brightWhite; rightFg[5] = palette.bg; rightGlow[5] = brightWhite
                    holdAnchor = HoldAnchor(ApcTarget.RightCtrl(5), "HOLD SHIFT")
                    knobLabels = listOf("K1 L.TY", "K2 L.SP", "K3 L.AM", "K4 L.DS", "K5 CUT", "K6 RES", "K7 F.EN", "K8 K.TR")
                    val sweep = (sin(timeMs / 430.0) * 0.38 + 0.52).toFloat()
                    knobValues[4] = sweep
                    knobHighlightMask = 1 shl 4
                } else if (tapShift) {
                    rightBg[5] = brightWhite; rightFg[5] = palette.bg; rightGlow[5] = brightWhite
                }
                primaryFinger = { m ->
                    val pShift = m.touchPointOf(ApcTarget.RightCtrl(5))
                    val kCut = m.touchPointOf(ApcTarget.Knob(4))
                    when {
                        timeMs < 800L -> FingerPose(pShift.x, pShift.y, FingerPhase.HOVER, alpha = fingerAlpha)
                        tapShift -> FingerPose(pShift.x, pShift.y, FingerPhase.PRESS, tapPulse = (timeMs - 800L) / 550f, badge = "NEXT VIEW", alpha = fingerAlpha)
                        timeMs < 2_200L -> {
                            val k = easeInOut((timeMs - 1_350L) / 850f)
                            FingerPose(lerp(pShift.x, kCut.x, k), lerp(pShift.y, kCut.y, k), FingerPhase.HOVER, alpha = fingerAlpha)
                        }
                        else -> FingerPose(kCut.x, kCut.y, FingerPhase.PRESS, badge = "CUTOFF", alpha = fingerAlpha)
                    }
                }
                caption = if (inHoldPhase) "Hold Shift → K1–K4 become LFO · K5–K8 become Filter" else "Quick-tap Shift (under Sustain) to rotate FM-1 sub-pages"
            }

            "kn_arrows" -> {
                fillTracksAnd2RowMeters(selectedTrackCol = 1)
                fillScenes(activeIdx = 1, filled = setOf(1, 2, 3, 4), page2 = timeMs >= 2_550L)
                softBg[0] = brightWhite; softFg[0] = palette.bg
                if (timeMs < 2_550L && arrowBlinkOn) {
                    bottomBg[3] = redBtnLit; bottomFg[3] = brightWhite; bottomGlow[3] = redBtnLit
                } else if (timeMs >= 2_550L && arrowBlinkOn) {
                    bottomBg[2] = redBtnLit; bottomFg[2] = brightWhite; bottomGlow[2] = redBtnLit
                }
                val upTap = timeMs in 850L until 1_450L
                val rightTap = timeMs in 2_450L until 3_050L
                if (upTap) {
                    bottomBg[0] = brightWhite; bottomFg[0] = palette.bg; bottomGlow[0] = brightWhite
                }
                if (rightTap) {
                    bottomBg[3] = brightWhite; bottomFg[3] = palette.bg; bottomGlow[3] = brightWhite
                }
                primaryFinger = { m ->
                    val pUp = m.touchPointOf(ApcTarget.Bottom(0))
                    val pRight = m.touchPointOf(ApcTarget.Bottom(3))
                    when {
                        timeMs < 850L -> {
                            val k = easeInOut(timeMs / 850f)
                            val p0 = m.touchPointOf(ApcTarget.Pad(4, 1))
                            FingerPose(lerp(p0.x, pUp.x, k), lerp(p0.y, pUp.y, k), FingerPhase.HOVER, alpha = fingerAlpha)
                        }
                        upTap -> FingerPose(pUp.x, pUp.y, FingerPhase.PRESS, tapPulse = (timeMs - 850L) / 600f, badge = "PRESET ▲", alpha = fingerAlpha)
                        timeMs < 2_450L -> {
                            val k = easeInOut((timeMs - 1_450L) / 1_000f)
                            FingerPose(lerp(pUp.x, pRight.x, k), lerp(pUp.y, pRight.y, k), FingerPhase.HOVER, alpha = fingerAlpha)
                        }
                        rightTap -> FingerPose(pRight.x, pRight.y, FingerPhase.PRESS, tapPulse = (timeMs - 2_450L) / 600f, badge = "PAGE ▶", alpha = fingerAlpha)
                        else -> FingerPose(pRight.x, pRight.y, FingerPhase.HOVER, alpha = fingerAlpha)
                    }
                }
                caption = when {
                    timeMs >= 2_550L -> "◀ / ▶ paginate Scenes, Track Sequencer & Drum Sequencer when available"
                    upTap -> "▲ / ▼ step presets & kits on the selected track"
                    else -> "Bottom-left arrows: ▲/▼ step presets · blinking ◀/▶ paginate"
                }
            }

            else -> { // kn_shortcuts (Pan -> Arp, Send -> Global, Device -> Edit)
                fillTracksAnd4RowMeters(selectedTrackCol = 1)
                val panLit = timeMs in 800L until 1_900L
                val sendLit = timeMs in 1_900L until 3_100L
                val devLit = timeMs >= 3_100L
                bottomBg[5] = if (panLit) brightWhite else redBtnLit
                bottomFg[5] = if (panLit) palette.bg else brightWhite
                if (panLit) bottomGlow[5] = brightWhite
                bottomBg[6] = if (sendLit) brightWhite else redBtnLit
                bottomFg[6] = if (sendLit) palette.bg else brightWhite
                if (sendLit) bottomGlow[6] = brightWhite
                bottomBg[7] = if (devLit) brightWhite else redBtnLit
                bottomFg[7] = if (devLit) palette.bg else brightWhite
                if (devLit) bottomGlow[7] = brightWhite
                primaryFinger = { m ->
                    val pPan = m.touchPointOf(ApcTarget.Bottom(5))
                    val pSend = m.touchPointOf(ApcTarget.Bottom(6))
                    val pDev = m.touchPointOf(ApcTarget.Bottom(7))
                    when {
                        timeMs < 800L -> {
                            val k = easeInOut(timeMs / 800f)
                            val p0 = m.touchPointOf(ApcTarget.Pad(4, 5))
                            FingerPose(lerp(p0.x, pPan.x, k), lerp(p0.y, pPan.y, k), FingerPhase.HOVER, alpha = fingerAlpha)
                        }
                        timeMs < 1_350L -> FingerPose(pPan.x, pPan.y, FingerPhase.PRESS, tapPulse = (timeMs - 800L) / 550f, badge = "ARP", alpha = fingerAlpha)
                        timeMs < 1_900L -> {
                            val k = easeInOut((timeMs - 1_350L) / 550f)
                            FingerPose(lerp(pPan.x, pSend.x, k), lerp(pPan.y, pSend.y, k), FingerPhase.HOVER, alpha = fingerAlpha)
                        }
                        timeMs < 2_500L -> FingerPose(pSend.x, pSend.y, FingerPhase.PRESS, tapPulse = (timeMs - 1_900L) / 600f, badge = "GLOBAL", alpha = fingerAlpha)
                        timeMs < 3_100L -> {
                            val k = easeInOut((timeMs - 2_500L) / 600f)
                            FingerPose(lerp(pSend.x, pDev.x, k), lerp(pSend.y, pDev.y, k), FingerPhase.HOVER, alpha = fingerAlpha)
                        }
                        timeMs < 3_700L -> FingerPose(pDev.x, pDev.y, FingerPhase.PRESS, tapPulse = (timeMs - 3_100L) / 600f, badge = "EDIT", alpha = fingerAlpha)
                        else -> FingerPose(pDev.x, pDev.y, FingerPhase.HOVER, alpha = fingerAlpha)
                    }
                }
                caption = when {
                    devLit -> "Device (under T8) jumps straight to FM-1 Edit view"
                    sendLit -> "Send (under T7) jumps straight to FM-1 Global pages"
                    panLit -> "Pan (under T6) jumps straight to FM-1 Arp / Players"
                    else -> "View shortcuts: Pan → Arp · Send → Global · Device → Edit"
                }
            }
        }

        GuideTab.TRANSPORT -> when (actionId) {
            "tr_playrec" -> {
                fillTracksAnd2RowMeters(selectedTrackCol = 1)
                fillScenes(activeIdx = 1, filled = setOf(1, 2, 3, 4))
                softBg[0] = brightWhite; softFg[0] = palette.bg
                val playing = timeMs >= 1_050L
                val recording = timeMs >= 2_950L
                val beatOn = ((timeMs % 500L) < 160L)
                if (playing && beatOn) {
                    stopAllBg = brightWhite; stopAllFg = palette.bg; stopAllGlow = brightWhite
                    rightBg[3] = brightWhite; rightFg[3] = palette.bg; rightGlow[3] = brightWhite
                }
                if (recording && beatOn) {
                    softBg[3] = redConfirm; softFg[3] = Color.White; softGlow[3] = redConfirm
                    rightBg[4] = redConfirm; rightFg[4] = Color.White; rightGlow[4] = redConfirm
                }
                primaryFinger = { m ->
                    val pPlay = m.touchPointOf(ApcTarget.RightCtrl(3))
                    val pRec = m.touchPointOf(ApcTarget.RightCtrl(4))
                    when {
                        timeMs < 800L -> {
                            val k = easeInOut(timeMs / 800f)
                            val p0 = m.touchPointOf(ApcTarget.Knob(6))
                            FingerPose(lerp(p0.x, pPlay.x, k), lerp(p0.y, pPlay.y, k), FingerPhase.HOVER, alpha = fingerAlpha)
                        }
                        timeMs < 1_400L -> FingerPose(pPlay.x, pPlay.y, FingerPhase.PRESS, tapPulse = (timeMs - 800L) / 600f, badge = "PLAY", alpha = fingerAlpha)
                        timeMs < 2_700L -> {
                            val k = easeInOut((timeMs - 1_400L) / 1_300f)
                            FingerPose(lerp(pPlay.x, pRec.x, k), lerp(pPlay.y, pRec.y, k), FingerPhase.HOVER, alpha = fingerAlpha)
                        }
                        timeMs < 3_300L -> FingerPose(pRec.x, pRec.y, FingerPhase.PRESS, tapPulse = (timeMs - 2_700L) / 600f, badge = "REC ●", alpha = fingerAlpha)
                        else -> FingerPose(pRec.x, pRec.y, FingerPhase.HOVER, alpha = fingerAlpha)
                    }
                }
                caption = when {
                    recording -> "Live Recording — Rec Arm & Stop All blink in BPM unison"
                    playing -> "Playing — Stop All pulses white at FM-1's BPM"
                    else -> "Play ▶/❚❚ and Rec ● sit on the right under K7 & K8"
                }
            }

            "tr_rec_hold" -> {
                fillTracksAnd2RowMeters(selectedTrackCol = 1)
                fillScenes(activeIdx = 1, filled = setOf(1, 2, 3, 4))
                softBg[0] = brightWhite; softFg[0] = palette.bg
                rightBg[4] = redConfirm; rightFg[4] = Color.White; rightGlow[4] = redConfirm
                holdAnchor = HoldAnchor(ApcTarget.RightCtrl(4), "HOLD ●")
                knobLabels = listOf("K1 FX1", "K2 FX2", "K3 PAN", "K4 LVL", "K5 CLK", "K6 CNT", "K7 QNT", "K8 MOD")
                val sweep = (sin(timeMs / 430.0) * 0.35 + 0.50).toFloat()
                knobValues[5] = sweep
                knobHighlightMask = 1 shl 5
                primaryFinger = { m ->
                    val kCnt = m.touchPointOf(ApcTarget.Knob(5))
                    FingerPose(kCnt.x, kCnt.y, FingerPhase.PRESS, badge = "COUNT", alpha = fingerAlpha)
                }
                caption = "Hold ● or Rec Arm → K5–K8 edit CLICK, COUNT, QUANT & MODE (release won't record)"
            }

            "tr_sustain" -> {
                fillTracksAnd2RowMeters(selectedTrackCol = 1)
                fillScenes(activeIdx = 1, filled = setOf(1, 2, 3, 4))
                softBg[0] = brightWhite; softFg[0] = palette.bg
                val armed = timeMs in 1_050L until 2_450L
                val latched = timeMs >= 2_450L
                if (latched || (armed && arrowBlinkOn)) {
                    rightBg[0] = brightWhite; rightFg[0] = palette.bg; rightGlow[0] = brightWhite
                }
                primaryFinger = { m ->
                    val pSus = m.touchPointOf(ApcTarget.RightCtrl(0))
                    when {
                        timeMs < 800L -> {
                            val k = easeInOut(timeMs / 800f)
                            val p0 = m.touchPointOf(ApcTarget.Knob(4))
                            FingerPose(lerp(p0.x, pSus.x, k), lerp(p0.y, pSus.y, k), FingerPhase.HOVER, alpha = fingerAlpha)
                        }
                        timeMs < 1_400L -> FingerPose(pSus.x, pSus.y, FingerPhase.PRESS, tapPulse = (timeMs - 800L) / 600f, badge = "ARM SUS", alpha = fingerAlpha)
                        else -> FingerPose(pSus.x, pSus.y, FingerPhase.HOVER, badge = if (latched) "HOLDING" else null, alpha = fingerAlpha)
                    }
                }
                caption = when {
                    latched -> "Sustain latched ON — keys hold hands-free until tapped again"
                    armed -> "Sustain ARMED (blinking) — play any chord on the keys to latch"
                    else -> "Tap Sustain once (under K5) to arm latching sustain"
                }
            }

            "tr_vel" -> {
                fillTracksAnd4RowMeters(selectedTrackCol = 1)
                val active = timeMs >= 1_200L
                if (active) {
                    bottomBg[4] = brightWhite; bottomFg[4] = palette.bg; bottomGlow[4] = brightWhite
                } else {
                    bottomBg[4] = redBtnLit; bottomFg[4] = brightWhite
                }
                primaryFinger = { m ->
                    val pVol = m.touchPointOf(ApcTarget.Bottom(4))
                    when {
                        timeMs < 950L -> {
                            val k = easeInOut(timeMs / 950f)
                            val p0 = m.touchPointOf(ApcTarget.Pad(4, 4))
                            FingerPose(lerp(p0.x, pVol.x, k), lerp(p0.y, pVol.y, k), FingerPhase.HOVER, alpha = fingerAlpha)
                        }
                        timeMs < 1_600L -> FingerPose(pVol.x, pVol.y, FingerPhase.PRESS, tapPulse = (timeMs - 950L) / 650f, badge = "FIXED VEL", alpha = fingerAlpha)
                        else -> FingerPose(pVol.x, pVol.y, FingerPhase.HOVER, alpha = fingerAlpha)
                    }
                }
                caption = if (active) "Volume lit white → Fixed Velocity ON (matches FM-1's built-in keys)" else "Tap Volume (bottom row under T5, right of ▶) to fix key velocity"
            }

            else -> { // tr_stop
                fillTracksAnd2RowMeters(selectedTrackCol = 1)
                fillScenes(activeIdx = 1, filled = setOf(1, 2, 3, 4))
                softBg[0] = brightWhite; softFg[0] = palette.bg
                val inPanicPhase = timeMs >= 2_200L
                val stopPressed = timeMs in 950L until 1_550L
                val panicPressed = timeMs in 2_850L until 3_500L
                if (inPanicPhase) {
                    rightBg[5] = brightWhite; rightFg[5] = palette.bg; rightGlow[5] = brightWhite
                    holdAnchor = HoldAnchor(ApcTarget.RightCtrl(5), "HOLD SHIFT")
                }
                if (stopPressed || panicPressed) {
                    stopAllBg = if (panicPressed) redConfirm else brightWhite
                    stopAllFg = if (panicPressed) Color.White else palette.bg
                    stopAllGlow = stopAllBg
                }
                primaryFinger = { m ->
                    val pStop = m.touchPointOf(ApcTarget.StopAll)
                    when {
                        timeMs < 950L -> {
                            val k = easeInOut(timeMs / 950f)
                            val p0 = m.touchPointOf(ApcTarget.SoftKey(4))
                            FingerPose(lerp(p0.x, pStop.x, k), lerp(p0.y, pStop.y, k), FingerPhase.HOVER, alpha = fingerAlpha)
                        }
                        stopPressed -> FingerPose(pStop.x, pStop.y, FingerPhase.PRESS, tapPulse = (timeMs - 950L) / 600f, badge = "STOP", alpha = fingerAlpha)
                        panicPressed -> FingerPose(pStop.x, pStop.y, FingerPhase.PRESS, tapPulse = (timeMs - 2_850L) / 650f, badge = "PANIC!", alpha = fingerAlpha)
                        else -> FingerPose(pStop.x, pStop.y, FingerPhase.HOVER, alpha = fingerAlpha)
                    }
                }
                caption = when {
                    panicPressed -> "Shift + Stop All sends All-Notes-Off Panic"
                    inPanicPhase -> "Hold Shift (right of Stop All) + tap Stop All for Panic"
                    stopPressed -> "Stop All stops playback, clears sustain & opens Track Sequencer"
                    else -> "Tap Stop All Clips to stop & enter the 16-step Sequencer"
                }
            }
        }
    }

    val softKeys = List(5) { r ->
        ButtonVisual(
            bg = softBg[r],
            fg = softFg[r],
            border = if (softGlow[r] != null) brightWhite else palette.line,
            label = softLabels[r],
            activeGlow = softGlow[r],
        )
    }
    val stopAllBtn = ButtonVisual(
        bg = stopAllBg,
        fg = stopAllFg,
        border = if (stopAllGlow != null) brightWhite else palette.line,
        label = "STOP",
        activeGlow = stopAllGlow,
    )
    val bottomBtns = List(8) { c ->
        ButtonVisual(
            bg = bottomBg[c],
            fg = bottomFg[c],
            border = if (bottomGlow[c] != null) brightWhite else Color(0xFF6B3238),
            label = bottomLabels[c],
            activeGlow = bottomGlow[c],
        )
    }
    val rightCtrlBtns = List(6) { i ->
        ButtonVisual(
            bg = rightBg[i],
            fg = rightFg[i],
            border = if (rightGlow[i] != null) brightWhite else palette.line,
            label = rightLabels[i],
            activeGlow = rightGlow[i],
        )
    }

    return ApcFrameState(
        pads = pads,
        softKeys = softKeys,
        stopAllBtn = stopAllBtn,
        bottomBtns = bottomBtns,
        rightCtrlBtns = rightCtrlBtns,
        knobValues = knobValues,
        knobLabels = knobLabels,
        knobHighlightMask = knobHighlightMask,
        shiftKnobsActive = shiftKnobsActive,
        primaryFinger = primaryFinger,
        holdAnchor = holdAnchor,
        statusCaption = caption,
    )
}

private fun easeInOut(x: Float): Float {
    val t = x.coerceIn(0f, 1f)
    return t * t * (3f - 2f * t)
}

private fun lerp(a: Float, b: Float, t: Float): Float = a + (b - a) * t

@Preview(
    name = "LOOM-8 Visual Guide — Real APC Layout",
    device = "spec:width=854dp,height=390dp,dpi=320",
)
@Composable
private fun LoomGuideOverlayPreview() {
    LOOM8ControlTheme {
        LoomGuideOverlay(themeIx = 2, onDismiss = {})
    }
}

@Preview(
    name = "LOOM-8 Visual Guide — Pattern Clone Fingers",
    device = "spec:width=854dp,height=390dp,dpi=320",
)
@Composable
private fun LoomGuideClonePreview() {
    LOOM8ControlTheme {
        val palette = loomPaletteFor(2)
        val theme = LcpConstants.themeAt(2)
        val frame = buildFrame(
            tab = GuideTab.PATTERNS,
            actionId = "pat_clone",
            timeMs = 1_700L,
            inLoopPause = false,
            palette = palette,
            theme = theme,
        )
        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(palette.bg)
                .padding(12.dp),
        ) {
            ApcHardwareCanvas(
                frame = frame,
                highlightZone = null,
                palette = palette,
                accent = theme.ink[1].toComposeColor(),
                modifier = Modifier.fillMaxSize(),
            )
        }
    }
}
