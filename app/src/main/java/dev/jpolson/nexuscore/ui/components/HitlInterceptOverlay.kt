package dev.jpolson.nexuscore.ui.components

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.jpolson.nexuscore.core.contract.HitlResolution
import dev.jpolson.nexuscore.core.contract.PendingHitlRequest
import dev.jpolson.nexuscore.core.contract.RiskTier
import dev.jpolson.nexuscore.ui.haptics.rememberNxHaptics
import dev.jpolson.nexuscore.ui.theme.LocalReducedMotion
import dev.jpolson.nexuscore.ui.theme.Nx
import dev.jpolson.nexuscore.ui.theme.NxMotion
import dev.jpolson.nexuscore.ui.theme.NxShapes
import dev.jpolson.nexuscore.ui.theme.NxType
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject

private val prettyJson = Json {
    prettyPrint = true
    ignoreUnknownKeys = true
}

/**
 * Full-screen Human-in-the-Loop intercept overlay (§A5.5, §A8, P0 #3, §B5):
 * - Backdrop dim capped at `0.78f` alpha (Android 12+ untrusted-touch safety)
 * - 1px crimson perimeter trace animating inward from all 4 corners in 240ms
 * - Editable JSON argument box (with live parse validation & syntax-highlighted preview toggle)
 * - **700ms HOLD TO APPROVE** with anti-tapjacking obscured-touch rejection
 * - **DRY-RUN** single tap
 * - **DENY** single tap
 */
@Composable
fun HitlInterceptOverlay(
    request: PendingHitlRequest,
    onResolve: (HitlResolution) -> Unit,
    modifier: Modifier = Modifier
) {
    val haptics = rememberNxHaptics()
    val reducedMotion = LocalReducedMotion.current
    val density = LocalDensity.current.density

    val perimeterProgress = remember(request.requestId) { Animatable(if (reducedMotion) 1f else 0f) }

    LaunchedEffect(request.requestId) {
        haptics.hitlIntercept()
        if (!reducedMotion) {
            perimeterProgress.snapTo(0f)
            perimeterProgress.animateTo(
                targetValue = 1f,
                animationSpec = tween(durationMillis = NxMotion.T_BASE, easing = NxMotion.Emph)
            )
        }
    }

    val initialJsonText = remember(request.requestId) {
        when (request) {
            is PendingHitlRequest.ToolApproval ->
                prettyJson.encodeToString(JsonObject.serializer(), request.call.arguments)
            is PendingHitlRequest.CloudEscalationApproval -> ""
        }
    }

    var editedJson by remember(request.requestId) { mutableStateOf(initialJsonText) }
    var editingArgs by remember(request.requestId) { mutableStateOf(false) }
    var rememberSession by remember(request.requestId) { mutableStateOf(false) }

    val parsedArgs: Result<JsonObject>? = remember(request, editedJson) {
        if (request is PendingHitlRequest.ToolApproval) {
            runCatching { Json.parseToJsonElement(editedJson).jsonObject }
        } else {
            null
        }
    }
    val jsonValid = parsedArgs?.isSuccess != false

    val riskTier: RiskTier? = (request as? PendingHitlRequest.ToolApproval)?.toolDefinition?.riskTier
    val riskLabel = when (request) {
        is PendingHitlRequest.ToolApproval -> riskTier?.name ?: "UNCLASSIFIED"
        is PendingHitlRequest.CloudEscalationApproval -> "CLOUD_ESCALATION"
    }
    val riskColor = when {
        request is PendingHitlRequest.CloudEscalationApproval -> Nx.Cloud.core
        riskTier == RiskTier.DESTRUCTIVE_OR_SENSITIVE -> Nx.Threat.core
        riskTier == RiskTier.PRIVILEGED_SHELL_OR_UI -> Nx.Threat.core
        riskTier == RiskTier.EXTERNAL_NETWORK -> Nx.Cloud.core
        else -> Nx.Local.core
    }
    val canRememberForSession = request is PendingHitlRequest.ToolApproval &&
        !request.requiresBiometric &&
        riskTier != RiskTier.DESTRUCTIVE_OR_SENSITIVE

    Box(
        modifier = modifier
            .fillMaxSize()
            // Alpha <= 0.78f complies with Android 12+ untrusted-touch threshold (§B5)
            .background(Nx.Abyss.copy(alpha = 0.78f))
            .clickable(
                interactionSource = remember { MutableInteractionSource() },
                indication = null,
                onClick = { /* Consume backdrop taps */ }
            )
            .drawBehind {
                val p = perimeterProgress.value
                val halfW = size.width * 0.5f * p
                val halfH = size.height * 0.5f * p
                val c = Nx.Threat.core
                val w = size.width
                val h = size.height
                // 4-corner inward 1px crimson perimeter trace
                // Top-left
                drawLine(c, Offset(0f, 1f), Offset(halfW, 1f), strokeWidth = 2f)
                drawLine(c, Offset(1f, 0f), Offset(1f, halfH), strokeWidth = 2f)
                // Top-right
                drawLine(c, Offset(w, 1f), Offset(w - halfW, 1f), strokeWidth = 2f)
                drawLine(c, Offset(w - 1f, 0f), Offset(w - 1f, halfH), strokeWidth = 2f)
                // Bottom-left
                drawLine(c, Offset(0f, h - 1f), Offset(halfW, h - 1f), strokeWidth = 2f)
                drawLine(c, Offset(1f, h), Offset(1f, h - halfH), strokeWidth = 2f)
                // Bottom-right
                drawLine(c, Offset(w, h - 1f), Offset(w - halfW, h - 1f), strokeWidth = 2f)
                drawLine(c, Offset(w - 1f, h), Offset(w - 1f, h - halfH), strokeWidth = 2f)
            }
            .safeDrawingPadding()
            .padding(16.dp),
        contentAlignment = Alignment.Center
    ) {
        ChamferPanel(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(max = 640.dp),
            chamferSize = 16.dp,
            containerColor = Nx.Glass,
            borderColor = Nx.Threat.line,
            focused = true,
            focusSignal = Nx.Threat,
            contentPadding = PaddingValues(16.dp)
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                // Header
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    NxReticleAlertIcon(tint = Nx.Threat.core, size = 18.dp)
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = "HITL INTERCEPT",
                            style = NxType.L0,
                            color = Nx.Threat.core,
                            maxLines = 1
                        )
                        Text(
                            text = "REQ // ${request.requestId.take(12).uppercase()}",
                            style = NxType.L4,
                            color = Nx.TextMid,
                            maxLines = 1
                        )
                    }
                    // Risk tier badge
                    Box(
                        modifier = Modifier
                            .clip(NxShapes.ChamferXs)
                            .background(riskColor.copy(alpha = 0.12f))
                            .border(1.dp.div(density), riskColor.copy(alpha = 0.5f), NxShapes.ChamferXs)
                            .padding(horizontal = 6.dp, vertical = 3.dp)
                    ) {
                        Text(
                            text = riskLabel,
                            style = NxType.L4,
                            color = riskColor,
                            maxLines = 1
                        )
                    }
                }

                // Biometric requirement banner
                if (request.requiresBiometric) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(NxShapes.ChamferXs)
                            .background(Nx.Threat.ghost)
                            .border(1.dp.div(density), Nx.Threat.line, NxShapes.ChamferXs)
                            .padding(horizontal = 8.dp, vertical = 6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        NxBiometricIcon(tint = Nx.Threat.core, size = 14.dp)
                        Text(
                            text = "BIOMETRIC GATE REQUIRED AFTER HOLD",
                            style = NxType.L4,
                            color = Nx.Threat.core,
                            maxLines = 1
                        )
                    }
                }

                // Summary
                Text(
                    text = request.summary,
                    style = NxType.L2,
                    color = Nx.TextHi
                )

                // Request-specific payload
                when (request) {
                    is PendingHitlRequest.ToolApproval -> {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text("TOOL CALL", style = NxType.L1, color = Nx.TextLo)
                                Text(
                                    text = request.call.toolName,
                                    style = NxType.L3Medium,
                                    color = Nx.Local.core,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                            }
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(6.dp)
                            ) {
                                Text(
                                    text = if (jsonValid) "JSON OK" else "PARSE ERR",
                                    style = NxType.L4,
                                    color = if (jsonValid) Nx.Ok.core else Nx.Threat.core
                                )
                                Box(
                                    modifier = Modifier
                                        .clip(NxShapes.ChamferXs)
                                        .background(if (editingArgs) Nx.Local.wash else Nx.PanelRaised)
                                        .border(
                                            1.dp.div(density),
                                            if (editingArgs) Nx.Local.line else Nx.Hairline,
                                            NxShapes.ChamferXs
                                        )
                                        .clickable(role = Role.Button) { editingArgs = !editingArgs }
                                        .padding(horizontal = 8.dp, vertical = 4.dp)
                                ) {
                                    Text(
                                        text = if (editingArgs) "PREVIEW" else "EDIT JSON",
                                        style = NxType.L4,
                                        color = if (editingArgs) Nx.Local.core else Nx.TextMid
                                    )
                                }
                            }
                        }

                        // Editable JSON box / syntax-highlighted preview
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .heightIn(min = 96.dp, max = 220.dp)
                                .clip(NxShapes.ChamferSm)
                                .background(Nx.Void)
                                .border(
                                    1.dp.div(density),
                                    if (jsonValid) Nx.Hairline else Nx.Threat.core,
                                    NxShapes.ChamferSm
                                )
                                .verticalScroll(rememberScrollState())
                                .padding(10.dp)
                        ) {
                            if (editingArgs) {
                                BasicTextField(
                                    value = editedJson,
                                    onValueChange = { editedJson = it },
                                    textStyle = NxType.L3.copy(color = Nx.TextHi),
                                    cursorBrush = SolidColor(Nx.Local.core),
                                    modifier = Modifier.fillMaxWidth()
                                )
                            } else {
                                SyntaxJsonBlock(
                                    jsonText = editedJson,
                                    modifier = Modifier.fillMaxWidth()
                                )
                            }
                        }

                        if (canRememberForSession) {
                            TacticalToggleLed(
                                checked = rememberSession,
                                onCheckedChange = { rememberSession = it },
                                label = "ALLOW THIS SESSION",
                                sublabel = "Auto-clear identical risk tier until restart",
                                signal = Nx.Cloud,
                                modifier = Modifier.fillMaxWidth()
                            )
                        }
                    }

                    is PendingHitlRequest.CloudEscalationApproval -> {
                        ChamferPanel(
                            modifier = Modifier.fillMaxWidth(),
                            chamferSize = 6.dp,
                            containerColor = Nx.Void,
                            borderColor = Nx.Cloud.line,
                            contentPadding = PaddingValues(10.dp)
                        ) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween
                            ) {
                                Text("TARGET MODEL", style = NxType.L1, color = Nx.TextLo)
                                Text(request.targetModel, style = NxType.L3, color = Nx.Cloud.core)
                            }
                            Spacer(modifier = Modifier.height(6.dp))
                            Text("REASON: ${request.reason}", style = NxType.L4, color = Nx.TextMid)
                            if (request.redactedPreview.isNotBlank()) {
                                Spacer(modifier = Modifier.height(8.dp))
                                Text("REDACTED PAYLOAD", style = NxType.L1, color = Nx.TextLo)
                                Spacer(modifier = Modifier.height(2.dp))
                                Text(
                                    text = request.redactedPreview,
                                    style = NxType.L3,
                                    color = Nx.Bone
                                )
                            }
                        }
                    }
                }

                Spacer(modifier = Modifier.height(2.dp))

                // Primary action: 700ms hold to approve
                HoldToConfirmButton(
                    label = "HOLD TO APPROVE",
                    holdDurationMs = 700L,
                    signal = Nx.Threat,
                    enabled = jsonValid,
                    modifier = Modifier.fillMaxWidth(),
                    onConfirmed = {
                        val modified = if (request is PendingHitlRequest.ToolApproval) {
                            parsedArgs?.getOrNull()
                        } else {
                            null
                        }
                        onResolve(
                            HitlResolution.Approved(
                                modifiedArgumentsJson = modified,
                                rememberForSession = rememberSession && canRememberForSession
                            )
                        )
                    }
                )

                // Secondary actions: DRY-RUN + single-tap DENY
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Box(
                        modifier = Modifier
                            .weight(1f)
                            .height(40.dp)
                            .clip(NxShapes.ChamferSm)
                            .background(Nx.Cloud.ghost)
                            .border(1.dp.div(density), Nx.Cloud.line, NxShapes.ChamferSm)
                            .clickable(role = Role.Button) {
                                haptics.toolStart()
                                onResolve(HitlResolution.DryRunOnly)
                            },
                        contentAlignment = Alignment.Center
                    ) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            NxDryRunIcon(tint = Nx.Cloud.core, size = 14.dp)
                            Text("DRY-RUN", style = NxType.L1, color = Nx.Cloud.core)
                        }
                    }

                    Box(
                        modifier = Modifier
                            .weight(1f)
                            .height(40.dp)
                            .clip(NxShapes.ChamferSm)
                            .background(Nx.PanelRaised)
                            .border(1.dp.div(density), Nx.Hairline, NxShapes.ChamferSm)
                            .clickable(role = Role.Button) {
                                haptics.toolFail()
                                onResolve(HitlResolution.Denied())
                            },
                        contentAlignment = Alignment.Center
                    ) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            NxCloseIcon(tint = Nx.TextMid, size = 14.dp)
                            Text("DENY", style = NxType.L1, color = Nx.TextHi)
                        }
                    }
                }
            }
        }
    }
}
