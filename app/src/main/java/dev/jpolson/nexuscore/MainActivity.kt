package dev.jpolson.nexuscore

import android.graphics.Color as AndroidColor
import android.os.Bundle
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.PredictiveBackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import dev.jpolson.nexuscore.core.contract.McpLayerSource
import dev.jpolson.nexuscore.core.contract.RoutingPolicyMode
import dev.jpolson.nexuscore.ui.NexusRootViewModel
import dev.jpolson.nexuscore.ui.components.AnnunciatorStrip
import dev.jpolson.nexuscore.ui.components.HitlInterceptOverlay
import dev.jpolson.nexuscore.ui.components.TacticalDeckRail
import dev.jpolson.nexuscore.ui.components.TelemetryGridBackground
import dev.jpolson.nexuscore.ui.decks.Deck01Command
import dev.jpolson.nexuscore.ui.decks.Deck02Ops
import dev.jpolson.nexuscore.ui.decks.Deck03Mesh
import dev.jpolson.nexuscore.ui.decks.Deck04Soul
import dev.jpolson.nexuscore.ui.decks.Deck05Surgeon
import dev.jpolson.nexuscore.ui.decks.Deck06Shield
import dev.jpolson.nexuscore.ui.onboarding.PixelOnboardingSheet
import dev.jpolson.nexuscore.ui.shader.OrbVisualMode
import dev.jpolson.nexuscore.ui.state.AgentRunPhase
import dev.jpolson.nexuscore.ui.state.CockpitActions
import dev.jpolson.nexuscore.ui.state.CockpitUiState
import dev.jpolson.nexuscore.ui.state.PermissionCheckStatus
import dev.jpolson.nexuscore.ui.theme.LocalActiveSignal
import dev.jpolson.nexuscore.ui.theme.NexusTheme
import dev.jpolson.nexuscore.ui.theme.Nx
import dev.jpolson.nexuscore.ui.theme.NxDecks
import dev.jpolson.nexuscore.ui.theme.NxShapes
import dev.jpolson.nexuscore.ui.theme.NxType
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

class MainActivity : ComponentActivity() {

    private val viewModel: NexusRootViewModel by viewModels {
        NexusRootViewModel.Factory((application as NexusApplication).container)
    }

    private val runtimePermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) {
        viewModel.onRefreshOnboardingChecks()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.dark(AndroidColor.BLACK),
            navigationBarStyle = SystemBarStyle.dark(AndroidColor.parseColor("#030508"))
        )
        super.onCreate(savedInstanceState)

        viewModel.secureWindowCallback = { secure ->
            runOnUiThread {
                if (secure) {
                    window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
                } else {
                    window.clearFlags(WindowManager.LayoutParams.FLAG_SECURE)
                }
            }
        }

        viewModel.permissionRequestCallback = { perms ->
            runtimePermissionLauncher.launch(perms)
        }

        setContent {
            val state by viewModel.uiState.collectAsState()
            NexusCockpitRoot(
                state = state,
                actions = viewModel
            )
        }
    }

    override fun onResume() {
        super.onResume()
        viewModel.onRefreshOnboardingChecks()
    }
}

@Composable
fun NexusCockpitRoot(
    state: CockpitUiState,
    actions: CockpitActions
) {
    val localLocked = state.routingPolicyMode == RoutingPolicyMode.LOCAL_LOCK
    val hitlActive = state.pendingHitl != null
    val pagerState = rememberPagerState(
        initialPage = state.selectedDeckIndex,
        pageCount = { 6 }
    )
    val scope = rememberCoroutineScope()

    // Sync state.selectedDeckIndex <-> HorizontalPager
    LaunchedEffect(state.selectedDeckIndex) {
        if (pagerState.currentPage != state.selectedDeckIndex) {
            pagerState.animateScrollToPage(state.selectedDeckIndex)
        }
    }
    LaunchedEffect(pagerState.settledPage) {
        if (pagerState.settledPage != state.selectedDeckIndex) {
            actions.onSelectDeck(pagerState.settledPage)
        }
    }

    // §A4 Predictive back panel retract (scale 1.0 -> 0.94) when on non-home deck or onboarding open
    val backProgress = remember { mutableFloatStateOf(0f) }
    PredictiveBackHandler(enabled = state.showOnboardingSheet || pagerState.currentPage != 0) { progressFlow ->
        try {
            progressFlow.collect { event ->
                backProgress.floatValue = event.progress
            }
            backProgress.floatValue = 0f
            if (state.showOnboardingSheet) {
                actions.onOpenOnboarding(false)
            } else if (pagerState.currentPage != 0) {
                scope.launch { pagerState.animateScrollToPage(0) }
            }
        } catch (_: CancellationException) {
            backProgress.floatValue = 0f
        }
    }

    DisposableEffect(Unit) {
        onDispose { actions.onSetSecureWindow(false) }
    }

    NexusTheme(
        venue = state.activeVenue,
        localLocked = localLocked,
        hitlActive = hitlActive
    ) {
        val activeSignal = LocalActiveSignal.current
        val layerLeds = remember(state.mcpServers, state.reverseMcp.isRunning, state.archBridge.isReachable) {
            listOf(
                state.mcpServers.any { it.layer == McpLayerSource.NATIVE_PHONE_PACK && it.enabled },
                state.mcpServers.any { it.layer == McpLayerSource.ANDROID_APP_FUNCTIONS && it.enabled },
                state.archBridge.isReachable,
                state.mcpServers.any { it.layer == McpLayerSource.REMOTE_STREAMABLE_HTTP && it.enabled },
                state.reverseMcp.isRunning
            )
        }
        val miniOrbMode = when {
            hitlActive -> OrbVisualMode.HITL
            state.runPhase == AgentRunPhase.LISTENING -> OrbVisualMode.LISTEN
            state.runPhase == AgentRunPhase.SPEAKING -> OrbVisualMode.SPEAK
            state.runPhase == AgentRunPhase.THINKING || state.runPhase == AgentRunPhase.EXECUTING_TOOL -> OrbVisualMode.THINK
            else -> OrbVisualMode.IDLE
        }
        val pendingSetupCount = remember(state.onboardingItems) {
            state.onboardingItems.count {
                it.status == PermissionCheckStatus.ACTION_REQUIRED ||
                    it.status == PermissionCheckStatus.RESTRICTED_LOCKED
            }
        }

        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(Nx.Abyss)
        ) {
            TelemetryGridBackground(
                pagerOffset = { pagerState.currentPage + pagerState.currentPageOffsetFraction },
                modifier = Modifier
                    .fillMaxSize()
                    .windowInsetsPadding(WindowInsets.safeDrawing)
                    .background(Nx.Void)
                    .graphicsLayer {
                        val s = 1f - (backProgress.floatValue * 0.06f)
                        scaleX = s
                        scaleY = s
                    }
            ) {
                Column(modifier = Modifier.fillMaxSize()) {
                    // Persistent 28dp Top Telemetry Annunciator Strip (§A4)
                    AnnunciatorStrip(
                        venue = state.activeVenue,
                        localLocked = localLocked,
                        hitlActive = hitlActive,
                        thermalHeadroom = state.thermalHeadroom,
                        usedTokens = state.tokenBudget.usedTokens,
                        maxTokens = state.tokenBudget.tokenLimit,
                        tainted = state.isSessionTainted,
                        firewallActive = true,
                        mcpLayerStates = layerLeds,
                        shizukuActive = state.shizuku.permissionGranted,
                        showMiniOrb = pagerState.currentPage != 0,
                        miniOrbMode = miniOrbMode,
                        onJumpToDeck = { idx ->
                            scope.launch { pagerState.animateScrollToPage(idx) }
                        }
                    )

                    // L0 Deck Title + Onboarding / Hardware Status Trigger Bar
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .background(Nx.Panel)
                            .padding(horizontal = 12.dp, vertical = 6.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        val deckMeta = NxDecks.All.getOrElse(pagerState.currentPage) { NxDecks.All.first() }
                        Text(
                            text = "${deckMeta.code} // ${deckMeta.title}",
                            style = NxType.L0,
                            color = activeSignal.core.copy(alpha = 0.88f)
                        )

                        Row(
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            if (state.statusBannerText.isNotBlank()) {
                                Text(
                                    text = state.statusBannerText.take(28),
                                    style = NxType.L4,
                                    color = Nx.TextMid
                                )
                            }
                            Box(
                                modifier = Modifier
                                    .clip(NxShapes.ChamferXs)
                                    .background(
                                        if (pendingSetupCount > 0) Nx.Cloud.wash else activeSignal.wash
                                    )
                                    .border(
                                        Dp.Hairline,
                                        if (pendingSetupCount > 0) Nx.Cloud.line else activeSignal.line,
                                        NxShapes.ChamferXs
                                    )
                                    .clickable { actions.onOpenOnboarding(true) }
                                    .padding(horizontal = 8.dp, vertical = 3.dp)
                            ) {
                                Text(
                                    text = if (pendingSetupCount > 0) "SYS INIT [$pendingSetupCount]" else "SYS READY",
                                    style = NxType.L4,
                                    color = if (pendingSetupCount > 0) Nx.Cloud.core else Nx.Ok.core
                                )
                            }
                        }
                    }

                    // 6-Deck Horizontal Pager (`beyondViewportPageCount = 0` so off-screen shaders sleep!)
                    HorizontalPager(
                        state = pagerState,
                        beyondViewportPageCount = 0,
                        modifier = Modifier
                            .weight(1f)
                            .fillMaxWidth()
                    ) { page ->
                        when (page) {
                            0 -> Deck01Command(state = state, actions = actions)
                            1 -> Deck02Ops(state = state, actions = actions)
                            2 -> Deck03Mesh(state = state, actions = actions)
                            3 -> Deck04Soul(state = state, actions = actions)
                            4 -> Deck05Surgeon(state = state, actions = actions)
                            5 -> Deck06Shield(state = state, actions = actions)
                        }
                    }

                    // 6-Segment Tactical Hardware Deck Rail (§A4)
                    TacticalDeckRail(
                        selectedIndex = pagerState.currentPage,
                        onSelectDeck = { idx ->
                            scope.launch { pagerState.animateScrollToPage(idx) }
                        }
                    )
                }

                // 1px Cyan Screen-Perimeter Lock Frame when LOCAL LOCK is engaged (§A8.1)
                if (localLocked) {
                    Box(
                        modifier = Modifier
                            .fillMaxSize()
                            .border(Dp.Hairline, Nx.Local.line)
                    )
                }

                // Full-screen 4-Corner Crimson HITL Intercept Modal (§A5, §A8)
                val activeHitl = state.pendingHitl
                if (activeHitl != null) {
                    HitlInterceptOverlay(
                        request = activeHitl,
                        onResolve = { resolution -> actions.onResolveHitl(resolution) }
                    )
                }

                // Pixel 11 Onboarding & Sideload Restricted-Settings Unlocker Sheet
                if (state.showOnboardingSheet) {
                    PixelOnboardingSheet(
                        state = state,
                        actions = actions,
                        onDismiss = { actions.onOpenOnboarding(false) }
                    )
                }
            }
        }
    }
}
