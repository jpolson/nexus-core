package dev.jpolson.nexuscore.voice

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.speech.RecognitionService
import android.speech.SpeechRecognizer

/**
 * Creates a platform [SpeechRecognizer] without binding back into NEXUS CORE's own
 * [RecognitionService]. When this app is the default recognizer, the default
 * [SpeechRecognizer.createSpeechRecognizer] path would loop into itself and never
 * produce transcripts.
 */
object PlatformSpeechRecognizerFactory {

    fun create(context: Context): SpeechRecognizer {
        val app = context.applicationContext ?: context
        if (SpeechRecognizer.isOnDeviceRecognitionAvailable(app)) {
            return SpeechRecognizer.createOnDeviceSpeechRecognizer(app)
        }
        val external = findExternalRecognitionService(app)
        return if (external != null) {
            SpeechRecognizer.createSpeechRecognizer(app, external)
        } else {
            SpeechRecognizer.createSpeechRecognizer(app)
        }
    }

    /**
     * Delegate used by [dev.jpolson.nexuscore.service.NexusRecognitionService].
     * Returns null when the only available recognizer would be this app itself.
     */
    fun createExternalDelegate(context: Context): SpeechRecognizer? {
        val app = context.applicationContext ?: context
        if (SpeechRecognizer.isOnDeviceRecognitionAvailable(app)) {
            return SpeechRecognizer.createOnDeviceSpeechRecognizer(app)
        }
        val external = findExternalRecognitionService(app) ?: return null
        return SpeechRecognizer.createSpeechRecognizer(app, external)
    }

    fun findExternalRecognitionService(context: Context): ComponentName? {
        val intent = Intent(RecognitionService.SERVICE_INTERFACE)
        val matches = context.packageManager.queryIntentServices(intent, 0)
        val selfPkg = context.packageName
        val match = matches.firstOrNull { info ->
            val pkg = info.serviceInfo?.packageName
            !pkg.isNullOrBlank() && pkg != selfPkg
        } ?: return null
        val service = match.serviceInfo ?: return null
        return ComponentName(service.packageName, service.name)
    }
}
