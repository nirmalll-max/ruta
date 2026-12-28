package dev.codesurgen.ruta

import android.content.Context
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.util.Locale
import java.util.concurrent.Executors
import kotlin.math.roundToInt

data class WeatherSnapshot(
    val fetchedAtMs: Long,
    val tempC: Double,
    val rainChancePct: Int,
    val windSpeedKmh: Double,
    val windDirDeg: Int
) {
    val hasRainWarning: Boolean get() = rainChancePct >= 50
    val hasHeadwindWarning: Boolean get() = windSpeedKmh >= 22.0

    fun advisoryText(): String {
        val windInt = if (windSpeedKmh.isNaN() || windSpeedKmh.isInfinite()) 0 else windSpeedKmh.roundToInt()
        return when {
            hasRainWarning && hasHeadwindWarning -> "Rain ($rainChancePct%) + strong wind ($windInt km/h): expect lower range."
            hasRainWarning -> "Rain chance $rainChancePct%: wet roads, plan extra braking distance."
            hasHeadwindWarning -> "Strong wind ($windInt km/h): headwinds may cut range ~10%."
            else -> String.format(Locale.US, "%.1f°C · Wind %.0f km/h · Rain %d%%", tempC, if (windSpeedKmh.isNaN()) 0.0 else windSpeedKmh, rainChancePct)
        }
    }
}

/**
 * M4 Free Open-Meteo Weather & Headwind client (no API key required).
 * Runs off the main thread with caching and graceful offline fallback.
 */
object WeatherClient {
    private const val PREFS = "weather_cache"
    private const val CACHE_TTL_MS = 20L * 60_000L
    private val io = Executors.newSingleThreadExecutor { r -> Thread(r, "RutaWeather").apply { isDaemon = true } }

    @Volatile var latest: WeatherSnapshot? = null
        private set

    fun loadCache(ctx: Context): WeatherSnapshot? {
        latest?.let { return it }
        val raw = ctx.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString("json", null) ?: return null
        return runCatching {
            val o = JSONObject(raw)
            WeatherSnapshot(
                fetchedAtMs = o.optLong("ts"),
                tempC = o.optDouble("temp"),
                rainChancePct = o.optInt("rain"),
                windSpeedKmh = o.optDouble("wind"),
                windDirDeg = o.optInt("dir")
            ).also { latest = it }
        }.getOrNull()
    }

    fun fetchAsync(ctx: Context, lat: Double, lng: Double, force: Boolean = false, onDone: ((WeatherSnapshot?) -> Unit)? = null) {
        val cached = loadCache(ctx)
        if (!force && cached != null && System.currentTimeMillis() - cached.fetchedAtMs < CACHE_TTL_MS) {
            Ui.post { onDone?.invoke(cached) }
            return
        }
        val app = ctx.applicationContext
        io.execute {
            val result = runCatching {
                val url = String.format(
                    Locale.US,
                    "https://api.open-meteo.com/v1/forecast?latitude=%.4f&longitude=%.4f&current=temperature_2m,wind_speed_10m,wind_direction_10m&hourly=precipitation_probability&forecast_hours=3",
                    lat, lng
                )
                val conn = (URL(url).openConnection() as HttpURLConnection).apply {
                    connectTimeout = 6_000
                    readTimeout = 6_000
                    requestMethod = "GET"
                }
                val body = conn.inputStream.bufferedReader().use { it.readText() }
                conn.disconnect()
                val root = JSONObject(body)
                val cur = root.getJSONObject("current")
                val hourly = root.optJSONObject("hourly")?.optJSONArray("precipitation_probability")
                val rain = if (hourly != null && hourly.length() > 0) hourly.optInt(0, 0) else 0
                val snap = WeatherSnapshot(
                    fetchedAtMs = System.currentTimeMillis(),
                    tempC = cur.optDouble("temperature_2m", 0.0),
                    rainChancePct = rain,
                    windSpeedKmh = cur.optDouble("wind_speed_10m", 0.0),
                    windDirDeg = cur.optInt("wind_direction_10m", 0)
                )
                app.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
                    .putString(
                        "json",
                        JSONObject().apply {
                            put("ts", snap.fetchedAtMs)
                            put("temp", snap.tempC)
                            put("rain", snap.rainChancePct)
                            put("wind", snap.windSpeedKmh)
                            put("dir", snap.windDirDeg)
                        }.toString()
                    ).apply()
                latest = snap
                snap
            }.getOrNull()
            Ui.post { onDone?.invoke(result ?: cached) }
        }
    }
}
