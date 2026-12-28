package dev.codesurgen.ruta

import android.location.Location
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.util.Locale
import java.util.concurrent.Executors

data class EvCharger(
    val name: String,
    val lat: Double,
    val lng: Double,
    val distanceM: Float,
    val socketInfo: String
)

/**
 * M5 Nearby EV Chargers via free OpenStreetMap Overpass API (`amenity=charging_station`).
 * No API key required. Graceful timeout + offline error handling.
 */
object ChargerFinder {
    private val io = Executors.newSingleThreadExecutor { r -> Thread(r, "RutaChargers").apply { isDaemon = true } }

    fun findNearby(
        lat: Double,
        lng: Double,
        radiusM: Int = 5_000,
        onResult: (List<EvCharger>, String?) -> Unit
    ) {
        io.execute {
            try {
                val query = "[out:json][timeout:12];node[\"amenity\"=\"charging_station\"](around:$radiusM,$lat,$lng);out body 25;"
                val encoded = URLEncoder.encode(query, "UTF-8")
                val conn = (URL("https://overpass-api.de/api/interpreter?data=$encoded").openConnection() as HttpURLConnection).apply {
                    connectTimeout = 8_000
                    readTimeout = 10_000
                    requestMethod = "GET"
                    setRequestProperty("User-Agent", "RutaCompanion/1.1")
                }
                val body = conn.inputStream.bufferedReader().use { it.readText() }
                conn.disconnect()
                val elems = JSONObject(body).optJSONArray("elements")
                val list = mutableListOf<EvCharger>()
                if (elems != null) {
                    for (i in 0 until elems.length()) {
                        val el = elems.optJSONObject(i) ?: continue
                        val elat = el.optDouble("lat", Double.NaN)
                        val elng = el.optDouble("lon", Double.NaN)
                        if (elat.isNaN() || elng.isNaN()) continue
                        val tags = el.optJSONObject("tags")
                        val name = tags?.optString("name")?.takeIf { it.isNotBlank() }
                            ?: tags?.optString("operator")?.takeIf { it.isNotBlank() }
                            ?: "EV Charging Station"
                        val socket = buildList {
                            tags?.optString("socket:type2")?.takeIf { it.isNotBlank() }?.let { add("Type 2") }
                            tags?.optString("socket:indian_3pin")?.takeIf { it.isNotBlank() }?.let { add("3-Pin") }
                            tags?.optString("capacity")?.takeIf { it.isNotBlank() }?.let { add("$it bays") }
                            tags?.optString("fee")?.takeIf { it.isNotBlank() }?.let { add("Fee: $it") }
                        }.joinToString(" · ").ifBlank { "EV socket" }
                        val dist = FloatArray(1)
                        Location.distanceBetween(lat, lng, elat, elng, dist)
                        list.add(EvCharger(name, elat, elng, dist[0], socket))
                    }
                }
                list.sortBy { it.distanceM }
                Ui.post { onResult(list, null) }
            } catch (e: Exception) {
                Ui.post { onResult(emptyList(), "Could not load chargers (offline or Overpass busy)") }
            }
        }
    }
}
