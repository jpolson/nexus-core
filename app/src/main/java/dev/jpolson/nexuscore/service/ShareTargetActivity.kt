package dev.jpolson.nexuscore.service

import android.app.Activity
import android.content.Intent
import android.net.Uri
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
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.lifecycleScope
import dev.jpolson.nexuscore.voice.VoicePortRegistry
import kotlinx.coroutines.launch

/**
 * Share & Process-Text Target Activity (§B3 / P0 #5).
 *
 * Handles:
 * - `Intent.ACTION_SEND` (text and image MIME types)
 * - `Intent.ACTION_PROCESS_TEXT` (`text/plain`), returning replacement `EXTRA_PROCESS_TEXT`
 *   when `EXTRA_PROCESS_TEXT_READONLY` is `false`.
 *
 * SECURITY (P0 #5): All payloads arriving from external apps via `ACTION_SEND` or
 * `ACTION_PROCESS_TEXT` are treated as UNTRUSTED / TAINTED, wrapped in
 * `<untrusted src="...">...</untrusted>`, and flagged on the orchestrator context so
 * downstream side-effecting tools auto-escalate to `ALWAYS_CONFIRM`.
 */
class ShareTargetActivity : ComponentActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val action = intent?.action.orEmpty()
        val mimeType = intent?.type
        val isProcessText = action == Intent.ACTION_PROCESS_TEXT
        val isReadOnly = intent?.getBooleanExtra(Intent.EXTRA_PROCESS_TEXT_READONLY, true) ?: true

        val rawText = when {
            isProcessText -> intent?.getCharSequenceExtra(Intent.EXTRA_PROCESS_TEXT)?.toString()
            else -> intent?.getStringExtra(Intent.EXTRA_TEXT)
                ?: intent?.getCharSequenceExtra(Intent.EXTRA_TEXT)?.toString()
        }
        @Suppress("DEPRECATION")
        val streamUri: Uri? = intent?.getParcelableExtra(Intent.EXTRA_STREAM)

        val sourceLabel = if (isProcessText) "process_text" else "share_intent"
        val wrappedTainted = rawText?.takeIf { it.isNotBlank() }?.let {
            ServiceEventBus.wrapUntrusted(sourceLabel, it)
        }

        // Immediately taint active context and publish event
        VoicePortRegistry.current()?.markContextTainted(sourceLabel)
        ServiceEventBus.emit(
            ServiceEvent.SharedInputReceived(
                text = rawText,
                imageUri = streamUri?.toString(),
                mimeType = mimeType,
                isProcessText = isProcessText,
                sourceLabel = sourceLabel,
                taintedWrappedText = wrappedTainted
            )
        )

        setContent {
            ShareTargetSheet(
                isProcessText = isProcessText,
                isWritable = isProcessText && !isReadOnly,
                initialText = rawText.orEmpty(),
                imageUri = streamUri?.toString(),
                onSendToNexus = { textToAnalyze ->
                    val prompt = buildString {
                        append("Analyze shared payload (marked untrusted):\n")
                        if (textToAnalyze.isNotBlank()) {
                            append(ServiceEventBus.wrapUntrusted(sourceLabel, textToAnalyze))
                        }
                        if (streamUri != null) {
                            append("\n[ATTACHED_URI: ").append(streamUri).append(']')
                        }
                    }
                    lifecycleScope.launch {
                        VoicePortRegistry.current()?.markContextTainted(sourceLabel)
                        VoicePortRegistry.current()?.onTranscriptFinalized(
                            transcript = prompt,
                            isVoiceMode = false
                        )
                    }
                    val launch = packageManager.getLaunchIntentForPackage(packageName)?.apply {
                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                    }
                    if (launch != null) startActivity(launch)
                    setResult(Activity.RESULT_CANCELED)
                    finish()
                },
                onReturnProcessText = { replacement ->
                    val resultIntent = Intent().apply {
                        putExtra(Intent.EXTRA_PROCESS_TEXT, replacement)
                    }
                    setResult(Activity.RESULT_OK, resultIntent)
                    finish()
                },
                onCancel = {
                    setResult(Activity.RESULT_CANCELED)
                    finish()
                }
            )
        }
    }
}

@Composable
private fun ShareTargetSheet(
    isProcessText: Boolean,
    isWritable: Boolean,
    initialText: String,
    imageUri: String?,
    onSendToNexus: (String) -> Unit,
    onReturnProcessText: (String) -> Unit,
    onCancel: () -> Unit
) {
    var editableText by remember { mutableStateOf(initialText) }
    val shape = CutCornerShape(topStart = 10.dp, bottomEnd = 10.dp)

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(Color(0x99030508))
            .safeDrawingPadding()
            .padding(16.dp),
        contentAlignment = Alignment.BottomCenter
    ) {
        Surface(
            modifier = Modifier
                .fillMaxWidth()
                .border(Dp.Hairline, Color(0xFFFFB800).copy(alpha = 0.6f), shape),
            shape = shape,
            color = Color(0xFF0A0F15),
            border = BorderStroke(Dp.Hairline, Color(0xFF1C2833))
        ) {
            Column(
                modifier = Modifier.padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Text(
                        text = if (isProcessText) {
                            "NEXUS // PROCESS_TEXT [TAINTED]"
                        } else {
                            "NEXUS // INGEST SHARE [TAINTED]"
                        },
                        color = Color(0xFFFFB800),
                        fontSize = 10.sp,
                        fontWeight = FontWeight.Bold,
                        fontFamily = FontFamily.Monospace,
                        letterSpacing = 1.4.sp
                    )
                    Text(
                        text = "CANCEL",
                        color = Color(0xFF8FA3B3),
                        fontSize = 10.sp,
                        fontFamily = FontFamily.Monospace,
                        modifier = Modifier.pointerInput(Unit) {
                            detectTapGestures(onTap = { onCancel() })
                        }
                    )
                }

                if (imageUri != null) {
                    Text(
                        text = "MEDIA_STREAM: $imageUri",
                        color = Color(0xFF8FA3B3),
                        fontSize = 10.sp,
                        fontFamily = FontFamily.Monospace,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }

                if (isWritable) {
                    BasicTextField(
                        value = editableText,
                        onValueChange = { editableText = it },
                        textStyle = TextStyle(
                            color = Color(0xFFE6F7FF),
                            fontSize = 13.sp,
                            fontFamily = FontFamily.Monospace
                        ),
                        cursorBrush = SolidColor(Color(0xFF00F0FF)),
                        modifier = Modifier
                            .fillMaxWidth()
                            .background(Color(0xFF030508))
                            .border(Dp.Hairline, Color(0xFF1C2833))
                            .padding(10.dp)
                    )
                } else if (initialText.isNotBlank()) {
                    Text(
                        text = initialText.take(280),
                        color = Color(0xFFE6F7FF),
                        fontSize = 13.sp,
                        maxLines = 4,
                        overflow = TextOverflow.Ellipsis
                    )
                }

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Box(
                        modifier = Modifier
                            .weight(1f)
                            .background(Color(0x1F00F0FF), CutCornerShape(topStart = 4.dp, bottomEnd = 4.dp))
                            .border(Dp.Hairline, Color(0xFF00F0FF), CutCornerShape(topStart = 4.dp, bottomEnd = 4.dp))
                            .padding(vertical = 10.dp)
                            .pointerInput(editableText) {
                                detectTapGestures(onTap = { onSendToNexus(editableText) })
                            },
                        contentAlignment = Alignment.Center
                    ) {
                        Text(
                            text = "DISPATCH TO NEXUS",
                            color = Color(0xFF00F0FF),
                            fontSize = 10.sp,
                            fontFamily = FontFamily.Monospace
                        )
                    }

                    if (isWritable) {
                        Box(
                            modifier = Modifier
                                .weight(1f)
                                .background(Color(0x1F3DFFA8), CutCornerShape(topStart = 4.dp, bottomEnd = 4.dp))
                                .border(Dp.Hairline, Color(0xFF3DFFA8), CutCornerShape(topStart = 4.dp, bottomEnd = 4.dp))
                                .padding(vertical = 10.dp)
                                .pointerInput(editableText) {
                                    detectTapGestures(onTap = { onReturnProcessText(editableText) })
                                },
                            contentAlignment = Alignment.Center
                        ) {
                            Text(
                                text = "APPLY REPLACEMENT",
                                color = Color(0xFF3DFFA8),
                                fontSize = 10.sp,
                                fontFamily = FontFamily.Monospace
                            )
                        }
                    }
                }
            }
        }
    }
}
