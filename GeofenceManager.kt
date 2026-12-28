package dev.codesurgen.ruta

import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.location.Location
import android.media.AudioManager
import android.media.ToneGenerator
import android.os.BatteryManager
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors

enum class GeofenceTrigger { ENTER, EXIT, BOTH }

data class GeofenceZone(
    val id: String,
    val name: String,
    val lat: Double,
    val lng: Double,
    val radiusM: Float = 250f,
    val trigger: GeofenceTrigger = GeofenceTrigger.BOTH,
    val speedLimitKmh: Int = 0,
    val themePresetId: String? = null,
    val enabled: Boolean = true
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("id", id)
        put("name", name)
        put("lat", lat)
        put("lng", lng)
        put("radius", radiusM.toDouble())
        put("trigger", trigger.name)
        put("speedLimit", speedLimitKmh)
        themePresetId?.let { put("theme", it) }
        put("enabled", enabled)
    }

    companion object {
        fun fromJson(o: JSONObject) = GeofenceZone(
            id = o.optString("id"),
            name = o.optString("name", "Zone"),
            lat = o.optDouble("lat"),
            lng = o.optDouble("lng"),
            radiusM = o.optDouble("radius", 250.0).toFloat().coerceIn(100f, 50_000f),
            trigger = GeofenceTrigger.entries.firstOrNull { it.name == o.optString("trigger") } ?: GeofenceTrigger.BOTH,
            speedLimitKmh = o.optInt("speedLimit", 0),
            themePresetId = o.optString("theme", "").takeIf { it.isNotBlank() },
            enabled = o.optBoolean("enabled", true)
        )
    }
}

/**
 * M5 Geofence Engine & Spare-Phone Parked Watch Mode.
 *  - Named geofences persisted in `filesDir/geofences.json` (100m–50,000m radius).
 *  - Riding Zone Mode: Enter/Exit event log + optional speed-limit alert + optional auto theme switch.
 *  - Parked Watch Mode (for spare phone kept in scooter boot): arms at parked GPS with drift radius
 *    (default 150m), requires **2 consecutive GPS fixes outside radius with accuracy < 50m** before
 *    triggering siren + optional HTTP POST to user-entered `ntfy.sh` or custom Cloudflare Worker webhook.
 *  - No hardcoded URLs or secrets anywhere.
 */
object GeofenceManager {
    private const val FILE_NAME = "geofences.json"
    private const val PREFS = "geofence_prefs"
    private const val HISTORY_KEY = "zone_history"
    private val io = Executors.newSingleThreadExecutor { r -> Thread(r, "RutaGeofence").apply { isDaemon = true } }
    private val insideState = HashMap<String, Boolean>()
    private val fmt = SimpleDateFormat("dd MMM HH:mm:ss", Locale.US)

    @Volatile var parkedWatchArmed: Boolean = false
        private set
    @Volatile var watchLat: Double = 0.0
        private set
    @Volatile var watchLng: Double = 0.0
        private set
    @Volatile var watchRadiusM: Float = 150f
    private var consecutiveOutFixes = 0

    private fun file(ctx: Context) = File(ctx.applicationContext.filesDir, FILE_NAME)

    fun loadZones(ctx: Context): List<GeofenceZone> {
        val f = file(ctx)
        if (!f.isFile) return emptyList()
        return runCatching {
            val arr = JSONArray(f.readText())
            buildList { for (i in 0 until arr.length()) add(GeofenceZone.fromJson(arr.getJSONObject(i))) }
        }.getOrDefault(emptyList())
    }

    fun saveZones(ctx: Context, zones: List<GeofenceZone>) {
        val arr = JSONArray()
        zones.forEach { arr.put(it.toJson()) }
        runCatching { file(ctx).writeText(arr.toString(2)) }
    }

    fun addZone(ctx: Context, zone: GeofenceZone) {
        saveZones(ctx, loadZones(ctx).filterNot { it.id == zone.id } + zone)
    }

    fun webhookUrl(ctx: Context): String =
        ctx.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString("webhook_url", "").orEmpty()

    fun setWebhookUrl(ctx: Context, url: String) {
        ctx.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putString("webhook_url", url.trim()).apply()
    }

    fun history(ctx: Context): List<String> {
        val raw = ctx.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(HISTORY_KEY, "[]") ?: "[]"
        return runCatching {
            val arr = JSONArray(raw)
            buildList { for (i in 0 until arr.length()) add(arr.getString(i)) }
        }.getOrDefault(emptyList())
    }

    private fun logEvent(ctx: Context, msg: String) {
        val line = "${synchronized(fmt) { fmt.format(Date()) }} · $msg"
        val updated = (listOf(line) + history(ctx)).take(60)
        ctx.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putString(HISTORY_KEY, JSONArray(updated).toString()).apply()
        DiagLog.append("Geofence: $msg")
    }

    fun armParkedWatch(ctx: Context, lat: Double, lng: Double, radiusM: Float = 150f) {
        watchLat = lat
        watchLng = lng
        watchRadiusM = radiusM.coerceIn(50f, 1000f)
        consecutiveOutFixes = 0
        parkedWatchArmed = true
        logEvent(ctx, "Parked Watch armed (${watchRadiusM.toInt()}m radius)")
    }

    fun disarmParkedWatch(ctx: Context) {
        parkedWatchArmed = false
        consecutiveOutFixes = 0
        logEvent(ctx, "Parked Watch disarmed")
    }

    /** Processes each incoming GPS fix for both Riding Zones and Spare-Phone Parked Watch Mode. */
    fun onLocationUpdate(ctx: Context, lat: Double, lng: Double, accuracyM: Float, speedKmh: Double) {
        val res = FloatArray(1)

        // 1. Riding Zone checks
        for (z in loadZones(ctx)) {
            if (!z.enabled) continue
            Location.distanceBetween(lat, lng, z.lat, z.lng, res)
            val isInside = res[0] <= z.radiusM
            val prev = insideState[z.id]
            insideState[z.id] = isInside
            if (prev != null && prev != isInside) {
                val fire = (isInside && (z.trigger == GeofenceTrigger.ENTER || z.trigger == GeofenceTrigger.BOTH)) ||
                    (!isInside && (z.trigger == GeofenceTrigger.EXIT || z.trigger == GeofenceTrigger.BOTH))
                if (fire) {
                    val event = if (isInside) "Entered ${z.name}" else "Exited ${z.name}"
                    logEvent(ctx, event)
                    VoiceAssistant.speak(ctx, event)
                    if (isInside && !z.themePresetId.isNullOrBlank()) {
                        val preset = GaugePreset.entries.firstOrNull { it.id == z.themePresetId }
                        if (preset != null) {
                            val cfg = ClusterThemeConfig.load(ctx).copy(preset = preset)
                            ClusterThemeConfig.save(ctx, cfg)
                        }
                    }
                }
            }
            if (isInside && z.speedLimitKmh > 0 && speedKmh > z.speedLimitKmh) {
                SafetyManager.playWarningChime(ctx, "Speed limit ${z.speedLimitKmh} inside ${z.name}")
            }
        }

        // 2. Spare-Phone Parked Watch Mode (2 consecutive fixes outside radius with accuracy < 50m)
        if (parkedWatchArmed) {
            if (accuracyM > 50f) return // ignore noisy drift fixes
            Location.distanceBetween(lat, lng, watchLat, watchLng, res)
            if (res[0] > watchRadiusM) {
                consecutiveOutFixes++
                if (consecutiveOutFixes >= 2) {
                    triggerParkedAlert(ctx, lat, lng, res[0])
                    consecutiveOutFixes = 0
                }
            } else {
                consecutiveOutFixes = 0
            }
        }
    }

    /** Demo / test trigger for M8 indoor suite. */
    fun simulateExit(ctx: Context) {
        val lat = AppTelemetryHub.current.lat ?: 12.9716
        val lng = AppTelemetryHub.current.lng ?: 77.5946
        logEvent(ctx, "Simulated geofence EXIT (${String.format(Locale.US, "%.4f, %.4f", lat, lng)})")
        sendWebhookAsync(ctx, "Ruta Watch Alert (Simulated Exit)", lat, lng)
    }

    fun triggerParkedAlert(ctx: Context, lat: Double, lng: Double, distM: Float) {
        logEvent(ctx, "PARKED WATCH ALARM! Moved ${distM.toInt()}m")
        playSirenBurst()
        sendWebhookAsync(ctx, "Ruta Parked Watch Alert: scooter moved ${distM.toInt()}m", lat, lng)
    }

    fun playSirenBurst() {
        io.execute {
            runCatching {
                val tg = ToneGenerator(AudioManager.STREAM_ALARM, 100)
                repeat(4) {
                    tg.startTone(ToneGenerator.TONE_CDMA_EMERGENCY_RINGBACK, 280)
                    Thread.sleep(340)
                }
                tg.release()
            }
        }
    }

    fun phoneBatteryPercent(ctx: Context): Int {
        val bm = ctx.applicationContext.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        val level = bm?.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) ?: -1
        val scale = bm?.getIntExtra(BatteryManager.EXTRA_SCALE, -1) ?: -1
        return if (level >= 0 && scale > 0) (level * 100) / scale else -1
    }

    /** Sends an optional HTTP POST to user-entered `ntfy.sh` topic or custom Cloudflare Worker webhook. */
    fun sendWebhookAsync(ctx: Context, title: String, lat: Double, lng: Double) {
        val urlStr = webhookUrl(ctx)
        if (urlStr.isBlank()) return
        val bat = phoneBatteryPercent(ctx)
        val ts = synchronized(fmt) { fmt.format(Date()) }
        val mapsLink = String.format(Locale.US, "https://maps.google.com/?q=%.6f,%.6f", lat, lng)
        val body = "$title\nTime: $ts\nBattery: $bat%\nMap: $mapsLink"
        io.execute {
            runCatching {
                val conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
                    connectTimeout = 7_000
                    readTimeout = 7_000
                    requestMethod = "POST"
                    doOutput = true
                    setRequestProperty("Title", title)
                    setRequestProperty("Content-Type", "text/plain; charset=utf-8")
                }
                conn.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
                conn.responseCode
                conn.disconnect()
            }.onFailure {
                DiagLog.append("Webhook POST failed: ${it.javaClass.simpleName}")
            }
        }
    }
}
