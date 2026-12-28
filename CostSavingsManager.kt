package dev.codesurgen.ruta

import android.content.Context
import java.util.Locale

data class CostConfig(
    val electricityTariffInrPerKwh: Double = 8.0,
    val petrolPriceInrPerLitre: Double = 104.0,
    val petrolScooterKmPerLitre: Double = 45.0,
    val kwhPerFullCharge: Double = 3.4
)

data class SavingsSummary(
    val evInrPerKm: Double,
    val petrolInrPerKm: Double,
    val totalEvSpentInr: Double,
    val equivalentPetrolInr: Double,
    val totalSavedInr: Double
)

/**
 * M4 Running Cost & Petrol Savings Vault.
 * Configurable ₹/kWh, ₹/L petrol price, and comparison petrol scooter mileage (km/L).
 */
object CostSavingsManager {
    private const val PREFS = "cost_savings"

    fun load(ctx: Context): CostConfig {
        val p = ctx.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        return CostConfig(
            electricityTariffInrPerKwh = p.getFloat("elec_inr", 8.0f).toDouble(),
            petrolPriceInrPerLitre = p.getFloat("petrol_inr", 104.0f).toDouble(),
            petrolScooterKmPerLitre = p.getFloat("petrol_kmpl", 45.0f).toDouble(),
            kwhPerFullCharge = p.getFloat("pack_kwh", 3.4f).toDouble()
        )
    }

    fun save(ctx: Context, cfg: CostConfig) {
        ctx.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putFloat("elec_inr", cfg.electricityTariffInrPerKwh.toFloat())
            .putFloat("petrol_inr", cfg.petrolPriceInrPerLitre.toFloat())
            .putFloat("petrol_kmpl", cfg.petrolScooterKmPerLitre.toFloat())
            .putFloat("pack_kwh", cfg.kwhPerFullCharge.toFloat())
            .apply()
    }

    fun summary(ctx: Context, totalDistanceKm: Double, kmPerPct: Double = RangeModel.DEFAULT_KM_PER_PERCENT): SavingsSummary {
        val c = load(ctx)
        val fullRangeKm = (kmPerPct.coerceAtLeast(0.4) * 100.0)
        val evCostPerKm = (c.kwhPerFullCharge * c.electricityTariffInrPerKwh) / fullRangeKm
        val petrolCostPerKm = c.petrolPriceInrPerLitre / c.petrolScooterKmPerLitre.coerceAtLeast(5.0)
        val evTotal = totalDistanceKm * evCostPerKm
        val petrolTotal = totalDistanceKm * petrolCostPerKm
        return SavingsSummary(
            evInrPerKm = evCostPerKm,
            petrolInrPerKm = petrolCostPerKm,
            totalEvSpentInr = evTotal,
            equivalentPetrolInr = petrolTotal,
            totalSavedInr = (petrolTotal - evTotal).coerceAtLeast(0.0)
        )
    }

    fun tripSplitText(ctx: Context, distanceKm: Double, riders: Int = 2): String {
        val s = summary(ctx, distanceKm)
        val each = s.totalEvSpentInr / riders.coerceAtLeast(1)
        return String.format(Locale.US, "Trip ₹%.2f total (₹%.2f each for %d riders)", s.totalEvSpentInr, each, riders)
    }
}
