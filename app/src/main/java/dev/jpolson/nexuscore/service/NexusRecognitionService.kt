package dev.jpolson.nexuscore.service

import android.content.AttributionSource
import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.speech.ModelDownloadListener
import android.speech.RecognitionListener
import android.speech.RecognitionService
import android.speech.RecognitionSupport
import android.speech.RecognitionSupportCallback
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import dev.jpolson.nexuscore.voice.PlatformSpeechRecognizerFactory
import java.util.concurrent.Executor

/**
 * Required [RecognitionService] implementation so Android lists NEXUS // CORE in the
 * system Digital Assistant picker (`ROLE_ASSISTANT`, §B4).
 *
 * Delegates recognition requests to the platform on-device [SpeechRecognizer] safely on Main.
 */
class NexusRecognitionService : RecognitionService() {

    private val mainHandler = Handler(Looper.getMainLooper())
    private val mainExecutor = Executor { r ->
        if (Looper.myLooper() == Looper.getMainLooper()) r.run() else mainHandler.post(r)
    }
    private var delegateRecognizer: SpeechRecognizer? = null

    override fun onStartListening(recognizerIntent: Intent?, callback: Callback?) {
        if (callback == null) return
        mainHandler.post {
            runCatching { delegateRecognizer?.destroy() }
            val recognizer = PlatformSpeechRecognizerFactory.createExternalDelegate(this)
            if (recognizer == null) {
                runCatching { callback.error(SpeechRecognizer.ERROR_CLIENT) }
                return@post
            }
            delegateRecognizer = recognizer

            recognizer.setRecognitionListener(object : RecognitionListener {
                override fun onReadyForSpeech(params: Bundle?) {
                    runCatching { callback.readyForSpeech(params ?: Bundle()) }
                }

                override fun onBeginningOfSpeech() {
                    runCatching { callback.beginningOfSpeech() }
                }

                override fun onRmsChanged(rmsdB: Float) {
                    runCatching { callback.rmsChanged(rmsdB) }
                }

                override fun onBufferReceived(buffer: ByteArray?) {
                    if (buffer != null) runCatching { callback.bufferReceived(buffer) }
                }

                override fun onEndOfSpeech() {
                    runCatching { callback.endOfSpeech() }
                }

                override fun onError(error: Int) {
                    runCatching { callback.error(error) }
                }

                override fun onResults(results: Bundle?) {
                    runCatching { callback.results(results ?: Bundle()) }
                }

                override fun onPartialResults(partialResults: Bundle?) {
                    runCatching { callback.partialResults(partialResults ?: Bundle()) }
                }

                override fun onEvent(eventType: Int, params: Bundle?) {}
            })

            val intent = (recognizerIntent ?: Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH)).apply {
                putExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE, true)
            }
            runCatching { recognizer.startListening(intent) }
                .onFailure { runCatching { callback.error(SpeechRecognizer.ERROR_CLIENT) } }
        }
    }

    override fun onStopListening(callback: Callback?) {
        mainHandler.post {
            runCatching { delegateRecognizer?.stopListening() }
        }
    }

    override fun onCancel(callback: Callback?) {
        mainHandler.post {
            runCatching { delegateRecognizer?.cancel() }
            runCatching { delegateRecognizer?.destroy() }
            delegateRecognizer = null
        }
    }

    override fun onCheckRecognitionSupport(
        recognizerIntent: Intent,
        attributionSource: AttributionSource,
        callback: SupportCallback
    ) {
        mainHandler.post {
            if (!SpeechRecognizer.isOnDeviceRecognitionAvailable(this)) {
                callback.onError(SpeechRecognizer.ERROR_LANGUAGE_NOT_SUPPORTED)
                return@post
            }
            val recognizer = SpeechRecognizer.createOnDeviceSpeechRecognizer(this)
            recognizer.checkRecognitionSupport(
                recognizerIntent,
                mainExecutor,
                object : RecognitionSupportCallback {
                    override fun onSupportResult(recognitionSupport: RecognitionSupport) {
                        callback.onSupportResult(recognitionSupport)
                        runCatching { recognizer.destroy() }
                    }

                    override fun onError(error: Int) {
                        callback.onError(error)
                        runCatching { recognizer.destroy() }
                    }
                }
            )
        }
    }

    override fun onTriggerModelDownload(
        recognizerIntent: Intent,
        attributionSource: AttributionSource,
        listener: ModelDownloadListener
    ) {
        mainHandler.post {
            if (!SpeechRecognizer.isOnDeviceRecognitionAvailable(this)) {
                listener.onError(SpeechRecognizer.ERROR_LANGUAGE_NOT_SUPPORTED)
                return@post
            }
            val recognizer = SpeechRecognizer.createOnDeviceSpeechRecognizer(this)
            recognizer.triggerModelDownload(
                recognizerIntent,
                mainExecutor,
                object : ModelDownloadListener {
                    override fun onProgress(completedPercent: Int) = listener.onProgress(completedPercent)
                    override fun onSuccess() {
                        listener.onSuccess()
                        runCatching { recognizer.destroy() }
                    }

                    override fun onScheduled() = listener.onScheduled()
                    override fun onError(error: Int) {
                        listener.onError(error)
                        runCatching { recognizer.destroy() }
                    }
                }
            )
        }
    }

    override fun onDestroy() {
        runCatching { delegateRecognizer?.destroy() }
        delegateRecognizer = null
        super.onDestroy()
    }
}
