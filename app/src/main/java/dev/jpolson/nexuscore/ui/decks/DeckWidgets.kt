package dev.jpolson.nexuscore.ui.decks

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import dev.jpolson.nexuscore.core.contract.ComputeVenue
import dev.jpolson.nexuscore.core.contract.FirewallAction
import dev.jpolson.nexuscore.core.contract.RiskTier
import dev.jpolson.nexuscore.ui.theme.Nx
import dev.jpolson.nexuscore.ui.theme.NxShapes
import dev.jpolson.nexuscore.ui.theme.NxType
import dev.jpolson.nexuscore.ui.theme.Signal
import kotlin.math.cos
import kotlin.math.sin

internal fun venueSignal(venue: ComputeVenue): Signal = when (venue) {
    ComputeVenue.LOCAL_AICORE_NPU, ComputeVenue.LOCAL_ARCH_PROOT -> Nx.Local
    ComputeVenue.CLOUD_GEMINI, ComputeVenue.CLOUD_MULTI_PROVIDER -> Nx.Cloud
    ComputeVenue.CLOUD_GEMINI_LIVE_DUPLEX -> Nx.Live
}

internal fun venueShortCode(venue: ComputeVenue): String = when (venue) {
    ComputeVenue.LOCAL_AICORE_NPU -> "NPU"
    ComputeVenue.LOCAL_ARCH_PROOT -> "ARCH"
    ComputeVenue.CLOUD_GEMINI -> "GEM"
    ComputeVenue.CLOUD_MULTI_PROVIDER -> "CLOUD"
    ComputeVenue.CLOUD_GEMINI_LIVE_DUPLEX -> "LIVE"
}

internal fun riskTierSignal(tier: RiskTier): Signal = when (tier) {
    RiskTier.READ_ONLY -> Nx.Local
    RiskTier.LOCAL_MUTATION -> Nx.Cloud
    RiskTier.EXTERNAL_NETWORK -> Nx.Cloud
    RiskTier.PRIVILEGED_SHELL_OR_UI -> Nx.Threat
    RiskTier.DESTRUCTIVE_OR_SENSITIVE -> Nx.Threat
}

internal fun firewallActionLabel(action: FirewallAction): String = when (action) {
    FirewallAction.AUTO_ALLOW -> "AUTO"
    FirewallAction.ASK_ONCE_SESSION -> "ONCE"
    FirewallAction.ALWAYS_CONFIRM -> "CONFIRM"
    FirewallAction.BIOMETRIC_LOCK -> "BIO"
    FirewallAction.DRY_RUN -> "DRY"
    FirewallAction.BLOCK -> "BLOCK"
}

internal fun firewallActionSignal(action: FirewallAction): Signal = when (action) {
    FirewallAction.AUTO_ALLOW -> Nx.Ok
    FirewallAction.ASK_ONCE_SESSION -> Nx.Local
    FirewallAction.ALWAYS_CONFIRM -> Nx.Cloud
    FirewallAction.BIOMETRIC_LOCK -> Nx.Threat
    FirewallAction.DRY_RUN -> Nx.Live
    FirewallAction.BLOCK -> Nx.Threat
}

internal fun formatDurationMs(ms: Long): String = when {
    ms <= 0L -> "—"
    ms < 1000L -> "${ms}ms"
    else -> String.format("%.1fs", ms / 1000f)
}

internal fun formatShortHash(hash: String): String =
    if (hash.length <= 6) hash.ifBlank { "—" } else "${hash.take(4)}…"

@Composable
internal fun NxLedDot(
    color: Color,
    size: Dp = 6.dp,
    glow: Boolean = false,
    modifier: Modifier = Modifier
) {
    Canvas(modifier = modifier.size(size)) {
        val center = Offset(this.size.width / 2f, this.size.height / 2f)
        val r = this.size.minDimension / 2f
        if (glow) {
            drawCircle(
                color = color.copy(alpha = 0.28f),
                radius = r * 1.4f,
                center = center
            )
        }
        drawCircle(
            color = color,
            radius = r * 0.72f,
            center = center
        )
    }
}

@Composable
internal fun NxTagChip(
    label: String,
    signal: Signal,
    selected: Boolean = false,
    enabled: Boolean = true,
    onClick: (() -> Unit)? = null,
    modifier: Modifier = Modifier
) {
    val bg = when {
        !enabled -> Nx.Panel
        selected -> signal.wash
        else -> Nx.PanelRaised
    }
    val borderColor = when {
        !enabled -> Nx.Hairline
        selected -> signal.core
        else -> Nx.Hairline
    }
    val textColor = when {
        !enabled -> Nx.TextOff
        selected -> Nx.accentText(signal)
        else -> Nx.TextMid
    }
    Box(
        modifier = modifier
            .clip(NxShapes.ChamferXs)
            .background(bg)
            .border(Dp.Hairline, borderColor, NxShapes.ChamferXs)
            .then(
                if (onClick != null && enabled) Modifier.clickable(onClick = onClick) else Modifier
            )
            .padding(horizontal = 8.dp, vertical = 4.dp),
        contentAlignment = Alignment.Center
    ) {
        Text(
            text = label,
            style = NxType.L4.copy(color = textColor),
            maxLines = 1,
            softWrap = false,
            overflow = TextOverflow.Ellipsis
        )
    }
}

@Composable
internal fun NxActionButton(
    label: String,
    signal: Signal,
    filled: Boolean = false,
    enabled: Boolean = true,
    onClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    val bg = when {
        !enabled -> Nx.Panel
        filled -> signal.wash
        else -> Nx.PanelRaised
    }
    val borderColor = if (enabled) signal.core.copy(alpha = if (filled) 0.9f else 0.45f) else Nx.Hairline
    val fg = if (enabled) Nx.accentText(signal) else Nx.TextOff
    Box(
        modifier = modifier
            .height(34.dp)
            .clip(NxShapes.ChamferSm)
            .background(bg)
            .border(Dp.Hairline, borderColor, NxShapes.ChamferSm)
            .clickable(enabled = enabled, onClick = onClick)
            .padding(horizontal = 12.dp),
        contentAlignment = Alignment.Center
    ) {
        Text(
            text = label,
            style = NxType.L1.copy(color = fg),
            maxLines = 1,
            softWrap = false
        )
    }
}

@Composable
internal fun NxTerminalField(
    value: String,
    onValueChange: (String) -> Unit,
    placeholder: String,
    modifier: Modifier = Modifier,
    singleLine: Boolean = true,
    maxLines: Int = if (singleLine) 1 else 6,
    textStyle: TextStyle = NxType.L3,
    accentColor: Color = Nx.Local.core,
    keyboardOptions: KeyboardOptions = KeyboardOptions.Default,
    keyboardActions: KeyboardActions = KeyboardActions.Default
) {
    Box(
        modifier = modifier
            .clip(NxShapes.ChamferXs)
            .background(Nx.Void)
            .border(Dp.Hairline, Nx.Hairline, NxShapes.ChamferXs)
            .padding(horizontal = 10.dp, vertical = 8.dp),
        contentAlignment = if (singleLine) Alignment.CenterStart else Alignment.TopStart
    ) {
        if (value.isEmpty()) {
            Text(
                text = placeholder,
                style = textStyle.copy(color = Nx.TextLo),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }
        BasicTextField(
            value = value,
            onValueChange = onValueChange,
            singleLine = singleLine,
            maxLines = maxLines,
            textStyle = textStyle,
            cursorBrush = SolidColor(accentColor),
            keyboardOptions = keyboardOptions,
            keyboardActions = keyboardActions,
            modifier = Modifier.fillMaxWidth()
        )
    }
}

/**
 * Compact latency micro-oscilloscope for MCP Layer rows (real samples only; flat dim line if empty).
 */
@Composable
internal fun NxMicroOscilloscope(
    samplesMs: List<Float>,
    color: Color,
    modifier: Modifier = Modifier
) {
    Canvas(modifier = modifier) {
        val w = size.width
        val h = size.height
        val midY = h * 0.5f
        // Baseline grid
        drawLine(
            color = Nx.Hairline,
            start = Offset(0f, midY),
            end = Offset(w, midY),
            strokeWidth = 1f
        )
        if (samplesMs.size < 2) {
            // Draw flat dashed indicator — no fake waveform
            var x = 0f
            while (x < w) {
                drawLine(
                    color = Nx.TextOff,
                    start = Offset(x, midY),
                    end = Offset((x + 4f).coerceAtMost(w), midY),
                    strokeWidth = 1f
                )
                x += 8f
            }
            return@Canvas
        }
        val maxVal = samplesMs.maxOrNull()?.coerceAtLeast(10f) ?: 10f
        val path = Path()
        val stepX = w / (samplesMs.size - 1).coerceAtLeast(1)
        samplesMs.forEachIndexed { idx, v ->
            val x = idx * stepX
            val norm = (v / maxVal).coerceIn(0f, 1f)
            val y = h - 2f - norm * (h - 4f)
            if (idx == 0) path.moveTo(x, y) else path.lineTo(x, y)
        }
        drawPath(
            path = path,
            color = color.copy(alpha = 0.85f),
            style = Stroke(width = 1.5f, cap = StrokeCap.Square)
        )
    }
}

/**
 * Diagonal hatch stripe overlay used for reserved output tokens and disabled ContextBlocks.
 */
internal fun androidx.compose.ui.graphics.drawscope.DrawScope.drawDiagonalHatch(
    color: Color,
    spacingPx: Float = 10f,
    strokePx: Float = 1f,
    topLeft: Offset = Offset.Zero,
    areaSize: Size = size
) {
    val startX = topLeft.x
    val startY = topLeft.y
    val w = areaSize.width
    val h = areaSize.height
    var offset = -h
    while (offset < w + h) {
        val x1 = startX + offset
        val y1 = startY + h
        val x2 = startX + offset + h
        val y2 = startY
        // Clip crudely against box bounds via clamping endpoints on diagonals
        val dx = x2 - x1
        val dy = y2 - y1
        var t0 = 0f
        var t1 = 1f
        if (dx != 0f) {
            val ta = (startX - x1) / dx
            val tb = (startX + w - x1) / dx
            t0 = maxOf(t0, minOf(ta, tb))
            t1 = minOf(t1, maxOf(ta, tb))
        }
        if (dy != 0f) {
            val ta = (startY - y1) / dy
            val tb = (startY + h - y1) / dy
            t0 = maxOf(t0, minOf(ta, tb))
            t1 = minOf(t1, maxOf(ta, tb))
        }
        if (t1 > t0) {
            drawLine(
                color = color,
                start = Offset(x1 + dx * t0, y1 + dy * t0),
                end = Offset(x1 + dx * t1, y1 + dy * t1),
                strokeWidth = strokePx
            )
        }
        offset += spacingPx
    }
}

/**
 * Custom 1.5px-stroke square-cap tactical line icons (§A9 #5).
 */
@Composable
internal fun NxMicIcon(color: Color, modifier: Modifier = Modifier.size(16.dp)) {
    Canvas(modifier = modifier) {
        val s = size.minDimension
        val cx = s / 2f
        val st = Stroke(width = 1.5f, cap = StrokeCap.Square)
        drawRect(color, topLeft = Offset(cx - s * 0.14f, s * 0.14f), size = Size(s * 0.28f, s * 0.42f), style = st)
        drawArc(
            color = color,
            startAngle = 0f,
            sweepAngle = 180f,
            useCenter = false,
            topLeft = Offset(cx - s * 0.28f, s * 0.30f),
            size = Size(s * 0.56f, s * 0.40f),
            style = st
        )
        drawLine(color, Offset(cx, s * 0.70f), Offset(cx, s * 0.86f), strokeWidth = 1.5f, cap = StrokeCap.Square)
        drawLine(color, Offset(cx - s * 0.18f, s * 0.86f), Offset(cx + s * 0.18f, s * 0.86f), strokeWidth = 1.5f, cap = StrokeCap.Square)
    }
}

@Composable
internal fun NxVisionIcon(color: Color, modifier: Modifier = Modifier.size(16.dp)) {
    Canvas(modifier = modifier) {
        val s = size.minDimension
        val st = Stroke(width = 1.5f, cap = StrokeCap.Square)
        val path = Path().apply {
            moveTo(s * 0.10f, s * 0.50f)
            lineTo(s * 0.34f, s * 0.24f)
            lineTo(s * 0.66f, s * 0.24f)
            lineTo(s * 0.90f, s * 0.50f)
            lineTo(s * 0.66f, s * 0.76f)
            lineTo(s * 0.34f, s * 0.76f)
            close()
        }
        drawPath(path, color, style = st)
        drawCircle(color, radius = s * 0.11f, center = Offset(s * 0.5f, s * 0.5f), style = st)
    }
}

@Composable
internal fun NxSendIcon(color: Color, modifier: Modifier = Modifier.size(16.dp)) {
    Canvas(modifier = modifier) {
        val s = size.minDimension
        val st = Stroke(width = 1.5f, cap = StrokeCap.Square)
        val path = Path().apply {
            moveTo(s * 0.14f, s * 0.50f)
            lineTo(s * 0.86f, s * 0.18f)
            lineTo(s * 0.62f, s * 0.84f)
            lineTo(s * 0.44f, s * 0.54f)
            close()
        }
        drawPath(path, color, style = st)
    }
}

@Composable
internal fun NxLockBracketIcon(color: Color, locked: Boolean, modifier: Modifier = Modifier.size(14.dp)) {
    Canvas(modifier = modifier) {
        val s = size.minDimension
        val st = Stroke(width = 1.5f, cap = StrokeCap.Square)
        if (locked) {
            drawRect(color, Offset(s * 0.22f, s * 0.45f), Size(s * 0.56f, s * 0.40f), style = st)
            drawArc(
                color,
                startAngle = 180f,
                sweepAngle = 180f,
                useCenter = false,
                topLeft = Offset(s * 0.30f, s * 0.16f),
                size = Size(s * 0.40f, s * 0.52f),
                style = st
            )
        } else {
            drawRect(color, Offset(s * 0.22f, s * 0.45f), Size(s * 0.56f, s * 0.40f), style = st)
            drawLine(color, Offset(s * 0.30f, s * 0.45f), Offset(s * 0.30f, s * 0.24f), 1.5f, StrokeCap.Square)
            drawLine(color, Offset(s * 0.30f, s * 0.24f), Offset(s * 0.62f, s * 0.24f), 1.5f, StrokeCap.Square)
        }
    }
}

/**
 * Draw shape-coded memory node marker (dot / ring / diamond / square / hex — zero rainbow slop).
 */
internal fun androidx.compose.ui.graphics.drawscope.DrawScope.drawMemoryShape(
    kind: String,
    center: Offset,
    radius: Float,
    color: Color,
    isFocused: Boolean
) {
    val stroke = Stroke(width = if (isFocused) 2f else 1.25f, cap = StrokeCap.Square)
    when (kind.uppercase()) {
        "CONCEPT" -> drawCircle(color = color, radius = radius, center = center)
        "PERSON" -> {
            drawCircle(color = Nx.Panel, radius = radius * 1.15f, center = center)
            drawCircle(color = color, radius = radius * 1.15f, center = center, style = stroke)
            drawCircle(color = color, radius = radius * 0.35f, center = center)
        }
        "APP" -> {
            val d = radius * 1.35f
            val p = Path().apply {
                moveTo(center.x, center.y - d)
                lineTo(center.x + d, center.y)
                lineTo(center.x, center.y + d)
                lineTo(center.x - d, center.y)
                close()
            }
            drawPath(p, Nx.Panel)
            drawPath(p, color, style = stroke)
        }
        "SKILL" -> {
            val h = radius * 1.15f
            val tl = Offset(center.x - h, center.y - h)
            val sz = Size(h * 2f, h * 2f)
            drawRect(Nx.Panel, tl, sz)
            drawRect(color, tl, sz, style = stroke)
        }
        "FACT", "PREFERENCE" -> {
            val hexR = radius * 1.3f
            val p = Path().apply {
                for (i in 0 until 6) {
                    val a = Math.toRadians((i * 60 - 30).toDouble())
                    val px = center.x + (cos(a) * hexR).toFloat()
                    val py = center.y + (sin(a) * hexR).toFloat()
                    if (i == 0) moveTo(px, py) else lineTo(px, py)
                }
                close()
            }
            drawPath(p, Nx.Panel)
            drawPath(p, color, style = stroke)
        }
        else -> drawCircle(color = color, radius = radius, center = center)
    }
}

@Composable
internal fun NxRowDivider() {
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .height(Dp.Hairline)
            .background(Nx.Hairline)
    )
}

@Composable
internal fun NxLabeledRow(
    label: String,
    value: String,
    valueColor: Color = Nx.TextHi,
    modifier: Modifier = Modifier
) {
    Row(
        modifier = modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(text = label, style = NxType.L4.copy(color = Nx.TextLo))
        Text(
            text = value,
            style = NxType.L3.copy(color = valueColor),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis
        )
    }
}
