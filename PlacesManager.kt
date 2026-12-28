package dev.codesurgen.ruta

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.location.Location
import android.net.Uri
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.util.Locale

data class SavedPlace(
    val id: String,
    val name: String,
    val lat: Double,
    val lng: Double,
    val icon: String = "pin_drop"
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("id", id)
        put("name", name)
        put("lat", lat)
        put("lng", lng)
        put("icon", icon)
    }

    companion object {
        fun fromJson(o: JSONObject) = SavedPlace(
            id = o.optString("id"),
            name = o.optString("name"),
            lat = o.optDouble("lat"),
            lng = o.optDouble("lng"),
            icon = o.optString("icon", "pin_drop")
        )
    }
}

/**
 * M5 Saved Places & Parked-Location Finder.
 * Stores Home, College, and custom stops in `filesDir/places.json`.
 * Auto-saves last parked GPS + optional parking-pillar photo in `filesDir/places/last_parked.jpg`,
 * with compass bearing + distance arrow back to the scooter.
 */
object PlacesManager {
    private const val FILE_NAME = "places.json"
    private const val PHOTO_DIR = "places"
    private const val PHOTO_NAME = "last_parked.jpg"

    private fun file(ctx: Context) = File(ctx.applicationContext.filesDir, FILE_NAME)
    fun parkedPhotoFile(ctx: Context): File = File(File(ctx.applicationContext.filesDir, PHOTO_DIR).apply { mkdirs() }, PHOTO_NAME)

    fun loadPlaces(ctx: Context): List<SavedPlace> {
        val f = file(ctx)
        if (!f.isFile) return emptyList()
        return runCatching {
            val arr = JSONArray(f.readText())
            buildList { for (i in 0 until arr.length()) add(SavedPlace.fromJson(arr.getJSONObject(i))) }
        }.getOrDefault(emptyList())
    }

    fun savePlace(ctx: Context, place: SavedPlace) {
        val next = loadPlaces(ctx).filterNot { it.id == place.id } + place
        val arr = JSONArray()
        next.forEach { arr.put(it.toJson()) }
        runCatching { file(ctx).writeText(arr.toString(2)) }
    }

    fun deletePlace(ctx: Context, id: String) {
        val next = loadPlaces(ctx).filterNot { it.id == id }
        val arr = JSONArray()
        next.forEach { arr.put(it.toJson()) }
        runCatching { file(ctx).writeText(arr.toString(2)) }
    }

    /** Copies a selected/captured parking-pillar photo into `filesDir/places/last_parked.jpg`. */
    fun saveParkedPhoto(ctx: Context, uri: Uri): Boolean {
        return runCatching {
            val target = parkedPhotoFile(ctx)
            ctx.contentResolver.openInputStream(uri)?.use { input ->
                FileOutputStream(target).use { out -> input.copyTo(out) }
            } ?: return false
            true
        }.getOrDefault(false)
    }

    /** Computes straight-line distance (m) and compass bearing (deg) from current GPS to parked spot. */
    fun compassToParked(ctx: Context): Pair<Float, Float>? {
        val spot = Parking.spot(ctx) ?: return null
        val lat = AppTelemetryHub.current.lat ?: return null
        val lng = AppTelemetryHub.current.lng ?: return null
        val res = FloatArray(2)
        Location.distanceBetween(lat, lng, spot.lat, spot.lng, res)
        return res[0] to ((res[1] + 360f) % 360f)
    }

    fun openInGoogleMaps(ctx: Context, lat: Double, lng: Double, walking: Boolean = false) {
        val mode = if (walking) "w" else "d"
        val uri = Uri.parse(String.format(Locale.US, "google.navigation:q=%.6f,%.6f&mode=%s", lat, lng, mode))
        val intent = Intent(Intent.ACTION_VIEW, uri).setPackage("com.google.android.apps.maps")
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        try {
            ctx.startActivity(intent)
        } catch (_: ActivityNotFoundException) {
            val web = Intent(Intent.ACTION_VIEW, Uri.parse(String.format(Locale.US, "https://maps.google.com/?q=%.6f,%.6f", lat, lng)))
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            runCatching { ctx.startActivity(web) }
        }
    }
}
