package dev.codesurgen.ruta

import android.app.AlertDialog
import android.content.Context
import android.content.Intent
import android.media.AudioManager
import android.media.ToneGenerator
import android.net.Uri
import android.os.CountDownTimer
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.util.Locale
import java.util.concurrent.Executors

/**
 * M6 Safety & Sharing Manager (NO `SEND_SMS` permission — Play Protect friendly!).
 *  - Possible-Crash Alert: high-G impact + stop triggers 30s "I'm Okay" cancel screen; if uncancelled,
 *    fires optional webhook (`ntfy.sh` / Cloudflare) and opens `ACTION_SENDTO` (`smsto:`) composer.
 *  - Live Ride Sharing: optional periodic POST `{lat, lng, speed, batteryPct, timestamp}` to user URL.
 *  - Audio Speed & Low-Range Chimes via `ToneGenerator` / `TextToSpeech`.
 *  - Anti-Tamper Parked Phone Alarm for spare-phone watch mode.
 */
object SafetyManager {
    private const val PREFS = "safety_prefs"
    private val io = Executors.newSingleThreadExecutor { r -> Thread(r, "RutaSafety").apply { isDaemon = true } }
    private var lastChimeAt = 0L
    private var crashDialogOpen = false
    private var lastLivePostAt = 0L

    @Volatile var antiTamperArmed: Boolean = false

    fun emergencyPhone(ctx: Context): String =
        ctx.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString("emergency_phone", "").orEmpty()

    fun setEmergencyPhone(ctx: Context, phone: String) {
        ctx.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putString("emergency_phone", phone.trim()).apply()
    }

    fun speedWarningKmh(ctx: Context): Int =
        ctx.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getInt("speed_warn_kmh", 75)

    fun setSpeedWarningKmh(ctx: Context, kmh: Int) {
        ctx.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putInt("speed_warn_kmh", kmh.coerceIn(0, 110)).apply()
    }

    fun liveShareUrl(ctx: Context): String =
        ctx.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString("live_share_url", "").orEmpty()

    fun setLiveShareUrl(ctx: Context, url: String) {
        ctx.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putString("live_share_url", url.trim()).apply()
    }

    fun liveShareEnabled(ctx: Context): Boolean =
        ctx.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean("live_share_on", false)

    fun setLiveShareEnabled(ctx: Context, on: Boolean) {
        ctx.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putBoolean("live_share_on", on).apply()
    }

    fun playWarningChime(ctx: Context, spokenHint: String? = null) {
        val now = System.currentTimeMillis()
        if (now - lastChimeAt < 10_000L) return
        lastChimeAt = now
        io.execute {
            runCatching {
                val tg = ToneGenerator(AudioManager.STREAM_MUSIC, 85)
                tg.startTone(ToneGenerator.TONE_PROP_BEEP2, 220)
                Thread.sleep(260)
                tg.release()
            }
        }
        spokenHint?.let { VoiceAssistant.speak(ctx, it) }
    }

    /** Evaluates speed and low-range chimes + periodic live ride sharing POST. */
    fun checkTelemetry(ctx: Context, snap: TelemetrySnapshot) {
        val warnKmh = speedWarningKmh(ctx)
        if (warnKmh > 0 && snap.speedKmh >= warnKmh && !snap.demo) {
            playWarningChime(ctx, "Speed ${snap.speedKmh.toInt()}")
        }
        if (snap.rangeKm != null && snap.rangeKm in 1.0..12.0 && snap.riding && !snap.demo) {
            playWarningChime(ctx, "Low range, ${snap.rangeKm.toInt()} kilometres left")
        }
        if (liveShareEnabled(ctx) && !snap.demo) {
            val urlStr = liveShareUrl(ctx)
            val now = System.currentTimeMillis()
            if (urlStr.isNotBlank() && now - lastLivePostAt >= 15_000L && snap.lat != null && snap.lng != null) {
                lastLivePostAt = now
                val payload = JSONObject().apply {
                    put("lat", snap.lat)
                    put("lng", snap.lng)
                    put("speed", snap.speedKmh)
                    put("batteryPct", snap.totalSoc ?: 0.0)
                    put("timestamp", now)
                }.toString()
                io.execute {
                    runCatching {
                        val conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
                            connectTimeout = 6_000
                            readTimeout = 6_000
                            requestMethod = "POST"
                            doOutput = true
                            setRequestProperty("Content-Type", "application/json")
                        }
                        conn.outputStream.use { it.write(payload.toByteArray(Charsets.UTF_8)) }
                        conn.responseCode
                        conn.disconnect()
                    }
                }
            }
        }
    }

    fun onTamperMotion(ctx: Context, deltaG: Double) {
        val now = System.currentTimeMillis()
        if (now - lastChimeAt < 12_000L) return
        lastChimeAt = now
        GeofenceManager.playSirenBurst()
        val lat = AppTelemetryHub.current.lat ?: 0.0
        val lng = AppTelemetryHub.current.lng ?: 0.0
        GeofenceManager.sendWebhookAsync(ctx, "Ruta Anti-Tamper Alert (${String.format(Locale.US, "%.1fG", deltaG)})", lat, lng)
    }

    fun onHighImpactDetected(ctx: Context, deltaG: Double) {
        DiagnosticsLogger.logEvent(ctx, "IMPACT_HIGH_G", "High-G impact detected", AppTelemetryHub.current, gDelta = deltaG)
    }

    /** Displays the 30-second "I'm Okay" possible-crash countdown dialog (also used in M8 Demo Suite). */
    fun showCrashCountdown(host: Host, simulated: Boolean = false) {
        if (crashDialogOpen) return
        crashDialogOpen = true
        val act = host.activity
        var timer: CountDownTimer? = null
        val dialog = AlertDialog.Builder(act)
            .setTitle(if (simulated) "Crash Alert Preview (30s)" else "Possible Crash Detected!")
            .setMessage("Sending emergency alert in 30 seconds...")
            .setCancelable(false)
            .setPositiveButton("I'M OKAY") { d, _ ->
                timer?.cancel()
                crashDialogOpen = false
                d.dismiss()
                host.showSnackbar("Crash alert cancelled")
            }
            .create()

        dialog.setOnDismissListener {
            timer?.cancel()
            crashDialogOpen = false
        }
        dialog.show()

        timer = object : CountDownTimer(30_000L, 1_000L) {
            override fun onTick(millisUntilFinished: Long) {
                val s = (millisUntilFinished / 1000L).toInt()
                dialog.setMessage("Tap \"I'M OKAY\" to cancel.\nSending emergency alert in $s s...")
            }

            override fun onFinish() {
                dialog.dismiss()
                if (simulated) {
                    host.showSnackbar("Preview finished (no real alert sent)")
                    return
                }
                val lat = AppTelemetryHub.current.lat ?: 0.0
                val lng = AppTelemetryHub.current.lng ?: 0.0
                GeofenceManager.sendWebhookAsync(act, "EMERGENCY: Possible scooter crash!", lat, lng)
                val phone = emergencyPhone(act)
                val mapsLink = String.format(Locale.US, "https://maps.google.com/?q=%.6f,%.6f", lat, lng)
                val sms = Intent(Intent.ACTION_SENDTO, Uri.parse("smsto:${Uri.encode(phone)}")).apply {
                    putExtra("sms_body", "Possible scooter crash detected by Ruta. Last location: $mapsLink")
                }
                runCatching { act.startActivity(sms) }
            }
        }.start()
    }
}
