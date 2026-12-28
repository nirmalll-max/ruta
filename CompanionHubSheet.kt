package dev.codesurgen.ruta

import android.app.AlertDialog
import android.content.Context
import android.text.InputType
import android.view.Gravity
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import java.util.Locale
import kotlin.math.roundToInt

/**
 * Unified one-tap launcher sheet exposing ALL M1–M8 modules + indoor Demo Suite controls,
 * keeping `MainActivity.kt` and existing tab screens crisp and uncluttered.
 */
object CompanionHubSheet {
    fun show(host: Host) {
        val ctx = host.context
        val snap = AppTelemetryHub.current
        val body = ctx.column().apply {
            setPadding(ctx.dp(Spacing.L), ctx.dp(Spacing.S), ctx.dp(Spacing.L), ctx.dp(Spacing.L))
        }

        // Quick Cinematic Theme & Studio Launch Strip
        val quickRow = ctx.row().apply { gravity = Gravity.CENTER }
        quickRow.addView(ctx.filledButton("Open Studio", "speed") {
            ClusterStudioDialog.show(host)
        }, ctx.weighted())
        quickRow.addView(ctx.tonalButton("Voice Ask", "notifications") {
            VoiceAssistant.launchPrompt(host)
        }, ctx.weighted(start = Spacing.S))
        body.addView(quickRow)

        val pillRow = ctx.row().apply { gravity = Gravity.CENTER }
        pillRow.addView(ctx.tonalButton("Crimson Rain") {
            val cfg = ClusterThemeConfig.load(ctx).copy(preset = GaugePreset.CRIMSON_RAIN, accentColor = 0xFFFF1F2A.toInt())
            ClusterThemeConfig.save(ctx, cfg)
            ClusterStudioDialog.show(host)
        }, ctx.weighted())
        pillRow.addView(ctx.tonalButton("Inverted Neon") {
            val cfg = ClusterThemeConfig.load(ctx).copy(preset = GaugePreset.INVERTED_NEON, accentColor = 0xFF29E8D9.toInt())
            ClusterThemeConfig.save(ctx, cfg)
            ClusterStudioDialog.show(host)
        }, ctx.weighted(start = Spacing.S))
        body.addView(pillRow, ctx.params(Spacing.XS))

        // M1–M7 Feature Hub
        body.addView(ctx.textView("Vida VX2 Plus Modules", Typography.titleSmall, Theme.primary), ctx.params(Spacing.M))
        val modGroup = ListGroup(ctx)
        modGroup.addView(ListItem(ctx, "Safe Mode & Connection Log", "Black-box CSV, cutouts, potholes, balance", "bug_report") {
            DiagnosticsLogger.showSheet(host)
        })
        modGroup.addView(ListItem(ctx, "Dual-Battery Lab & Trends", "F/R packs, charge log, cycles, curve", "battery_full") {
            BatteryLabManager.showSheet(host)
        })
        modGroup.addView(ListItem(ctx, "Range & Petrol Savings", "Adaptive km/%, return lock, ₹ saved", "bolt") {
            showRangeAndSavingsSheet(host)
        })
        modGroup.addView(ListItem(ctx, "Weather & Headwind Check", "Open-Meteo free no-key forecast", "schedule") {
            val lat = snap.lat ?: 12.9716
            val lng = snap.lng ?: 77.5946
            host.showSnackbar("Checking weather...")
            WeatherClient.fetchAsync(ctx, lat, lng, force = true) { wx ->
                host.showSnackbar(wx?.advisoryText() ?: "Weather offline — using cached data")
            }
        })
        modGroup.addView(ListItem(ctx, "Nearby EV Chargers", "OpenStreetMap Overpass stations", "ev_station") {
            showChargersSheet(host)
        })
        modGroup.addView(ListItem(ctx, "Geofence & Parked Watch", "Riding zones, spare-phone siren & ntfy", "shield") {
            showGeofenceSheet(host)
        })
        modGroup.addView(ListItem(ctx, "Physics & Sprint Telemetry", PhysicsMonitor.formatBestSprints(), "speed") {
            showPhysicsSheet(host)
        })
        modGroup.addView(ListItem(ctx, "Vault & Maintenance", "RC/DL/Insurance docs & reminders", "lock") {
            showVaultSheet(host)
        })
        modGroup.addView(ListItem(ctx, "Ride Replay (1x / 2x / 5x)", "Animated custom cluster scrubber", "play_arrow") {
            RideReplayDialog.show(host, host.lastRide, emptyList())
        })
        modGroup.addView(ListItem(ctx, "Weekly Report (Spoken)", "Smooth-riding score & savings", "insights") {
            val text = RideAnalytics.weeklySummaryText(ctx)
            VoiceAssistant.speak(ctx, text)
            host.showSnackbar(text)
        })
        modGroup.addView(ListItem(ctx, "Export Story Card (1080×1920)", "Transparent PNG overlay for Reels", "share") {
            StoryCardExporter.renderAndShare(host, host.lastRide, emptyList(), ClusterThemeConfig.load(ctx).accentColor)
        })
        modGroup.addView(SwitchListItem(ctx, "EV Sound Synth (Experimental)", "AudioTrack hum — demo/headset only", "music_note", EvSoundSynth.enabled) { on ->
            EvSoundSynth.toggle(on)
            host.showSnackbar(if (on) "EV Synth ON (experimental)" else "EV Synth OFF")
        })
        modGroup.addView(ListItem(ctx, "Export GPX / Full Backup ZIP", "Share rides, settings & skins", "download") {
            showBackupSheet(host)
        })
        body.addView(modGroup, ctx.params(Spacing.XS))

        // M8 Indoor Demo Suite
        body.addView(ctx.textView("Indoor Demo Test Suite (M8)", Typography.titleSmall, Theme.primary), ctx.params(Spacing.M))
        val demoGroup = ListGroup(ctx)
        demoGroup.addView(SwitchListItem(ctx, "Smooth 0 ↔ 90 km/h Speed Sweep", "Test dial redline (70) & chromatic (55)", "moving", AppTelemetryHub.demoSweepOverride) { on ->
            AppTelemetryHub.demoSweepOverride = on
            host.showSnackbar(if (on) "Speed sweep ON (0 ↔ 90 km/h)" else "Speed sweep OFF")
        })
        demoGroup.addView(SwitchListItem(ctx, "Pull Live Spotify Art in Demo", "Use real Spotify cover while testing", "music_note", MediaArtworkBridge.pullLiveInDemo) { on ->
            MediaArtworkBridge.pullLiveInDemo = on
            MediaArtworkBridge.refresh()
        })
        demoGroup.addView(ListItem(ctx, "Simulate Safe Mode Cutout Log", "Writes bump + cutout CSV rows", "warning") {
            DiagnosticsLogger.simulateCutout(ctx)
            host.showSnackbar("Logged simulated cutout to CSV")
        })
        demoGroup.addView(ListItem(ctx, "Simulate Pothole Spike (2.8G)", "Tests >2.2G detector + CSV", "trending_up") {
            DiagnosticsLogger.logPothole(ctx, 2.8, snap)
            host.showSnackbar("Logged simulated 2.8G pothole")
        })
        demoGroup.addView(ListItem(ctx, "Simulate Geofence Exit", "Tests log + optional webhook", "location_on") {
            GeofenceManager.simulateExit(ctx)
            host.showSnackbar("Simulated geofence exit logged")
        })
        demoGroup.addView(ListItem(ctx, "Preview 30s Crash Alert", "Safe countdown preview (no alert sent)", "error") {
            SafetyManager.showCrashCountdown(host, simulated = true)
        })
        demoGroup.addView(ListItem(ctx, "Generate Sample Story Card", "1080×1920 transparent PNG", "share") {
            StoryCardExporter.renderAndShare(host, null, emptyList(), ClusterThemeConfig.load(ctx).accentColor)
        })
        body.addView(demoGroup, ctx.params(Spacing.XS))

        host.showSheet(ScrollView(ctx).apply { addView(body) }, "Vida VX2 Plus Hub & Studio")
    }

    private fun showRangeAndSavingsSheet(host: Host) {
        val ctx = host.context
        val snap = AppTelemetryHub.current
        val reach = RangeLearner.canIMakeIt(ctx, 20.0, snap.totalSoc)
        val savings = CostSavingsManager.summary(ctx, 1200.0, snap.efficiencyKmPerPct)
        val body = ctx.column().apply { setPadding(ctx.dp(Spacing.L), ctx.dp(Spacing.S), ctx.dp(Spacing.L), ctx.dp(Spacing.L)) }
        val g = ListGroup(ctx)
        g.addView(ListItem(ctx, "Can I make 20 km?", reach.message, "navigation"))
        g.addView(SwitchListItem(ctx, "Pillion Load Profile", "Adjusts learned km/1%", "two_wheeler", RangeLearner.isPillion(ctx)) {
            RangeLearner.setPillion(ctx, it)
        })
        g.addView(SwitchListItem(ctx, "Return-Trip Reserve Lock", "Doubles required distance check", "lock", RangeLearner.returnTripLock(ctx)) {
            RangeLearner.setReturnTripLock(ctx, it)
        })
        g.addView(ListItem(ctx, "EV vs Petrol Cost", String.format(Locale.US, "₹%.2f/km vs ₹%.2f/km", savings.evInrPerKm, savings.petrolInrPerKm), "bolt"))
        g.addView(ListItem(ctx, "Savings per 1,200 km", String.format(Locale.US, "₹%.0f saved vs petrol scooter", savings.totalSavedInr), "check_circle"))
        g.addView(ListItem(ctx, "Trip Split (15 km, 2 riders)", CostSavingsManager.tripSplitText(ctx, 15.0, 2), "share"))
        body.addView(g)
        host.showSheet(body, "Range & Savings Vault")
    }

    private fun showChargersSheet(host: Host) {
        val ctx = host.context
        val lat = AppTelemetryHub.current.lat ?: 12.9716
        val lng = AppTelemetryHub.current.lng ?: 77.5946
        host.showSnackbar("Searching OpenStreetMap chargers...")
        ChargerFinder.findNearby(lat, lng) { list, err ->
            val body = ctx.column().apply { setPadding(ctx.dp(Spacing.L), ctx.dp(Spacing.S), ctx.dp(Spacing.L), ctx.dp(Spacing.L)) }
            val g = ListGroup(ctx)
            if (err != null) {
                g.addView(ListItem(ctx, "Unavailable", err, "warning"))
            } else if (list.isEmpty()) {
                g.addView(ListItem(ctx, "No stations found nearby", "Try a wider radius later", "info"))
            } else {
                list.take(12).forEach { c ->
                    val km = String.format(Locale.US, "%.1f km · %s", c.distanceM / 1000f, c.socketInfo)
                    g.addView(ListItem(ctx, c.name, km, "ev_station") {
                        PlacesManager.openInGoogleMaps(ctx, c.lat, c.lng, walking = false)
                    })
                }
            }
            body.addView(g)
            host.showSheet(ScrollView(ctx).apply { addView(body) }, "Nearby EV Chargers")
        }
    }

    private fun showGeofenceSheet(host: Host) {
        val ctx = host.context
        val body = ctx.column().apply { setPadding(ctx.dp(Spacing.L), ctx.dp(Spacing.S), ctx.dp(Spacing.L), ctx.dp(Spacing.L)) }
        val g = ListGroup(ctx)
        g.addView(SwitchListItem(ctx, "Parked Watch Mode (Spare Phone)", "150m drift radius · 2 fixes <50m acc", "shield", GeofenceManager.parkedWatchArmed) { on ->
            if (on) {
                val lat = AppTelemetryHub.current.lat ?: 12.9716
                val lng = AppTelemetryHub.current.lng ?: 77.5946
                GeofenceManager.armParkedWatch(ctx, lat, lng)
                host.showSnackbar("Parked Watch armed")
            } else {
                GeofenceManager.disarmParkedWatch(ctx)
                host.showSnackbar("Parked Watch disarmed")
            }
        })
        g.addView(SwitchListItem(ctx, "Anti-Tamper Motion Alarm", "Accelerometer siren when moved", "warning", SafetyManager.antiTamperArmed) {
            SafetyManager.antiTamperArmed = it
        })
        g.addView(ListItem(ctx, "Configure ntfy.sh / Webhook URL", GeofenceManager.webhookUrl(ctx).ifBlank { "Not set (pick a long random ntfy topic)" }, "link") {
            val input = EditText(ctx).apply {
                setText(GeofenceManager.webhookUrl(ctx))
                hint = "https://ntfy.sh/your-long-random-topic"
                inputType = InputType.TYPE_TEXT_VARIATION_URI
            }
            AlertDialog.Builder(host.activity)
                .setTitle("Alert Webhook URL")
                .setMessage("Use a long random topic name on ntfy.sh (topics are public by name) or your own Cloudflare Worker URL.")
                .setView(input)
                .setPositiveButton("Save") { _, _ -> GeofenceManager.setWebhookUrl(ctx, input.text.toString()) }
                .setNegativeButton("Cancel", null)
                .show()
        })
        g.addView(ListItem(ctx, "Save Current GPS as Zone", "Adds 250m Riding Zone", "add") {
            val lat = AppTelemetryHub.current.lat ?: 12.9716
            val lng = AppTelemetryHub.current.lng ?: 77.5946
            GeofenceManager.addZone(ctx, GeofenceZone("z_${System.currentTimeMillis()}", "Zone ${GeofenceManager.loadZones(ctx).size + 1}", lat, lng))
            host.showSnackbar("Saved geofence zone")
        })
        val hist = GeofenceManager.history(ctx)
        hist.take(5).forEach { line -> g.addView(ListItem(ctx, line, null, "history")) }
        body.addView(g)
        host.showSheet(ScrollView(ctx).apply { addView(body) }, "Geofence & Parked Watch")
    }

    private fun showPhysicsSheet(host: Host) {
        val ctx = host.context
        val body = ctx.column().apply { setPadding(ctx.dp(Spacing.L), ctx.dp(Spacing.S), ctx.dp(Spacing.L), ctx.dp(Spacing.L)) }
        val circle = TractionCircleView(ctx).apply {
            gLat = PhysicsMonitor.gx
            gLon = PhysicsMonitor.gy
        }
        body.addView(circle, LinearLayout.LayoutParams(ctx.dp(150), ctx.dp(150)).apply { gravity = Gravity.CENTER_HORIZONTAL })
        val g = ListGroup(ctx)
        g.addView(ListItem(ctx, "Best Sprint Times", PhysicsMonitor.formatBestSprints(), "speed"))
        g.addView(ListItem(ctx, "Lean Angle / Peak", String.format(Locale.US, "%.1f° / Peak %.1f°", PhysicsMonitor.leanDeg, PhysicsMonitor.peakLeanDeg), "moving"))
        g.addView(ListItem(ctx, "Slope / Grade", String.format(Locale.US, "%.1f%%", PhysicsMonitor.slopePct), "trending_up"))
        g.addView(ListItem(ctx, "Calibrate Handlebar Zero", "Resets lean angle reference", "tune") {
            PhysicsMonitor.calibrateLeanZero()
            host.showSnackbar("Lean angle zero calibrated")
        })
        g.addView(ListItem(ctx, "Test Pothole Spike", "Logs 2.6G hit", "warning") {
            DiagnosticsLogger.logPothole(ctx, 2.6)
            host.showSnackbar("Logged 2.6G pothole")
        })
        body.addView(g, ctx.params(Spacing.M))
        host.showSheet(body, "Physics & Telemetry")
    }

    private fun showVaultSheet(host: Host) {
        val ctx = host.context
        val body = ctx.column().apply { setPadding(ctx.dp(Spacing.L), ctx.dp(Spacing.S), ctx.dp(Spacing.L), ctx.dp(Spacing.L)) }
        val g = ListGroup(ctx)
        val docs = VaultAndReminders.loadDocs(ctx)
        if (docs.isEmpty()) g.addView(ListItem(ctx, "No documents saved", "RC, DL, Insurance, Vida warranty (filesDir/vault/)", "info"))
        else docs.forEach { d -> g.addView(ListItem(ctx, d.title, "Expires: ${d.expiryDate}", "check_circle") { VaultAndReminders.openDoc(host, d) }) }
        VaultAndReminders.loadReminders(ctx).forEach { r ->
            val sub = buildString {
                append(r.dueDateIso)
                if (r.dueOdoKm > 0) append(" · or ${r.dueOdoKm} km")
            }
            g.addView(ListItem(ctx, r.title, sub, "schedule"))
        }
        body.addView(g)
        host.showSheet(ScrollView(ctx).apply { addView(body) }, "Document Vault & Reminders")
    }

    private fun showBackupSheet(host: Host) {
        val ctx = host.context
        val body = ctx.column().apply { setPadding(ctx.dp(Spacing.L), ctx.dp(Spacing.S), ctx.dp(Spacing.L), ctx.dp(Spacing.L)) }
        val g = ListGroup(ctx)
        g.addView(ListItem(ctx, "Export Rides as GPX", "Plain-text XML via Share Sheet", "route") {
            BackupManager.exportGpxAndShare(host)
        })
        g.addView(ListItem(ctx, "Export Diagnostics CSV", "Safe Mode & connection logs", "bug_report") {
            DiagnosticsLogger.exportCsvShare(host)
        })
        g.addView(ListItem(ctx, "Export Full Backup ZIP", "Settings, skins, geofences, logs", "download") {
            BackupManager.exportFullBackupZip(host)
        })
        body.addView(g)
        host.showSheet(body, "Export & Backup")
    }
}
