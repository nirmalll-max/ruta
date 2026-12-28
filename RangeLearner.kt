package dev.codesurgen.ruta

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.Locale
import kotlin.math.max
import kotlin.math.roundToInt

/** Recorded ride efficiency profile for M4 adaptive range learning. */
data class LearnedRideProfile(
    val timestampMs: Long,
    val distanceKm: Double,
    val batteryUsedPct: Double,
    val avgSpeedKmh: Double,
    val mode: String, // Eco / Ride / Sports
    val pillion: Boolean
) {
    val kmPerPct: Double get() = if (batteryUsedPct <= 0.1) 1.0 else distanceKm / batteryUsedPct

    fun toJson(): JSONObject = JSONObject().apply {
        put("ts", timestampMs)
        put("km", distanceKm)
        put("pct", batteryUsedPct)
        put("spd", avgSpeedKmh)
        put("mode", mode)
        put("pillion", pillion)
    }

    companion object {
        fun fromJson(o: JSONObject) = LearnedRideProfile(
            timestampMs = o.optLong("ts"),
            distanceKm = o.optDouble("km", 0.0),
            batteryUsedPct = o.optDouble("pct", 0.0),
            avgSpeedKmh = o.optDouble("spd", 0.0),
            mode = o.optString("mode", "Ride"),
            pillion = o.optBoolean("pillion", false)
        )
    }
}

data class ReachabilityResult(
    val canReach: Boolean,
    val rangeKm: Double,
    val requiredKm: Double,
    val spareKm: Double,
    val reservePct: Int,
    val rateUsedKmPerPct: Double,
    val message: String
)

/**
 * M4 Adaptive Range Learner & "Can I Make It?" engine.
 * Learns rolling weighted km per 1% by mode (`Eco` / `Ride` / `Sports`) and load (`Solo` / `Pillion`).
 * Supports adjustable reserve buffer (default 20%) and Return-Trip Reserve Lock.
 */
object RangeLearner {
    private const val FILE_NAME = "range_profiles.json"
    private const val PREFS = "range_learner"

    // Sensible Hero Vida VX2 Plus baseline defaults (km per 1% SOC) until real rides teach it.
    private fun defaultRate(mode: String, pillion: Boolean): Double {
        val base = when (mode) {
            "Eco" -> 1.25
            "Sports" -> 0.88
            else -> 1.08
        }
        return if (pillion) base * 0.88 else base
    }

    private fun file(ctx: Context) = File(ctx.applicationContext.filesDir, FILE_NAME)

    fun loadRides(ctx: Context): List<LearnedRideProfile> {
        val f = file(ctx)
        if (!f.isFile) return emptyList()
        return runCatching {
            val arr = JSONArray(f.readText())
            buildList { for (i in 0 until arr.length()) add(LearnedRideProfile.fromJson(arr.getJSONObject(i))) }
                .sortedByDescending { it.timestampMs }
        }.getOrDefault(emptyList())
    }

    fun recordRide(ctx: Context, profile: LearnedRideProfile) {
        if (profile.distanceKm < 1.0 || profile.batteryUsedPct < 1.0) return
        val list = (listOf(profile) + loadRides(ctx)).take(400)
        val arr = JSONArray()
        list.forEach { arr.put(it.toJson()) }
        runCatching { file(ctx).writeText(arr.toString(2)) }
    }

    fun isPillion(ctx: Context): Boolean =
        ctx.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean("pillion", false)

    fun setPillion(ctx: Context, pillion: Boolean) {
        ctx.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putBoolean("pillion", pillion).apply()
    }

    fun reserveBufferPct(ctx: Context): Int =
        ctx.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getInt("reserve_pct", 20).coerceIn(5, 45)

    fun setReserveBufferPct(ctx: Context, pct: Int) {
        ctx.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putInt("reserve_pct", pct.coerceIn(5, 45)).apply()
    }

    fun returnTripLock(ctx: Context): Boolean =
        ctx.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean("return_lock", false)

    fun setReturnTripLock(ctx: Context, locked: Boolean) {
        ctx.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putBoolean("return_lock", locked).apply()
    }

    /** Rolling recency-weighted km per 1% for the requested mode + pillion profile. */
    fun learnedRate(ctx: Context, mode: String, pillion: Boolean): Double {
        val matching = loadRides(ctx).filter { it.mode.equals(mode, true) && it.pillion == pillion }.take(20)
        if (matching.isEmpty()) return defaultRate(mode, pillion)
        var wSum = 0.0
        var vSum = 0.0
        matching.forEachIndexed { idx, r ->
            val w = 1.0 / (1.0 + idx * 0.25)
            wSum += w
            vSum += r.kmPerPct.coerceIn(0.45, 2.2) * w
        }
        return if (wSum > 0.0) vSum / wSum else defaultRate(mode, pillion)
    }

    /** Evaluates whether current battery % can cover [tripKm] safely with reserve + optional return-trip lock. */
    fun canIMakeIt(ctx: Context, tripKm: Double, currentSocPct: Double?, mode: String = AppTelemetryHub.manualRideMode): ReachabilityResult {
        val soc = currentSocPct ?: 0.0
        val pillion = isPillion(ctx)
        val reserve = reserveBufferPct(ctx)
        val roundTrip = returnTripLock(ctx)
        val rate = learnedRate(ctx, mode, pillion)
        val weatherFactor = if ((WeatherClient.latest?.windSpeedKmh ?: 0.0) >= 22.0) 0.90 else 1.0
        val usableSoc = (soc - reserve).coerceAtLeast(0.0)
        val safeRangeKm = usableSoc * rate * weatherFactor
        val requiredKm = if (roundTrip) tripKm * 2.0 else tripKm
        val spareKm = safeRangeKm - requiredKm
        val can = spareKm >= 0.0
        val msg = if (can) {
            String.format(Locale.US, "Yes — %.1f km spare (%.0f%% reserve%s)", spareKm, reserve.toDouble(), if (roundTrip) ", round trip" else "")
        } else {
            String.format(Locale.US, "Short by %.1f km (need recharge or Eco mode)", -spareKm)
        }
        return ReachabilityResult(can, safeRangeKm, requiredKm, spareKm, reserve, rate * weatherFactor, msg)
    }
}
