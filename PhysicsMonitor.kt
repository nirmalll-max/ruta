package dev.codesurgen.ruta

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.location.Location
import android.os.SystemClock
import android.view.View
import java.util.Locale
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.sqrt

/**
 * M6 Performance & Physics Telemetry:
 *  - 0–40 & 0–60 km/h sprint timers (auto-arms at 0 km/h, saves best runs locally).
 *  - Live lean-angle gauge & peak memory with handlebar-mount zero calibration.
 *  - G-force / braking smoothness traction circle view (`TractionCircleView`).
 *  - Pothole detector (>2.2G vertical spike cross-linked to [DiagnosticsLogger]).
 *  - Slope / grade % meter from smoothed GPS altitude deltas.
 *  - Efficiency heatmap polyline color helper (green / amber / red).
 */
object PhysicsMonitor : SensorEventListener {
    private const val PREFS = "physics_monitor"
    private const val GRAVITY = 9.80665f

    private var appCtx: Context? = null
    private var sensorManager: SensorManager? = null
    private var running = false

    @Volatile var leanDeg: Float = 0f; private set
    @Volatile var peakLeanDeg: Float = 0f; private set
    @Volatile var leanZeroOffsetDeg: Float = 0f; private set
    @Volatile var gx: Float = 0f; private set
    @Volatile var gy: Float = 0f; private set
    @Volatile var gz: Float = 0f; private set
    @Volatile var slopePct: Float = 0f; private set

    // Sprint timer
    private var sprintArmed = false
    private var sprintStartMs = 0L
    @Volatile var lastSprint040S: Double? = null; private set
    @Volatile var lastSprint060S: Double? = null; private set
    @Volatile var bestSprint040S: Double? = null; private set
    @Volatile var bestSprint060S: Double? = null; private set

    // Altitude slope smoothing
    private var lastAltM: Double? = null
    private var lastLat: Double? = null
    private var lastLng: Double? = null

    fun start(ctx: Context) {
        if (running) return
        val app = ctx.applicationContext
        appCtx = app
        val p = app.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        leanZeroOffsetDeg = p.getFloat("lean_zero", 0f)
        bestSprint040S = p.getFloat("best_040", -1f).takeIf { it > 0f }?.toDouble()
        bestSprint060S = p.getFloat("best_060", -1f).takeIf { it > 0f }?.toDouble()

        val mgr = app.getSystemService(SensorManager::class.java) ?: return
        sensorManager = mgr
        mgr.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)?.let {
            mgr.registerListener(this, it, SensorManager.SENSOR_DELAY_GAME)
        }
        running = true
    }

    fun stop() {
        if (!running) return
        runCatching { sensorManager?.unregisterListener(this) }
        running = false
    }

    fun calibrateLeanZero() {
        leanZeroOffsetDeg += leanDeg
        peakLeanDeg = 0f
        appCtx?.getSharedPreferences(PREFS, Context.MODE_PRIVATE)?.edit()
            ?.putFloat("lean_zero", leanZeroOffsetDeg)?.apply()
    }

    fun resetPeakLean() {
        peakLeanDeg = 0f
    }

    /** Updates sprint timers & smoothed GPS slope % from live/demo speed & altitude. */
    fun updateFromTelemetry(speedKmh: Double, lat: Double?, lng: Double?, altitudeM: Double?) {
        val now = SystemClock.elapsedRealtime()
        if (speedKmh < 1.2) {
            sprintArmed = true
            sprintStartMs = 0L
        } else if (sprintArmed) {
            if (sprintStartMs == 0L && speedKmh >= 2.5) {
                sprintStartMs = now
                lastSprint040S = null
                lastSprint060S = null
            } else if (sprintStartMs > 0L) {
                val elapsedS = (now - sprintStartMs) / 1000.0
                if (speedKmh >= 40.0 && lastSprint040S == null && elapsedS in 1.2..20.0) {
                    lastSprint040S = elapsedS
                    if (bestSprint040S == null || elapsedS < bestSprint040S!!) {
                        bestSprint040S = elapsedS
                        appCtx?.getSharedPreferences(PREFS, Context.MODE_PRIVATE)?.edit()
                            ?.putFloat("best_040", elapsedS.toFloat())?.apply()
                    }
                }
                if (speedKmh >= 60.0 && lastSprint060S == null && elapsedS in 2.5..30.0) {
                    lastSprint060S = elapsedS
                    sprintArmed = false
                    if (bestSprint060S == null || elapsedS < bestSprint060S!!) {
                        bestSprint060S = elapsedS
                        appCtx?.getSharedPreferences(PREFS, Context.MODE_PRIVATE)?.edit()
                            ?.putFloat("best_060", elapsedS.toFloat())?.apply()
                    }
                }
            }
        }

        if (lat != null && lng != null && altitudeM != null) {
            val prevAlt = lastAltM
            val prevLat = lastLat
            val prevLng = lastLng
            if (prevAlt != null && prevLat != null && prevLng != null) {
                val d = FloatArray(1)
                Location.distanceBetween(prevLat, prevLng, lat, lng, d)
                if (d[0] >= 12f) {
                    val rawGrade = (((altitudeM - prevAlt) / d[0]) * 100.0).toFloat().coerceIn(-25f, 25f)
                    slopePct = slopePct * 0.72f + rawGrade * 0.28f
                    lastAltM = altitudeM
                    lastLat = lat
                    lastLng = lng
                }
            } else {
                lastAltM = altitudeM
                lastLat = lat
                lastLng = lng
            }
        }
        AppTelemetryHub.updatePhysics(leanDeg, gx, gy, gz, slopePct)
    }

    override fun onSensorChanged(event: SensorEvent) {
        if (event.sensor.type != Sensor.TYPE_ACCELEROMETER) return
        val ax = event.values[0]
        val ay = event.values[1]
        val az = event.values[2]
        gx = ax / GRAVITY
        gy = ay / GRAVITY
        gz = az / GRAVITY

        val rawLean = Math.toDegrees(atan2(ax.toDouble(), ay.toDouble())).toFloat()
        leanDeg = (rawLean - leanZeroOffsetDeg).coerceIn(-65f, 65f)
        if (abs(leanDeg) > abs(peakLeanDeg)) peakLeanDeg = leanDeg

        val totalG = sqrt((gx * gx + gy * gy + gz * gz).toDouble())
        val deltaG = abs(totalG - 1.0)
        val ctx = appCtx ?: return
        if (deltaG >= 2.2) {
            DiagnosticsLogger.logPothole(ctx, deltaG, AppTelemetryHub.current)
        }
        if (deltaG >= 4.2 && AppTelemetryHub.current.speedKmh > 12.0) {
            SafetyManager.onHighImpactDetected(ctx, deltaG)
        }
        if (SafetyManager.antiTamperArmed && deltaG >= 0.35) {
            SafetyManager.onTamperMotion(ctx, deltaG)
        }
        AppTelemetryHub.updatePhysics(leanDeg, gx, gy, gz, slopePct)
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {}

    /** Returns green/amber/red ARGB color for route efficiency heatmap segments. */
    fun heatmapColorForSpeed(speedKmh: Double): Int = when {
        speedKmh <= 42.0 -> 0xFF4CAF50.toInt() // Eco green
        speedKmh <= 65.0 -> 0xFFFFB300.toInt() // Moderate amber
        else -> 0xFFFF3D3D.toInt() // High draw red
    }

    fun formatBestSprints(): String {
        val s40 = bestSprint040S?.let { String.format(Locale.US, "0-40: %.2fs", it) } ?: "0-40: --"
        val s60 = bestSprint060S?.let { String.format(Locale.US, "0-60: %.2fs", it) } ?: "0-60: --"
        return "$s40 · $s60"
    }
}

/** Smooth native Canvas G-force & braking traction circle indicator. */
class TractionCircleView(context: Context) : View(context) {
    private val density = resources.displayMetrics.density
    private val ring = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = density * 1.5f
        color = Color.argb(95, 255, 255, 255)
    }
    private val dot = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = 0xFF29E8D9.toInt()
    }

    var gLat: Float = 0f
    var gLon: Float = 0f

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val cx = width / 2f
        val cy = height / 2f
        val r = (minOf(width, height) / 2f) - density * 6f
        if (r <= 0f) return
        canvas.drawCircle(cx, cy, r, ring)
        canvas.drawCircle(cx, cy, r * 0.5f, ring)
        canvas.drawLine(cx - r, cy, cx + r, cy, ring)
        canvas.drawLine(cx, cy - r, cx, cy + r, ring)
        val px = cx + (gLat.coerceIn(-1.5f, 1.5f) / 1.5f) * r
        val py = cy + (gLon.coerceIn(-1.5f, 1.5f) / 1.5f) * r
        dot.color = if (kotlin.math.sqrt(gLat * gLat + gLon * gLon) > 0.9f) 0xFFFF3D3D.toInt() else 0xFF29E8D9.toInt()
        canvas.drawCircle(px, py, density * 5.5f, dot)
    }
}
