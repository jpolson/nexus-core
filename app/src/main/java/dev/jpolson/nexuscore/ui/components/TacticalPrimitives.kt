package dev.jpolson.nexuscore.ui.components

import android.view.MotionEvent
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.keyframes
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Canvas as ComposeCanvas
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.Paint
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathMeasure
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.pointerInteropFilter
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import dev.jpolson.nexuscore.ui.haptics.rememberNxHaptics
import dev.jpolson.nexuscore.ui.theme.LocalActiveSignal
import dev.jpolson.nexuscore.ui.theme.LocalReducedMotion
import dev.jpolson.nexuscore.ui.theme.Nx
import dev.jpolson.nexuscore.ui.theme.NxMotion
import dev.jpolson.nexuscore.ui.theme.NxShapes
import dev.jpolson.nexuscore.ui.theme.NxType
import dev.jpolson.nexuscore.ui.theme.Signal
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlin.math.ceil
import kotlin.math.roundToInt

/**
 * Cached 24dp telemetry hairline grid + static 2px 3%-alpha scanlines with 0.3x
 * horizontal parallax translation read strictly inside draw phase (§A4).
 */
@Composable
fun TelemetryGridBackground(
    pagerOffset: () -> Float = { 0f },
    modifier: Modifier = Modifier,
    content: @Composable BoxScope.() -> Unit = {}
) {
    val density = LocalDensity.current
    val cellPx = remember(density) { with(density) { 24.dp.toPx() }.coerceAtLeast(16f).roundToInt() }

    Box(
        modifier = modifier
            .background(Nx.Void)
            .drawWithCache {
                val extraTileW = (size.width + cellPx * 2f).roundToInt().coerceAtLeast(cellPx)
                val fullH = size.height.roundToInt().coerceAtLeast(1)
                val bmp = ImageBitmap(extraTileW, fullH)
                val canvas = ComposeCanvas(bmp)
                val gridPaint = Paint().apply {
                    color = Nx.Grid
                    strokeWidth = 1f
                }
                val scanPaint = Paint().apply {
                    color = Color(0x08E6F7FF) // ~3% alpha static scanline
                    strokeWidth = 1f
                }

                // Vertical 24dp grid lines
                var x = 0f
                while (x <= extraTileW.toFloat()) {
                    canvas.drawLine(Offset(x, 0f), Offset(x, fullH.toFloat()), gridPaint)
                    x += cellPx
                }
                // Horizontal 24dp grid lines
                var y = 0f
                while (y <= fullH.toFloat()) {
                    canvas.drawLine(Offset(0f, y), Offset(extraTileW.toFloat(), y), gridPaint)
                    y += cellPx
                }
                // Static 2px-period scanlines
                var sy = 0f
                while (sy <= fullH.toFloat()) {
                    canvas.drawLine(Offset(0f, sy), Offset(extraTileW.toFloat(), sy), scanPaint)
                    sy += 2f
                }

                onDrawBehind {
                    val shift = ((-pagerOffset() * 0.3f * size.width) % cellPx).let {
                        if (it > 0f) it - cellPx else it
                    }
                    drawImage(
                        image = bmp,
                        srcOffset = IntOffset.Zero,
                        srcSize = IntSize(bmp.width, bmp.height),
                        dstOffset = IntOffset(shift.roundToInt(), 0),
                        dstSize = IntSize(bmp.width, bmp.height)
                    )
                }
            },
        content = content
    )
}

/**
 * Opposing-corner chamfered hardware panel with 1-physical-px stroke, optional
 * one-time clockwise PathMeasure boot-in trace + 2-frame content flicker, and
 * animated 12dp HUD corner brackets when [focused] is true (§A4, §A5).
 */
@Composable
fun ChamferPanel(
    modifier: Modifier = Modifier,
    chamferSize: Dp = 10.dp,
    containerColor: Color = Nx.Panel,
    borderColor: Color = Nx.Hairline,
    focused: Boolean = false,
    focusSignal: Signal = LocalActiveSignal.current,
    bootInKey: String? = null,
    enableBootIn: Boolean = false,
    contentPadding: PaddingValues = PaddingValues(12.dp),
    content: @Composable ColumnScope.() -> Unit
) {
    val reducedMotion = LocalReducedMotion.current
    val density = LocalDensity.current
    val cutPx = remember(chamferSize, density) { with(density) { chamferSize.toPx() } }
    val bracketMaxPx = remember(density) { with(density) { 12.dp.toPx() } }
    val shape = remember(chamferSize) {
        when (chamferSize) {
            4.dp -> NxShapes.ChamferXs
            6.dp -> NxShapes.ChamferSm
            10.dp -> NxShapes.ChamferMd
            16.dp -> NxShapes.ChamferLg
            else -> androidx.compose.foundation.shape.CutCornerShape(
                topStart = chamferSize,
                bottomEnd = chamferSize
            )
        }
    }

    var bootCompleted by rememberSaveable(bootInKey) { mutableStateOf(!enableBootIn || reducedMotion) }
    val traceProgress = remember { Animatable(if (bootCompleted) 1f else 0f) }
    val contentAlpha = remember { Animatable(if (bootCompleted) 1f else 0f) }
    val bracketProgress = remember { Animatable(if (focused) 1f else 0f) }

    LaunchedEffect(bootCompleted, enableBootIn, reducedMotion) {
        if (!bootCompleted && enableBootIn && !reducedMotion) {
            traceProgress.snapTo(0f)
            contentAlpha.snapTo(0f)
            traceProgress.animateTo(
                targetValue = 1f,
                animationSpec = tween(durationMillis = 220, easing = NxMotion.Emph)
            )
            contentAlpha.animateTo(
                targetValue = 1f,
                animationSpec = keyframes {
                    durationMillis = 120
                    0f at 0
                    0.6f at 32
                    0.3f at 64
                    1f at 120
                }
            )
            bootCompleted = true
        } else {
            traceProgress.snapTo(1f)
            contentAlpha.snapTo(1f)
        }
    }

    LaunchedEffect(focused, reducedMotion) {
        if (reducedMotion) {
            bracketProgress.snapTo(if (focused) 1f else 0f)
        } else {
            bracketProgress.animateTo(
                targetValue = if (focused) 1f else 0f,
                animationSpec = tween(durationMillis = 180, easing = NxMotion.Emph)
            )
        }
    }

    val effectiveBorder = if (focused) focusSignal.line else borderColor
    val pathMeasure = remember { PathMeasure() }
    val partialPath = remember { Path() }

    Box(
        modifier = modifier
            .clip(shape)
            .background(containerColor)
            .drawBehind {
                val borderPath = NxShapes.chamferPath(size, cutPx, insetPx = 0.5f)
                val tp = traceProgress.value
                if (tp < 0.999f) {
                    pathMeasure.setPath(borderPath, false)
                    partialPath.reset()
                    pathMeasure.getSegment(0f, pathMeasure.length * tp, partialPath, true)
                    drawPath(
                        path = partialPath,
                        color = if (focused) focusSignal.core else effectiveBorder,
                        style = Stroke(width = 1f)
                    )
                } else {
                    drawPath(
                        path = borderPath,
                        color = effectiveBorder,
                        style = Stroke(width = 1f)
                    )
                }

                // HUD brackets: 12dp legs, 1 physical px, drawn ONLY on focused panel
                val bp = bracketProgress.value
                if (bp > 0.01f) {
                    val leg = bracketMaxPx * bp
                    val bc = focusSignal.line
                    val w = size.width
                    val h = size.height
                    // Top-end right-angle bracket
                    drawLine(bc, Offset(w - leg, 1f), Offset(w - 1f, 1f), strokeWidth = 1f)
                    drawLine(bc, Offset(w - 1f, 1f), Offset(w - 1f, leg), strokeWidth = 1f)
                    // Bottom-start right-angle bracket
                    drawLine(bc, Offset(1f, h - leg), Offset(1f, h - 1f), strokeWidth = 1f)
                    drawLine(bc, Offset(1f, h - 1f), Offset(leg, h - 1f), strokeWidth = 1f)
                    // Top-start chamfer tick bracket
                    val tick = (leg * 0.65f).coerceAtMost(cutPx.coerceAtLeast(4f))
                    drawLine(bc, Offset(cutPx, 1f), Offset(cutPx + tick, 1f), strokeWidth = 1f)
                    drawLine(bc, Offset(1f, cutPx), Offset(1f, cutPx + tick), strokeWidth = 1f)
                    // Bottom-end chamfer tick bracket
                    drawLine(bc, Offset(w - cutPx - tick, h - 1f), Offset(w - cutPx, h - 1f), strokeWidth = 1f)
                    drawLine(bc, Offset(w - 1f, h - cutPx - tick), Offset(w - 1f, h - cutPx), strokeWidth = 1f)
                }
            }
    ) {
        Column(
            modifier = Modifier
                .graphicsLayer { alpha = contentAlpha.value }
                .padding(contentPadding),
            content = content
        )
    }
}

private const val CIPHER_GLYPHS = "0123456789ABCDEF/<>_"

/**
 * L1 section header (`03 // MESH LAYERS`) with one-time 240ms hex-cipher decode
 * animation on first mount (skipped when reduced motion is active, <= 24 chars, §A5).
 */
@Composable
fun CipherSectionHeader(
    index: String,
    title: String,
    modifier: Modifier = Modifier,
    signal: Signal? = null,
    trailing: (@Composable RowScope.() -> Unit)? = null
) {
    val reducedMotion = LocalReducedMotion.current
    val upperTitle = remember(title) { title.uppercase().take(24) }
    val saveKey = remember(index, upperTitle) { "cipher_${index}_$upperTitle" }
    var decoded by rememberSaveable(saveKey) { mutableStateOf(reducedMotion) }
    var rendered by remember(upperTitle, decoded) { mutableStateOf(if (decoded) upperTitle else "") }

    LaunchedEffect(upperTitle, reducedMotion) {
        if (decoded || reducedMotion) {
            rendered = upperTitle
            decoded = true
            return@LaunchedEffect
        }
        val t0 = withFrameNanos { it }
        val durationNanos = NxMotion.T_BASE * 1_000_000L
        while (true) {
            val now = withFrameNanos { it }
            val progress = ((now - t0).toFloat() / durationNanos.toFloat()).coerceIn(0f, 1f)
            val resolvedCount = ceil(progress * upperTitle.length).toInt()
            val sb = StringBuilder(upperTitle.length)
            for (i in upperTitle.indices) {
                val c = upperTitle[i]
                if (c == ' ' || c == '/' || i < resolvedCount) {
                    sb.append(c)
                } else {
                    val idx = ((i * 7 + (now / 16_000_000L).toInt()) and 0x7FFFFFFF) % CIPHER_GLYPHS.length
                    sb.append(CIPHER_GLYPHS[idx])
                }
            }
            rendered = sb.toString()
            if (progress >= 1f) {
                rendered = upperTitle
                decoded = true
                break
            }
        }
    }

    val indexColor = signal?.let { Nx.accentText(it).copy(alpha = 0.78f) } ?: Nx.TextLo

    Row(
        modifier = modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp)
    ) {
        Text(
            text = "$index //",
            style = NxType.L1,
            color = indexColor,
            maxLines = 1
        )
        Text(
            text = rendered.ifEmpty { upperTitle },
            style = NxType.L1,
            color = Nx.TextMid,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f)
        )
        if (trailing != null) {
            trailing()
        }
    }
}

/**
 * 28sp HeroNumeral metric with per-digit vertical roll animation (8dp, 120ms, §A3).
 */
@Composable
fun RollingHeroMetric(
    label: String,
    valueText: String,
    unit: String,
    signal: Signal = LocalActiveSignal.current,
    modifier: Modifier = Modifier
) {
    val reducedMotion = LocalReducedMotion.current
    val unitColor = Nx.accentText(signal).copy(alpha = 0.85f)

    Column(modifier = modifier) {
        Text(
            text = label.uppercase(),
            style = NxType.L1,
            color = Nx.TextLo,
            maxLines = 1
        )
        Spacer(modifier = Modifier.height(2.dp))
        Row(verticalAlignment = Alignment.Bottom) {
            valueText.forEachIndexed { idx, ch ->
                if (reducedMotion || (!ch.isDigit() && ch != '—')) {
                    Text(
                        text = ch.toString(),
                        style = NxType.HeroNumeral,
                        color = Nx.TextHi
                    )
                } else {
                    AnimatedContent(
                        targetState = ch,
                        transitionSpec = {
                            (slideInVertically(tween(120, easing = NxMotion.Emph)) { it / 2 } +
                                fadeIn(tween(100))) togetherWith
                                (slideOutVertically(tween(120, easing = NxMotion.Exit)) { -it / 2 } +
                                    fadeOut(tween(100)))
                        },
                        label = "heroDigit_$idx"
                    ) { digit ->
                        Text(
                            text = digit.toString(),
                            style = NxType.HeroNumeral,
                            color = Nx.TextHi
                        )
                    }
                }
            }
            if (unit.isNotEmpty()) {
                Spacer(modifier = Modifier.width(4.dp))
                Text(
                    text = unit.uppercase(),
                    style = NxType.L4,
                    color = unitColor,
                    modifier = Modifier.padding(bottom = 5.dp),
                    maxLines = 1
                )
            }
        }
    }
}

/**
 * Two-stage mechanical **LOCAL LOCK** guarded aircraft switch (§A8.1):
 * - Tap 1 flips open the translucent 3D safety guard (`rotationX 0 -> -110°`, auto-closes in 3s).
 * - Tap 2 throws the cyan lock latch with [NxHaptics.engageLocalLock] / [NxHaptics.releaseLocalLock].
 */
@Composable
fun GuardedAircraftSwitch(
    locked: Boolean,
    onToggle: (Boolean) -> Unit,
    modifier: Modifier = Modifier,
    label: String = "LOCAL LOCK",
    enabled: Boolean = true
) {
    val haptics = rememberNxHaptics()
    val reducedMotion = LocalReducedMotion.current
    val density = LocalDensity.current.density
    var guardOpen by remember { mutableStateOf(false) }
    val guardAngle = remember { Animatable(0f) }
    val latchSlide = remember { Animatable(if (locked) 1f else 0f) }

    LaunchedEffect(guardOpen, reducedMotion) {
        val target = if (guardOpen) -110f else 0f
        if (reducedMotion) {
            guardAngle.snapTo(target)
        } else {
            guardAngle.animateTo(
                targetValue = target,
                animationSpec = if (guardOpen) NxMotion.Ui else tween(NxMotion.T_FAST, easing = NxMotion.Exit)
            )
        }
        if (guardOpen) {
            delay(3_000L)
            guardOpen = false
        }
    }

    LaunchedEffect(locked, reducedMotion) {
        if (reducedMotion) {
            latchSlide.snapTo(if (locked) 1f else 0f)
        } else {
            latchSlide.animateTo(if (locked) 1f else 0f, animationSpec = NxMotion.Ui)
        }
    }

    val statusColor = if (locked) Nx.Local.core else Nx.Cloud.core
    val statusText = when {
        locked && !guardOpen -> "LOCKED"
        !locked && !guardOpen -> "AUTO"
        guardOpen && locked -> "TAP UNLOCK"
        else -> "TAP LOCK"
    }

    Box(
        modifier = modifier
            .height(44.dp)
            .clip(NxShapes.ChamferSm)
            .background(Nx.PanelRaised)
            .border(1.dp.div(density), if (locked) Nx.Local.line else Nx.Hairline, NxShapes.ChamferSm)
            .clickable(
                enabled = enabled,
                role = Role.Switch,
                interactionSource = remember { MutableInteractionSource() },
                indication = null
            ) {
                if (!guardOpen) {
                    guardOpen = true
                    haptics.pillSnap()
                } else {
                    val next = !locked
                    if (next) haptics.engageLocalLock() else haptics.releaseLocalLock()
                    guardOpen = false
                    onToggle(next)
                }
            }
            .semantics {
                contentDescription = "$label ${if (locked) "engaged" else "released"}"
            }
            .padding(horizontal = 10.dp),
        contentAlignment = Alignment.Center
    ) {
        // Underlying toggle track + latch
        Row(
            modifier = Modifier.fillMaxSize(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Column(modifier = Modifier.padding(end = 8.dp)) {
                Text(
                    text = label.uppercase(),
                    style = NxType.L4,
                    color = Nx.TextMid,
                    maxLines = 1
                )
                Text(
                    text = statusText,
                    style = NxType.L1,
                    color = statusColor,
                    maxLines = 1
                )
            }

            // Mechanical latch track
            Canvas(modifier = Modifier.size(width = 34.dp, height = 18.dp)) {
                drawRect(
                    color = Nx.Void,
                    size = size
                )
                drawRect(
                    color = if (locked) Nx.Local.line else Nx.Hairline,
                    size = size,
                    style = Stroke(width = 1f)
                )
                val knobW = size.width * 0.42f
                val travel = size.width - knobW - 4f
                val x = 2f + travel * latchSlide.value
                drawRect(
                    color = if (locked) Nx.Local.core else Nx.TextLo,
                    topLeft = Offset(x, 2f),
                    size = Size(knobW, size.height - 4f)
                )
            }
        }

        // Translucent 3D flip-up safety guard cover
        Box(
            modifier = Modifier
                .fillMaxSize()
                .graphicsLayer {
                    rotationX = guardAngle.value
                    cameraDistance = 12f * density
                    transformOrigin = TransformOrigin(0.5f, 0f)
                }
                .drawBehind {
                    val coverAlpha = if (guardOpen) 0.10f else 0.22f
                    val tint = if (locked) Nx.Local.core else Nx.Cloud.core
                    drawRect(color = tint.copy(alpha = coverAlpha))
                    // Diagonal caution hash inside guard
                    val step = 12f
                    var hx = -size.height
                    while (hx < size.width) {
                        drawLine(
                            color = tint.copy(alpha = 0.08f),
                            start = Offset(hx, size.height),
                            end = Offset(hx + size.height, 0f),
                            strokeWidth = 1f
                        )
                        hx += step
                    }
                    // Guard bottom latch lip
                    drawLine(
                        color = tint.copy(alpha = 0.65f),
                        start = Offset(0f, size.height - 1f),
                        end = Offset(size.width, size.height - 1f),
                        strokeWidth = 1.5f
                    )
                }
        )
    }
}

/**
 * Press-and-hold tactical confirmation button with progressive fill bar (or circular arc),
 * 100ms escalating haptic ticks, and anti-hijack obscured-touch rejection (P0 #3, §A7).
 */
@OptIn(ExperimentalComposeUiApi::class)
@Composable
fun HoldToConfirmButton(
    label: String,
    onConfirmed: () -> Unit,
    modifier: Modifier = Modifier,
    holdDurationMs: Long = 700L,
    signal: Signal = Nx.Threat,
    enabled: Boolean = true,
    circularProgress: Boolean = false,
    onProgressChanged: ((Float) -> Unit)? = null
) {
    val haptics = rememberNxHaptics()
    val view = LocalView.current
    val scope = rememberCoroutineScope()
    val density = LocalDensity.current.density

    val progress = remember { mutableFloatStateOf(0f) }
    var buttonSize by remember { mutableStateOf(IntSize.Zero) }
    var isHolding by remember { mutableStateOf(false) }
    var confirmed by remember { mutableStateOf(false) }
    var holdJob by remember { mutableStateOf<Job?>(null) }

    // OS-level anti-tapjacking filter on the host ComposeView while button is on screen
    DisposableEffect(view) {
        val previous = view.filterTouchesWhenObscured
        view.filterTouchesWhenObscured = true
        onDispose { view.filterTouchesWhenObscured = previous }
    }

    fun cancelHold() {
        holdJob?.cancel()
        holdJob = null
        isHolding = false
        confirmed = false
        progress.floatValue = 0f
        onProgressChanged?.invoke(0f)
    }

    fun startHold() {
        if (!enabled || isHolding) return
        isHolding = true
        confirmed = false
        holdJob?.cancel()
        holdJob = scope.launch {
            val startNanos = withFrameNanos { it }
            var lastTickBucket = -1
            while (true) {
                val now = withFrameNanos { it }
                val elapsedMs = (now - startNanos) / 1_000_000f
                val p = (elapsedMs / holdDurationMs.toFloat()).coerceIn(0f, 1f)
                progress.floatValue = p
                onProgressChanged?.invoke(p)

                val bucket = (elapsedMs / 100f).toInt()
                if (bucket > lastTickBucket && p < 1f) {
                    lastTickBucket = bucket
                    haptics.approveHoldTick(p)
                }

                if (p >= 1f) {
                    confirmed = true
                    isHolding = false
                    if (holdDurationMs >= 1000L) {
                        haptics.killSwitch()
                    } else {
                        haptics.approveConfirm()
                    }
                    onConfirmed()
                    break
                }
            }
        }
    }

    val fgColor = if (enabled) Nx.accentText(signal) else Nx.TextOff
    val borderColor = if (enabled) signal.core.copy(alpha = 0.72f) else Nx.Hairline

    Box(
        modifier = modifier
            .height(44.dp)
            .onSizeChanged { buttonSize = it }
            .clip(NxShapes.ChamferSm)
            .background(if (enabled) signal.ghost else Nx.Panel)
            .border(1.dp.div(density), borderColor, NxShapes.ChamferSm)
            .drawBehind {
                val p = progress.floatValue
                if (p > 0f) {
                    drawRect(
                        color = signal.wash.copy(alpha = 0.28f),
                        size = Size(size.width * p, size.height)
                    )
                    drawLine(
                        color = signal.core,
                        start = Offset(0f, size.height - 2f),
                        end = Offset(size.width * p, size.height - 2f),
                        strokeWidth = 2f
                    )
                }
            }
            .pointerInteropFilter { event ->
                // P0 #3: Reject obscured / untrusted overlay-hijacked motion events
                val obscured = (event.flags and MotionEvent.FLAG_WINDOW_IS_OBSCURED) != 0 ||
                    (event.flags and MotionEvent.FLAG_WINDOW_IS_PARTIALLY_OBSCURED) != 0
                if (obscured || !enabled) {
                    cancelHold()
                    return@pointerInteropFilter true
                }
                when (event.actionMasked) {
                    MotionEvent.ACTION_DOWN -> {
                        startHold()
                        true
                    }
                    MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                        if (!confirmed) cancelHold()
                        true
                    }
                    MotionEvent.ACTION_MOVE -> {
                        val slop = 48f
                        val maxX = if (buttonSize.width > 0) buttonSize.width.toFloat() else Float.MAX_VALUE
                        val maxY = if (buttonSize.height > 0) buttonSize.height.toFloat() else Float.MAX_VALUE
                        val inside = event.x in -slop..(maxX + slop) && event.y in -slop..(maxY + slop)
                        if (!inside) cancelHold()
                        true
                    }
                    else -> false
                }
            }
            .semantics {
                role = Role.Button
                contentDescription = "$label. Hold for ${holdDurationMs} milliseconds."
            }
            .padding(horizontal = 14.dp),
        contentAlignment = Alignment.Center
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            if (circularProgress) {
                Canvas(modifier = Modifier.size(16.dp)) {
                    drawArc(
                        color = Nx.Hairline,
                        startAngle = -90f,
                        sweepAngle = 360f,
                        useCenter = false,
                        style = Stroke(width = 2f)
                    )
                    val p = progress.floatValue
                    if (p > 0f) {
                        drawArc(
                            color = signal.core,
                            startAngle = -90f,
                            sweepAngle = 360f * p,
                            useCenter = false,
                            style = Stroke(width = 2f, cap = StrokeCap.Butt)
                        )
                    }
                }
            }
            Text(
                text = if (isHolding) "HOLDING..." else label.uppercase(),
                style = NxType.L1,
                color = if (isHolding) Nx.TextHi else fgColor,
                maxLines = 1
            )
        }
    }
}

/**
 * Custom chamfered 1px hardware stepper slider (ZERO stock Material Slider, §A9.4).
 */
@Composable
fun TacticalStepperSlider(
    value: Float,
    onValueChange: (Float) -> Unit,
    modifier: Modifier = Modifier,
    valueRange: ClosedFloatingPointRange<Float> = 0f..1f,
    steps: Int = 10,
    label: String = "",
    valueLabel: String = "",
    signal: Signal = LocalActiveSignal.current,
    enabled: Boolean = true
) {
    val haptics = rememberNxHaptics()
    val density = LocalDensity.current.density
    val span = (valueRange.endInclusive - valueRange.start).coerceAtLeast(1e-5f)
    val safeSteps = steps.coerceAtLeast(1)
    val fraction = ((value - valueRange.start) / span).coerceIn(0f, 1f)

    fun setNormalized(norm: Float) {
        val snapped = (norm.coerceIn(0f, 1f) * safeSteps).roundToInt().toFloat() / safeSteps
        val next = valueRange.start + snapped * span
        if (next != value) {
            haptics.toolStart()
            onValueChange(next)
        }
    }

    Column(modifier = modifier) {
        if (label.isNotEmpty() || valueLabel.isNotEmpty()) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(text = label.uppercase(), style = NxType.L1, color = Nx.TextLo, maxLines = 1)
                Text(
                    text = valueLabel,
                    style = NxType.L3,
                    color = if (enabled) Nx.accentText(signal) else Nx.TextOff,
                    maxLines = 1
                )
            }
            Spacer(modifier = Modifier.height(6.dp))
        }
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            // Decrement cap
            Box(
                modifier = Modifier
                    .size(26.dp)
                    .clip(NxShapes.ChamferXs)
                    .background(Nx.PanelRaised)
                    .border(1.dp.div(density), Nx.Hairline, NxShapes.ChamferXs)
                    .clickable(enabled = enabled) { setNormalized(fraction - 1f / safeSteps) },
                contentAlignment = Alignment.Center
            ) {
                Text("-", style = NxType.L3Medium, color = if (enabled) Nx.TextMid else Nx.TextOff)
            }

            // Segmented LED bar
            Canvas(
                modifier = Modifier
                    .weight(1f)
                    .height(22.dp)
                    .pointerInput(enabled, safeSteps, valueRange) {
                        if (!enabled) return@pointerInput
                        detectTapGestures { offset ->
                            setNormalized(offset.x / size.width.toFloat().coerceAtLeast(1f))
                        }
                    }
                    .pointerInput(enabled, safeSteps, valueRange) {
                        if (!enabled) return@pointerInput
                        detectHorizontalDragGestures { change, _ ->
                            change.consume()
                            setNormalized(change.position.x / size.width.toFloat().coerceAtLeast(1f))
                        }
                    }
            ) {
                val gap = 3f
                val totalGaps = gap * (safeSteps - 1)
                val segW = ((size.width - totalGaps) / safeSteps).coerceAtLeast(2f)
                val activeCount = (fraction * safeSteps).roundToInt()
                val cy = size.height * 0.5f
                val barH = size.height * 0.52f
                for (i in 0 until safeSteps) {
                    val x = i * (segW + gap)
                    val active = i < activeCount
                    drawRect(
                        color = when {
                            !enabled -> Nx.TextOff
                            active -> signal.core
                            else -> Nx.Hairline
                        },
                        topLeft = Offset(x, cy - barH * 0.5f),
                        size = Size(segW, barH)
                    )
                }
            }

            // Increment cap
            Box(
                modifier = Modifier
                    .size(26.dp)
                    .clip(NxShapes.ChamferXs)
                    .background(Nx.PanelRaised)
                    .border(1.dp.div(density), Nx.Hairline, NxShapes.ChamferXs)
                    .clickable(enabled = enabled) { setNormalized(fraction + 1f / safeSteps) },
                contentAlignment = Alignment.Center
            ) {
                Text("+", style = NxType.L3Medium, color = if (enabled) Nx.TextMid else Nx.TextOff)
            }
        }
    }
}

/**
 * Custom chamfered 1px hardware toggle with square status LED (ZERO stock Material Switch, §A9.4).
 */
@Composable
fun TacticalToggleLed(
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
    modifier: Modifier = Modifier,
    label: String = "",
    sublabel: String? = null,
    signal: Signal = LocalActiveSignal.current,
    enabled: Boolean = true
) {
    val haptics = rememberNxHaptics()
    val density = LocalDensity.current.density

    Row(
        modifier = modifier
            .clip(NxShapes.ChamferXs)
            .background(if (checked) signal.ghost else Nx.Panel)
            .border(
                1.dp.div(density),
                when {
                    !enabled -> Nx.TextOff
                    checked -> signal.line
                    else -> Nx.Hairline
                },
                NxShapes.ChamferXs
            )
            .clickable(enabled = enabled, role = Role.Switch) {
                if (checked) haptics.toolStart() else haptics.toolOk()
                onCheckedChange(!checked)
            }
            .padding(horizontal = 10.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        Canvas(modifier = Modifier.size(8.dp)) {
            if (checked && enabled) {
                drawRect(color = signal.core)
            } else {
                drawRect(color = if (enabled) Nx.TextLo else Nx.TextOff, style = Stroke(width = 1f))
            }
        }
        Column(modifier = Modifier.weight(1f, fill = false)) {
            if (label.isNotEmpty()) {
                Text(
                    text = label.uppercase(),
                    style = NxType.L1,
                    color = when {
                        !enabled -> Nx.TextOff
                        checked -> Nx.TextHi
                        else -> Nx.TextMid
                    },
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
            if (!sublabel.isNullOrEmpty()) {
                Text(
                    text = sublabel,
                    style = NxType.L4,
                    color = Nx.TextLo,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
        }
        Text(
            text = if (checked) "ON" else "OFF",
            style = NxType.L4,
            color = if (checked && enabled) Nx.accentText(signal) else Nx.TextLo,
            maxLines = 1
        )
    }
}

/**
 * Monospace `tnum, zero` JSON syntax highlighter (§A8.1):
 * keys = Local.core @ 70%, strings = Bone, numbers = Cloud.core, bool/null = TextLo.
 */
@Composable
fun SyntaxJsonBlock(
    jsonText: String,
    modifier: Modifier = Modifier,
    maxLines: Int = Int.MAX_VALUE
) {
    val highlighted = remember(jsonText) { highlightJson(jsonText) }
    Text(
        text = highlighted,
        style = NxType.L3,
        maxLines = maxLines,
        overflow = TextOverflow.Ellipsis,
        modifier = modifier
    )
}

/**
 * Lightweight zero-dependency JSON lexer producing an [AnnotatedString].
 */
fun highlightJson(raw: String): AnnotatedString {
    val keyStyle = SpanStyle(color = Nx.Local.core.copy(alpha = 0.70f))
    val stringStyle = SpanStyle(color = Nx.Bone)
    val numberStyle = SpanStyle(color = Nx.Cloud.core)
    val literalStyle = SpanStyle(color = Nx.TextLo)
    val punctStyle = SpanStyle(color = Nx.TextMid)

    return buildAnnotatedString {
        append(raw)
        var i = 0
        val n = raw.length
        while (i < n) {
            val ch = raw[i]
            when {
                ch == '"' -> {
                    val start = i
                    i++
                    while (i < n) {
                        if (raw[i] == '\\' && i + 1 < n) {
                            i += 2
                        } else if (raw[i] == '"') {
                            i++
                            break
                        } else {
                            i++
                        }
                    }
                    // Look ahead past whitespace to distinguish object key vs string value
                    var j = i
                    while (j < n && raw[j].isWhitespace()) j++
                    val isKey = j < n && raw[j] == ':'
                    addStyle(if (isKey) keyStyle else stringStyle, start, i)
                }
                ch == '-' || ch.isDigit() -> {
                    val start = i
                    i++
                    while (i < n && (raw[i].isDigit() || raw[i] == '.' || raw[i] == 'e' || raw[i] == 'E' || raw[i] == '+' || raw[i] == '-')) {
                        i++
                    }
                    addStyle(numberStyle, start, i)
                }
                raw.startsWith("true", i) -> {
                    addStyle(literalStyle, i, i + 4)
                    i += 4
                }
                raw.startsWith("false", i) -> {
                    addStyle(literalStyle, i, i + 5)
                    i += 5
                }
                raw.startsWith("null", i) -> {
                    addStyle(literalStyle, i, i + 4)
                    i += 4
                }
                ch == '{' || ch == '}' || ch == '[' || ch == ']' || ch == ':' || ch == ',' -> {
                    addStyle(punctStyle, i, i + 1)
                    i++
                }
                else -> i++
            }
        }
    }
}
