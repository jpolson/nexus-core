package dev.jpolson.nexuscore.ui.decks

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.rememberTransformableState
import androidx.compose.foundation.gestures.transformable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import dev.jpolson.nexuscore.ui.components.ChamferPanel
import dev.jpolson.nexuscore.ui.components.CipherSectionHeader
import dev.jpolson.nexuscore.ui.state.CockpitActions
import dev.jpolson.nexuscore.ui.state.CockpitUiState
import dev.jpolson.nexuscore.ui.state.DiffLineKind
import dev.jpolson.nexuscore.ui.state.MemoryNodeUi
import dev.jpolson.nexuscore.ui.state.SkillDocumentUi
import dev.jpolson.nexuscore.ui.state.SoulViewMode
import dev.jpolson.nexuscore.ui.theme.LocalActiveSignal
import dev.jpolson.nexuscore.ui.theme.Nx
import dev.jpolson.nexuscore.ui.theme.NxShapes
import dev.jpolson.nexuscore.ui.theme.NxType
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.sin

/**
 * 04 // SOUL CONSTELLATION & SKILL.MD STUDIO (§A8.4)
 * Tabbed hardware view:
 * - CONSTELLATION: high-speed batched Canvas with shape-coded memory nodes
 *   (dot=CONCEPT, ring=PERSON, diamond=APP, square=SKILL, hex=FACT/PREFERENCE),
 *   pan/zoom + ±6° rotation-vector parallax (registered ONLY while visible),
 *   LOD labels near focus, and tap-to-inspect/create/prune.
 * - SKILL.MD STUDIO: Hermes-style self-evolving skills list, line-numbered editor
 *   with YAML frontmatter highlight, .prev.md diff viewer, and synthesis trigger.
 */
@Composable
fun Deck04Soul(
    state: CockpitUiState,
    actions: CockpitActions,
    modifier: Modifier = Modifier
) {
    val activeSignal = LocalActiveSignal.current

    Column(
        modifier = modifier
            .fillMaxSize()
            .padding(horizontal = 12.dp, vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        // Header + Mode Switcher
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = "04 // SOUL & SKILLS",
                    style = NxType.L0,
                    color = Nx.accentText(activeSignal).copy(alpha = 0.85f)
                )
                Text(
                    text = "${state.memoryNodes.size} MEM NODES · ${state.skills.size} SKILLS",
                    style = NxType.L4,
                    color = Nx.TextLo
                )
            }
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                NxTagChip(
                    label = "CONSTELLATION",
                    signal = activeSignal,
                    selected = state.soulViewMode == SoulViewMode.CONSTELLATION,
                    onClick = { actions.onSelectSoulViewMode(SoulViewMode.CONSTELLATION) }
                )
                NxTagChip(
                    label = "SKILL.MD",
                    signal = activeSignal,
                    selected = state.soulViewMode == SoulViewMode.SKILLS_STUDIO,
                    onClick = { actions.onSelectSoulViewMode(SoulViewMode.SKILLS_STUDIO) }
                )
            }
        }

        when (state.soulViewMode) {
            SoulViewMode.CONSTELLATION -> ConstellationView(
                nodes = state.memoryNodes,
                edges = state.memoryEdges,
                onCreateNode = actions::onCreateMemoryNode,
                onPruneNode = actions::onPruneMemoryNode,
                modifier = Modifier.weight(1f)
            )
            SoulViewMode.SKILLS_STUDIO -> SkillsStudioView(
                skills = state.skills,
                selectedSlug = state.selectedSkillSlug,
                onSelectSkill = actions::onSelectSkill,
                onSaveSkill = actions::onSaveSkillMarkdown,
                onSynthesize = actions::onSynthesizeSkillFromSession,
                modifier = Modifier.weight(1f)
            )
        }
    }
}

@Composable
private fun ConstellationView(
    nodes: List<MemoryNodeUi>,
    edges: List<dev.jpolson.nexuscore.ui.state.MemoryEdgeUi>,
    onCreateNode: (String, String, String) -> Unit,
    onPruneNode: (String) -> Unit,
    modifier: Modifier = Modifier
) {
    val activeSignal = LocalActiveSignal.current
    val context = LocalContext.current
    val textMeasurer = rememberTextMeasurer()

    var selectedNodeId by remember { mutableStateOf<String?>(null) }
    var showCreateForm by remember { mutableStateOf(false) }
    var newLabel by remember { mutableStateOf("") }
    var newKind by remember { mutableStateOf("CONCEPT") }
    var newContent by remember { mutableStateOf("") }

    var zoom by remember { mutableFloatStateOf(1f) }
    var pan by remember { mutableStateOf(Offset.Zero) }
    var parallaxEnabled by remember { mutableStateOf(true) }

    // ±6° rotation-vector parallax registered ONLY while this view is visible & enabled
    val tiltX = remember { mutableFloatStateOf(0f) }
    val tiltY = remember { mutableFloatStateOf(0f) }
    DisposableEffect(context, parallaxEnabled) {
        if (!parallaxEnabled) {
            tiltX.floatValue = 0f
            tiltY.floatValue = 0f
            onDispose { }
        } else {
            val sm = context.getSystemService(Context.SENSOR_SERVICE) as? SensorManager
            val sensor = sm?.getDefaultSensor(Sensor.TYPE_GAME_ROTATION_VECTOR)
                ?: sm?.getDefaultSensor(Sensor.TYPE_ROTATION_VECTOR)
            val rotMatrix = FloatArray(9)
            val orientation = FloatArray(3)
            val listener = object : SensorEventListener {
                override fun onSensorChanged(event: SensorEvent) {
                    SensorManager.getRotationMatrixFromVector(rotMatrix, event.values)
                    SensorManager.getOrientation(rotMatrix, orientation)
                    val maxRad = Math.toRadians(6.0).toFloat()
                    tiltX.floatValue = (orientation[2].coerceIn(-maxRad, maxRad) / maxRad) * 18f
                    tiltY.floatValue = (orientation[1].coerceIn(-maxRad, maxRad) / maxRad) * 18f
                }

                override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit
            }
            if (sensor != null) {
                sm?.registerListener(listener, sensor, SensorManager.SENSOR_DELAY_UI)
            }
            onDispose {
                sm?.unregisterListener(listener)
            }
        }
    }

    val transformState = rememberTransformableState { zoomChange, panChange, _ ->
        zoom = (zoom * zoomChange).coerceIn(0.5f, 3.0f)
        pan += panChange
    }

    // Deterministic ring projection fallback when node coordinates are (0,0)
    val projectedNodes = remember(nodes) {
        val visible = nodes.take(2000)
        visible.mapIndexed { idx, n ->
            if (n.x != 0f || n.y != 0f) {
                n
            } else {
                val angle = (idx * 2.399963f) // golden angle spiral
                val radius = 0.2f + 0.7f * kotlin.math.sqrt((idx + 0.5f) / visible.size.coerceAtLeast(1))
                n.copy(
                    x = cos(angle) * radius,
                    y = sin(angle) * radius,
                    z = ((idx % 5) - 2) * 0.2f
                )
            }
        }
    }
    val nodeById = remember(projectedNodes) { projectedNodes.associateBy { it.nodeId } }
    val selectedNode = selectedNodeId?.let { nodeById[it] }

    Column(modifier = modifier, verticalArrangement = Arrangement.spacedBy(8.dp)) {
        // Shape legend + controls
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            NxTagChip(label = "● CONCEPT", signal = Nx.Local)
            NxTagChip(label = "◎ PERSON", signal = Nx.Local)
            NxTagChip(label = "◆ APP", signal = Nx.Local)
            NxTagChip(label = "■ SKILL", signal = Nx.Local)
            NxTagChip(label = "⬡ FACT", signal = Nx.Local)
            NxTagChip(
                label = if (parallaxEnabled) "TILT: ON" else "TILT: OFF",
                signal = activeSignal,
                selected = parallaxEnabled,
                onClick = { parallaxEnabled = !parallaxEnabled }
            )
            NxTagChip(
                label = "+ NODE",
                signal = Nx.Ok,
                selected = showCreateForm,
                onClick = { showCreateForm = !showCreateForm }
            )
        }

        // Inline Create Memory Node Panel
        AnimatedVisibility(visible = showCreateForm) {
            ChamferPanel(focused = true, focusSignal = Nx.Ok, modifier = Modifier.fillMaxWidth()) {
                CipherSectionHeader(index = "MEM", title = "NEW MEMORY NODE", signal = Nx.Ok)
                Spacer(modifier = Modifier.height(6.dp))
                Row(
                    modifier = Modifier.horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    listOf("CONCEPT", "PERSON", "APP", "SKILL", "PREFERENCE", "FACT").forEach { k ->
                        NxTagChip(
                            label = k,
                            signal = Nx.Ok,
                            selected = newKind == k,
                            onClick = { newKind = k }
                        )
                    }
                }
                Spacer(modifier = Modifier.height(6.dp))
                NxTerminalField(
                    value = newLabel,
                    onValueChange = { newLabel = it },
                    placeholder = "Node label",
                    accentColor = Nx.Ok.core
                )
                Spacer(modifier = Modifier.height(6.dp))
                NxTerminalField(
                    value = newContent,
                    onValueChange = { newContent = it },
                    placeholder = "Semantic memory fact / detail",
                    singleLine = false,
                    maxLines = 2,
                    accentColor = Nx.Ok.core
                )
                Spacer(modifier = Modifier.height(6.dp))
                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                    NxActionButton(
                        label = "STORE NODE",
                        signal = Nx.Ok,
                        filled = true,
                        enabled = newLabel.isNotBlank() && newContent.isNotBlank(),
                        onClick = {
                            onCreateNode(newLabel.trim(), newKind, newContent.trim())
                            newLabel = ""
                            newContent = ""
                            showCreateForm = false
                        }
                    )
                }
            }
        }

        // Batched Constellation Canvas
        Box(
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth()
                .clip(NxShapes.ChamferMd)
                .background(Nx.Void)
                .border(Dp.Hairline, Nx.Hairline, NxShapes.ChamferMd)
                .transformable(state = transformState)
                .pointerInput(projectedNodes, zoom, pan) {
                    detectTapGestures { tap ->
                        val cx = size.width * 0.5f + pan.x
                        val cy = size.height * 0.5f + pan.y
                        val baseR = minOf(size.width, size.height) * 0.42f * zoom
                        val hit = projectedNodes.minByOrNull { n ->
                            val px = cx + n.x * baseR + tiltX.floatValue * (1f + n.z)
                            val py = cy + n.y * baseR + tiltY.floatValue * (1f + n.z)
                            hypot(tap.x - px, tap.y - py)
                        }
                        if (hit != null) {
                            val px = cx + hit.x * baseR + tiltX.floatValue * (1f + hit.z)
                            val py = cy + hit.y * baseR + tiltY.floatValue * (1f + hit.z)
                            selectedNodeId = if (hypot(tap.x - px, tap.y - py) <= 44f) hit.nodeId else null
                        }
                    }
                }
        ) {
            if (projectedNodes.isEmpty()) {
                Text(
                    text = "SOUL GRAPH · NO SIGNAL",
                    style = NxType.L1,
                    color = Nx.TextLo,
                    modifier = Modifier.align(Alignment.Center)
                )
            } else {
                Canvas(modifier = Modifier.fillMaxSize()) {
                    val cx = size.width * 0.5f + pan.x
                    val cy = size.height * 0.5f + pan.y
                    val baseR = minOf(size.width, size.height) * 0.42f * zoom
                    val tx = tiltX.floatValue
                    val ty = tiltY.floatValue

                    // Concentric scale reticle rings (data = graph radius)
                    drawCircle(
                        color = Nx.Grid,
                        radius = baseR * 0.5f,
                        center = Offset(cx, cy),
                        style = androidx.compose.ui.graphics.drawscope.Stroke(width = 1f)
                    )
                    drawCircle(
                        color = Nx.Grid,
                        radius = baseR,
                        center = Offset(cx, cy),
                        style = androidx.compose.ui.graphics.drawscope.Stroke(width = 1f)
                    )

                    // Draw edges
                    edges.forEach { e ->
                        val a = nodeById[e.fromNodeId] ?: return@forEach
                        val b = nodeById[e.toNodeId] ?: return@forEach
                        val ax = cx + a.x * baseR + tx * (1f + a.z)
                        val ay = cy + a.y * baseR + ty * (1f + a.z)
                        val bx = cx + b.x * baseR + tx * (1f + b.z)
                        val by = cy + b.y * baseR + ty * (1f + b.z)
                        val connected = selectedNodeId != null &&
                            (e.fromNodeId == selectedNodeId || e.toNodeId == selectedNodeId)
                        drawLine(
                            color = if (connected) activeSignal.line else Nx.Hairline.copy(alpha = 0.65f),
                            start = Offset(ax, ay),
                            end = Offset(bx, by),
                            strokeWidth = if (connected) 1.5f else 1f
                        )
                    }

                    // Draw shape-coded nodes (monochrome tactical ramp — NO rainbow slop)
                    projectedNodes.forEach { n ->
                        val px = cx + n.x * baseR + tx * (1f + n.z)
                        val py = cy + n.y * baseR + ty * (1f + n.z)
                        val depthScale = (0.75f + (n.z + 1f) * 0.25f).coerceIn(0.6f, 1.3f)
                        val r = (4.5f + n.importance * 5f) * depthScale
                        val isFocused = n.nodeId == selectedNodeId
                        val color = when {
                            isFocused -> activeSignal.core
                            n.importance >= 0.78f -> Nx.TextHi
                            else -> Nx.TextMid.copy(alpha = (0.55f + depthScale * 0.35f).coerceIn(0.35f, 1f))
                        }

                        drawMemoryShape(
                            kind = n.kind,
                            center = Offset(px, py),
                            radius = r,
                            color = color,
                            isFocused = isFocused
                        )

                        // LOD labels: only near center focus, selected node, or zoomed in
                        val distFromCenter = hypot(px - size.width * 0.5f, py - size.height * 0.5f)
                        val showLabel = isFocused || zoom >= 1.35f ||
                            (distFromCenter < minOf(size.width, size.height) * 0.24f && n.importance >= 0.55f)
                        if (showLabel) {
                            val labelRes = textMeasurer.measure(
                                text = n.label.take(18).uppercase(),
                                style = NxType.L4.copy(
                                    color = if (isFocused) Nx.accentText(activeSignal) else Nx.TextMid
                                )
                            )
                            drawText(labelRes, topLeft = Offset(px + r + 5f, py - labelRes.size.height * 0.5f))
                        }
                    }
                }
            }
        }

        // Node Inspector Drawer
        AnimatedVisibility(visible = selectedNode != null) {
            selectedNode?.let { node ->
                ChamferPanel(focused = true, focusSignal = activeSignal, modifier = Modifier.fillMaxWidth()) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = "${node.kind} · ${node.label.uppercase()}",
                                style = NxType.L1,
                                color = Nx.accentText(activeSignal)
                            )
                            Text(
                                text = "IMP ${String.format("%.2f", node.importance)} · HITS ${node.accessCount}",
                                style = NxType.L4,
                                color = Nx.TextLo
                            )
                        }
                        NxActionButton(
                            label = "PRUNE",
                            signal = Nx.Threat,
                            onClick = {
                                onPruneNode(node.nodeId)
                                selectedNodeId = null
                            }
                        )
                    }
                    Spacer(modifier = Modifier.height(6.dp))
                    Text(text = node.content, style = NxType.L2.copy(color = Nx.TextMid))
                }
            }
        }
    }
}

@Composable
private fun SkillsStudioView(
    skills: List<SkillDocumentUi>,
    selectedSlug: String?,
    onSelectSkill: (String) -> Unit,
    onSaveSkill: (String, String) -> Unit,
    onSynthesize: () -> Unit,
    modifier: Modifier = Modifier
) {
    val activeSignal = LocalActiveSignal.current
    val activeSkill = remember(skills, selectedSlug) {
        skills.firstOrNull { it.slug == selectedSlug } ?: skills.firstOrNull()
    }
    var editorDraft by remember(activeSkill?.slug, activeSkill?.markdownContent) {
        mutableStateOf(activeSkill?.markdownContent ?: "")
    }
    var showDiff by remember(activeSkill?.slug) { mutableStateOf(false) }

    Column(modifier = modifier, verticalArrangement = Arrangement.spacedBy(8.dp)) {
        // Skills horizontal strip + Synthesize trigger
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            Row(
                modifier = Modifier
                    .weight(1f)
                    .horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                skills.forEach { sk ->
                    NxTagChip(
                        label = sk.slug,
                        signal = activeSignal,
                        selected = sk.slug == activeSkill?.slug,
                        onClick = { onSelectSkill(sk.slug) }
                    )
                }
            }
            NxActionButton(
                label = "SYNTHESIZE",
                signal = Nx.Cloud,
                onClick = onSynthesize
            )
        }

        if (activeSkill == null) {
            ChamferPanel(modifier = Modifier.fillMaxWidth()) {
                Text(text = "NO SKILL.MD FILES LOADED", style = NxType.L1, color = Nx.TextLo)
            }
            return@Column
        }

        // Skill Meta + Action Row
        ChamferPanel(
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth()
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = "${activeSkill.name.uppercase()} · V${activeSkill.version}",
                        style = NxType.L1,
                        color = Nx.accentText(activeSignal),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    Text(
                        text = activeSkill.description,
                        style = NxType.L4,
                        color = Nx.TextLo,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    if (activeSkill.hasPrevVersion) {
                        NxTagChip(
                            label = if (showDiff) "EDITOR" else "DIFF .PREV",
                            signal = Nx.Cloud,
                            selected = showDiff,
                            onClick = { showDiff = !showDiff }
                        )
                    }
                    NxActionButton(
                        label = "SAVE",
                        signal = Nx.Ok,
                        filled = true,
                        onClick = { onSaveSkill(activeSkill.slug, editorDraft) }
                    )
                }
            }
            Spacer(modifier = Modifier.height(8.dp))
            NxRowDivider()
            Spacer(modifier = Modifier.height(8.dp))

            if (showDiff) {
                SkillDiffViewer(
                    diffLines = activeSkill.diffLines,
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxWidth()
                )
            } else {
                SkillMarkdownLineEditor(
                    markdown = editorDraft,
                    onMarkdownChange = { editorDraft = it },
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxWidth()
                )
            }
        }
    }
}

@Composable
private fun SkillMarkdownLineEditor(
    markdown: String,
    onMarkdownChange: (String) -> Unit,
    modifier: Modifier = Modifier
) {
    val lines = remember(markdown) { markdown.lines() }
    val scroll = rememberScrollState()

    Column(
        modifier = modifier
            .verticalScroll(scroll)
            .background(Nx.Void)
            .border(Dp.Hairline, Nx.Hairline)
            .padding(8.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp)
    ) {
        // Highlighted YAML frontmatter preview
        val highlighted = remember(markdown) { highlightSkillFrontmatter(markdown) }
        Text(
            text = "PREVIEW · ${lines.size} LINES",
            style = NxType.L4,
            color = Nx.TextLo
        )
        Row(modifier = Modifier.fillMaxWidth()) {
            Column(modifier = Modifier.width(28.dp)) {
                lines.forEachIndexed { idx, _ ->
                    Text(
                        text = "${idx + 1}",
                        style = NxType.L4.copy(color = Nx.TextOff)
                    )
                }
            }
            Text(
                text = highlighted,
                style = NxType.L3,
                modifier = Modifier.weight(1f)
            )
        }
        Spacer(modifier = Modifier.height(6.dp))
        NxRowDivider()
        Spacer(modifier = Modifier.height(6.dp))
        Text(text = "RAW EDITOR", style = NxType.L4, color = Nx.TextLo)
        NxTerminalField(
            value = markdown,
            onValueChange = onMarkdownChange,
            placeholder = "---\nname: skill-name\n---",
            singleLine = false,
            maxLines = 28,
            modifier = Modifier.fillMaxWidth()
        )
    }
}

private fun highlightSkillFrontmatter(raw: String) = buildAnnotatedString {
    append(raw)
    val fenceColor = SpanStyle(color = Nx.Cloud.core)
    val keyColor = SpanStyle(color = Nx.Local.core.copy(alpha = 0.8f))
    val valueColor = SpanStyle(color = Nx.Bone)
    val headingColor = SpanStyle(color = Nx.Ok.core)

    var inFrontmatter = false
    var fenceCount = 0
    var cursor = 0
    val lines = raw.split('\n')
    for (line in lines) {
        val len = line.length
        when {
            line.trim() == "---" && fenceCount < 2 -> {
                fenceCount++
                inFrontmatter = fenceCount == 1
                addStyle(fenceColor, cursor, cursor + len)
            }
            inFrontmatter && line.contains(':') -> {
                val colon = line.indexOf(':')
                addStyle(keyColor, cursor, cursor + colon + 1)
                addStyle(valueColor, cursor + colon + 1, cursor + len)
            }
            line.startsWith("#") -> {
                addStyle(headingColor, cursor, cursor + len)
            }
        }
        cursor += len + 1
    }
}

@Composable
private fun SkillDiffViewer(
    diffLines: List<dev.jpolson.nexuscore.ui.state.SkillDiffLine>,
    modifier: Modifier = Modifier
) {
    Column(
        modifier = modifier
            .verticalScroll(rememberScrollState())
            .background(Nx.Void)
            .border(Dp.Hairline, Nx.Hairline)
            .padding(8.dp),
        verticalArrangement = Arrangement.spacedBy(2.dp)
    ) {
        if (diffLines.isEmpty()) {
            Text("NO DIFFERENCES VS .PREV.MD", style = NxType.L4, color = Nx.TextLo)
        } else {
            diffLines.forEach { line ->
                val bg = when (line.kind) {
                    DiffLineKind.ADDED -> Nx.Ok.ghost
                    DiffLineKind.REMOVED -> Nx.Threat.ghost
                    DiffLineKind.CONTEXT -> Color.Transparent
                }
                val fg = when (line.kind) {
                    DiffLineKind.ADDED -> Nx.Ok.core
                    DiffLineKind.REMOVED -> Nx.Threat.core
                    DiffLineKind.CONTEXT -> Nx.TextMid
                }
                val prefix = when (line.kind) {
                    DiffLineKind.ADDED -> "+ "
                    DiffLineKind.REMOVED -> "- "
                    DiffLineKind.CONTEXT -> "  "
                }
                Text(
                    text = "$prefix${line.text}",
                    style = NxType.L3.copy(color = fg),
                    modifier = Modifier
                        .fillMaxWidth()
                        .background(bg)
                        .padding(horizontal = 4.dp, vertical = 1.dp)
                )
            }
        }
    }
}
