package dev.jpolson.nexuscore.voice

import android.content.Context
import android.content.Intent
import android.media.AudioAttributes
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.speech.ModelDownloadListener
import android.speech.RecognitionListener
import android.speech.RecognitionSupport
import android.speech.RecognitionSupportCallback
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.util.Locale
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executor
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.sin

sealed interface OnDeviceModelStatus {
    data object Unknown : OnDeviceModelStatus
    data object SupportedInstalled : OnDeviceModelStatus
    data class Downloadable(val languageTag: String) : OnDeviceModelStatus
    data class Downloading(val progressPercent: Int) : OnDeviceModelStatus
    data class Unavailable(val reason: String) : OnDeviceModelStatus
}

/**
 * Offline-first local STT + sentence-chunked TTS + foreground wake-word engine (§B7).
 *
 * - Never opens a competing microphone: feeds [SpeechRecognizer] exclusively from
 *   [AudioCaptureHub.createSttAudioPipe] via `RecognizerIntent.EXTRA_AUDIO_SOURCE`.
 * - Speaks via [TextToSpeech] configured with `AudioAttributes.USAGE_VOICE_COMMUNICATION`
 *   so hardware/platform AEC cancels TTS echo from the mic input.
 * - Subscribes to [AudioCaptureHub.vadSpeechStartEvents] for `<20 ms` VAD barge-in (`tts.stop()`).
 * - Wake-phrase mode ("hey nexus" / "nexus core") runs ONLY when explicitly started inside
 *   the foreground `VoiceSessionService` (never from background receivers).
 */
class LocalVoiceEngine(
    context: Context,
    private val audioHub: AudioCaptureHub,
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
) {
    private val appContext: Context = context.applicationContext ?: context
    private val mainHandler = Handler(Looper.getMainLooper())
    private val mainExecutor = Executor { runnable ->
        if (Looper.myLooper() == Looper.getMainLooper()) runnable.run()
        else mainHandler.post(runnable)
    }

    private val _sessionState = MutableStateFlow(VoiceSessionState.IDLE)
    val sessionState: StateFlow<VoiceSessionState> = _sessionState.asStateFlow()

    private val _partialTranscript = MutableStateFlow("")
    val partialTranscript: StateFlow<String> = _partialTranscript.asStateFlow()

    private val _finalTranscripts = MutableSharedFlow<String>(replay = 0, extraBufferCapacity = 16)
    val finalTranscripts: SharedFlow<String> = _finalTranscripts.asSharedFlow()

    private val _wakeWordDetected = MutableSharedFlow<String>(replay = 0, extraBufferCapacity = 8)
    val wakeWordDetected: SharedFlow<String> = _wakeWordDetected.asSharedFlow()

    private val _isListening = MutableStateFlow(false)
    val isListening: StateFlow<Boolean> = _isListening.asStateFlow()

    private val _isWakeWordActive = MutableStateFlow(false)
    val isWakeWordActive: StateFlow<Boolean> = _isWakeWordActive.asStateFlow()

    private val _isSpeaking = MutableStateFlow(false)
    val isSpeaking: StateFlow<Boolean> = _isSpeaking.asStateFlow()

    private val _outputRmsLevel = MutableStateFlow(0f)
    val outputRmsLevel: StateFlow<Float> = _outputRmsLevel.asStateFlow()

    private val _modelStatus = MutableStateFlow<OnDeviceModelStatus>(OnDeviceModelStatus.Unknown)
    val modelStatus: StateFlow<OnDeviceModelStatus> = _modelStatus.asStateFlow()

    private val _lastError = MutableStateFlow<String?>(null)
    val lastError: StateFlow<String?> = _lastError.asStateFlow()

    private val ttsReady = AtomicBoolean(false)
    private var textToSpeech: TextToSpeech? = null
    private var speechRecognizer: SpeechRecognizer? = null
    private var activeReadPipeFd: ParcelFileDescriptor? = null

    private val streamingSentenceBuffer = StringBuilder()
    private val activeUtterances = ConcurrentHashMap.newKeySet<String>()
    private val wakeModeRequested = AtomicBoolean(false)
    private val singleTurnListening = AtomicBoolean(false)
    private val bargeInEnabled = AtomicBoolean(true)

    private var rmsEstimatorJob: Job? = null
    private var bargeInMonitorJob: Job? = null
    private var focusLossMonitorJob: Job? = null
    private var wakeRestartRunnable: Runnable? = null

    init {
        initTextToSpeech()
        startHubEventObservers()
    }

    private fun startHubEventObservers() {
        bargeInMonitorJob = scope.launch {
            audioHub.vadSpeechStartEvents.collect {
                if (bargeInEnabled.get() && _isSpeaking.getCurrent()) {
                    // <20ms immediate barge-in
                    stopSpeakingNow()
                }
            }
        }
        focusLossMonitorJob = scope.launch {
            audioHub.audioFocusLostEvents.collect {
                stopSpeakingNow()
                stopListening()
                _sessionState.value = VoiceSessionState.PAUSED_AUDIO_FOCUS
            }
        }
    }

    private fun StateFlow<Boolean>.getCurrent(): Boolean = value

    private fun initTextToSpeech() {
        textToSpeech = TextToSpeech(appContext) { status ->
            if (status == TextToSpeech.SUCCESS) {
                val tts = textToSpeech ?: return@TextToSpeech
                runCatching {
                    tts.language = Locale.US
                    tts.setAudioAttributes(
                        AudioAttributes.Builder()
                            .setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
                            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                            .build()
                    )
                    tts.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                        override fun onStart(utteranceId: String?) {
                            if (utteranceId != null) activeUtterances.add(utteranceId)
                            _isSpeaking.value = true
                            if (!_isListening.value && !_isWakeWordActive.value) {
                                _sessionState.value = VoiceSessionState.SPEAKING
                            }
                            ensureRmsEstimatorRunning()
                        }

                        override fun onDone(utteranceId: String?) {
                            if (utteranceId != null) activeUtterances.remove(utteranceId)
                            if (activeUtterances.isEmpty()) {
                                _isSpeaking.value = false
                                _outputRmsLevel.value = 0f
                                if (!_isListening.value && !_isWakeWordActive.value) {
                                    _sessionState.value = VoiceSessionState.IDLE
                                }
                            }
                        }

                        @Deprecated("Deprecated in Java")
                        override fun onError(utteranceId: String?) {
                            onDone(utteranceId)
                        }

                        override fun onError(utteranceId: String?, errorCode: Int) {
                            onDone(utteranceId)
                        }

                        override fun onStop(utteranceId: String?, interrupted: Boolean) {
                            if (utteranceId != null) activeUtterances.remove(utteranceId)
                            if (interrupted || activeUtterances.isEmpty()) {
                                activeUtterances.clear()
                                _isSpeaking.value = false
                                _outputRmsLevel.value = 0f
                            }
                        }
                    })
                }
                ttsReady.set(true)
            } else {
                ttsReady.set(false)
                _lastError.value = "TTS_INIT_FAILED_$status"
            }
        }
    }

    /**
     * Checks whether on-device speech recognition models are installed or downloadable,
     * and optionally triggers download via Android 14+ `triggerModelDownload`.
     */
    suspend fun checkRecognitionSupport(
        languageTag: String = "en-US",
        autoTriggerDownload: Boolean = false
    ): OnDeviceModelStatus {
        if (!SpeechRecognizer.isOnDeviceRecognitionAvailable(appContext)) {
            val status = OnDeviceModelStatus.Unavailable("ON_DEVICE_RECOGNITION_UNAVAILABLE")
            _modelStatus.value = status
            return status
        }

        val deferred = CompletableDeferred<OnDeviceModelStatus>()
        runOnMain {
            val recognizer = createPlatformRecognizer()
            val intent = buildBaseRecognizerIntent(languageTag)
            try {
                recognizer.checkRecognitionSupport(
                    intent,
                    mainExecutor,
                    object : RecognitionSupportCallback {
                        override fun onSupportResult(recognitionSupport: RecognitionSupport) {
                            val installed = recognitionSupport.installedOnDeviceLanguages
                            val downloadable = recognitionSupport.supportedOnDeviceLanguages
                            val matchedInstalled = installed.any {
                                it.equals(languageTag, ignoreCase = true) ||
                                    it.startsWith(languageTag.substringBefore('-'), ignoreCase = true)
                            }
                            if (matchedInstalled) {
                                _modelStatus.value = OnDeviceModelStatus.SupportedInstalled
                                deferred.complete(OnDeviceModelStatus.SupportedInstalled)
                                runCatching { recognizer.destroy() }
                            } else if (downloadable.isNotEmpty()) {
                                if (autoTriggerDownload) {
                                    triggerModelDownloadInternal(recognizer, intent, languageTag, deferred)
                                } else {
                                    val st = OnDeviceModelStatus.Downloadable(languageTag)
                                    _modelStatus.value = st
                                    deferred.complete(st)
                                    runCatching { recognizer.destroy() }
                                }
                            } else {
                                val st = OnDeviceModelStatus.Unavailable("NO_ON_DEVICE_LANGUAGE_PACK")
                                _modelStatus.value = st
                                deferred.complete(st)
                                runCatching { recognizer.destroy() }
                            }
                        }

                        override fun onError(error: Int) {
                            val st = OnDeviceModelStatus.Unavailable("SUPPORT_CHECK_ERR_$error")
                            _modelStatus.value = st
                            deferred.complete(st)
                            runCatching { recognizer.destroy() }
                        }
                    }
                )
            } catch (t: Throwable) {
                val st = OnDeviceModelStatus.Unavailable(t.message ?: "SUPPORT_CHECK_FAILED")
                _modelStatus.value = st
                deferred.complete(st)
                runCatching { recognizer.destroy() }
            }
        }
        return deferred.await()
    }

    fun triggerModelDownload(languageTag: String = "en-US") {
        if (!SpeechRecognizer.isOnDeviceRecognitionAvailable(appContext)) {
            _modelStatus.value = OnDeviceModelStatus.Unavailable("ON_DEVICE_RECOGNITION_UNAVAILABLE")
            return
        }
        runOnMain {
            val recognizer = createPlatformRecognizer()
            val intent = buildBaseRecognizerIntent(languageTag)
            triggerModelDownloadInternal(recognizer, intent, languageTag, null)
        }
    }

    private fun triggerModelDownloadInternal(
        recognizer: SpeechRecognizer,
        intent: Intent,
        languageTag: String,
        deferred: CompletableDeferred<OnDeviceModelStatus>?
    ) {
        try {
            recognizer.triggerModelDownload(
                intent,
                mainExecutor,
                object : ModelDownloadListener {
                    override fun onProgress(completedPercent: Int) {
                        _modelStatus.value = OnDeviceModelStatus.Downloading(completedPercent)
                    }

                    override fun onSuccess() {
                        _modelStatus.value = OnDeviceModelStatus.SupportedInstalled
                        deferred?.complete(OnDeviceModelStatus.SupportedInstalled)
                        runCatching { recognizer.destroy() }
                    }

                    override fun onScheduled() {
                        _modelStatus.value = OnDeviceModelStatus.Downloading(0)
                    }

                    override fun onError(error: Int) {
                        val st = OnDeviceModelStatus.Unavailable("MODEL_DOWNLOAD_ERR_$error")
                        _modelStatus.value = st
                        deferred?.complete(st)
                        runCatching { recognizer.destroy() }
                    }
                }
            )
        } catch (t: Throwable) {
            val st = OnDeviceModelStatus.Unavailable(t.message ?: "MODEL_DOWNLOAD_FAILED")
            _modelStatus.value = st
            deferred?.complete(st)
            runCatching { recognizer.destroy() }
        }
    }

    /**
     * Starts a single-turn offline STT session fed by [AudioCaptureHub.createSttAudioPipe].
     * Automatically halts active TTS if barge-in is triggered.
     */
    fun startListening(
        languageTag: String = "en-US",
        dispatchToOrchestrator: Boolean = true
    ) {
        wakeModeRequested.set(false)
        singleTurnListening.set(true)
        _partialTranscript.value = ""
        _lastError.value = null

        if (!audioHub.startCapture()) {
            _lastError.value = audioHub.captureError.value ?: "MIC_CAPTURE_FAILED"
            _sessionState.value = VoiceSessionState.ERROR
            singleTurnListening.set(false)
            return
        }

        startRecognizerSession(languageTag = languageTag, isWakeLoop = false, dispatchToOrchestrator = dispatchToOrchestrator)
    }

    /**
     * Starts foreground-only wake-phrase detection ("hey nexus" / "nexus core").
     * Must ONLY be called while `VoiceSessionService` holds an active microphone FGS (P0 #8 / §B4).
     */
    fun startForegroundWakeWordLoop(
        isForegroundMicServiceActive: Boolean,
        languageTag: String = "en-US"
    ) {
        if (!isForegroundMicServiceActive) {
            _lastError.value = "WAKE_WORD_REQUIRES_FOREGROUND_MIC_SERVICE"
            return
        }
        singleTurnListening.set(false)
        wakeModeRequested.set(true)
        _isWakeWordActive.value = true

        if (!audioHub.startCapture()) {
            _isWakeWordActive.value = false
            wakeModeRequested.set(false)
            _lastError.value = audioHub.captureError.value ?: "MIC_CAPTURE_FAILED"
            return
        }

        startRecognizerSession(languageTag = languageTag, isWakeLoop = true, dispatchToOrchestrator = false)
    }

    fun stopWakeWordLoop() {
        wakeModeRequested.set(false)
        _isWakeWordActive.value = false
        cancelPendingWakeRestart()
        stopListening()
    }

    /**
     * Ends the current utterance without destroying the recognizer so
     * [RecognitionListener.onResults] can still deliver the transcript.
     * Push-to-talk release must call this instead of [stopListening].
     */
    fun finishListening() {
        if (!singleTurnListening.get() && !_isListening.value) return
        runOnMain {
            runCatching { speechRecognizer?.stopListening() }
        }
    }

    fun stopListening() {
        singleTurnListening.set(false)
        wakeModeRequested.set(false)
        _isListening.value = false
        _isWakeWordActive.value = false
        cancelPendingWakeRestart()
        runOnMain {
            runCatching { speechRecognizer?.stopListening() }
            runCatching { speechRecognizer?.cancel() }
            runCatching { speechRecognizer?.destroy() }
            speechRecognizer = null
            closeActiveReadPipe()
        }
        audioHub.closeSttAudioPipe()
        if (!_isSpeaking.value) {
            _sessionState.value = VoiceSessionState.IDLE
        }
    }

    /**
     * Buffers streaming LLM tokens and speaks complete sentences cleanly with
     * `USAGE_VOICE_COMMUNICATION` so AEC protects against self-triggering.
     */
    fun speakStreamingDelta(delta: String) {
        if (delta.isEmpty()) return
        synchronized(streamingSentenceBuffer) {
            streamingSentenceBuffer.append(delta)
            flushReadySentencesLocked()
        }
    }

    fun flushStreamingSpeech() {
        synchronized(streamingSentenceBuffer) {
            val remaining = streamingSentenceBuffer.toString().trim()
            streamingSentenceBuffer.clear()
            if (remaining.isNotEmpty()) {
                enqueueSentence(remaining)
            }
        }
    }

    fun speakImmediate(text: String) {
        stopSpeakingNow()
        val trimmed = text.trim()
        if (trimmed.isNotEmpty()) {
            enqueueSentence(trimmed)
        }
    }

    fun stopSpeakingNow() {
        synchronized(streamingSentenceBuffer) {
            streamingSentenceBuffer.clear()
        }
        activeUtterances.clear()
        runCatching { textToSpeech?.stop() }
        _isSpeaking.value = false
        _outputRmsLevel.value = 0f
        rmsEstimatorJob?.cancel()
        rmsEstimatorJob = null
    }

    fun setBargeInEnabled(enabled: Boolean) {
        bargeInEnabled.set(enabled)
    }

    fun shutdown() {
        stopWakeWordLoop()
        stopSpeakingNow()
        bargeInMonitorJob?.cancel()
        focusLossMonitorJob?.cancel()
        runCatching { textToSpeech?.shutdown() }
        textToSpeech = null
        ttsReady.set(false)
    }

    private fun flushReadySentencesLocked() {
        while (true) {
            val text = streamingSentenceBuffer.toString()
            val boundaryIdx = findSentenceBoundary(text)
            if (boundaryIdx >= 0) {
                val sentence = text.substring(0, boundaryIdx + 1).trim()
                streamingSentenceBuffer.delete(0, boundaryIdx + 1)
                if (sentence.isNotEmpty()) {
                    enqueueSentence(sentence)
                }
            } else if (text.length >= 140) {
                val spaceIdx = text.lastIndexOf(' ', 140)
                val cut = if (spaceIdx > 20) spaceIdx else 140
                val chunk = text.substring(0, cut).trim()
                streamingSentenceBuffer.delete(0, cut)
                if (chunk.isNotEmpty()) {
                    enqueueSentence(chunk)
                }
            } else {
                break
            }
        }
    }

    private fun findSentenceBoundary(text: String): Int {
        for (i in text.indices) {
            val c = text[i]
            if (c == '\n') return i
            if ((c == '.' || c == '!' || c == '?') &&
                (i == text.lastIndex || text[i + 1].isWhitespace())
            ) {
                return i
            }
        }
        return -1
    }

    private fun enqueueSentence(sentence: String) {
        if (!ttsReady.get()) return
        val tts = textToSpeech ?: return
        val utteranceId = "nx_utt_${UUID.randomUUID()}"
        activeUtterances.add(utteranceId)
        _isSpeaking.value = true
        ensureRmsEstimatorRunning()
        tts.speak(sentence, TextToSpeech.QUEUE_ADD, null, utteranceId)
    }

    private fun ensureRmsEstimatorRunning() {
        if (rmsEstimatorJob?.isActive == true) return
        rmsEstimatorJob = scope.launch {
            var phase = 0f
            while (isActive && _isSpeaking.value) {
                phase += 0.35f
                val env = (0.38f + 0.28f * sin(phase) + 0.14f * sin(phase * 2.3f))
                    .coerceIn(0.12f, 0.85f)
                _outputRmsLevel.value = env
                delay(30L)
            }
            _outputRmsLevel.value = 0f
        }
    }

    private fun startRecognizerSession(
        languageTag: String,
        isWakeLoop: Boolean,
        dispatchToOrchestrator: Boolean
    ) {
        runOnMain {
            cancelPendingWakeRestart()
            runCatching { speechRecognizer?.destroy() }
            closeActiveReadPipe()

            val recognizer = createPlatformRecognizer()
            speechRecognizer = recognizer

            val readPipe = try {
                audioHub.createSttAudioPipe()
            } catch (t: Throwable) {
                _lastError.value = t.message ?: "AUDIO_PIPE_CREATE_FAILED"
                _isListening.value = false
                return@runOnMain
            }
            activeReadPipeFd = readPipe

            val intent = buildBaseRecognizerIntent(languageTag).apply {
                putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
                putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 3)
            }
            audioHub.attachAudioPipeExtras(intent, readPipe)

            recognizer.setRecognitionListener(object : RecognitionListener {
                override fun onReadyForSpeech(params: Bundle?) {
                    _isListening.value = !isWakeLoop
                    _sessionState.value = if (isWakeLoop) VoiceSessionState.IDLE else VoiceSessionState.LISTENING
                }

                override fun onBeginningOfSpeech() {
                    if (bargeInEnabled.get() && _isSpeaking.value) {
                        stopSpeakingNow()
                    }
                }

                override fun onRmsChanged(rmsdB: Float) {
                    // RMS comes from AudioCaptureHub for consistent 30ms/180ms Orb dynamics.
                }

                override fun onBufferReceived(buffer: ByteArray?) {}

                override fun onEndOfSpeech() {
                    if (!isWakeLoop) {
                        _isListening.value = false
                    }
                }

                override fun onError(error: Int) {
                    closeActiveReadPipe()
                    audioHub.closeSttAudioPipe()
                    if (isWakeLoop && wakeModeRequested.get()) {
                        scheduleWakeRestart(languageTag, delayMs = 250L)
                        return
                    }
                    _isListening.value = false
                    if (error != SpeechRecognizer.ERROR_NO_MATCH && error != SpeechRecognizer.ERROR_SPEECH_TIMEOUT) {
                        _lastError.value = "STT_ERROR_$error"
                        _sessionState.value = VoiceSessionState.ERROR
                    } else {
                        _sessionState.value = VoiceSessionState.IDLE
                    }
                    singleTurnListening.set(false)
                }

                override fun onResults(results: Bundle?) {
                    closeActiveReadPipe()
                    audioHub.closeSttAudioPipe()
                    val best = results
                        ?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                        ?.firstOrNull()
                        ?.trim()
                        .orEmpty()

                    if (isWakeLoop) {
                        if (best.isNotEmpty()) {
                            handleWakePhraseMatch(best, languageTag)
                        } else if (wakeModeRequested.get()) {
                            scheduleWakeRestart(languageTag, delayMs = 120L)
                        }
                        return
                    }

                    _isListening.value = false
                    singleTurnListening.set(false)
                    if (best.isNotEmpty()) {
                        _partialTranscript.value = best
                        _finalTranscripts.tryEmit(best)
                        if (dispatchToOrchestrator) {
                            _sessionState.value = VoiceSessionState.THINKING
                            scope.launch(Dispatchers.IO) {
                                VoicePortRegistry.current()?.onTranscriptFinalized(
                                    transcript = best,
                                    isVoiceMode = true,
                                    fromWakeWord = false
                                )
                            }
                        } else {
                            _sessionState.value = VoiceSessionState.IDLE
                        }
                    } else {
                        _sessionState.value = VoiceSessionState.IDLE
                    }
                }

                override fun onPartialResults(partialResults: Bundle?) {
                    val partial = partialResults
                        ?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                        ?.firstOrNull()
                        ?.trim()
                        .orEmpty()
                    if (partial.isEmpty()) return

                    if (isWakeLoop) {
                        if (containsWakePhrase(partial)) {
                            handleWakePhraseMatch(partial, languageTag)
                        }
                    } else {
                        _partialTranscript.value = partial
                    }
                }

                override fun onEvent(eventType: Int, params: Bundle?) {}
            })

            try {
                recognizer.startListening(intent)
            } catch (t: Throwable) {
                closeActiveReadPipe()
                audioHub.closeSttAudioPipe()
                _lastError.value = t.message ?: "STT_START_FAILED"
                _isListening.value = false
                if (isWakeLoop && wakeModeRequested.get()) {
                    scheduleWakeRestart(languageTag, delayMs = 600L)
                }
            }
        }
    }

    private fun handleWakePhraseMatch(transcript: String, languageTag: String) {
        if (!containsWakePhrase(transcript)) {
            if (wakeModeRequested.get()) {
                scheduleWakeRestart(languageTag, delayMs = 150L)
            }
            return
        }
        val trailingCommand = extractCommandAfterWakePhrase(transcript)
        wakeModeRequested.set(false)
        _isWakeWordActive.value = false
        cancelPendingWakeRestart()
        runOnMain {
            runCatching { speechRecognizer?.cancel() }
            runCatching { speechRecognizer?.destroy() }
            speechRecognizer = null
            closeActiveReadPipe()
        }
        audioHub.closeSttAudioPipe()

        _wakeWordDetected.tryEmit(trailingCommand.ifBlank { transcript })
        if (trailingCommand.isNotBlank()) {
            _finalTranscripts.tryEmit(trailingCommand)
            _sessionState.value = VoiceSessionState.THINKING
            scope.launch(Dispatchers.IO) {
                VoicePortRegistry.current()?.onTranscriptFinalized(
                    transcript = trailingCommand,
                    isVoiceMode = true,
                    fromWakeWord = true
                )
            }
        } else {
            // Wake phrase spoken alone -> immediately open single-turn command listening
            startListening(languageTag = languageTag, dispatchToOrchestrator = true)
        }
    }

    private fun scheduleWakeRestart(languageTag: String, delayMs: Long) {
        cancelPendingWakeRestart()
        val runnable = Runnable {
            if (wakeModeRequested.get() && !singleTurnListening.get()) {
                startRecognizerSession(
                    languageTag = languageTag,
                    isWakeLoop = true,
                    dispatchToOrchestrator = false
                )
            }
        }
        wakeRestartRunnable = runnable
        mainHandler.postDelayed(runnable, delayMs)
    }

    private fun cancelPendingWakeRestart() {
        wakeRestartRunnable?.let { mainHandler.removeCallbacks(it) }
        wakeRestartRunnable = null
    }

    private fun createPlatformRecognizer(): SpeechRecognizer {
        return PlatformSpeechRecognizerFactory.create(appContext)
    }

    private fun buildBaseRecognizerIntent(languageTag: String): Intent {
        return Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            putExtra(RecognizerIntent.EXTRA_LANGUAGE, languageTag)
            putExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE, true)
            putExtra(RecognizerIntent.EXTRA_CALLING_PACKAGE, appContext.packageName)
        }
    }

    private fun closeActiveReadPipe() {
        runCatching { activeReadPipeFd?.close() }
        activeReadPipeFd = null
    }

    private fun runOnMain(block: () -> Unit) {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            block()
        } else {
            mainHandler.post(block)
        }
    }

    companion object {
        private val WAKE_PHRASES = listOf("hey nexus", "nexus core")

        fun containsWakePhrase(text: String): Boolean {
            val norm = text.lowercase(Locale.US).replace(",", " ").replace(Regex("\\s+"), " ").trim()
            return WAKE_PHRASES.any { norm.contains(it) }
        }

        fun extractCommandAfterWakePhrase(text: String): String {
            val lower = text.lowercase(Locale.US)
            for (phrase in WAKE_PHRASES) {
                val idx = lower.indexOf(phrase)
                if (idx >= 0) {
                    return text.substring(idx + phrase.length).trim().trimStart(',', ':', '-', ' ')
                }
            }
            return ""
        }
    }
}
