package dev.codesurgen.ruta

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.view.Gravity
import android.view.View
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors
import kotlin.math.abs

/** Summary counters computed from black-box CSV logs. */
data class DiagnosticsSummary(
    val totalEvents: Int = 0,
    val disconnectCount: Int = 0,
    val bumpCutoutCount: Int = 0,
    val potholeCount: Int = 0,
    val speedDropCount: Int = 0,
    val socJumpCount: Int = 0,
    val balanceGapWarning: Boolean = false,
    val tempWarning: Boolean = false,
    val maxBalanceGapPct: Double = 0.0,
    val maxTempC: Double = 0.0,
    val totalBytes: Long = 0L,
    val recentLines: List<String> = emptyList()
)

/**
 * M1 Black-Box Diagnostics Logger: rotating CSV files inside `filesDir/diagnostics/`
 * (capped at 10 MB total). Captures:
 *  - BLE disconnect/reconnect events with status/reason and last telemetry snapshot.
 *  - Sharp speed drops (>15 km/h within ~1.5 s while moving) and sudden pack % jumps (>5% drop or 0/null).
 *  - Sharp vertical accelerometer bumps/potholes (>2.2G delta) tagged with GPS & speed.
 * Strictly read-only with respect to BLE — never emits any commands to the scooter.
 */
object DiagnosticsLogger {
    private const val DIR_NAME = "diagnostics"
    private const val MAX_TOTAL_BYTES = 10L * 1024L * 1024L
    private const val MAX_FILE_BYTES = 2L * 1024L * 1024L
    private const val BUMP_CORRELATION_MS = 10_000L
    private const val CSV_HEADER =
        "timestamp,event_type,detail,speed_kmh,front_pct,rear_pct,range_km,temp_c,lat,lng,g_delta\n"

    private val io = Executors.newSingleThreadExecutor { r ->
        Thread(r, "RutaDiagCSV").apply { isDaemon = true }
    }
    private val timeFmt = SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", Locale.US)
    private val fileFmt = SimpleDateFormat("yyyyMMdd", Locale.US)

    @Volatile private var lastSpeedKmh = 0.0
    @Volatile private var lastSpeedAt = 0L
    @Volatile private var lastFrontPct: Double? = null
    @Volatile private var lastRearPct: Double? = null
    @Volatile private var lastBumpAt = 0L
    @Volatile private var lastPhase: LinkPhase = LinkPhase.IDLE

    private fun dir(context: Context): File = File(context.applicationContext.filesDir, DIR_NAME).apply { mkdirs() }

    private fun currentFile(context: Context): File {
        val d = dir(context)
        val day = synchronized(fileFmt) { fileFmt.format(Date()) }
        var idx = 0
        while (true) {
            val f = File(d, if (idx == 0) "diag-$day.csv" else "diag-$day-$idx.csv")
            if (!f.exists() || f.length() < MAX_FILE_BYTES) return f
            idx++
        }
    }

    private fun escapeCsv(s: String): String =
        "\"" + s.replace("\"", "\"\"").replace("\n", " ").replace("\r", " ") + "\""

    private fun formatNum(v: Double?, decimals: Int = 1): String =
        if (v == null || !v.isFinite()) "" else String.format(Locale.US, "%.${decimals}f", v)

    /** Appends one timestamped event row asynchronously and rotates logs above 10 MB total. */
    fun logEvent(
        context: Context,
        eventType: String,
        detail: String,
        snapshot: TelemetrySnapshot = AppTelemetryHub.current,
        gDelta: Double? = null
    ) {
        val app = context.applicationContext
        val now = System.currentTimeMillis()
        val ts = synchronized(timeFmt) { timeFmt.format(Date(now)) }
        val row = buildString {
            append(ts).append(',')
            append(eventType).append(',')
            append(escapeCsv(detail)).append(',')
            append(formatNum(snapshot.speedKmh)).append(',')
            append(formatNum(snapshot.frontSoc)).append(',')
            append(formatNum(snapshot.rearSoc)).append(',')
            append(formatNum(snapshot.rangeKm)).append(',')
            append(formatNum(snapshot.tempC)).append(',')
            append(formatNum(snapshot.lat, 6)).append(',')
            append(formatNum(snapshot.lng, 6)).append(',')
            append(formatNum(gDelta, 2)).append('\n')
        }
        io.execute {
            runCatching {
                val f = currentFile(app)
                if (!f.exists() || f.length() == 0L) f.writeText(CSV_HEADER)
                f.appendText(row)
                enforceLimit(dir(app))
            }
        }
    }

    /** Inspects incoming telemetry snapshots for link changes, speed drops, and pack % jumps. */
    fun observe(context: Context, snap: TelemetrySnapshot) {
        val now = snap.timestampMs.takeIf { it > 0 } ?: System.currentTimeMillis()

        // (a) BLE disconnect / reconnect
        if (snap.linkPhase != lastPhase) {
            if (lastPhase == LinkPhase.READY && snap.linkPhase != LinkPhase.READY) {
                val bumpNear = lastBumpAt > 0L && (now - lastBumpAt) <= BUMP_CORRELATION_MS
                val tag = if (bumpNear) "BLE_DISCONNECT_BUMP" else "BLE_DISCONNECT"
                logEvent(context, tag, if (bumpNear) "Disconnect within 10s of bump" else "Link dropped/ended", snap)
            } else if (lastPhase != LinkPhase.READY && snap.linkPhase == LinkPhase.READY) {
                logEvent(context, "BLE_RECONNECT", "Link ready (${snap.deviceName ?: "scooter"})", snap)
            }
            lastPhase = snap.linkPhase
        }

        // (b) Sharp speed drop (>15 km/h in ~1.5s while moving)
        if (!snap.demo && snap.hasSpeed) {
            val dt = now - lastSpeedAt
            if (lastSpeedAt > 0L && dt in 150L..2_200L && lastSpeedKmh > 18.0 && (lastSpeedKmh - snap.speedKmh) > 15.0) {
                val bumpNear = lastBumpAt > 0L && (now - lastBumpAt) <= BUMP_CORRELATION_MS
                logEvent(
                    context,
                    if (bumpNear) "CUTOUT_BUMP" else "SPEED_DROP",
                    "Dropped from ${formatNum(lastSpeedKmh)} to ${formatNum(snap.speedKmh)} km/h in ${dt}ms",
                    snap
                )
            }
            lastSpeedKmh = snap.speedKmh
            lastSpeedAt = now
        }

        // (b) Sudden pack % jump (>5% drop or unexpected 0)
        if (!snap.demo && snap.linkPhase == LinkPhase.READY) {
            val f = snap.frontSoc
            val r = snap.rearSoc
            val prevF = lastFrontPct
            val prevR = lastRearPct
            if (prevF != null && prevF > 8.0 && f != null && (prevF - f > 5.0 || f == 0.0)) {
                logEvent(context, "SOC_JUMP", "Front pack dropped ${formatNum(prevF)}% -> ${formatNum(f)}%", snap)
            }
            if (prevR != null && prevR > 8.0 && r != null && (prevR - r > 5.0 || r == 0.0)) {
                logEvent(context, "SOC_JUMP", "Rear pack dropped ${formatNum(prevR)}% -> ${formatNum(r)}%", snap)
            }
            if (f != null) lastFrontPct = f
            if (r != null) lastRearPct = r
        }
    }

    /** (c) Sharp vertical accelerometer bump/pothole (>2.2G delta). */
    fun logPothole(context: Context, gDelta: Double, snap: TelemetrySnapshot = AppTelemetryHub.current) {
        if (gDelta < 2.2) return
        val now = System.currentTimeMillis()
        if (now - lastBumpAt < 600L) return // debounce continuous vibration
        lastBumpAt = now
        logEvent(
            context,
            "POTHOLE",
            "Vertical spike ${formatNum(gDelta, 2)}G",
            snap,
            gDelta = gDelta
        )
    }

    /** Demo/indoor simulation helper for testing Safe Mode cutout reporting. */
    fun simulateCutout(context: Context) {
        val fake = AppTelemetryHub.current.copy(
            speedKmh = 46.0,
            frontSoc = 62.0,
            rearSoc = 51.0,
            rangeKm = 54.0,
            tempC = 43.2,
            lat = 12.9716,
            lng = 77.5946
        )
        logEvent(context, "POTHOLE", "Simulated bump spike", fake, gDelta = 2.85)
        logEvent(context, "CUTOUT_BUMP", "Simulated Safe Mode cutout (speed 46 -> 0 km/h)", fake.copy(speedKmh = 0.0), gDelta = 2.85)
    }

    private fun enforceLimit(d: File) {
        val files = d.listFiles { f -> f.isFile && f.name.endsWith(".csv") }?.sortedBy { it.lastModified() } ?: return
        var total = files.sumOf { it.length() }
        for (f in files) {
            if (total <= MAX_TOTAL_BYTES) break
            val len = f.length()
            if (f.delete()) total -= len
        }
    }

    /** Computes summary metrics and returns the latest log rows for UI display. */
    fun summary(context: Context): DiagnosticsSummary {
        val d = dir(context)
        val files = d.listFiles { f -> f.isFile && f.name.endsWith(".csv") }?.sortedBy { it.lastModified() }.orEmpty()
        var totalBytes = 0L
        var disconnects = 0
        var bumpCutouts = 0
        var potholes = 0
        var speedDrops = 0
        var socJumps = 0
        val recent = ArrayDeque<String>()

        for (f in files) {
            totalBytes += f.length()
            runCatching {
                f.forEachLine { line ->
                    if (line.startsWith("timestamp,") || line.isBlank()) return@forEachLine
                    when {
                        line.contains(",BLE_DISCONNECT_BUMP,") || line.contains(",CUTOUT_BUMP,") -> {
                            bumpCutouts++
                            if (line.contains(",BLE_DISCONNECT_BUMP,")) disconnects++
                        }
                        line.contains(",BLE_DISCONNECT,") -> disconnects++
                        line.contains(",POTHOLE,") -> potholes++
                        line.contains(",SPEED_DROP,") -> speedDrops++
                        line.contains(",SOC_JUMP,") -> socJumps++
                    }
                    recent.addLast(line)
                    if (recent.size > 40) recent.removeFirst()
                }
            }
        }
        val snap = AppTelemetryHub.current
        val gap = snap.balanceGapPct ?: 0.0
        val maxTemp = listOfNotNull(snap.tempC, snap.frontTempC, snap.rearTempC).maxOrNull() ?: 0.0
        val total = disconnects + potholes + speedDrops + socJumps + bumpCutouts
        return DiagnosticsSummary(
            totalEvents = total,
            disconnectCount = disconnects,
            bumpCutoutCount = bumpCutouts,
            potholeCount = potholes,
            speedDropCount = speedDrops,
            socJumpCount = socJumps,
            balanceGapWarning = gap > 8.0,
            tempWarning = maxTemp >= 42.0,
            maxBalanceGapPct = gap,
            maxTempC = maxTemp,
            totalBytes = totalBytes,
            recentLines = recent.toList().reversed()
        )
    }

    /** Combines all CSV logs into one export file inside filesDir/diagnostics/ and shares it via FileProvider. */
    fun exportCsvShare(host: Host) {
        val ctx = host.context
        io.execute {
            val outFile = runCatching {
                val d = dir(ctx)
                val export = File(d, "ruta-diagnostics-export.csv")
                export.writeText(CSV_HEADER)
                d.listFiles { f -> f.isFile && f.name.endsWith(".csv") && f.name != export.name }
                    ?.sortedBy { it.name }
                    ?.forEach { src ->
                        src.forEachLine { line ->
                            if (!line.startsWith("timestamp,") && line.isNotBlank()) export.appendText(line + "\n")
                        }
                    }
                export
            }.getOrNull()
            Ui.post {
                if (outFile == null || !outFile.exists()) {
                    host.showSnackbar("No diagnostics logs to export")
                    return@post
                }
                val uri = runCatching { RutaFileProvider.uriFor(ctx, outFile) }.getOrNull()
                if (uri == null) {
                    host.showSnackbar("Could not prepare CSV share URI")
                    return@post
                }
                val intent = Intent(Intent.ACTION_SEND)
                    .setType("text/csv")
                    .putExtra(Intent.EXTRA_SUBJECT, "Ruta Safe Mode & Connection Log")
                    .putExtra(Intent.EXTRA_STREAM, uri)
                    .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                try {
                    host.activity.startActivity(Intent.createChooser(intent, "Export Diagnostics CSV"))
                } catch (_: ActivityNotFoundException) {
                    host.showSnackbar("No app available to share CSV")
                }
            }
        }
    }

    fun clearLogs(context: Context) {
        val app = context.applicationContext
        io.execute {
            dir(app).listFiles()?.forEach { it.delete() }
        }
    }

    /** Opens the "Safe Mode & Connection Log" modal sheet. */
    fun showSheet(host: Host) {
        val ctx = host.context
        val stats = summary(ctx)
        val root = ctx.column().apply {
            setPadding(ctx.dp(Spacing.L), ctx.dp(Spacing.S), ctx.dp(Spacing.L), ctx.dp(Spacing.L))
        }
        val group = ListGroup(ctx)
        group.addView(ListItem(ctx, "BLE disconnects", "${stats.disconnectCount} logged", "bluetooth_disabled"))
        group.addView(ListItem(ctx, "Bump-correlated cutouts", "${stats.bumpCutoutCount} events", "warning"))
        group.addView(ListItem(ctx, "Pothole spikes (>2.2G)", "${stats.potholeCount} hits", "trending_up"))
        group.addView(ListItem(ctx, "Speed drops / SOC jumps", "${stats.speedDropCount} / ${stats.socJumpCount}", "speed"))
        val gapStatus = if (stats.balanceGapWarning) "WARNING: ${String.format(Locale.US, "%.1f", stats.maxBalanceGapPct)}% (>8%)" else "${String.format(Locale.US, "%.1f", stats.maxBalanceGapPct)}% gap (OK)"
        group.addView(ListItem(ctx, "Front vs rear balance", gapStatus, "battery_alert"))
        val tempStatus = if (stats.tempWarning) "WARNING: ${String.format(Locale.US, "%.1f", stats.maxTempC)} °C" else "${String.format(Locale.US, "%.1f", stats.maxTempC)} °C (OK)"
        group.addView(ListItem(ctx, "Pack temperature", tempStatus, "device_thermostat"))
        val mb = String.format(Locale.US, "%.2f MB / 10 MB", stats.totalBytes / (1024.0 * 1024.0))
        group.addView(ListItem(ctx, "Black-box storage", mb, "memory"))
        root.addView(group)

        val btnRow = ctx.row().apply { gravity = Gravity.CENTER }
        var sheetRef: BottomSheet? = null
        btnRow.addView(ctx.filledButton("Export CSV", "share") { exportCsvShare(host) }, ctx.weighted())
        btnRow.addView(ctx.tonalButton("Clear Logs", "delete") {
            clearLogs(ctx)
            sheetRef?.dismiss()
            host.showSnackbar("Diagnostics logs cleared")
        }, ctx.weighted(start = Spacing.S))
        root.addView(btnRow, ctx.params(Spacing.M))

        val logTitle = ctx.textView("Recent events (${stats.recentLines.size})", Typography.titleSmall, Theme.onSurfaceVariant)
        root.addView(logTitle, ctx.params(Spacing.M))

        val logText = TextView(ctx).apply {
            text = if (stats.recentLines.isEmpty()) "No black-box events recorded yet."
            else stats.recentLines.take(25).joinToString("\n")
            textSize = 11f
            setTextColor(Theme.onSurfaceVariant)
            setPadding(ctx.dp(Spacing.S), ctx.dp(Spacing.S), ctx.dp(Spacing.S), ctx.dp(Spacing.S))
        }
        val logScroll = ScrollView(ctx).apply {
            addView(logText)
            setBackgroundColor(Theme.surfaceContainerLow)
        }
        root.addView(logScroll, LinearLayout.LayoutParams(MATCH, ctx.dp(180)).apply { topMargin = ctx.dp(Spacing.XS) })

        sheetRef = host.showSheet(root, "Safe Mode & Connection Log")
    }
}
