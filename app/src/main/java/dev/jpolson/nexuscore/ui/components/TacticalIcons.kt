package dev.jpolson.nexuscore.ui.components

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import dev.jpolson.nexuscore.ui.theme.Nx

/**
 * Custom 1.5px-stroke square-cap tactical line icons on a 24x24 virtual grid (§A9.5).
 * Zero emojis, zero sparkles, zero rounded fills.
 */
@Composable
fun NxShieldLockIcon(
    tint: Color = Nx.TextHi,
    modifier: Modifier = Modifier,
    size: Dp = 18.dp
) = NxGridIcon(modifier = modifier, size = size) { s, stroke ->
    val shield = Path().apply {
        moveTo(12f * s, 2.5f * s)
        lineTo(20f * s, 5.5f * s)
        lineTo(20f * s, 11.5f * s)
        lineTo(12f * s, 21f * s)
        lineTo(4f * s, 11.5f * s)
        lineTo(4f * s, 5.5f * s)
        close()
    }
    drawPath(shield, color = tint, style = stroke)
    // Lock shackle + body
    drawLine(tint, Offset(9.5f * s, 11f * s), Offset(9.5f * s, 8.8f * s), stroke.width, StrokeCap.Square)
    drawLine(tint, Offset(14.5f * s, 11f * s), Offset(14.5f * s, 8.8f * s), stroke.width, StrokeCap.Square)
    drawLine(tint, Offset(9.5f * s, 8.8f * s), Offset(14.5f * s, 8.8f * s), stroke.width, StrokeCap.Square)
    drawRect(
        color = tint,
        topLeft = Offset(8.5f * s, 11f * s),
        size = Size(7f * s, 5f * s),
        style = stroke
    )
}

@Composable
fun NxCloseIcon(
    tint: Color = Nx.TextMid,
    modifier: Modifier = Modifier,
    size: Dp = 16.dp
) = NxGridIcon(modifier = modifier, size = size) { s, stroke ->
    drawLine(tint, Offset(6f * s, 6f * s), Offset(18f * s, 18f * s), stroke.width, StrokeCap.Square)
    drawLine(tint, Offset(18f * s, 6f * s), Offset(6f * s, 18f * s), stroke.width, StrokeCap.Square)
}

@Composable
fun NxCheckIcon(
    tint: Color = Nx.Ok.core,
    modifier: Modifier = Modifier,
    size: Dp = 16.dp
) = NxGridIcon(modifier = modifier, size = size) { s, stroke ->
    val path = Path().apply {
        moveTo(5f * s, 12.5f * s)
        lineTo(10f * s, 17.5f * s)
        lineTo(19f * s, 6.5f * s)
    }
    drawPath(path, color = tint, style = stroke)
}

@Composable
fun NxChevronIcon(
    tint: Color = Nx.TextMid,
    expanded: Boolean = false,
    modifier: Modifier = Modifier,
    size: Dp = 14.dp
) = NxGridIcon(modifier = modifier, size = size) { s, stroke ->
    val path = Path().apply {
        if (expanded) {
            moveTo(6f * s, 9f * s)
            lineTo(12f * s, 15f * s)
            lineTo(18f * s, 9f * s)
        } else {
            moveTo(9f * s, 6f * s)
            lineTo(15f * s, 12f * s)
            lineTo(9f * s, 18f * s)
        }
    }
    drawPath(path, color = tint, style = stroke)
}

@Composable
fun NxDryRunIcon(
    tint: Color = Nx.Cloud.core,
    modifier: Modifier = Modifier,
    size: Dp = 16.dp
) = NxGridIcon(modifier = modifier, size = size) { s, stroke ->
    drawRect(
        color = tint,
        topLeft = Offset(4f * s, 4f * s),
        size = Size(16f * s, 16f * s),
        style = stroke
    )
    val diag = Path().apply {
        moveTo(4f * s, 12f * s)
        lineTo(12f * s, 4f * s)
        moveTo(4f * s, 20f * s)
        lineTo(20f * s, 4f * s)
        moveTo(12f * s, 20f * s)
        lineTo(20f * s, 12f * s)
    }
    drawPath(diag, color = tint.copy(alpha = 0.65f), style = Stroke(width = 1f, cap = StrokeCap.Square))
}

@Composable
fun NxReticleAlertIcon(
    tint: Color = Nx.Threat.core,
    modifier: Modifier = Modifier,
    size: Dp = 18.dp
) = NxGridIcon(modifier = modifier, size = size) { s, stroke ->
    val diamond = Path().apply {
        moveTo(12f * s, 3f * s)
        lineTo(21f * s, 12f * s)
        lineTo(12f * s, 21f * s)
        lineTo(3f * s, 12f * s)
        close()
    }
    drawPath(diamond, color = tint, style = stroke)
    drawLine(tint, Offset(12f * s, 8f * s), Offset(12f * s, 13.5f * s), stroke.width, StrokeCap.Square)
    drawRect(tint, topLeft = Offset(11.2f * s, 15.6f * s), size = Size(1.6f * s, 1.6f * s))
}

@Composable
fun NxBiometricIcon(
    tint: Color = Nx.Threat.core,
    modifier: Modifier = Modifier,
    size: Dp = 14.dp
) = NxGridIcon(modifier = modifier, size = size) { s, stroke ->
    drawRect(tint, Offset(6f * s, 6f * s), Size(12f * s, 12f * s), style = stroke)
    drawLine(tint, Offset(12f * s, 3f * s), Offset(12f * s, 7f * s), stroke.width, StrokeCap.Square)
    drawLine(tint, Offset(12f * s, 17f * s), Offset(12f * s, 21f * s), stroke.width, StrokeCap.Square)
    drawLine(tint, Offset(3f * s, 12f * s), Offset(7f * s, 12f * s), stroke.width, StrokeCap.Square)
    drawLine(tint, Offset(17f * s, 12f * s), Offset(21f * s, 12f * s), stroke.width, StrokeCap.Square)
    drawRect(tint, Offset(10.5f * s, 10.5f * s), Size(3f * s, 3f * s))
}

@Composable
private fun NxGridIcon(
    modifier: Modifier,
    size: Dp,
    draw: DrawScope.(scale: Float, stroke: Stroke) -> Unit
) {
    Canvas(modifier = modifier.size(size)) {
        val scale = this.size.minDimension / 24f
        val stroke = Stroke(width = 1.5f, cap = StrokeCap.Square, join = StrokeJoin.Miter)
        draw(scale, stroke)
    }
}
