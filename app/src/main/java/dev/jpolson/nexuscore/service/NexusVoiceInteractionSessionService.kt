package dev.jpolson.nexuscore.service

import android.app.assist.AssistStructure
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.os.Bundle
import android.service.voice.VoiceInteractionSession
import android.service.voice.VoiceInteractionSessionService
import android.view.View
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.CutCornerShape
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.jpolson.nexuscore.voice.VoicePortRegistry
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import java.io.File
import java.io.FileOutputStream

class NexusVoiceInteractionSessionService : VoiceInteractionSessionService() {
    override fun onNewSession(args: Bundle?): VoiceInteractionSession {
        return NexusVoiceInteractionSession(this)
    }
}

/**
 * Digital Assistant session receiving `onHandleAssist(AssistState)` view-tree structure and
 * `onHandleScreenshot(Bitmap?)`, hosting a Tactical Neural OS `ComposeView` backed by
 * [OverlayLifecycleOwner] (§B4 / §B5).
 */
class NexusVoiceInteractionSession(context: Context) : VoiceInteractionSession(context) {

    private val sessionScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var lifecycleOwner: OverlayLifecycleOwner? = null

    private val _capturedPackage = MutableStateFlow<String?>(null)
    private val _capturedSummary = MutableStateFlow<String>("")
    private val _hasScreenshot = MutableStateFlow(false)
    private var latestScreenshotPath: String? = null

    override fun onCreateContentView(): View {
        val owner = OverlayLifecycleOwner().apply { performCreate() }
        lifecycleOwner = owner

        return ComposeView(context).apply {
            filterTouchesWhenObscured = true
            owner.attachToView(this)
            setContent {
                AssistantSessionSheet()
            }
        }
    }

    override fun onShow(args: Bundle?, showFlags: Int) {
        super.onShow(args, showFlags)
        lifecycleOwner?.performResume()
    }

    override fun onHide() {
        lifecycleOwner?.performPause()
        super.onHide()
    }

    override fun onDestroy() {
        lifecycleOwner?.performDestroy()
        lifecycleOwner = null
        sessionScope.cancel()
        super.onDestroy()
    }

    override fun onHandleAssist(state: AssistState) {
        super.onHandleAssist(state)
        val structure = state.assistStructure
        val content = state.assistContent
        val selfPkg = context.packageName

        var topPackage: String? = null
        var topTitle: String? = null
        val sb = StringBuilder()

        if (structure != null) {
            val winCount = structure.windowNodeCount
            for (i in 0 until winCount) {
                val winNode = structure.getWindowNodeAt(i)
                val title = winNode.title?.toString()
                val root = winNode.rootViewNode ?: continue
                val idPkg = root.idPackage
                if (idPkg == selfPkg) continue
                if (topPackage == null) topPackage = idPkg
                if (topTitle == null && !title.isNullOrBlank()) topTitle = title

                sb.append("WINDOW: ").append(title ?: idPkg ?: "unknown").append('\n')
                appendViewNodeSummary(root, sb, depth = 0, selfPkg = selfPkg)
                if (sb.length >= MAX_ASSIST_SUMMARY_CHARS) break
            }
        }

        val webUri = content?.webUri?.toString()
        if (!webUri.isNullOrBlank()) {
            sb.append("WEB_URI: ").append(webUri).append('\n')
        }

        val rawSummary = sb.toString().take(MAX_ASSIST_SUMMARY_CHARS).trim()
        val wrappedSummary = if (rawSummary.isNotBlank()) {
            ServiceEventBus.wrapUntrusted("assist_screen", rawSummary)
        } else {
            ""
        }

        _capturedPackage.value = topPackage
        _capturedSummary.value = rawSummary

        ServiceEventBus.emit(
            ServiceEvent.AssistCaptured(
                packageName = topPackage,
                windowTitle = topTitle,
                structureSummary = wrappedSummary,
                screenshotPath = latestScreenshotPath,
                hasScreenshot = _hasScreenshot.value
            )
        )
    }

    override fun onHandleScreenshot(screenshot: Bitmap?) {
        super.onHandleScreenshot(screenshot)
        if (screenshot == null) {
            _hasScreenshot.value = false
            return
        }
        _hasScreenshot.value = true
        val copy = screenshot.copy(Bitmap.Config.ARGB_8888, false) ?: return
        sessionScope.launch {
            runCatching {
                val outFile = File(context.cacheDir, "nexus_assist_screenshot.jpg")
                FileOutputStream(outFile).use { fos ->
                    copy.compress(Bitmap.CompressFormat.JPEG, 82, fos)
                }
                latestScreenshotPath = outFile.absolutePath
                ServiceEventBus.emit(
                    ServiceEvent.AssistCaptured(
                        packageName = _capturedPackage.value,
                        windowTitle = null,
                        structureSummary = _capturedSummary.value.let {
                            if (it.isNotBlank()) ServiceEventBus.wrapUntrusted("assist_screen", it) else ""
                        },
                        screenshotPath = latestScreenshotPath,
                        hasScreenshot = true
                    )
                )
            }
            copy.recycle()
        }
    }

    private fun appendViewNodeSummary(
        node: AssistStructure.ViewNode,
        sb: StringBuilder,
        depth: Int,
        selfPkg: String
    ) {
        if (depth > 16 || sb.length >= MAX_ASSIST_SUMMARY_CHARS) return
        if (node.idPackage == selfPkg) return

        val text = node.text?.toString()?.trim()
        val desc = node.contentDescription?.toString()?.trim()
        val cls = node.className?.substringAfterLast('.') ?: "View"

        if (!text.isNullOrEmpty() || !desc.isNullOrEmpty()) {
            sb.append("  ".repeat(depth.coerceAtMost(4)))
                .append(cls)
                .append(": ")
                .append((text ?: desc).orEmpty().replace('\n', ' ').take(160))
                .append('\n')
        }

        val childCount = node.childCount.coerceAtMost(40)
        for (i in 0 until childCount) {
            appendViewNodeSummary(node.getChildAt(i), sb, depth + 1, selfPkg)
            if (sb.length >= MAX_ASSIST_SUMMARY_CHARS) break
        }
    }

    @Composable
    private fun AssistantSessionSheet() {
        val pkg by _capturedPackage.asStateFlow().collectAsState()
        val summary by _capturedSummary.asStateFlow().collectAsState()
        val hasShot by _hasScreenshot.asStateFlow().collectAsState()
        val shape = CutCornerShape(topStart = 12.dp, bottomEnd = 12.dp)

        Box(
            modifier = Modifier
                .fillMaxWidth()
                .padding(16.dp),
            contentAlignment = Alignment.BottomCenter
        ) {
            Surface(
                modifier = Modifier
                    .fillMaxWidth()
                    .border(Dp.Hairline, Color(0xFF00F0FF).copy(alpha = 0.6f), shape),
                shape = shape,
                color = Color(0xCC0B1017),
                border = BorderStroke(Dp.Hairline, Color(0xFF1C2833))
            ) {
                Column(
                    modifier = Modifier.padding(14.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = "NEXUS // ASSISTANT CONTEXT",
                            color = Color(0xFF00F0FF),
                            fontSize = 11.sp,
                            fontWeight = FontWeight.Bold,
                            fontFamily = FontFamily.Monospace,
                            letterSpacing = 1.4.sp
                        )
                        Text(
                            text = "CLOSE",
                            color = Color(0xFF8FA3B3),
                            fontSize = 10.sp,
                            fontFamily = FontFamily.Monospace,
                            modifier = Modifier.pointerInput(Unit) {
                                detectTapGestures(onTap = { hide() })
                            }
                        )
                    }

                    Text(
                        text = buildString {
                            append("TARGET: ").append(pkg ?: "NO_SCREEN_CONTEXT")
                            if (hasShot) append(" · SCREENSHOT_CAPTURED")
                        },
                        color = Color(0xFF8FA3B3),
                        fontSize = 10.sp,
                        fontFamily = FontFamily.Monospace
                    )

                    if (summary.isNotBlank()) {
                        Text(
                            text = summary.take(240),
                            color = Color(0xFFE6F7FF),
                            fontSize = 12.sp,
                            maxLines = 3,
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
                                .pointerInput(Unit) {
                                    detectTapGestures(onTap = {
                                        ServiceEventBus.emit(
                                            ServiceEvent.VoiceActivationRequested(
                                                source = "ASSISTANT",
                                                mode = "LOCAL"
                                            )
                                        )
                                        VoiceSessionService.startFromVisibleUi(
                                            context = context,
                                            mode = VoiceSessionService.MODE_LOCAL_COMMAND
                                        )
                                        hide()
                                    })
                                },
                            contentAlignment = Alignment.Center
                        ) {
                            Text(
                                text = "VOICE COMMAND",
                                color = Color(0xFF00F0FF),
                                fontSize = 11.sp,
                                fontFamily = FontFamily.Monospace
                            )
                        }

                        Box(
                            modifier = Modifier
                                .weight(1f)
                                .background(Color(0x1FD37CFF), CutCornerShape(topStart = 4.dp, bottomEnd = 4.dp))
                                .border(Dp.Hairline, Color(0xFFD37CFF), CutCornerShape(topStart = 4.dp, bottomEnd = 4.dp))
                                .padding(vertical = 10.dp)
                                .pointerInput(Unit) {
                                    detectTapGestures(onTap = {
                                        val prompt = if (summary.isNotBlank()) {
                                            "Analyze the current screen context:\n" +
                                                ServiceEventBus.wrapUntrusted("assist_screen", summary)
                                        } else {
                                            "Assist me with the current screen."
                                        }
                                        sessionScope.launch {
                                            VoicePortRegistry.current()?.markContextTainted("assist_screen")
                                            VoicePortRegistry.current()?.onTranscriptFinalized(
                                                transcript = prompt,
                                                isVoiceMode = false
                                            )
                                        }
                                        val launch = context.packageManager
                                            .getLaunchIntentForPackage(context.packageName)
                                            ?.apply { addFlags(Intent.FLAG_ACTIVITY_NEW_TASK) }
                                        if (launch != null) context.startActivity(launch)
                                        hide()
                                    })
                                },
                            contentAlignment = Alignment.Center
                        ) {
                            Text(
                                text = "ANALYZE SCREEN",
                                color = Color(0xFFD37CFF),
                                fontSize = 11.sp,
                                fontFamily = FontFamily.Monospace
                            )
                        }
                    }
                }
            }
        }
    }

    companion object {
        private const val MAX_ASSIST_SUMMARY_CHARS = 3_200
    }
}
