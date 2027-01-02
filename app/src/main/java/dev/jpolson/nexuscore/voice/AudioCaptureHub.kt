package dev.jpolson.nexuscore.voice

import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioFocusRequest
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.MediaRecorder
import android.media.audiofx.AcousticEchoCanceler
import android.media.audiofx.NoiseSuppressor
import android.os.ParcelFileDescriptor
import android.speech.RecognizerIntent
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.io.IOException
import java.io.OutputStream
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.exp
import kotlin.math.log10
import kotlin.math.sqrt

/**
 * Single microphone owner for NEXUS // CORE (§B7).
 *
 * Enforces real hardware/platform AEC by:
 * 1. Owning the ONLY [AudioRecord] instance (`VOICE_COMMUNICATION`, 16 kHz, mono, PCM16).
 * 2. Setting [AudioManager.MODE_IN_COMMUNICATION] and routing output via
 *    [AudioManager.setCommunicationDevice] (active BT/USB headset or built-in speaker).
 * 3. Always restoring `clearCommunicationDevice()` and `MODE_NORMAL` in `finally`/stop.
 * 4. Attaching [AcousticEchoCanceler] & [NoiseSuppressor] when available.
 * 5. Holding `AUDIOFOCUS_GAIN_TRANSIENT_EXCLUSIVE` and pausing/flushing on focus loss.
 * 6. Fanning out 16 kHz PCM frames to:
 *    - Orb smoothed RMS (`30 ms` attack / `180 ms` release)
 *    - Fast energy VAD + `<20 ms` speech-onset barge-in events
 *    - Gemini Live WebSocket [rawPcmFlow]
 *    - Android on-device `SpeechRecognizer` via [createSttAudioPipe] (`EXTRA_AUDIO_SOURCE`)
 */
class AudioCaptureHub(
    context: Context,
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
) {
    private val appContext: Context = context.applicationContext ?: context
    private val audioManager: AudioManager =
        appContext.getSystemService(Context.AUDIO_SERVICE) as AudioManager

    private val _isCapturing = MutableStateFlow(false)
    val isCapturing: StateFlow<Boolean> = _isCapturing.asStateFlow()

    private val _rmsLevel = MutableStateFlow(0f)
    val rmsLevel: StateFlow<Float> = _rmsLevel.asStateFlow()

    private val _vadSpeechActive = MutableStateFlow(false)
    val vadSpeechActive: StateFlow<Boolean> = _vadSpeechActive.asStateFlow()

    private val _hasAudioFocus = MutableStateFlow(false)
    val hasAudioFocus: StateFlow<Boolean> = _hasAudioFocus.asStateFlow()

    private val _captureError = MutableStateFlow<String?>(null)
    val captureError: StateFlow<String?> = _captureError.asStateFlow()

    private val _rawPcmFlow = MutableSharedFlow<ByteArray>(
        replay = 0,
        extraBufferCapacity = 64
    )
    val rawPcmFlow: SharedFlow<ByteArray> = _rawPcmFlow.asSharedFlow()

    private val _vadSpeechStartEvents = MutableSharedFlow<Unit>(
        replay = 0,
        extraBufferCapacity = 8
    )
    val vadSpeechStartEvents: SharedFlow<Unit> = _vadSpeechStartEvents.asSharedFlow()

    private val _audioFocusLostEvents = MutableSharedFlow<Int>(
        replay = 0,
        extraBufferCapacity = 4
    )
    val audioFocusLostEvents: SharedFlow<Int> = _audioFocusLostEvents.asSharedFlow()

    private val captureRunning = AtomicBoolean(false)
    private var captureJob: Job? = null

    private val pipeLock = Any()
    @Volatile
    private var sttWriteStream: OutputStream? = null
    @Volatile
    private var sttWriteFd: ParcelFileDescriptor? = null

    private var activeFocusRequest: AudioFocusRequest? = null
    private var duckFocusRequest: AudioFocusRequest? = null
    private var previousAudioMode: Int = AudioManager.MODE_NORMAL

    private val communicationAttributes: AudioAttributes by lazy {
        AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
            .build()
    }

    /**
     * Starts single-mic capture with `VOICE_COMMUNICATION`, AEC, NS, communication routing,
     * and `AUDIOFOCUS_GAIN_TRANSIENT_EXCLUSIVE`. Idempotent if already running.
     */
    @SuppressLint("MissingPermission")
    fun startCapture(): Boolean {
        if (captureRunning.get()) return true

        _captureError.value = null
        if (!requestExclusiveCommunicationFocus()) {
            _captureError.value = "AUDIO_FOCUS_DENIED"
            return false
        }

        val minBuf = AudioRecord.getMinBufferSize(
            SAMPLE_RATE_HZ,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT
        )
        if (minBuf == AudioRecord.ERROR || minBuf == AudioRecord.ERROR_BAD_VALUE) {
            abandonExclusiveFocus()
            _captureError.value = "AUDIO_RECORD_UNSUPPORTED_FORMAT"
            return false
        }

        val bufferBytes = maxOf(minBuf * 2, FRAME_BYTES * 6)
        val recorder = try {
            AudioRecord(
                MediaRecorder.AudioSource.VOICE_COMMUNICATION,
                SAMPLE_RATE_HZ,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT,
                bufferBytes
            )
        } catch (se: SecurityException) {
            abandonExclusiveFocus()
            _captureError.value = "RECORD_AUDIO_PERMISSION_DENIED"
            return false
        } catch (t: Throwable) {
            abandonExclusiveFocus()
            _captureError.value = t.message ?: "AUDIO_RECORD_INIT_FAILED"
            return false
        }

        if (recorder.state != AudioRecord.STATE_INITIALIZED) {
            runCatching { recorder.release() }
            abandonExclusiveFocus()
            _captureError.value = "AUDIO_RECORD_NOT_INITIALIZED"
            return false
        }

        captureRunning.set(true)
        _isCapturing.value = true

        captureJob = scope.launch {
            var aec: AcousticEchoCanceler? = null
            var ns: NoiseSuppressor? = null
            try {
                configureCommunicationAudioRouting()

                val sessionId = recorder.audioSessionId
                if (AcousticEchoCanceler.isAvailable()) {
                    aec = runCatching {
                        AcousticEchoCanceler.create(sessionId)?.apply { enabled = true }
                    }.getOrNull()
                }
                if (NoiseSuppressor.isAvailable()) {
                    ns = runCatching {
                        NoiseSuppressor.create(sessionId)?.apply { enabled = true }
                    }.getOrNull()
                }

                recorder.startRecording()
                readLoop(recorder)
            } catch (t: Throwable) {
                _captureError.value = t.message ?: "AUDIO_CAPTURE_FAILED"
            } finally {
                captureRunning.set(false)
                _isCapturing.value = false
                _rmsLevel.value = 0f
                _vadSpeechActive.value = false

                runCatching { aec?.release() }
                runCatching { ns?.release() }
                runCatching {
                    if (recorder.recordingState == AudioRecord.RECORDSTATE_RECORDING) {
                        recorder.stop()
                    }
                }
                runCatching { recorder.release() }
                closeSttAudioPipe()
                restoreNormalAudioRouting()
                abandonExclusiveFocus()
            }
        }
        return true
    }

    /**
     * Stops microphone capture and guarantees audio routing & focus are restored.
     */
    fun stopCapture() {
        captureRunning.set(false)
        captureJob?.cancel()
        captureJob = null
        closeSttAudioPipe()
    }

    /**
     * Creates a `ParcelFileDescriptor` read-end pipe fed directly from the active [AudioRecord]
     * so `SpeechRecognizer` consumes AEC-processed audio via `RecognizerIntent.EXTRA_AUDIO_SOURCE`
     * without opening a second microphone stream.
     */
    fun createSttAudioPipe(): ParcelFileDescriptor {
        synchronized(pipeLock) {
            closeSttAudioPipeLocked()
            val pipe = ParcelFileDescriptor.createPipe()
            val readFd = pipe[0]
            val writeFd = pipe[1]
            sttWriteFd = writeFd
            sttWriteStream = ParcelFileDescriptor.AutoCloseOutputStream(writeFd)
            return readFd
        }
    }

    fun closeSttAudioPipe() {
        synchronized(pipeLock) {
            closeSttAudioPipeLocked()
        }
    }

    private fun closeSttAudioPipeLocked() {
        runCatching { sttWriteStream?.flush() }
        runCatching { sttWriteStream?.close() }
        runCatching { sttWriteFd?.close() }
        sttWriteStream = null
        sttWriteFd = null
    }

    /**
     * Populates a [RecognizerIntent] with API 33+ `EXTRA_AUDIO_SOURCE` metadata matching our
     * 16 kHz mono PCM16 capture stream.
     */
    fun attachAudioPipeExtras(intent: Intent, audioSourceReadFd: ParcelFileDescriptor): Intent {
        return intent.apply {
            putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE, audioSourceReadFd)
            putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE_SAMPLING_RATE, SAMPLE_RATE_HZ)
            putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE_CHANNEL_COUNT, 1)
            putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE_ENCODING, AudioFormat.ENCODING_PCM_16BIT)
        }
    }

    /**
     * Requests transient ducking focus for short one-shot TTS replies outside a full session.
     */
    fun requestTransientDuckFocus(): Boolean {
        val req = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK)
            .setAudioAttributes(communicationAttributes)
            .setAcceptsDelayedFocusGain(false)
            .build()
        duckFocusRequest = req
        return audioManager.requestAudioFocus(req) == AudioManager.AUDIOFOCUS_REQUEST_GRANTED
    }

    fun abandonTransientDuckFocus() {
        duckFocusRequest?.let { req ->
            runCatching { audioManager.abandonAudioFocusRequest(req) }
        }
        duckFocusRequest = null
    }

    private suspend fun readLoop(recorder: AudioRecord) {
        val frameBuffer = ByteArray(FRAME_BYTES)
        var smoothedRms = 0f
        var noiseFloor = 0.012f
        var speechHangoverFrames = 0
        var prevSpeechActive = false

        val dtSec = FRAME_DURATION_MS / 1000f
        val attackCoeff = 1f - exp(-dtSec / RMS_ATTACK_SEC)
        val releaseCoeff = 1f - exp(-dtSec / RMS_RELEASE_SEC)

        while (scope.isActive && captureRunning.get()) {
            val readCount = recorder.read(frameBuffer, 0, frameBuffer.size, AudioRecord.READ_BLOCKING)
            if (readCount <= 0) {
                if (readCount < 0) {
                    _captureError.value = "AUDIO_READ_ERROR_$readCount"
                    break
                }
                continue
            }

            val packet = if (readCount == frameBuffer.size) {
                frameBuffer.copyOf()
            } else {
                frameBuffer.copyOf(readCount)
            }

            // 1. Fan out to Gemini Live WebSocket subscribers
            _rawPcmFlow.tryEmit(packet)

            // 2. Fan out to SpeechRecognizer pipe if active
            val sink = sttWriteStream
            if (sink != null) {
                try {
                    sink.write(packet)
                } catch (_: IOException) {
                    // Reader end closed by SpeechRecognizer at utterance end.
                    closeSttAudioPipe()
                }
            }

            // 3. Compute perceptual normalized RMS (30ms attack / 180ms release) for Orb shader
            val rawRms = computeNormalizedRms(packet, readCount)
            val alpha = if (rawRms > smoothedRms) attackCoeff else releaseCoeff
            smoothedRms += alpha * (rawRms - smoothedRms)
            _rmsLevel.value = smoothedRms.coerceIn(0f, 1f)

            // 4. Adaptive VAD + <20ms speech-start transition for instant TTS barge-in
            if (rawRms < noiseFloor * 1.4f) {
                noiseFloor = (noiseFloor * 0.96f + rawRms * 0.04f).coerceIn(0.008f, 0.08f)
            }
            val speechThreshold = (noiseFloor * 2.6f).coerceAtLeast(0.045f)
            val frameHasSpeech = rawRms >= speechThreshold
            if (frameHasSpeech) {
                speechHangoverFrames = VAD_HANGOVER_FRAMES
            } else if (speechHangoverFrames > 0) {
                speechHangoverFrames--
            }

            val nowSpeechActive = frameHasSpeech || speechHangoverFrames > 0
            if (nowSpeechActive != prevSpeechActive) {
                _vadSpeechActive.value = nowSpeechActive
                if (nowSpeechActive) {
                    _vadSpeechStartEvents.tryEmit(Unit)
                }
                prevSpeechActive = nowSpeechActive
            }
        }
    }

    private fun computeNormalizedRms(pcmBytes: ByteArray, length: Int): Float {
        val sampleCount = length / 2
        if (sampleCount <= 0) return 0f
        var sumSq = 0.0
        var i = 0
        while (i + 1 < length) {
            val lo = pcmBytes[i].toInt() and 0xFF
            val hi = pcmBytes[i + 1].toInt()
            val sample = (hi shl 8) or lo
            val norm = sample / 32768.0
            sumSq += norm * norm
            i += 2
        }
        val rms = sqrt(sumSq / sampleCount).toFloat()
        if (rms <= 1e-5f) return 0f
        // Map [-52 dBFS .. -8 dBFS] -> [0f .. 1f]
        val db = 20f * log10(rms)
        return ((db + 52f) / 44f).coerceIn(0f, 1f)
    }

    private fun configureCommunicationAudioRouting() {
        previousAudioMode = audioManager.mode
        audioManager.mode = AudioManager.MODE_IN_COMMUNICATION

        val preferredDevice = selectPreferredCommunicationDevice()
        if (preferredDevice != null) {
            audioManager.setCommunicationDevice(preferredDevice)
        }
    }

    /**
     * Re-evaluates communication device (BT/USB headset first, otherwise built-in speaker)
     * to avoid routing voice output to the quiet earpiece during hands-free use (§B7).
     */
    fun refreshCommunicationDeviceRouting() {
        if (!captureRunning.get()) return
        val device = selectPreferredCommunicationDevice() ?: return
        runCatching { audioManager.setCommunicationDevice(device) }
    }

    private fun selectPreferredCommunicationDevice(): AudioDeviceInfo? {
        val devices = audioManager.availableCommunicationDevices
        val priorityTypes = intArrayOf(
            AudioDeviceInfo.TYPE_BLE_HEADSET,
            AudioDeviceInfo.TYPE_BLUETOOTH_SCO,
            AudioDeviceInfo.TYPE_USB_HEADSET,
            AudioDeviceInfo.TYPE_WIRED_HEADSET,
            AudioDeviceInfo.TYPE_WIRED_HEADPHONES,
            AudioDeviceInfo.TYPE_BUILTIN_SPEAKER
        )
        for (type in priorityTypes) {
            val match = devices.firstOrNull { it.type == type }
            if (match != null) return match
        }
        return devices.firstOrNull()
    }

    private fun restoreNormalAudioRouting() {
        runCatching { audioManager.clearCommunicationDevice() }
        runCatching { audioManager.mode = AudioManager.MODE_NORMAL }
    }

    private fun requestExclusiveCommunicationFocus(): Boolean {
        val req = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_EXCLUSIVE)
            .setAudioAttributes(communicationAttributes)
            .setAcceptsDelayedFocusGain(true)
            .setOnAudioFocusChangeListener { focusChange ->
                when (focusChange) {
                    AudioManager.AUDIOFOCUS_GAIN -> {
                        _hasAudioFocus.value = true
                    }
                    AudioManager.AUDIOFOCUS_LOSS,
                    AudioManager.AUDIOFOCUS_LOSS_TRANSIENT -> {
                        _hasAudioFocus.value = false
                        _audioFocusLostEvents.tryEmit(focusChange)
                        stopCapture()
                    }
                    AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK -> {
                        // In voice communication mode, pause/flush on transient loss or duck gracefully
                        _hasAudioFocus.value = false
                        _audioFocusLostEvents.tryEmit(focusChange)
                    }
                }
            }
            .build()

        activeFocusRequest = req
        val result = audioManager.requestAudioFocus(req)
        val granted = result == AudioManager.AUDIOFOCUS_REQUEST_GRANTED ||
            result == AudioManager.AUDIOFOCUS_REQUEST_DELAYED
        _hasAudioFocus.value = result == AudioManager.AUDIOFOCUS_REQUEST_GRANTED
        return granted
    }

    private fun abandonExclusiveFocus() {
        activeFocusRequest?.let { req ->
            runCatching { audioManager.abandonAudioFocusRequest(req) }
        }
        activeFocusRequest = null
        _hasAudioFocus.value = false
    }

    companion object {
        const val SAMPLE_RATE_HZ = 16_000
        const val FRAME_DURATION_MS = 20
        const val SAMPLES_PER_FRAME = (SAMPLE_RATE_HZ * FRAME_DURATION_MS) / 1000 // 320
        const val FRAME_BYTES = SAMPLES_PER_FRAME * 2 // 640 bytes PCM16 mono

        private const val RMS_ATTACK_SEC = 0.030f
        private const val RMS_RELEASE_SEC = 0.180f
        private const val VAD_HANGOVER_FRAMES = 14 // ~280ms
    }
}
