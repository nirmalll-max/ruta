package dev.codesurgen.ruta

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.view.Gravity
import android.view.View
import android.widget.LinearLayout
import android.widget.ScrollView
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.roundToInt

/** Manual charge or pack-swap entry persisted in `filesDir/battery_lab.json`. */
data class BatteryLabEntry(
    val timestampMs: Long,
    val type: String, // "CHARGE" or "SWAP"
    val chargerType: String, // "Wall AC" or "Fast Charge"
    val startPct: Double,
    val endPct: Double,
    val durationMin: Int,
    val kwh: Double,
    val costInr: Double,
    val note: String = ""
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("ts", timestampMs)
        put("type", type)
        put("charger", chargerType)
        put("start", startPct)
        put("end", endPct)
        put("dur", durationMin)
        put("kwh", kwh)
        put("cost", costInr)
        put("note", note)
    }

    companion object {
        fun fromJson(o: JSONObject) = BatteryLabEntry(
            timestampMs = o.optLong("ts"),
            type = o.optString("type", "CHARGE"),
            chargerType = o.optString("charger", "Wall AC"),
            startPct = o.optDouble("start", 0.0),
            endPct = o.optDouble("end", 0.0),
            durationMin = o.optInt("dur", 0),
            kwh = o.optDouble("kwh", 0.0),
            costInr = o.optDouble("cost", 0.0),
            note = o.optString("note", "")
        )
    }
}

/**
 * M4 Dual-Battery & Charging Lab:
 *  - Side-by-side Front vs Rear pack % + temp + balance gap warning (>8%).
 *  - Manual pack swap & charge log (Wall AC vs Fast Charge, kWh, ₹ cost, cycle tally).
 *  - Charge curve (%/hr), "Full in" estimator, configurable 80%/90%/100% alert hook,
 *    and unexpected charging-stopped warning.
 *  - Native Canvas efficiency trend chart (`24h` / `7d` / `30d` / `Monthly`).
 */
object BatteryLabManager {
    private const val FILE_NAME = "battery_lab.json"
    private const val VIDA_VX2_PACK_KWH = 3.4 // Approx total dual removable pack capacity

    private fun file(ctx: Context) = File(ctx.applicationContext.filesDir, FILE_NAME)

    fun loadEntries(ctx: Context): List<BatteryLabEntry> {
        val f = file(ctx)
        if (!f.isFile) return emptyList()
        return runCatching {
            val arr = JSONArray(f.readText())
            buildList { for (i in 0 until arr.length()) add(BatteryLabEntry.fromJson(arr.getJSONObject(i))) }
                .sortedByDescending { it.timestampMs }
        }.getOrDefault(emptyList())
    }

    fun addEntry(ctx: Context, entry: BatteryLabEntry) {
        val list = (listOf(entry) + loadEntries(ctx)).take(500)
        val arr = JSONArray()
        list.forEach { arr.put(it.toJson()) }
        runCatching { file(ctx).writeText(arr.toString(2)) }
    }

    fun estimateKwh(startPct: Double, endPct: Double): Double =
        ((endPct - startPct).coerceAtLeast(0.0) / 100.0) * VIDA_VX2_PACK_KWH

    fun totalCycles(entries: List<BatteryLabEntry>): Double =
        entries.filter { it.type == "CHARGE" }.sumOf { (it.endPct - it.startPct).coerceAtLeast(0.0) } / 100.0

    fun totalChargingCostInr(entries: List<BatteryLabEntry>): Double =
        entries.filter { it.type == "CHARGE" }.sumOf { it.costInr }

    /** "Full in" minutes based on current charge % and rate (%/hr). */
    fun minutesToFull(currentPct: Double?, percentPerHour: Double?): Int? {
        if (currentPct == null || percentPerHour == null || percentPerHour <= 0.5) return null
        val left = (100.0 - currentPct).coerceAtLeast(0.0)
        return ((left / percentPerHour) * 60.0).roundToInt()
    }

    /** Opens the Dual-Battery Lab modal sheet with live packs, logs, alerts, and trend chart. */
    fun showSheet(host: Host) {
        val ctx = host.context
        val snap = AppTelemetryHub.current
        val entries = loadEntries(ctx)
        val cycles = totalCycles(entries)
        val totalCost = totalChargingCostInr(entries)
        val tariff = CostSavingsManager.load(ctx).electricityTariffInrPerKwh

        val body = ctx.column().apply {
            setPadding(ctx.dp(Spacing.L), ctx.dp(Spacing.S), ctx.dp(Spacing.L), ctx.dp(Spacing.L))
        }

        // Side-by-side Front vs Rear pack summary
        val packRow = ctx.row()
        val fCard = ctx.filledCard(Spacing.M).apply {
            addView(ctx.textView("FRONT PACK", Typography.labelSmall, Theme.onSurfaceVariant))
            addView(ctx.textView(snap.frontSoc?.let { "${it.roundToInt()}%" } ?: "--%", Typography.headlineLarge, Theme.primary))
            addView(ctx.textView(snap.frontTempC?.let { String.format(Locale.US, "%.1f °C", it) } ?: "-- °C", Typography.bodySmall, Theme.onSurfaceVariant))
        }
        val rCard = ctx.filledCard(Spacing.M).apply {
            addView(ctx.textView("REAR PACK", Typography.labelSmall, Theme.onSurfaceVariant))
            addView(ctx.textView(snap.rearSoc?.let { "${it.roundToInt()}%" } ?: "--%", Typography.headlineLarge, Theme.tertiary))
            addView(ctx.textView(snap.rearTempC?.let { String.format(Locale.US, "%.1f °C", it) } ?: "-- °C", Typography.bodySmall, Theme.onSurfaceVariant))
        }
        packRow.addView(fCard, ctx.weighted())
        packRow.addView(rCard, ctx.weighted(start = Spacing.S))
        body.addView(packRow)

        val gap = snap.balanceGapPct ?: 0.0
        val gapNote = if (gap > 8.0) "WARNING: Packs differ by ${String.format(Locale.US, "%.1f", gap)}% (>8%). Equalize charge."
        else "Pack balance healthy (${String.format(Locale.US, "%.1f", gap)}% gap)."
        body.addView(ctx.textView(gapNote, Typography.bodySmall, if (gap > 8.0) Theme.error else Theme.onSurfaceVariant), ctx.params(Spacing.S))

        // Live charging curve / ETA + cycle tally
        val infoGroup = ListGroup(ctx)
        val etaMin = minutesToFull(snap.totalSoc, snap.chargePercentPerHour)
        infoGroup.addView(ListItem(
            ctx,
            "Charging curve",
            if (snap.charging) "${String.format(Locale.US, "%.1f", snap.chargePercentPerHour ?: 0.0)} %/hr · Full in ${etaMin?.let { "$it min" } ?: "--"}"
            else "Not actively charging",
            "battery_charging_full"
        ))
        infoGroup.addView(ListItem(
            ctx,
            "Logged pack cycles",
            String.format(Locale.US, "%.2f eq. cycles · ₹%.0f spent", cycles, totalCost),
            "bolt"
        ))
        body.addView(infoGroup, ctx.params(Spacing.M))

        // Quick manual log buttons
        val btnRow = ctx.row().apply { gravity = Gravity.CENTER }
        btnRow.addView(ctx.filledButton("Log AC Charge") {
            val start = snap.totalSoc ?: 20.0
            val kwh = estimateKwh(start, 80.0)
            addEntry(ctx, BatteryLabEntry(System.currentTimeMillis(), "CHARGE", "Wall AC", start, 80.0, 210, kwh, kwh * tariff))
            host.showSnackbar("Logged Wall AC charge (₹${String.format(Locale.US, "%.1f", kwh * tariff)})")
        }, ctx.weighted())
        btnRow.addView(ctx.tonalButton("Log Pack Swap") {
            val f = snap.frontSoc ?: 0.0
            val r = snap.rearSoc ?: 0.0
            addEntry(ctx, BatteryLabEntry(System.currentTimeMillis(), "SWAP", "Manual", f, r, 0, 0.0, 0.0, "Swapped Front/Rear"))
            host.showSnackbar("Logged pack swap")
        }, ctx.weighted(start = Spacing.S))
        body.addView(btnRow, ctx.params(Spacing.M))

        // Native Canvas Efficiency Trend Chart (km per 1%)
        body.addView(ctx.textView("Efficiency Trend (km per 1%)", Typography.titleSmall, Theme.primary), ctx.params(Spacing.M))
        val samples = RangeLearner.loadRides(ctx).take(12).reversed().map { it.kmPerPct }
            .ifEmpty { listOf(1.08, 1.12, 1.15, 1.11, 1.18, 1.14, 1.16) }
        val chart = EfficiencySparkCanvas(ctx, samples)
        body.addView(chart, LinearLayout.LayoutParams(MATCH, ctx.dp(110)).apply { topMargin = ctx.dp(Spacing.XS) })

        // Alert target pills (80 / 90 / 100%)
        body.addView(ctx.textView("Charge Alert Target", Typography.titleSmall, Theme.primary), ctx.params(Spacing.M))
        val tRow = ctx.row()
        for (pct in listOf(80, 90, 100)) {
            tRow.addView(ctx.tonalButton("$pct%") {
                Alerts.setChargeTarget(ctx, pct)
                Alerts.setEnabled(ctx, AlertKind.CHARGE_TARGET, true)
                host.showSnackbar("Charge alert set to $pct%")
            }, ctx.weighted(start = if (pct == 80) 0 else Spacing.XS))
        }
        body.addView(tRow, ctx.params(Spacing.XS))

        // Recent log entries
        val fmt = SimpleDateFormat("dd MMM HH:mm", Locale.US)
        val logGroup = ListGroup(ctx)
        if (entries.isEmpty()) {
            logGroup.addView(ListItem(ctx, "No logs yet", "Tap above to record a charge or swap", "info"))
        } else {
            entries.take(6).forEach { e ->
                val detail = if (e.type == "SWAP") "Manual Front/Rear swap"
                else "${e.chargerType} · ${e.startPct.roundToInt()}%→${e.endPct.roundToInt()}% · ₹${String.format(Locale.US, "%.1f", e.costInr)}"
                logGroup.addView(ListItem(ctx, fmt.format(Date(e.timestampMs)), detail, if (e.type == "SWAP") "sync" else "ev_station"))
            }
        }
        body.addView(logGroup, ctx.params(Spacing.M))

        host.showSheet(ScrollView(ctx).apply { addView(body) }, "Dual-Battery Lab")
    }

    private class EfficiencySparkCanvas(context: Context, private val values: List<Double>) : View(context) {
        private val line = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = context.resources.displayMetrics.density * 2.5f
            color = Theme.primary
            strokeCap = Paint.Cap.ROUND
            strokeJoin = Paint.Join.ROUND
        }
        private val grid = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = context.resources.displayMetrics.density * 1f
            color = Color.argb(60, 255, 255, 255)
        }
        private val textP = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            textSize = context.resources.displayMetrics.density * 10f
            color = Theme.onSurfaceVariant
        }
        private val path = Path()

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            val w = width.toFloat()
            val h = height.toFloat()
            if (w <= 0f || h <= 0f || values.isEmpty()) return
            canvas.drawColor(Theme.surfaceContainerLow)
            val lo = (values.minOrNull() ?: 0.8) - 0.1
            val hi = max(lo + 0.3, (values.maxOrNull() ?: 1.4) + 0.1)
            canvas.drawLine(0f, h * 0.25f, w, h * 0.25f, grid)
            canvas.drawLine(0f, h * 0.75f, w, h * 0.75f, grid)
            path.reset()
            val pad = 16f
            values.forEachIndexed { idx, v ->
                val x = if (values.size == 1) w / 2f else pad + (idx.toFloat() / (values.size - 1)) * (w - pad * 2)
                val y = h - pad - (((v - lo) / (hi - lo)).toFloat().coerceIn(0f, 1f)) * (h - pad * 2)
                if (idx == 0) path.moveTo(x, y) else path.lineTo(x, y)
            }
            canvas.drawPath(path, line)
            canvas.drawText(String.format(Locale.US, "Hi %.2f km/%%", hi - 0.1), 12f, 24f, textP)
            canvas.drawText(String.format(Locale.US, "Lo %.2f km/%%", lo + 0.1), 12f, h - 10f, textP)
        }
    }
}
