package dev.codesurgen.ruta

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.speech.RecognizerIntent
import android.speech.tts.TextToSpeech
import java.util.Locale
import kotlin.math.roundToInt

/**
 * M6 Voice Summary & Hands-Free Commands.
 * Uses built-in `TextToSpeech` + `RecognizerIntent.ACTION_RECOGNIZE_SPEECH` (zero `RECORD_AUDIO`
 * manifest permission required, Play Protect friendly!).
 * Supported intents: battery, reachability, parked location, weather, start/stop ride, weekly summary.
 */
object VoiceAssistant {
    const val REQ_VOICE = 9201
    private var tts: TextToSpeech? = null
    private var ttsReady = false

    fun speak(ctx: Context, text: String) {
        if (tts == null) {
            tts = TextToSpeech(ctx.applicationContext) { status ->
                ttsReady = status == TextToSpeech.SUCCESS
                if (ttsReady) {
                    tts?.language = Locale.getDefault()
                    tts?.speak(text, TextToSpeech.QUEUE_FLUSH, null, "ruta_tts")
                }
            }
        } else if (ttsReady) {
            tts?.speak(text, TextToSpeech.QUEUE_FLUSH, null, "ruta_tts")
        }
    }

    fun release() {
        runCatching { tts?.stop(); tts?.shutdown() }
        tts = null
        ttsReady = false
    }

    fun launchPrompt(host: Host) {
        val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            putExtra(RecognizerIntent.EXTRA_PROMPT, "Ask Ruta: battery, weather, parked, or weekly summary")
        }
        runCatching {
            @Suppress("DEPRECATION")
            host.activity.startActivityForResult(intent, REQ_VOICE)
        }.onFailure {
            host.showSnackbar("Speech recognizer unavailable on this device")
        }
    }

    fun handleActivityResult(host: Host, requestCode: Int, resultCode: Int, data: Intent?): Boolean {
        if (requestCode != REQ_VOICE) return false
        if (resultCode != Activity.RESULT_OK) return true
        val spoken = data?.getStringArrayListExtra(RecognizerIntent.EXTRA_RESULTS)?.firstOrNull() ?: return true
        val reply = processCommand(host.context, spoken)
        speak(host.context, reply)
        host.showSnackbar(reply)
        return true
    }

    fun processCommand(ctx: Context, raw: String): String {
        val q = raw.lowercase(Locale.ROOT)
        val snap = AppTelemetryHub.current
        return when {
            q.contains("battery") || q.contains("charge") -> {
                val f = snap.frontSoc?.roundToInt()?.let { "$it%" } ?: "unknown"
                val r = snap.rearSoc?.roundToInt()?.let { "$it%" } ?: "unknown"
                val km = snap.rangeKm?.roundToInt()?.let { "$it km" } ?: "unknown range"
                "Front battery $f, rear battery $r, estimated $km."
            }
            q.contains("reach") || q.contains("make it") -> {
                val res = RangeLearner.canIMakeIt(ctx, 15.0, snap.totalSoc)
                res.message
            }
            q.contains("park") || q.contains("where") -> {
                val spot = Parking.spot(ctx)
                if (spot != null) "Your scooter was parked near ${spot.place ?: "saved coordinates"}."
                else "No parked location saved yet."
            }
            q.contains("weather") || q.contains("rain") || q.contains("wind") -> {
                WeatherClient.latest?.advisoryText() ?: "Weather cache is empty. Open the Hub while online to refresh."
            }
            q.contains("weekly") || q.contains("summary") || q.contains("report") -> {
                RideAnalytics.weeklySummaryText(ctx)
            }
            else -> "Try asking: how much battery, where did I park, weather check, or weekly summary."
        }
    }
}
