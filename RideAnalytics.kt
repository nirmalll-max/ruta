package dev.codesurgen.ruta

import android.content.Context
import java.util.Locale
import kotlin.math.roundToInt

data class RidingScoreResult(
    val score: Int,
    val label: String,
    val badges: List<String>
)

/**
 * M7 Ride Insights, Smooth-Riding Scoring, Gamification Badges & Weekly Report.
 */
object RideAnalytics {
    private const val WEEK_MS = 7L * 86_400_000L

    /** Scores a ride 0–100 based on cruising smoothness, efficiency vs baseline, and safe peak speed. */
    fun scoreRide(ride: Ride, baselineKmPerPct: Double = RangeModel.DEFAULT_KM_PER_PERCENT): RidingScoreResult {
        var score = 100
        if (ride.peakKmh > 78.0) score -= 18
        else if (ride.peakKmh > 65.0) score -= 8
        val used = if (ride.socStart != null && ride.socEnd != null) (ride.socStart - ride.socEnd) else 0.0
        val eff = if (used > 0.5) (ride.distanceM / 1000.0) / used else baselineKmPerPct
        if (eff < baselineKmPerPct * 0.8) score -= 14
        else if (eff > baselineKmPerPct * 1.1) score += 4
        if (ride.movingS > 0 && ride.avgKmh > 0 && (ride.peakKmh / ride.avgKmh) > 2.6) score -= 10
        val clamped = score.coerceIn(15, 100)
        val label = when {
            clamped >= 88 -> "Butter Smooth"
            clamped >= 72 -> "Balanced"
            else -> "Spirited"
        }
        val badges = mutableListOf<String>()
        if (eff >= 1.2) badges += "Hyper-Miler"
        if (ride.distanceM >= 15_000.0) badges += "Long Haul"
        if (ride.peakKmh in 10.0..55.0) badges += "City Zen"
        if (clamped >= 90) badges += "Pro Smooth"
        return RidingScoreResult(clamped, label, badges)
    }

    fun weeklySummaryText(ctx: Context): String {
        val store = TelemetryStore.shared(ctx)
        val since = System.currentTimeMillis() - WEEK_MS
        val rides = runCatching { store.rides(200, since) }.getOrDefault(emptyList())
        if (rides.isEmpty()) return "No rides logged in the last 7 days yet."
        val totalKm = rides.sumOf { it.distanceM } / 1000.0
        val topKmh = rides.maxOfOrNull { it.peakKmh } ?: 0.0
        val avgScore = rides.map { scoreRide(it).score }.average().roundToInt()
        val savings = CostSavingsManager.summary(ctx, totalKm)
        return String.format(
            Locale.US,
            "Weekly report: %d rides, %.1f km total, top %.0f km/h, smooth score %d/100, estimated ₹%.0f saved vs petrol.",
            rides.size, totalKm, topKmh, avgScore, savings.totalSavedInr
        )
    }
}
