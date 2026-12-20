package com.local.birdcam

import androidx.camera.view.PreviewView
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectDragGestures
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
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.Lens
import androidx.compose.material.icons.filled.Remove
import androidx.compose.material.icons.filled.Tune
import androidx.compose.material.icons.filled.Visibility
import androidx.compose.material.icons.filled.VisibilityOff
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathFillType
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlin.math.roundToInt
import androidx.compose.ui.viewinterop.AndroidView

enum class CameraPhase {
    DISARMED, SETTLING, ARMED
}

@Composable
fun BirdcamStudio(
    previewView: PreviewView,
    lensName: String,
    lensSwitchEnabled: Boolean,
    previewAspectRatio: Float,
    phase: CameraPhase,
    remain: Float,
    shutter: String,
    iso: Int,
    meanLuma: Int,
    clippedHighlightPercent: Float,
    diopter: Float,
    progress: Int,
    marks: List<Float>,
    threshold: Int,
    delay: Float,
    roi: Roi,
    shots: Int,
    sessionText: String,
    warn: Boolean,
    lensNote: String,
    onLensClick: () -> Unit,
    onPictureClick: () -> Unit,
    onWarnDismiss: () -> Unit,
    onShutterClick: () -> Unit,
    onIsoClick: () -> Unit,
    onFocusChange: (Int) -> Unit,
    onSenseChange: (Int) -> Unit,
    onDelayChange: (Float) -> Unit,
    onRoiChange: (Roi) -> Unit,
    onArmClick: () -> Unit
) {
    var tuneOpen by remember { mutableStateOf(true) }
    var sheetOpen by remember { mutableStateOf(false) }
    var isDragging by remember { mutableStateOf(false) }
    var aimed by remember { mutableStateOf(false) }

    val light = exposure(meanLuma, clippedHighlightPercent)
    val open = tuneOpen || sheetOpen
    val dimmed = !tuneOpen && phase != CameraPhase.DISARMED

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(BirdcamColors.Ink)
    ) {
        // Camera Finder / Viewfinder Area - Scales to available space above panel
        Box(
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth()
                .background(BirdcamColors.Ink)
        ) {
            // Background Camera Preview
            AndroidView(
                factory = { previewView },
                modifier = Modifier.fillMaxSize()
            )

            // Surface click overlay to toggle tuning
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .clickable(
                        interactionSource = remember { MutableInteractionSource() },
                        indication = null
                    ) {
                        if (sheetOpen) {
                            sheetOpen = false
                        } else {
                            tuneOpen = !tuneOpen
                        }
                        onPictureClick()
                    }
            )

            // ROI Interactive Box Overlay
            RoiInteractiveOverlay(
                roi = roi,
                phase = phase,
                previewAspectRatio = previewAspectRatio,
                aimed = aimed,
                isDragging = isDragging,
                onRoiChange = { newRoi ->
                    aimed = true
                    onRoiChange(newRoi)
                },
                onDragStateChange = { dragging ->
                    isDragging = dragging
                }
            )

            // Dim overlay when armed and controls hidden
            if (dimmed) {
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .background(BirdcamColors.Ink.copy(alpha = 0.46f))
                )
                Box(
                    modifier = Modifier
                        .align(Alignment.BottomStart)
                        .padding(12.dp)
                        .background(
                            BirdcamColors.Ink.copy(alpha = 0.78f),
                            RoundedCornerShape(100)
                        )
                        .border(1.dp, BirdcamColors.Line, RoundedCornerShape(100))
                        .padding(horizontal = 9.dp, vertical = 5.dp)
                ) {
                    Text(
                        text = "Dimmed",
                        color = BirdcamColors.Paper,
                        fontSize = 11.sp
                    )
                }
            }

            // TopBar
            TopBar(
                lensName = lensName,
                lensSwitchEnabled = lensSwitchEnabled,
                phase = phase,
                remain = remain,
                tuneOpen = tuneOpen,
                sheetOpen = sheetOpen,
                onLensClick = onLensClick,
                onEyeClick = {
                    sheetOpen = false
                    tuneOpen = !tuneOpen
                },
                onSlidersClick = {
                    tuneOpen = true
                    sheetOpen = !sheetOpen
                },
                modifier = Modifier
                    .align(Alignment.TopCenter)
                    .padding(horizontal = 9.dp, vertical = 9.dp)
            )

            // Toast message
            androidx.compose.animation.AnimatedVisibility(
                visible = lensNote.isNotEmpty(),
                enter = fadeIn(),
                exit = fadeOut(),
                modifier = Modifier
                    .align(Alignment.TopCenter)
                    .padding(top = 66.dp)
            ) {
                Box(
                    modifier = Modifier
                        .background(
                            BirdcamColors.Ink.copy(alpha = 0.85f),
                            RoundedCornerShape(100)
                        )
                        .border(1.dp, BirdcamColors.Line, RoundedCornerShape(100))
                        .padding(horizontal = 12.dp, vertical = 7.dp)
                ) {
                    Text(
                        text = lensNote,
                        color = BirdcamColors.Paper,
                        fontSize = 12.sp,
                        textAlign = TextAlign.Center
                    )
                }
            }

            // Camera Warning Banner
            if (tuneOpen && warn) {
                WarningBanner(
                    onDismiss = onWarnDismiss,
                    modifier = Modifier
                        .align(Alignment.BottomCenter)
                        .padding(11.dp)
                )
            }
        }

        // Dock Control Panel at Bottom
        DockPanel(
            open = open,
            sheetOpen = sheetOpen,
            phase = phase,
            shutter = shutter,
            iso = iso,
            word = light.word.label,
            diopter = diopter,
            progress = progress,
            marks = marks,
            threshold = threshold,
            delay = delay,
            roi = roi,
            sessionText = sessionText,
            onShutterClick = onShutterClick,
            onIsoClick = onIsoClick,
            onFocusChange = onFocusChange,
            onSenseChange = onSenseChange,
            onDelayChange = onDelayChange,
            onRoiChange = onRoiChange,
            onArmClick = onArmClick
        )
    }
}

@Composable
fun TopBar(
    lensName: String,
    lensSwitchEnabled: Boolean,
    phase: CameraPhase,
    remain: Float,
    tuneOpen: Boolean,
    sheetOpen: Boolean,
    onLensClick: () -> Unit,
    onEyeClick: () -> Unit,
    onSlidersClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    Row(
        modifier = modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        // Lens Chip
        Row(
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier
                .background(
                    BirdcamColors.Ink.copy(alpha = 0.64f),
                    RoundedCornerShape(100)
                )
                .border(1.dp, BirdcamColors.Line, RoundedCornerShape(100))
                .clickable(enabled = lensSwitchEnabled) { onLensClick() }
                .padding(horizontal = 12.dp, vertical = 8.dp)
        ) {
            Icon(
                imageVector = Icons.Default.Lens,
                contentDescription = null,
                tint = BirdcamColors.Paper,
                modifier = Modifier.size(15.dp)
            )
            Spacer(modifier = Modifier.width(6.dp))
            Text(
                text = lensName,
                color = BirdcamColors.Paper,
                fontSize = 13.sp,
                fontWeight = FontWeight.Medium
            )
        }

        // Status Pill
        Row(
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier
                .background(
                    BirdcamColors.Ink.copy(alpha = 0.64f),
                    RoundedCornerShape(100)
                )
                .border(1.dp, BirdcamColors.Line, RoundedCornerShape(100))
                .padding(horizontal = 12.dp, vertical = 8.dp)
        ) {
            StatusDot(phase = phase)
            Spacer(modifier = Modifier.width(6.dp))
            val phaseText = when (phase) {
                CameraPhase.ARMED -> "Armed"
                CameraPhase.SETTLING -> String.format(java.util.Locale.US, "Wait %.1fs", remain)
                CameraPhase.DISARMED -> "Disarmed"
            }
            Text(
                text = phaseText,
                color = BirdcamColors.Paper,
                fontSize = 13.sp,
                fontWeight = FontWeight.Medium
            )
        }

        // Action Icons
        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            GlassIconButton(
                onClick = onEyeClick,
                active = false
            ) {
                Icon(
                    imageVector = if (tuneOpen) Icons.Default.VisibilityOff else Icons.Default.Visibility,
                    contentDescription = if (tuneOpen) "Hide tuning" else "Show tuning",
                    tint = BirdcamColors.Paper,
                    modifier = Modifier.size(16.dp)
                )
            }
            GlassIconButton(
                onClick = onSlidersClick,
                active = sheetOpen
            ) {
                Icon(
                    imageVector = Icons.Default.Tune,
                    contentDescription = "Precise numbers",
                    tint = if (sheetOpen) BirdcamColors.Ink else BirdcamColors.Paper,
                    modifier = Modifier.size(16.dp)
                )
            }
        }
    }
}

@Composable
fun StatusDot(phase: CameraPhase) {
    val infiniteTransition = rememberInfiniteTransition(label = "pulse")
    val alpha by infiniteTransition.animateFloat(
        initialValue = 1f,
        targetValue = 0.35f,
        animationSpec = infiniteRepeatable(
            animation = tween(1600, easing = LinearEasing),
            repeatMode = RepeatMode.Reverse
        ),
        label = "dotAlpha"
    )

    val color = when (phase) {
        CameraPhase.ARMED -> BirdcamColors.Signal
        CameraPhase.SETTLING -> BirdcamColors.Amber
        CameraPhase.DISARMED -> BirdcamColors.Faint
    }

    Box(
        modifier = Modifier
            .size(7.dp)
            .clip(CircleShape)
            .background(color)
            .alpha(if (phase == CameraPhase.ARMED) alpha else 1f)
    )
}

@Composable
fun GlassIconButton(
    onClick: () -> Unit,
    active: Boolean,
    content: @Composable () -> Unit
) {
    Box(
        contentAlignment = Alignment.Center,
        modifier = Modifier
            .size(44.dp)
            .background(
                if (active) BirdcamColors.Paper else BirdcamColors.Ink.copy(alpha = 0.64f),
                CircleShape
            )
            .border(
                1.dp,
                if (active) BirdcamColors.Paper else BirdcamColors.Line,
                CircleShape
            )
            .clickable { onClick() }
    ) {
        content()
    }
}

@Composable
fun WarningBanner(
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier
) {
    Row(
        modifier = modifier
            .fillMaxWidth()
            .background(
                BirdcamColors.Ink.copy(alpha = 0.84f),
                RoundedCornerShape(16.dp)
            )
            .border(1.dp, BirdcamColors.Line, RoundedCornerShape(16.dp))
            .padding(horizontal = 12.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Icon(
            imageVector = Icons.Default.Info,
            contentDescription = null,
            tint = BirdcamColors.Paper,
            modifier = Modifier.size(16.dp)
        )
        Spacer(modifier = Modifier.width(8.dp))
        Text(
            text = "Shutter and ISO will not lock on this phone. A bright frame can still slip through.",
            color = BirdcamColors.Paper,
            fontSize = 12.sp,
            lineHeight = 16.sp,
            modifier = Modifier.weight(1f)
        )
        IconButton(
            onClick = onDismiss,
            modifier = Modifier.size(32.dp)
        ) {
            Icon(
                imageVector = Icons.Default.Close,
                contentDescription = "Dismiss camera warning",
                tint = BirdcamColors.Paper,
                modifier = Modifier.size(14.dp)
            )
        }
    }
}

@Composable
fun RoiInteractiveOverlay(
    roi: Roi,
    phase: CameraPhase,
    previewAspectRatio: Float,
    aimed: Boolean,
    isDragging: Boolean,
    onRoiChange: (Roi) -> Unit,
    onDragStateChange: (Boolean) -> Unit
) {
    var containerSize by remember { mutableStateOf(Size.Zero) }
    val currentRoi by androidx.compose.runtime.rememberUpdatedState(roi)
    val currentOnRoiChange by androidx.compose.runtime.rememberUpdatedState(onRoiChange)
    val currentOnDragStateChange by androidx.compose.runtime.rememberUpdatedState(onDragStateChange)

    val strokeColor = when (phase) {
        CameraPhase.SETTLING -> BirdcamColors.Amber
        else -> BirdcamColors.Signal
    }

    val dotRadius = with(LocalDensity.current) { 6.dp.toPx() }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .onGloballyPositioned { coords ->
                containerSize = Size(coords.size.width.toFloat(), coords.size.height.toFloat())
            }
    ) {
        if (containerSize.width > 0 && containerSize.height > 0) {
            val containerAspectRatio = containerSize.width / containerSize.height
            val contentWidth = if (containerAspectRatio > previewAspectRatio) {
                containerSize.height * previewAspectRatio
            } else {
                containerSize.width
            }
            val contentHeight = contentWidth / previewAspectRatio
            val contentLeft = (containerSize.width - contentWidth) / 2f
            val contentTop = (containerSize.height - contentHeight) / 2f
            val leftPx = contentLeft + (roi.x / 100f) * contentWidth
            val rightPx = leftPx + (roi.w / 100f) * contentWidth
            val topPx = contentTop + (roi.y / 100f) * contentHeight
            val bottomPx = topPx + (roi.h / 100f) * contentHeight
            val widthPx = rightPx - leftPx
            val heightPx = bottomPx - topPx

            // Outer Dimming + ROI Box Border + Handle Dots
            Canvas(modifier = Modifier.fillMaxSize()) {
                val fullRect = Rect(0f, 0f, containerSize.width, containerSize.height)
                val roiRect = Rect(leftPx, topPx, leftPx + widthPx, topPx + heightPx)

                // Draw dimming around ROI box
                val path = Path().apply {
                    fillType = PathFillType.EvenOdd
                    addRect(fullRect)
                    addRect(roiRect)
                }
                drawPath(path, color = Color.Black.copy(alpha = if (phase == CameraPhase.ARMED) 0.62f else 0.52f))

                // Draw ROI Box Border
                drawRect(
                    color = strokeColor,
                    topLeft = Offset(leftPx, topPx),
                    size = Size(widthPx, heightPx),
                    style = Stroke(width = 3.dp.toPx())
                )

                // Draw 4 Handle Dots
                val handlePositions = listOf(
                    Offset(leftPx, topPx),
                    Offset(leftPx + widthPx, topPx),
                    Offset(leftPx, topPx + heightPx),
                    Offset(leftPx + widthPx, topPx + heightPx)
                )
                for (pos in handlePositions) {
                    drawCircle(color = BirdcamColors.Paper, radius = dotRadius, center = pos)
                    drawCircle(color = strokeColor, radius = dotRadius + 2.dp.toPx(), center = pos, style = Stroke(width = 2.dp.toPx()))
                }
            }

            // Body Move Drag Target
            val density = LocalDensity.current
            val boxLeftDp = with(density) { leftPx.toDp() }
            val boxTopDp = with(density) { topPx.toDp() }
            val boxWidthDp = with(density) { widthPx.toDp() }
            val boxHeightDp = with(density) { heightPx.toDp() }

            Box(
                modifier = Modifier
                    .offset(x = boxLeftDp, y = boxTopDp)
                    .size(boxWidthDp, boxHeightDp)
                    .pointerInput(containerSize) {
                        detectDragGestures(
                            onDragStart = { currentOnDragStateChange(true) },
                            onDragEnd = { currentOnDragStateChange(false) },
                            onDragCancel = { currentOnDragStateChange(false) },
                            onDrag = { change, dragAmount ->
                                change.consume()
                                val dxPct = (dragAmount.x / contentWidth) * 100f
                                val dyPct = (dragAmount.y / contentHeight) * 100f
                                val updated = currentRoi
                                currentOnRoiChange(clampRoi(Roi(
                                    x = updated.x + dxPct,
                                    y = updated.y + dyPct,
                                    w = updated.w,
                                    h = updated.h
                                )))
                            }
                        )
                    }
            )

            // Corner Handles (NW, NE, SW, SE) with 44dp Touch Target
            val touchSizeDp = 44.dp
            val touchSizePx = with(density) { touchSizeDp.toPx() }

            val corners = listOf(
                Corner.NW to Offset(leftPx, topPx),
                Corner.NE to Offset(leftPx + widthPx, topPx),
                Corner.SW to Offset(leftPx, topPx + heightPx),
                Corner.SE to Offset(leftPx + widthPx, topPx + heightPx)
            )

            for ((corner, pos) in corners) {
                val startDp = with(density) { (pos.x - touchSizePx / 2f).toDp() }
                val topDp = with(density) { (pos.y - touchSizePx / 2f).toDp() }

                Box(
                    modifier = Modifier
                        .offset(x = startDp, y = topDp)
                        .size(touchSizeDp)
                        .pointerInput(corner, containerSize) {
                            detectDragGestures(
                                onDragStart = { currentOnDragStateChange(true) },
                                onDragEnd = { currentOnDragStateChange(false) },
                                onDragCancel = { currentOnDragStateChange(false) },
                                onDrag = { change, dragAmount ->
                                    change.consume()
                                    val dxPct = (dragAmount.x / contentWidth) * 100f
                                    val dyPct = (dragAmount.y / contentHeight) * 100f
                                    val updated = currentRoi
                                    currentOnRoiChange(clampRoi(resizeRoi(updated, corner, dxPct, dyPct)))
                                }
                            )
                        }
                )
            }

            // Coach Text Overlay
            if ((!aimed || isDragging) && roi.w >= 22f && roi.h >= 16f) {
                val coachText = if (isDragging) {
                    "${roi.w.toInt()} × ${roi.h.toInt()}"
                } else {
                    "Aim at the feeder"
                }
                val coachLeftDp = with(density) { (leftPx + widthPx / 2f - 60.dp.toPx()).toDp().coerceAtLeast(16.dp) }
                val coachTopDp = with(density) { (topPx + heightPx / 2f - 14.dp.toPx()).toDp().coerceAtLeast(16.dp) }

                Box(
                    modifier = Modifier.fillMaxSize(),
                    contentAlignment = Alignment.TopStart
                ) {
                    Box(
                        modifier = Modifier
                            .offset(x = coachLeftDp, y = coachTopDp)
                            .background(
                                BirdcamColors.Ink.copy(alpha = 0.72f),
                                RoundedCornerShape(100)
                            )
                            .padding(horizontal = 8.dp, vertical = 3.dp)
                    ) {
                        Text(
                            text = coachText,
                            color = BirdcamColors.Paper,
                            fontSize = 11.sp,
                            textAlign = TextAlign.Center
                        )
                    }
                }
            }
        }
    }
}

@Composable
fun DockPanel(
    open: Boolean,
    sheetOpen: Boolean,
    phase: CameraPhase,
    shutter: String,
    iso: Int,
    word: String,
    diopter: Float,
    progress: Int,
    marks: List<Float>,
    threshold: Int,
    delay: Float,
    roi: Roi,
    sessionText: String,
    onShutterClick: () -> Unit,
    onIsoClick: () -> Unit,
    onFocusChange: (Int) -> Unit,
    onSenseChange: (Int) -> Unit,
    onDelayChange: (Float) -> Unit,
    onRoiChange: (Roi) -> Unit,
    onArmClick: () -> Unit
) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .then(
                if (open) Modifier.fillMaxHeight(0.64f) else androidx.compose.ui.Modifier
            )
            .background(BirdcamColors.Panel)
            .border(1.dp, BirdcamColors.Line)
    ) {
        if (open) {
            Box(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState())
                    .padding(horizontal = 14.dp, vertical = 11.dp)
            ) {
                if (sheetOpen) {
                    PrecisePanel(
                        threshold = threshold,
                        roi = roi,
                        sessionText = sessionText,
                        onSenseChange = onSenseChange,
                        onRoiChange = onRoiChange
                    )
                } else {
                    TunePanel(
                        shutter = shutter,
                        iso = iso,
                        word = word,
                        diopter = diopter,
                        progress = progress,
                        marks = marks,
                        threshold = threshold,
                        delay = delay,
                        onShutterClick = onShutterClick,
                        onIsoClick = onIsoClick,
                        onFocusChange = onFocusChange,
                        onSenseChange = onSenseChange,
                        onDelayChange = onDelayChange
                    )
                }
            }
        }

        // Dock Pin (Main ARM Button)
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 14.dp, vertical = 10.dp)
        ) {
            val armBg = when (phase) {
                CameraPhase.DISARMED -> BirdcamColors.Signal
                CameraPhase.SETTLING -> BirdcamColors.Amber
                CameraPhase.ARMED -> BirdcamColors.Paper
            }
            val armLabel = when (phase) {
                CameraPhase.DISARMED -> "Arm"
                CameraPhase.SETTLING -> "Cancel"
                CameraPhase.ARMED -> "Disarm"
            }
            val armHint = when (phase) {
                CameraPhase.DISARMED -> "Watch the box, then shoot"
                CameraPhase.SETTLING -> "Ignoring motion"
                CameraPhase.ARMED -> "Watching the box"
            }

            Column(
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.Center,
                modifier = Modifier
                    .fillMaxWidth()
                    .height(58.dp)
                    .clip(RoundedCornerShape(16.dp))
                    .background(armBg)
                    .clickable { onArmClick() }
            ) {
                Text(
                    text = armLabel,
                    color = BirdcamColors.Ink,
                    fontSize = 16.sp,
                    fontWeight = FontWeight.Bold
                )
                Text(
                    text = armHint,
                    color = BirdcamColors.Ink.copy(alpha = 0.72f),
                    fontSize = 11.sp
                )
            }
        }
    }
}

@Composable
fun TunePanel(
    shutter: String,
    iso: Int,
    word: String,
    diopter: Float,
    progress: Int,
    marks: List<Float>,
    threshold: Int,
    delay: Float,
    onShutterClick: () -> Unit,
    onIsoClick: () -> Unit,
    onFocusChange: (Int) -> Unit,
    onSenseChange: (Int) -> Unit,
    onDelayChange: (Float) -> Unit
) {
    Column(verticalArrangement = Arrangement.spacedBy(16.dp)) {
        // Section 1: Exposure
        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.Bottom
            ) {
                Text(text = "Exposure", color = BirdcamColors.Mute, fontSize = 13.sp)
                val wordColor = when (word) {
                    "Even" -> BirdcamColors.Signal
                    "Hot" -> BirdcamColors.Amber
                    "Dark" -> BirdcamColors.Faint
                    else -> BirdcamColors.Paper
                }
                Text(text = word, color = wordColor, fontSize = 13.sp)
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                ExposureCard(
                    title = "Shutter",
                    value = shutter,
                    onClick = onShutterClick,
                    modifier = Modifier.weight(1f)
                )
                ExposureCard(
                    title = "ISO",
                    value = iso.toString(),
                    onClick = onIsoClick,
                    modifier = Modifier.weight(1f)
                )
            }
        }

        // Section 2: Focus
        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.Bottom
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(text = "Focus ", color = BirdcamColors.Mute, fontSize = 13.sp)
                    Text(text = "locked", color = BirdcamColors.Faint, fontSize = 13.sp)
                }
                Text(
                    text = "${formatFocus(diopter)} · ${String.format(java.util.Locale.US, "%.2f", diopter)} D",
                    color = BirdcamColors.Paper,
                    fontSize = 13.sp
                )
            }

            Slider(
                value = progress.toFloat(),
                onValueChange = { onFocusChange(it.toInt()) },
                valueRange = 0f..1000f,
                colors = SliderDefaults.colors(
                    thumbColor = BirdcamColors.Paper,
                    activeTrackColor = BirdcamColors.Signal,
                    inactiveTrackColor = BirdcamColors.Line
                ),
                modifier = Modifier.fillMaxWidth()
            )

            // Tick track labels
            val ticks = focusTicks(marks)
            androidx.compose.foundation.layout.BoxWithConstraints(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(16.dp)
            ) {
                val labelWidth = 44.dp
                for (tick in ticks) {
                    val centerX = maxWidth * (tick.pct / 100f)
                    val labelX = (centerX - labelWidth / 2)
                        .coerceIn(0.dp, (maxWidth - labelWidth).coerceAtLeast(0.dp))
                    Text(
                        text = tick.label,
                        color = BirdcamColors.Faint,
                        fontSize = 10.sp,
                        textAlign = TextAlign.Center,
                        modifier = Modifier
                            .offset(x = labelX)
                            .width(labelWidth)
                    )
                }
            }
        }

        // Section 3: Motion
        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.Bottom
            ) {
                Text(text = "Motion", color = BirdcamColors.Mute, fontSize = 13.sp)
                Text(text = senseLabel(threshold), color = BirdcamColors.Paper, fontSize = 13.sp)
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(4.dp)
            ) {
                for (sense in SENSES) {
                    val selected = threshold == sense.value
                    Box(
                        contentAlignment = Alignment.Center,
                        modifier = Modifier
                            .weight(1f)
                            .height(44.dp)
                            .clip(RoundedCornerShape(100))
                            .background(if (selected) BirdcamColors.Paper else Color.Transparent)
                            .border(1.dp, if (selected) BirdcamColors.Paper else BirdcamColors.Line, RoundedCornerShape(100))
                            .clickable { onSenseChange(sense.value) }
                    ) {
                        Text(
                            text = sense.label,
                            color = if (selected) BirdcamColors.Ink else BirdcamColors.Mute,
                            fontSize = 11.sp
                        )
                    }
                }
            }

            Text(
                text = thresholdHint(threshold),
                color = BirdcamColors.Mute,
                fontSize = 12.sp
            )
        }

        // Section 4: Pause after Arm
        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.Bottom
            ) {
                Text(text = "Pause after Arm", color = BirdcamColors.Mute, fontSize = 13.sp)
                Text(text = formatDelay(delay), color = BirdcamColors.Paper, fontSize = 13.sp)
            }

            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                modifier = Modifier.fillMaxWidth()
            ) {
                Box(
                    contentAlignment = Alignment.Center,
                    modifier = Modifier
                        .size(44.dp)
                        .clip(CircleShape)
                        .border(1.dp, BirdcamColors.Line, CircleShape)
                        .clickable(enabled = delay > 0f) { onDelayChange(-1f) }
                ) {
                    Icon(
                        imageVector = Icons.Default.Remove,
                        contentDescription = "Shorter pause",
                        tint = if (delay > 0f) BirdcamColors.Paper else BirdcamColors.Faint,
                        modifier = Modifier.size(16.dp)
                    )
                }

                // 10 Pip indicators
                val filled = (delay / 0.5f).toInt()
                Row(
                    modifier = Modifier.weight(1f),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    for (i in 0 until 10) {
                        Box(
                            modifier = Modifier
                                .size(6.dp)
                                .clip(CircleShape)
                                .background(if (i < filled) BirdcamColors.Amber else BirdcamColors.Line)
                        )
                    }
                }

                Box(
                    contentAlignment = Alignment.Center,
                    modifier = Modifier
                        .size(44.dp)
                        .clip(CircleShape)
                        .border(1.dp, BirdcamColors.Line, CircleShape)
                        .clickable(enabled = delay < 5f) { onDelayChange(1f) }
                ) {
                    Icon(
                        imageVector = Icons.Default.Add,
                        contentDescription = "Longer pause",
                        tint = if (delay < 5f) BirdcamColors.Paper else BirdcamColors.Faint,
                        modifier = Modifier.size(16.dp)
                    )
                }
            }
        }
    }
}

@Composable
fun ExposureCard(
    title: String,
    value: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    Column(
        modifier = modifier
            .height(58.dp)
            .clip(RoundedCornerShape(14.dp))
            .background(BirdcamColors.Paper.copy(alpha = 0.05f))
            .border(1.dp, BirdcamColors.Line, RoundedCornerShape(14.dp))
            .clickable { onClick() }
            .padding(horizontal = 12.dp, vertical = 7.dp),
        verticalArrangement = Arrangement.Center
    ) {
        Text(text = title, color = BirdcamColors.Mute, fontSize = 11.sp)
        Text(
            text = value,
            color = BirdcamColors.Paper,
            fontSize = 22.sp,
            fontWeight = FontWeight.Medium,
            letterSpacing = (-0.5).sp
        )
    }
}

@Composable
fun PrecisePanel(
    threshold: Int,
    roi: Roi,
    sessionText: String,
    onSenseChange: (Int) -> Unit,
    onRoiChange: (Roi) -> Unit
) {
    Column(verticalArrangement = Arrangement.spacedBy(16.dp)) {
        Text(text = "Fine adjustments.", color = BirdcamColors.Mute, fontSize = 12.sp)

        // Sensitivity Slider
        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.Bottom
            ) {
                Text(text = "Sensitivity", color = BirdcamColors.Mute, fontSize = 13.sp)
                Text(text = threshold.toString(), color = BirdcamColors.Paper, fontSize = 13.sp)
            }

            Slider(
                value = threshold.toFloat(),
                onValueChange = { onSenseChange(it.toInt()) },
                valueRange = 5f..100f,
                colors = SliderDefaults.colors(
                    thumbColor = BirdcamColors.Paper,
                    activeTrackColor = BirdcamColors.Paper,
                    inactiveTrackColor = BirdcamColors.Line
                ),
                modifier = Modifier.fillMaxWidth()
            )

            Text(
                text = thresholdHint(threshold),
                color = BirdcamColors.Mute,
                fontSize = 12.sp
            )
        }

        // Watch Box Percent Controls
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(text = "Watch box", color = BirdcamColors.Mute, fontSize = 12.sp)

            PercentRow(
                label = "From the left",
                value = roi.x.roundToInt(),
                min = 0,
                max = 90,
                onChange = { onRoiChange(clampRoi(roi.copy(x = it.toFloat()))) }
            )
            PercentRow(
                label = "From the top",
                value = roi.y.roundToInt(),
                min = 0,
                max = 90,
                onChange = { onRoiChange(clampRoi(roi.copy(y = it.toFloat()))) }
            )
            PercentRow(
                label = "Width",
                value = roi.w.roundToInt(),
                min = 10,
                max = 100,
                onChange = { onRoiChange(clampRoi(roi.copy(w = it.toFloat()))) }
            )
            PercentRow(
                label = "Height",
                value = roi.h.roundToInt(),
                min = 10,
                max = 100,
                onChange = { onRoiChange(clampRoi(roi.copy(h = it.toFloat()))) }
            )
        }

        // Green Monospace Session Console Card
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(12.dp))
                .background(BirdcamColors.Ink)
                .padding(12.dp)
        ) {
            Text(
                text = sessionText,
                color = BirdcamColors.Signal,
                fontFamily = FontFamily.Monospace,
                fontSize = 11.sp,
                lineHeight = 16.sp
            )
        }
    }
}

@Composable
fun PercentRow(
    label: String,
    value: Int,
    min: Int,
    max: Int,
    onChange: (Int) -> Unit
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .height(42.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(text = label, color = BirdcamColors.Mute, fontSize = 13.sp)

        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(4.dp)
        ) {
            Box(
                contentAlignment = Alignment.Center,
                modifier = Modifier
                    .size(38.dp)
                    .clip(CircleShape)
                    .border(1.dp, BirdcamColors.Line, CircleShape)
                    .clickable(enabled = value > min) { onChange(value - 1) }
            ) {
                Icon(
                    imageVector = Icons.Default.Remove,
                    contentDescription = "Decrease $label",
                    tint = if (value > min) BirdcamColors.Paper else BirdcamColors.Faint,
                    modifier = Modifier.size(15.dp)
                )
            }

            Text(
                text = "$value%",
                color = BirdcamColors.Paper,
                fontSize = 13.sp,
                fontWeight = FontWeight.Medium,
                textAlign = TextAlign.Center,
                modifier = Modifier.width(48.dp)
            )

            Box(
                contentAlignment = Alignment.Center,
                modifier = Modifier
                    .size(38.dp)
                    .clip(CircleShape)
                    .border(1.dp, BirdcamColors.Line, CircleShape)
                    .clickable(enabled = value < max) { onChange(value + 1) }
            ) {
                Icon(
                    imageVector = Icons.Default.Add,
                    contentDescription = "Increase $label",
                    tint = if (value < max) BirdcamColors.Paper else BirdcamColors.Faint,
                    modifier = Modifier.size(15.dp)
                )
            }
        }
    }
}
