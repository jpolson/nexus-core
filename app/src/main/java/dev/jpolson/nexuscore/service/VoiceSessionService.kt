package dev.jpolson.nexuscore.service

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import androidx.lifecycle.LifecycleService
import androidx.lifecycle.lifecycleScope
import dev.jpolson.nexuscore.core.security.KeystoreVault
import dev.jpolson.nexuscore.voice.AudioCaptureHub
import dev.jpolson.nexuscore.voice.GeminiLiveDuplexEngine
import dev.jpolson.nexuscore.voice.LiveModelMode
import dev.jpolson.nexuscore.voice.LiveVisionSource
import dev.jpolson.nexuscore.voice.LocalVoiceEngine
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import okhttp3.OkHttpClient

/**
 * Foreground service hosting active voice & vision capture (§B2 / P0 #8).
 *
 * CRITICAL ANDROID 14–17 RULE (P0 #8):
 * - Mic/Camera foreground services CANNOT be started from background receivers (`BOOT_COMPLETED`,
 *   `ACTION_POWER_CONNECTED`, alarms). Always start via [startFromVisibleUi] from a visible
 *   Activity, Cyber-HUD tap, Quick Settings tile, or Digital Assistant session.
 * - Uses `FOREGROUND_SERVICE_TYPE_MICROPHONE` by default and adds
 *   `FOREGROUND_SERVICE_TYPE_CAMERA` ONLY when camera vision is actively requested.
 */
class VoiceSessionService : LifecycleService() {

    private var audioHub: AudioCaptureHub? = null
    private var localEngine: LocalVoiceEngine? = null
    private var liveEngine: GeminiLiveDuplexEngine? = null
    private var cameraActive = false

    override fun onCreate() {
        super.onCreate()
        instance = this
        ensureChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        super.onStartCommand(intent, flags, startId)
        val action = intent?.action ?: MODE_LOCAL_COMMAND

        if (action == ACTION_STOP) {
            shutdownSessionAndStop()
            return START_NOT_STICKY
        }

        if (!hasPermission(Manifest.permission.RECORD_AUDIO)) {
            _lastServiceError.value = "RECORD_AUDIO_PERMISSION_MISSING"
            stopSelf()
            return START_NOT_STICKY
        }

        val wantsCamera = intent?.getBooleanExtra(EXTRA_ENABLE_CAMERA, false) == true &&
            hasPermission(Manifest.permission.CAMERA)
        val wantsScreenVision = intent?.getBooleanExtra(EXTRA_ENABLE_SCREEN_VISION, false) == true

        if (!promoteForegroundWithType(includeCamera = wantsCamera)) {
            stopSelf()
            return START_NOT_STICKY
        }

        ensureEnginesInitialized()
        _isRunning.value = true

        when (action) {
            MODE_LOCAL_COMMAND -> {
                lifecycleScope.launch {
                    liveEngine?.stopSession()
                    localEngine?.stopWakeWordLoop()
                    localEngine?.startListening()
                }
            }
            MODE_WAKE_WORD -> {
                // Foreground-only wake-word inside visible-UI-started mic FGS (§B4 / P0 #8)
                lifecycleScope.launch {
                    liveEngine?.stopSession()
                    localEngine?.startForegroundWakeWordLoop(isForegroundMicServiceActive = true)
                }
            }
            MODE_LIVE_DUPLEX, MODE_LIVE_1 -> {
                val modelMode = if (action == MODE_LIVE_DUPLEX) {
                    LiveModelMode.DUPLEX_1
                } else {
                    LiveModelMode.LIVE_1
                }
                val visionSource = when {
                    wantsCamera -> LiveVisionSource.CAMERA
                    wantsScreenVision -> LiveVisionSource.SCREEN
                    else -> LiveVisionSource.NONE
                }
                lifecycleScope.launch {
                    localEngine?.stopWakeWordLoop()
                    localEngine?.stopListening()
                    val ok = liveEngine?.startSession(
                        mode = modelMode,
                        initialVisionSource = if (visionSource == LiveVisionSource.CAMERA) {
                            LiveVisionSource.NONE
                        } else {
                            visionSource
                        }
                    ) ?: false
                    if (ok && wantsCamera) {
                        liveEngine?.startCameraVision(this@VoiceSessionService, this@VoiceSessionService)
                    }
                }
            }
            ACTION_TOGGLE_CAMERA -> {
                val enable = wantsCamera
                promoteForegroundWithType(includeCamera = enable)
                if (enable) {
                    liveEngine?.startCameraVision(this, this)
                } else {
                    liveEngine?.stopCameraVision()
                }
            }
        }

        return START_NOT_STICKY
    }

    override fun onDestroy() {
        _isRunning.value = false
        if (instance === this) {
            instance = null
        }
        lifecycleScope.launch {
            runCatching { liveEngine?.stopSession() }
            runCatching { localEngine?.stopWakeWordLoop() }
            runCatching { localEngine?.stopListening() }
            runCatching { localEngine?.stopSpeakingNow() }
            // Shared singleton engines outlive this FGS. Shutting them down here
            // destroyed TTS for the rest of the process and made later voice turns silent.
            if (localEngine !== registeredLocalEngine) {
                runCatching { localEngine?.shutdown() }
            }
            runCatching { audioHub?.stopCapture() }
        }
        super.onDestroy()
    }

    fun getAudioHub(): AudioCaptureHub? = audioHub
    fun getLocalEngine(): LocalVoiceEngine? = localEngine
    fun getLiveEngine(): GeminiLiveDuplexEngine? = liveEngine

    private fun ensureEnginesInitialized() {
        val hub = audioHub ?: registeredAudioHub ?: AudioCaptureHub(applicationContext).also {
            registeredAudioHub = it
        }
        audioHub = hub

        val local = localEngine ?: registeredLocalEngine ?: LocalVoiceEngine(applicationContext, hub).also {
            registeredLocalEngine = it
        }
        localEngine = local

        val live = liveEngine ?: registeredLiveEngine ?: GeminiLiveDuplexEngine(
            okHttpClient = OkHttpClient(),
            audioHub = hub,
            apiKeyProvider = { KeystoreVault(applicationContext).geminiApiKey }
        ).also {
            registeredLiveEngine = it
        }
        liveEngine = live
    }

    private fun promoteForegroundWithType(includeCamera: Boolean): Boolean {
        cameraActive = includeCamera
        val fgsType = if (includeCamera && hasPermission(Manifest.permission.CAMERA)) {
            ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE or ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA
        } else {
            ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
        }

        val stopIntent = Intent(this, VoiceSessionService::class.java).apply { action = ACTION_STOP }
        val stopPi = PendingIntent.getService(
            this,
            1,
            stopIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val notification = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_btn_speak_now)
            .setContentTitle(if (cameraActive) "NEXUS // LIVE AV ACTIVE" else "NEXUS // VOICE MIC ACTIVE")
            .setContentText("AEC Voice Communication session running")
            .setOngoing(true)
            .setSilent(true)
            .setCategory(NotificationCompat.CATEGORY_CALL)
            .addAction(0, "STOP", stopPi)
            .build()

        return try {
            startForeground(NOTIFICATION_ID, notification, fgsType)
            true
        } catch (t: Throwable) {
            // Protects against ForegroundServiceStartNotAllowedException if started improperly
            _lastServiceError.value = t.message ?: "FGS_MIC_START_NOT_ALLOWED"
            false
        }
    }

    private fun shutdownSessionAndStop() {
        lifecycleScope.launch {
            runCatching { liveEngine?.stopSession() }
            runCatching { localEngine?.stopWakeWordLoop() }
            runCatching { localEngine?.stopListening() }
            runCatching { localEngine?.stopSpeakingNow() }
            runCatching { audioHub?.stopCapture() }
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
        }
    }

    private fun ensureChannel() {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val channel = NotificationChannel(
            CHANNEL_ID,
            "NEXUS // Active Voice & Vision",
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            description = "Microphone and camera foreground session indicator"
        }
        nm.createNotificationChannel(channel)
    }

    private fun hasPermission(permission: String): Boolean =
        ContextCompat.checkSelfPermission(this, permission) == PackageManager.PERMISSION_GRANTED

    companion object {
        const val MODE_LOCAL_COMMAND = "dev.jpolson.nexuscore.voice.LOCAL_COMMAND"
        const val MODE_WAKE_WORD = "dev.jpolson.nexuscore.voice.WAKE_WORD"
        const val MODE_LIVE_DUPLEX = "dev.jpolson.nexuscore.voice.LIVE_DUPLEX"
        const val MODE_LIVE_1 = "dev.jpolson.nexuscore.voice.LIVE_1"
        const val ACTION_TOGGLE_CAMERA = "dev.jpolson.nexuscore.voice.TOGGLE_CAMERA"
        const val ACTION_STOP = "dev.jpolson.nexuscore.voice.STOP"

        const val EXTRA_ENABLE_CAMERA = "extra_enable_camera"
        const val EXTRA_ENABLE_SCREEN_VISION = "extra_enable_screen_vision"

        private const val CHANNEL_ID = "nexus_voice_session_channel"
        private const val NOTIFICATION_ID = 7702

        @Volatile
        var instance: VoiceSessionService? = null
            private set

        @Volatile
        private var registeredAudioHub: AudioCaptureHub? = null
        @Volatile
        private var registeredLocalEngine: LocalVoiceEngine? = null
        @Volatile
        private var registeredLiveEngine: GeminiLiveDuplexEngine? = null

        private val _isRunning = MutableStateFlow(false)
        val isRunning: StateFlow<Boolean> = _isRunning.asStateFlow()

        private val _lastServiceError = MutableStateFlow<String?>(null)
        val lastServiceError: StateFlow<String?> = _lastServiceError.asStateFlow()

        /**
         * Allows `NexusContainer` to share its singleton [AudioCaptureHub], [LocalVoiceEngine],
         * and [GeminiLiveDuplexEngine] instances with [VoiceSessionService].
         */
        fun registerSharedEngines(
            audioHub: AudioCaptureHub,
            localVoiceEngine: LocalVoiceEngine,
            geminiLiveEngine: GeminiLiveDuplexEngine
        ) {
            registeredAudioHub = audioHub
            registeredLocalEngine = localVoiceEngine
            registeredLiveEngine = geminiLiveEngine
        }

        /**
         * Starts [VoiceSessionService] strictly from visible UI (Activity, Cyber-HUD tap,
         * Quick Settings Tile click, or Digital Assistant session — NEVER from background).
         */
        fun startFromVisibleUi(
            context: Context,
            mode: String = MODE_LOCAL_COMMAND,
            enableCamera: Boolean = false,
            enableScreenVision: Boolean = false
        ): Boolean {
            if (ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) !=
                PackageManager.PERMISSION_GRANTED
            ) {
                _lastServiceError.value = "RECORD_AUDIO_PERMISSION_REQUIRED"
                return false
            }
            val intent = Intent(context, VoiceSessionService::class.java).apply {
                action = mode
                putExtra(EXTRA_ENABLE_CAMERA, enableCamera)
                putExtra(EXTRA_ENABLE_SCREEN_VISION, enableScreenVision)
            }
            return runCatching {
                context.startForegroundService(intent)
                true
            }.onFailure { err ->
                _lastServiceError.value = err.message ?: "FGS_START_BLOCKED"
            }.getOrDefault(false)
        }

        fun stop(context: Context) {
            val intent = Intent(context, VoiceSessionService::class.java).apply {
                action = ACTION_STOP
            }
            runCatching { context.startService(intent) }
        }
    }
}
