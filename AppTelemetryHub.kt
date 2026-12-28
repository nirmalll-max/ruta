package dev.codesurgen.ruta

import android.os.SystemClock

/**
 * Unified read-only telemetry snapshot shared across the custom cluster view, black-box logger,
 * range engine, geofence engine, voice assistant, EV sound synth, and home-screen widget.
 * Never holds raw BLE sockets or write commands — both live and Demo feeds publish here.
 */
data class TelemetrySnapshot(
    val timestampMs: Long = 0L,
    val demo: Boolean = false,
    val linkPhase: LinkPhase = LinkPhase.IDLE,
    val linkLive: Boolean = false,
    val deviceName: String? = null,
    val speedKmh: Double = 0.0,
    val hasSpeed: Boolean = false,
    val frontSoc: Double? = null,
    val rearSoc: Double? = null,
    val totalSoc: Double? = null,
    val rangeKm: Double? = null,
    val rangeEstimated: Boolean = true,
    val tempC: Double? = null,
    val frontTempC: Double? = null,
    val rearTempC: Double? = null,
    val healthPct: Double? = null,
    val odometerKm: Double? = null,
    val driveState: DriveState = DriveState.UNKNOWN,
    val riding: Boolean = false,
    val charging: Boolean = false,
    val chargePercentPerHour: Double? = null,
    val chargeStartSoc: Double? = null,
    val rideModeName: String = "Ride",
    val ignitionOn: Boolean? = null,
    val lat: Double? = null,
    val lng: Double? = null,
    val altitudeM: Double? = null,
    val accuracyM: Float? = null,
    val efficiencyKmPerPct: Double = RangeModel.DEFAULT_KM_PER_PERCENT,
    val leanAngleDeg: Float = 0f,
    val gForceX: Float = 0f,
    val gForceY: Float = 0f,
    val gForceZ: Float = 0f,
    val slopePct: Float = 0f,
    val parkedTimeMs: Long = 0L,
    val parkedPlace: String? = null,
    val isStale: Boolean = true
) {
    /** Gap between front and rear pack charge (percent), null when either pack is unavailable. */
    val balanceGapPct: Double?
        get() = if (frontSoc != null && rearSoc != null) kotlin.math.abs(frontSoc - rearSoc) else null

    /** Plain status text shared by widget, voice summary, and mode-reactive cluster rules. */
    val statusLabel: String
        get() = when {
            charging -> "Charging"
            riding || speedKmh > 2.5 -> "Riding"
            linkPhase == LinkPhase.READY && driveState == DriveState.STANDBY -> "Standby"
            else -> "Parked"
        }

    /** Mode-reactive skin bucket. */
    val clusterContextMode: ClusterContextMode
        get() = when {
            totalSoc != null && totalSoc < 20.0 -> ClusterContextMode.LOW_BATTERY
            charging -> ClusterContextMode.CHARGING
            riding || speedKmh > 2.5 -> ClusterContextMode.RIDING
            linkPhase == LinkPhase.IDLE && !isStale && totalSoc != null -> ClusterContextMode.PARKED
            linkPhase == LinkPhase.IDLE -> ClusterContextMode.STANDBY
            else -> ClusterContextMode.PARKED
        }
}

/** Reactive scene states supported by the custom cluster theme engine. */
enum class ClusterContextMode(val label: String) {
    PARKED("Parked"),
    RIDING("Riding"),
    CHARGING("Charging"),
    LOW_BATTERY("Low Battery"),
    STANDBY("Standby / Error")
}

/**
 * Process-wide telemetry hub. Any producer (MainActivity, Demo, PhysicsMonitor) updates fields
 * cleanly without duplicating BLE listeners. Subscribers receive updates on the main thread
 * throttled naturally to avoid wasted redraws.
 */
object AppTelemetryHub {
    private val listeners = linkedSetOf<(TelemetrySnapshot) -> Unit>()
    @Volatile var current: TelemetrySnapshot = TelemetrySnapshot()
        private set

    @Volatile private var lastNotifyElapsed = 0L
    @Volatile var demoSweepOverride: Boolean = false
    @Volatile var demoManualSpeedKmh: Double? = null
    @Volatile var demoManualCharging: Boolean = false
    @Volatile var demoManualRideMode: String? = null
    @Volatile var manualRideMode: String = "Ride"

    fun addListener(listener: (TelemetrySnapshot) -> Unit) {
        Ui.run { listeners += listener }
    }

    fun removeListener(listener: (TelemetrySnapshot) -> Unit) {
        Ui.run { listeners -= listener }
    }

    fun publish(snapshot: TelemetrySnapshot, force: Boolean = false) {
        val prev = current
        current = snapshot
        val now = SystemClock.elapsedRealtime()
        if (!force && now - lastNotifyElapsed < 80L && prev.linkPhase == snapshot.linkPhase &&
            prev.charging == snapshot.charging && prev.riding == snapshot.riding
        ) return
        lastNotifyElapsed = now
        Ui.post {
            val snap = current
            listeners.toList().forEach { it(snap) }
        }
    }

    /** Updates sensor/physics fields in-place without overwriting core BLE readings. */
    fun updatePhysics(leanDeg: Float, gx: Float, gy: Float, gz: Float, slopePct: Float) {
        current = current.copy(
            leanAngleDeg = leanDeg,
            gForceX = gx,
            gForceY = gy,
            gForceZ = gz,
            slopePct = slopePct
        )
    }

    /** Updates latest GPS coordinates/altitude for diagnostics, weather, chargers, and geofencing. */
    fun updateLocation(lat: Double, lng: Double, altitudeM: Double?, accuracyM: Float?) {
        current = current.copy(
            lat = lat,
            lng = lng,
            altitudeM = altitudeM ?: current.altitudeM,
            accuracyM = accuracyM ?: current.accuracyM
        )
    }
}
