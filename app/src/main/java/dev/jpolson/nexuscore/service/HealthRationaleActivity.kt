package dev.jpolson.nexuscore.service

import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.shape.CutCornerShape
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.health.connect.client.HealthConnectClient

/**
 * Mandatory Health Connect Permissions Rationale & Usage Activity (§B3).
 *
 * Handles:
 * - `androidx.health.ACTION_SHOW_PERMISSIONS_RATIONALE`
 * - `android.intent.action.VIEW_PERMISSION_USAGE` (category `HEALTH_PERMISSIONS`)
 *
 * Without this Activity declared in the manifest, Android's Health Connect permission sheet
 * silently returns no grants.
 */
class HealthRationaleActivity : ComponentActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val isUsageInspection = intent?.action == Intent.ACTION_VIEW_PERMISSION_USAGE

        setContent {
            HealthRationaleScreen(
                isUsageInspection = isUsageInspection,
                onOpenSettings = {
                    val settingsIntent = Intent(HealthConnectClient.ACTION_HEALTH_CONNECT_SETTINGS)
                    runCatching { startActivity(settingsIntent) }
                },
                onClose = { finish() }
            )
        }
    }
}

@Composable
private fun HealthRationaleScreen(
    isUsageInspection: Boolean,
    onOpenSettings: () -> Unit,
    onClose: () -> Unit
) {
    val shape = CutCornerShape(topStart = 10.dp, bottomEnd = 10.dp)
    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(Color(0xFF030508))
            .safeDrawingPadding()
            .padding(20.dp),
        contentAlignment = Alignment.Center
    ) {
        Surface(
            modifier = Modifier
                .fillMaxWidth()
                .border(Dp.Hairline, Color(0xFF00F0FF).copy(alpha = 0.5f), shape),
            shape = shape,
            color = Color(0xFF0A0F15),
            border = BorderStroke(Dp.Hairline, Color(0xFF1C2833))
        ) {
            Column(
                modifier = Modifier.padding(18.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                Text(
                    text = if (isUsageInspection) {
                        "04 // HEALTH TELEMETRY USAGE"
                    } else {
                        "04 // HEALTH CONNECT RATIONALE"
                    },
                    color = Color(0xFF00F0FF),
                    fontSize = 11.sp,
                    fontWeight = FontWeight.Bold,
                    fontFamily = FontFamily.Monospace,
                    letterSpacing = 1.6.sp
                )
                Text(
                    text = "NEXUS // CORE reads Health Connect metrics (steps, sleep sessions, heart rate, and background telemetry when authorized) exclusively to answer your local queries and run user-configured wellness automations.",
                    color = Color(0xFFE6F7FF),
                    fontSize = 14.sp,
                    lineHeight = 20.sp
                )
                Text(
                    text = "SECURITY POLICY: Data is processed locally on-device via AI Core NPU by default. Cloud escalation requires explicit operator approval and redaction.",
                    color = Color(0xFF8FA3B3),
                    fontSize = 12.sp,
                    fontFamily = FontFamily.Monospace,
                    lineHeight = 17.sp
                )

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    Box(
                        modifier = Modifier
                            .weight(1f)
                            .background(Color(0x1F00F0FF), CutCornerShape(topStart = 4.dp, bottomEnd = 4.dp))
                            .border(Dp.Hairline, Color(0xFF00F0FF), CutCornerShape(topStart = 4.dp, bottomEnd = 4.dp))
                            .padding(vertical = 10.dp)
                            .pointerInput(Unit) {
                                detectTapGestures(onTap = { onOpenSettings() })
                            },
                        contentAlignment = Alignment.Center
                    ) {
                        Text(
                            text = "HEALTH SETTINGS",
                            color = Color(0xFF00F0FF),
                            fontSize = 11.sp,
                            fontFamily = FontFamily.Monospace
                        )
                    }
                    Box(
                        modifier = Modifier
                            .weight(1f)
                            .background(Color(0xFF0F161E), CutCornerShape(topStart = 4.dp, bottomEnd = 4.dp))
                            .border(Dp.Hairline, Color(0xFF1C2833), CutCornerShape(topStart = 4.dp, bottomEnd = 4.dp))
                            .padding(vertical = 10.dp)
                            .pointerInput(Unit) {
                                detectTapGestures(onTap = { onClose() })
                            },
                        contentAlignment = Alignment.Center
                    ) {
                        Text(
                            text = "CLOSE",
                            color = Color(0xFFE6F7FF),
                            fontSize = 11.sp,
                            fontFamily = FontFamily.Monospace
                        )
                    }
                }
            }
        }
    }
}
