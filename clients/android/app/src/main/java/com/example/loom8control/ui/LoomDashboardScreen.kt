package com.example.loom8control.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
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
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.loom8control.engine.ActiveFm1Transport
import com.example.loom8control.engine.AuxTrackButtonUi
import com.example.loom8control.engine.HeaderPillUi
import com.example.loom8control.engine.KnobCellUi
import com.example.loom8control.engine.LinkStatus
import com.example.loom8control.engine.LoomDashboardState
import com.example.loom8control.engine.TrackRowUi
import com.example.loom8control.engine.TrackStatusKind
import com.example.loom8control.protocol.LcpConstants
import com.example.loom8control.ui.theme.LOOM8ControlTheme
import kotlin.math.abs
import kotlin.math.max

/**
 * Pure FM-1-mimetic landscape dashboard reproducing TouchOSC v0.9 (`build_tosc.py` 960x432)
 * using LOOM-8's exact Barlow Semi Condensed firmware typography (`tnum` tabular figures).
 */
@Composable
fun LoomDashboardScreen(
    state: LoomDashboardState,
    activeTransport: ActiveFm1Transport = ActiveFm1Transport.NONE,
    bridgeStopped: Boolean = false,
    onSelectAuxTrack: (Int) -> Unit = {},
    onOpenDevices: () -> Unit,
    onOpenSettings: () -> Unit,
    onOpenGuide: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val palette = remember(state.themeIx) { loomPaletteFor(state.themeIx) }

    Column(
        modifier = modifier
            .fillMaxSize()
            .background(palette.bg)
            .safeDrawingPadding()
            .padding(horizontal = 14.dp, vertical = 8.dp),
    ) {
        HeaderBar(
            state = state,
            activeTransport = activeTransport,
            bridgeStopped = bridgeStopped,
            palette = palette,
            onOpenDevices = onOpenDevices,
            onOpenSettings = onOpenSettings,
            onOpenGuide = onOpenGuide,
        )

        Spacer(modifier = Modifier.height(8.dp))

        BoxWithConstraints(
            modifier = Modifier
                .fillMaxWidth()
                .weight(1f),
        ) {
            if (maxWidth >= maxHeight) {
                Row(
                    modifier = Modifier.fillMaxSize(),
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    TrackColumn(
                        tracks = state.tracks,
                        auxTracks = state.auxTracks,
                        palette = palette,
                        onSelectAuxTrack = onSelectAuxTrack,
                        modifier = Modifier
                            .fillMaxHeight()
                            .weight(0.285f),
                    )

                    KnobArea(
                        state = state,
                        palette = palette,
                        onFooterClick = {
                            if (state.linkStatus != LinkStatus.LINKED || bridgeStopped) onOpenDevices()
                        },
                        modifier = Modifier
                            .fillMaxHeight()
                            .weight(0.715f),
                    )
                }
            } else {
                Column(
                    modifier = Modifier.fillMaxSize(),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    KnobArea(
                        state = state,
                        palette = palette,
                        onFooterClick = {
                            if (state.linkStatus != LinkStatus.LINKED || bridgeStopped) onOpenDevices()
                        },
                        modifier = Modifier
                            .fillMaxWidth()
                            .weight(0.55f),
                    )
                    TrackColumn(
                        tracks = state.tracks,
                        auxTracks = state.auxTracks,
                        palette = palette,
                        onSelectAuxTrack = onSelectAuxTrack,
                        modifier = Modifier
                            .fillMaxWidth()
                            .weight(0.45f),
                    )
                }
            }
        }
    }
}

@Composable
private fun HeaderBar(
    state: LoomDashboardState,
    activeTransport: ActiveFm1Transport,
    bridgeStopped: Boolean,
    palette: LoomUiPalette,
    onOpenDevices: () -> Unit,
    onOpenSettings: () -> Unit,
    onOpenGuide: () -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .height(34.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        // Track pill (e.g. "T2")
        Box(
            modifier = Modifier
                .height(30.dp)
                .widthIn(min = 52.dp)
                .clip(RoundedCornerShape(12.dp))
                .background(state.headerTrackBgRgb.toComposeColor())
                .padding(horizontal = 10.dp),
            contentAlignment = Alignment.Center,
        ) {
            Text(
                text = state.headerTrackText,
                color = palette.bg,
                fontSize = 17.sp,
                fontWeight = FontWeight.Bold,
                maxLines = 1,
                softWrap = false,
            )
        }

        Spacer(modifier = Modifier.width(8.dp))

        // Page title box (e.g. "Envelope")
        Box(
            modifier = Modifier
                .height(30.dp)
                .widthIn(min = 122.dp, max = 152.dp)
                .clip(RoundedCornerShape(6.dp))
                .background(palette.panel)
                .border(1.dp, palette.line, RoundedCornerShape(6.dp))
                .padding(horizontal = 10.dp),
            contentAlignment = Alignment.Center,
        ) {
            Text(
                text = state.headerPageText,
                color = palette.text,
                fontSize = 16.sp,
                fontWeight = FontWeight.Bold,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }

        Spacer(modifier = Modifier.width(12.dp))

        // Sound/preset name + engine tag
        Row(
            modifier = Modifier.weight(1f),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = state.headerSoundText,
                color = palette.text,
                fontSize = 17.sp,
                fontWeight = FontWeight.SemiBold,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f, fill = false),
            )
            if (state.headerEngineText.isNotEmpty()) {
                Spacer(modifier = Modifier.width(12.dp))
                Text(
                    text = state.headerEngineText,
                    color = palette.dim,
                    fontSize = 14.sp,
                    fontWeight = FontWeight.Medium,
                    maxLines = 1,
                )
            }
        }

        Spacer(modifier = Modifier.width(8.dp))

        // Compact status pills: Mode, (VEL when fixed), SUS, REC, PLAY
        Row(
            horizontalArrangement = Arrangement.spacedBy(5.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            StatusPill(pill = state.modePill, minWidthDp = 58)
            if (state.fixedVelocity) {
                StatusPill(
                    pill = HeaderPillUi(
                        text = "VEL",
                        bgRgb = LcpConstants.themeAt(state.themeIx).text,
                        fgRgb = LcpConstants.themeAt(state.themeIx).bg,
                    ),
                    minWidthDp = 40,
                )
            }
            StatusPill(pill = state.susPill, minWidthDp = 42)
            StatusPill(pill = state.recPill, minWidthDp = 44)
            StatusPill(pill = state.playPill, minWidthDp = 34)
        }

        Spacer(modifier = Modifier.width(8.dp))

        // Scene, BPM & Link indicator — tappable to open Devices & Bridge
        Row(
            modifier = Modifier
                .clip(RoundedCornerShape(6.dp))
                .clickable(
                    interactionSource = remember { MutableInteractionSource() },
                    indication = null,
                    onClick = onOpenDevices,
                )
                .padding(horizontal = 4.dp, vertical = 2.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text(
                text = state.sceneText,
                color = when {
                    state.linkStatus != LinkStatus.LINKED && state.linkStatus != LinkStatus.SYNCING -> palette.faint
                    state.sceneActiveHighlight -> palette.text
                    else -> palette.dim
                },
                fontSize = 17.sp,
                fontWeight = FontWeight.SemiBold,
                maxLines = 1,
                textAlign = TextAlign.End,
                modifier = Modifier.widthIn(min = 34.dp),
            )

            Text(
                text = state.bpmText,
                color = palette.text,
                fontSize = 18.sp,
                fontWeight = FontWeight.SemiBold,
                maxLines = 1,
                textAlign = TextAlign.End,
                modifier = Modifier.widthIn(min = 48.dp),
            )

            // Compact live link pill (dot + USB/BLE/OFF)
            Row(
                modifier = Modifier
                    .height(24.dp)
                    .clip(RoundedCornerShape(5.dp))
                    .background(palette.panel)
                    .border(1.dp, palette.line, RoundedCornerShape(5.dp))
                    .padding(horizontal = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(5.dp),
            ) {
                Box(
                    modifier = Modifier
                        .size(8.dp)
                        .clip(CircleShape)
                        .background(if (bridgeStopped) palette.faint else state.linkDotRgb.toComposeColor()),
                )
                val linkTag = when {
                    bridgeStopped -> "OFF"
                    activeTransport == ActiveFm1Transport.USB -> "USB"
                    activeTransport == ActiveFm1Transport.BLUETOOTH -> "BLE"
                    else -> "LINK"
                }
                Text(
                    text = linkTag,
                    color = if (state.linkStatus == LinkStatus.LINKED && !bridgeStopped) palette.text else palette.dim,
                    fontSize = 10.sp,
                    fontWeight = FontWeight.Bold,
                    letterSpacing = 0.4.sp,
                    maxLines = 1,
                )
            }
        }

        Spacer(modifier = Modifier.width(5.dp))

        // Quiet FM-1-styled sliders button for Controller Settings
        Box(
            modifier = Modifier
                .size(24.dp)
                .clip(RoundedCornerShape(5.dp))
                .background(palette.panel)
                .border(1.dp, palette.line, RoundedCornerShape(5.dp))
                .clickable(onClick = onOpenSettings),
            contentAlignment = Alignment.Center,
        ) {
            Canvas(modifier = Modifier.size(12.dp)) {
                val stroke = 1.4.dp.toPx()
                val ys = listOf(size.height * 0.22f, size.height * 0.50f, size.height * 0.78f)
                val knobs = listOf(size.width * 0.30f, size.width * 0.72f, size.width * 0.45f)
                ys.forEachIndexed { idx, y ->
                    drawLine(
                        color = palette.dim,
                        start = Offset(0f, y),
                        end = Offset(size.width, y),
                        strokeWidth = stroke,
                    )
                    drawCircle(
                        color = palette.text,
                        radius = 1.8.dp.toPx(),
                        center = Offset(knobs[idx], y),
                    )
                }
            }
        }

        Spacer(modifier = Modifier.width(5.dp))

        // Quiet FM-1-styled "?" badge to open the interactive Visual Guide
        Box(
            modifier = Modifier
                .size(24.dp)
                .clip(RoundedCornerShape(5.dp))
                .background(palette.panel)
                .border(1.dp, palette.line, RoundedCornerShape(5.dp))
                .clickable(onClick = onOpenGuide),
            contentAlignment = Alignment.Center,
        ) {
            Text(
                text = "?",
                color = palette.dim,
                fontSize = 13.sp,
                fontWeight = FontWeight.Bold,
                maxLines = 1,
            )
        }
    }
}

@Composable
private fun StatusPill(
    pill: HeaderPillUi,
    minWidthDp: Int,
) {
    Box(
        modifier = Modifier
            .height(24.dp)
            .widthIn(min = minWidthDp.dp)
            .clip(RoundedCornerShape(5.dp))
            .background(pill.bgRgb.toComposeColor())
            .padding(horizontal = 6.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = pill.text,
            color = pill.fgRgb.toComposeColor(),
            fontSize = 12.sp,
            fontWeight = FontWeight.SemiBold,
            letterSpacing = 0.3.sp,
            maxLines = 1,
            softWrap = false,
        )
    }
}

@Composable
private fun TrackColumn(
    tracks: List<TrackRowUi>,
    auxTracks: List<AuxTrackButtonUi>,
    palette: LoomUiPalette,
    onSelectAuxTrack: (Int) -> Unit,
    modifier: Modifier = Modifier,
) {
    Column(
        modifier = modifier
            .clip(RoundedCornerShape(10.dp))
            .background(palette.panel)
            .padding(horizontal = 6.dp, vertical = 6.dp),
        verticalArrangement = Arrangement.spacedBy(3.dp),
    ) {
        for (row in tracks) {
            TrackRowItem(
                row = row,
                palette = palette,
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f),
            )
        }
        if (auxTracks.isNotEmpty()) {
            AuxTrackRow(
                auxTracks = auxTracks,
                palette = palette,
                onSelectAuxTrack = onSelectAuxTrack,
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(0.85f),
            )
        }
    }
}

@Composable
private fun AuxTrackRow(
    auxTracks: List<AuxTrackButtonUi>,
    palette: LoomUiPalette,
    onSelectAuxTrack: (Int) -> Unit,
    modifier: Modifier = Modifier,
) {
    Row(
        modifier = modifier.padding(top = 2.dp),
        horizontalArrangement = Arrangement.spacedBy(4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        for (aux in auxTracks) {
            val bg = if (aux.isSelected) palette.aux else palette.panel2
            val fg = if (aux.isSelected) palette.bg else palette.dim
            val shape = RoundedCornerShape(5.dp)
            Box(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxHeight()
                    .clip(shape)
                    .background(bg)
                    .then(
                        if (!aux.isSelected) Modifier.border(1.dp, palette.line, shape) else Modifier,
                    )
                    .clickable { onSelectAuxTrack(aux.trackId0) },
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    text = aux.label,
                    color = fg,
                    fontSize = 11.sp,
                    fontWeight = if (aux.isSelected) FontWeight.Bold else FontWeight.SemiBold,
                    letterSpacing = 0.2.sp,
                    maxLines = 1,
                    softWrap = false,
                )
            }
        }
    }
}

@Composable
private fun TrackRowItem(
    row: TrackRowUi,
    palette: LoomUiPalette,
    modifier: Modifier = Modifier,
) {
    val ink = row.inkRgb.toComposeColor()
    val rowBg = if (row.isSelected) palette.panel2 else palette.panel
    val meterBg = if (row.isSelected) palette.bg else palette.panel2
    val numColor = when {
        row.isSelected -> palette.text
        row.isEffectivelyMuted -> palette.faint
        else -> palette.dim
    }
    val statusColor = when (row.statusKind) {
        TrackStatusKind.SOLO -> palette.text
        TrackStatusKind.MUTE -> palette.rec
        TrackStatusKind.WET -> palette.dim
        TrackStatusKind.NONE -> Color.Transparent
    }

    Row(
        modifier = modifier
            .clip(RoundedCornerShape(6.dp))
            .background(rowBg)
            .padding(horizontal = 5.dp, vertical = 2.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        // Left vertical activity bar (trk_mbar)
        Box(
            modifier = Modifier
                .width(4.dp)
                .fillMaxHeight(0.68f)
                .clip(RoundedCornerShape(2.dp))
                .background(if (row.meterNormalized > 0f) ink else Color.Transparent),
        )

        Spacer(modifier = Modifier.width(5.dp))

        // Track number (1..8)
        Text(
            text = row.trackNumber.toString(),
            color = numColor,
            fontSize = 16.sp,
            fontWeight = if (row.isSelected) FontWeight.Bold else FontWeight.Medium,
            textAlign = TextAlign.Center,
            maxLines = 1,
            modifier = Modifier.width(15.dp),
        )

        Spacer(modifier = Modifier.width(4.dp))

        // Pattern label (P1 / P2→3)
        Text(
            text = row.patternText,
            color = ink,
            fontSize = 15.sp,
            fontWeight = FontWeight.SemiBold,
            maxLines = 1,
            softWrap = false,
            modifier = Modifier.width(44.dp),
        )

        Spacer(modifier = Modifier.width(4.dp))

        // Track name + horizontal level meter bar
        Column(
            modifier = Modifier
                .weight(1f)
                .padding(end = 4.dp),
            verticalArrangement = Arrangement.Center,
        ) {
            Text(
                text = row.name,
                color = numColor,
                fontSize = 13.sp,
                lineHeight = 14.sp,
                fontWeight = if (row.isSelected) FontWeight.SemiBold else FontWeight.Medium,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Spacer(modifier = Modifier.height(3.dp))
            Canvas(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(6.dp),
            ) {
                val radius = CornerRadius(size.height / 2f, size.height / 2f)
                drawRoundRect(
                    color = meterBg,
                    topLeft = Offset.Zero,
                    size = size,
                    cornerRadius = radius,
                )
                if (row.meterNormalized > 0f) {
                    val fillW = max(size.height * 0.6f, size.width * row.meterNormalized).coerceAtMost(size.width)
                    drawRoundRect(
                        color = ink,
                        topLeft = Offset.Zero,
                        size = Size(fillW, size.height),
                        cornerRadius = radius,
                    )
                }
            }
        }

        // Right status tag (SOLO / MUTE / mute / wet)
        Text(
            text = row.statusText,
            color = statusColor,
            fontSize = 11.sp,
            fontWeight = FontWeight.SemiBold,
            textAlign = TextAlign.End,
            maxLines = 1,
            softWrap = false,
            modifier = Modifier.widthIn(min = 28.dp),
        )
    }
}

@Composable
private fun KnobArea(
    state: LoomDashboardState,
    palette: LoomUiPalette,
    onFooterClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val titleColor = if (state.shiftActive) palette.text else palette.dim

    Column(modifier = modifier) {
        KnobRowSection(
            title = state.row1Title,
            crumb = state.row1Crumb,
            titleColor = titleColor,
            knobs = state.row1Knobs,
            palette = palette,
            modifier = Modifier
                .fillMaxWidth()
                .weight(1f),
        )

        Spacer(modifier = Modifier.height(8.dp))

        KnobRowSection(
            title = state.row2Title,
            crumb = state.row2Crumb,
            titleColor = titleColor,
            knobs = state.row2Knobs,
            palette = palette,
            modifier = Modifier
                .fillMaxWidth()
                .weight(1f),
        )

        Spacer(modifier = Modifier.height(5.dp))

        Text(
            text = state.footerText,
            color = palette.dim,
            fontSize = 13.sp,
            fontWeight = FontWeight.Medium,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier
                .fillMaxWidth()
                .clickable(
                    interactionSource = remember { MutableInteractionSource() },
                    indication = null,
                    onClick = onFooterClick,
                )
                .padding(horizontal = 4.dp),
        )
    }
}

@Composable
private fun KnobRowSection(
    title: String,
    crumb: String,
    titleColor: Color,
    knobs: List<KnobCellUi>,
    palette: LoomUiPalette,
    modifier: Modifier = Modifier,
) {
    Column(modifier = modifier) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 4.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = title,
                color = titleColor,
                fontSize = 14.sp,
                fontWeight = FontWeight.SemiBold,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                text = crumb,
                color = palette.faint,
                fontSize = 12.sp,
                fontWeight = FontWeight.SemiBold,
                maxLines = 1,
            )
        }

        Spacer(modifier = Modifier.height(4.dp))

        Row(
            modifier = Modifier
                .fillMaxWidth()
                .weight(1f)
                .clip(RoundedCornerShape(10.dp))
                .background(palette.panel)
                .padding(vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            knobs.forEachIndexed { idx, knob ->
                if (idx > 0) {
                    Box(
                        modifier = Modifier
                            .width(1.dp)
                            .fillMaxHeight(0.84f)
                            .background(palette.line),
                    )
                }
                KnobCell(
                    knob = knob,
                    palette = palette,
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxHeight(),
                )
            }
        }
    }
}

@Composable
private fun KnobCell(
    knob: KnobCellUi,
    palette: LoomUiPalette,
    modifier: Modifier = Modifier,
) {
    val nameColor = when {
        knob.isTouched && knob.available && knob.isLinked -> Color.White
        !knob.isLinked || knob.available -> palette.dim
        else -> palette.faint
    }
    val valColor = when {
        !knob.isLinked -> palette.faint
        knob.isTouched && knob.available -> Color.White
        knob.isLiveLocked -> palette.rec
        else -> palette.text
    }
    val valFontSize = when {
        knob.valueText.length >= 9 -> 22.sp
        knob.valueText.length >= 7 -> 26.sp
        else -> 31.sp
    }

    Column(
        modifier = modifier.padding(horizontal = 12.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.SpaceBetween,
    ) {
        Text(
            text = knob.name,
            color = nameColor,
            fontSize = 16.sp,
            fontWeight = if (knob.isTouched) FontWeight.Bold else FontWeight.Medium,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            textAlign = TextAlign.Center,
        )

        Text(
            text = knob.valueText,
            color = valColor,
            fontSize = valFontSize,
            fontWeight = FontWeight.Bold,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            textAlign = TextAlign.Center,
        )

        KnobValueBar(
            knob = knob,
            palette = palette,
            modifier = Modifier
                .fillMaxWidth()
                .height(18.dp),
        )
    }
}

@Composable
private fun KnobValueBar(
    knob: KnobCellUi,
    palette: LoomUiPalette,
    modifier: Modifier = Modifier,
) {
    val fillColor = if (knob.isTouched) Color.White else knob.accentRgb.toComposeColor()

    Canvas(modifier = modifier) {
        val barH = size.height * 0.64f
        val barTop = (size.height - barH) / 2f
        val radius = CornerRadius(barH / 2f, barH / 2f)

        drawRoundRect(
            color = palette.panel2,
            topLeft = Offset(0f, barTop),
            size = Size(size.width, barH),
            cornerRadius = radius,
        )

        if (knob.showBar && knob.available && knob.isLinked) {
            val minCap = max(barH * 0.55f, 4.dp.toPx())
            if (knob.isBipolar) {
                val mid = size.width / 2f
                val ofs = (knob.normalizedValue - 0.5f) * size.width
                val fillW = max(minCap, abs(ofs))
                val fillX = if (ofs >= 0f) {
                    mid.coerceAtMost(size.width - fillW)
                } else {
                    (mid - fillW).coerceAtLeast(0f)
                }
                drawRoundRect(
                    color = fillColor,
                    topLeft = Offset(fillX, barTop),
                    size = Size(fillW, barH),
                    cornerRadius = radius,
                )
            } else {
                val fillW = max(minCap, knob.normalizedValue * size.width).coerceAtMost(size.width)
                drawRoundRect(
                    color = fillColor,
                    topLeft = Offset(0f, barTop),
                    size = Size(fillW, barH),
                    cornerRadius = radius,
                )
            }
        }

        val liveNorm = knob.liveNormalizedValue
        if (knob.isLiveLocked && liveNorm != null && knob.showBar && knob.isLinked) {
            val markerW = 7.dp.toPx()
            val markerH = size.height
            val markerX = (liveNorm * (size.width - markerW)).coerceIn(0f, size.width - markerW)
            drawRoundRect(
                color = palette.rec,
                topLeft = Offset(markerX, 0f),
                size = Size(markerW, markerH),
                cornerRadius = CornerRadius(markerW / 2f, markerW / 2f),
            )
        }
    }
}

// -----------------------------------------------------------------------------
// Previews (mirrors docs/img/touchosc-v09-preview.png with Barlow Semi Condensed)
// -----------------------------------------------------------------------------

private fun sampleLinkedState(themeIx: Int = 2): LoomDashboardState {
    val th = LcpConstants.themeAt(themeIx)
    val t2 = th.ink[1]
    return LoomDashboardState(
        themeIx = themeIx,
        linkStatus = LinkStatus.LINKED,
        fwVersion = "v0.34",
        rxCount = 1240,
        headerTrackText = "T2",
        headerTrackBgRgb = t2,
        headerPageText = "Envelope",
        headerSoundText = "warm bass *",
        headerEngineText = "knit",
        modePill = HeaderPillUi("SCNS 1", th.panel, th.dim),
        susPill = HeaderPillUi("SUS", th.text, th.bg),
        recPill = HeaderPillUi("REC", th.rec, th.text),
        playPill = HeaderPillUi("▶", th.panel2, th.text),
        sceneText = "S1→4",
        sceneActiveHighlight = true,
        bpmText = "126.0",
        linkDotRgb = LcpConstants.STATUS_OK,
        tracks = listOf(
            TrackRowUi(1, false, "P1", "808 kit", th.ink[0], false, 0.81f, "", TrackStatusKind.NONE),
            TrackRowUi(2, true, "P2→3", "warm bass", th.ink[1], false, 0.67f, "", TrackStatusKind.NONE),
            TrackRowUi(3, false, "P1", "bell pad", th.ink[2], false, 0.44f, "", TrackStatusKind.NONE),
            TrackRowUi(4, false, "P4", "acid 303", th.faint, true, 0f, "mute", TrackStatusKind.MUTE),
            TrackRowUi(5, false, "P2", "chord stab", th.faint, true, 0f, "mute", TrackStatusKind.MUTE),
            TrackRowUi(6, false, "P1", "pluck", th.ink[5], false, 0.54f, "", TrackStatusKind.NONE),
            TrackRowUi(7, false, "P3", "break", th.ink[6], false, 0f, "", TrackStatusKind.NONE),
            TrackRowUi(8, false, "P1", "ext synth", th.ink[7], false, 0f, "", TrackStatusKind.NONE),
        ),
        row1Title = "FX > Sends",
        row1Crumb = "K1–K4",
        row2Title = "ENV > Envelope",
        row2Crumb = "K5–K8",
        shiftActive = false,
        fixedVelocity = true,
        row1Knobs = listOf(
            KnobCellUi(1, "fx I", "24%", true, true, false, false, true, 31f / 127f, null, t2),
            KnobCellUi(2, "fx II", "12%", true, true, false, false, true, 15f / 127f, null, t2),
            KnobCellUi(3, "pan", "+14", true, true, false, true, true, 78f / 127f, null, t2),
            KnobCellUi(4, "level", "0 dB", true, true, false, false, true, 100f / 127f, null, t2),
        ),
        row2Knobs = listOf(
            KnobCellUi(5, "attack", "1 ms", true, true, false, false, true, 4f / 159f, null, t2),
            KnobCellUi(6, "decay", "331 ms", true, true, true, false, true, 72f / 159f, 52f / 159f, t2),
            KnobCellUi(7, "sustain", "87%", true, true, false, false, true, 110f / 127f, null, t2, isTouched = true),
            KnobCellUi(8, "release", "18 ms", true, true, false, false, true, 24f / 159f, null, t2),
        ),
        footerText = "T2 knit  >  P2  >  S1",
    )
}

@Preview(
    name = "LOOM-8 Dashboard — B/W (Barlow Semi Condensed)",
    widthDp = 960,
    heightDp = 432,
)
@Composable
fun LoomDashboardBwPreview() {
    LOOM8ControlTheme {
        LoomDashboardScreen(
            state = sampleLinkedState(themeIx = 2),
            activeTransport = ActiveFm1Transport.USB,
            onOpenDevices = {},
            onOpenSettings = {},
            onOpenGuide = {},
        )
    }
}

@Preview(
    name = "LOOM-8 Dashboard — Tape Deck Theme",
    widthDp = 960,
    heightDp = 432,
)
@Composable
fun LoomDashboardTapeDeckPreview() {
    LOOM8ControlTheme {
        LoomDashboardScreen(
            state = sampleLinkedState(themeIx = 0),
            activeTransport = ActiveFm1Transport.BLUETOOTH,
            onOpenDevices = {},
            onOpenSettings = {},
            onOpenGuide = {},
        )
    }
}

@Preview(
    name = "LOOM-8 Dashboard — Blueprint Theme",
    widthDp = 960,
    heightDp = 432,
)
@Composable
fun LoomDashboardBlueprintPreview() {
    LOOM8ControlTheme {
        LoomDashboardScreen(
            state = sampleLinkedState(themeIx = 1),
            activeTransport = ActiveFm1Transport.USB,
            onOpenDevices = {},
            onOpenSettings = {},
            onOpenGuide = {},
        )
    }
}
