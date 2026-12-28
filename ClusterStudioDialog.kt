package dev.codesurgen.ruta

import android.app.Activity
import android.app.Dialog
import android.app.PictureInPictureParams
import android.content.Intent
import android.content.pm.ActivityInfo
import android.graphics.Color
import android.net.Uri
import android.os.Build
import android.util.Rational
import android.view.Gravity
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.TextView

/**
 * M2 Fullscreen Custom Speedometer Studio Dialog (accessible from Live Cluster AND Demo Mode).
 * Features:
 *  - 1-tap preset switcher (5 base presets + `CRIMSON_RAIN` + `INVERTED_NEON`).
 *  - Per-theme gallery wallpaper picker (`ACTION_OPEN_DOCUMENT` + `takePersistableUriPermission`).
 *  - Orientation switch: `Portrait Cockpit` (default) vs `Landscape Smart-Fit`.
 *  - `Daylight Contrast Boost`, Scrim (0-85%), Blur (0-25px), Vignette, Rain/Halftone toggles.
 *  - Navigation HUD corner/opacity, Spotify Album Cover Card / Spinning Vinyl + Dynamic Backdrop.
 *  - Custom `.ttf`/`.otf` font importer, `.rutaskin` ZIP export/import, Figma PNG layer hint.
 *  - Mount-ready toggles: Keep Screen On, Landscape Lock, Sun-Boost Brightness, Night Pure-Black, OLED Anti-Burn-In, Big Number Mode, PiP mini-cluster.
 */
object ClusterStudioDialog {
    const val REQ_PICK_WALLPAPER = 9101
    const val REQ_PICK_VIDEO = 9102
    const val REQ_PICK_FONT = 9103
    const val REQ_PICK_SKIN_ZIP = 9104

    private var pendingWallpaperPreset: String? = null
    private var activeClusterView: CustomClusterView? = null
    private var activeConfig: ClusterThemeConfig? = null
    private var activeHost: Host? = null
    private var activeDialog: Dialog? = null

    fun show(host: Host) {
        val act = host.activity
        val ctx = host.context
        var cfg = ClusterThemeConfig.load(ctx)
        activeConfig = cfg
        activeHost = host

        val dialog = Dialog(act, android.R.style.Theme_Black_NoTitleBar_Fullscreen)
        activeDialog = dialog

        val root = FrameLayout(ctx).apply { setBackgroundColor(Color.BLACK) }
        val cluster = CustomClusterView(ctx).apply {
            config = cfg
            telemetry = AppTelemetryHub.current
            navPreview = host.navPreview
            rangeVerdict = NavBridge.rangeVerdict
            artwork = MediaArtworkBridge.current
        }
        activeClusterView = cluster
        root.addView(cluster, FrameLayout.LayoutParams(MATCH, MATCH))

        // Top compact action bar (quick pills + Studio + PiP + Close)
        val topBar = ctx.row().apply {
            gravity = Gravity.CENTER_VERTICAL
            setPadding(ctx.dp(10), ctx.dp(10), ctx.dp(10), ctx.dp(8))
            setBackgroundColor(Color.argb(145, 0, 0, 0))
        }
        val crimsonBtn = ctx.tonalButton("Crimson Rain") {
            cfg = cfg.copy(preset = GaugePreset.CRIMSON_RAIN, accentColor = 0xFFFF1F2A.toInt())
            applyConfig(ctx, cfg, cluster)
        }
        val neonBtn = ctx.tonalButton("Inverted Neon") {
            cfg = cfg.copy(preset = GaugePreset.INVERTED_NEON, accentColor = 0xFF29E8D9.toInt())
            applyConfig(ctx, cfg, cluster)
        }
        val studioBtn = ctx.filledButton("Studio", "tune") {
            showEditorSheet(host, cluster, { cfg }, { updated ->
                cfg = updated
                applyConfig(ctx, updated, cluster)
            })
        }
        val closeBtn = IconActionButton(ctx, "close", "Close") { dialog.dismiss() }
        topBar.addView(crimsonBtn, LinearLayout.LayoutParams(WRAP, WRAP))
        topBar.addView(neonBtn, LinearLayout.LayoutParams(WRAP, WRAP).apply { marginStart = ctx.dp(6) })
        topBar.addView(FrameLayout(ctx), LinearLayout.LayoutParams(0, 1, 1f))
        topBar.addView(studioBtn, LinearLayout.LayoutParams(WRAP, WRAP))
        topBar.addView(closeBtn, LinearLayout.LayoutParams(ctx.dp(40), ctx.dp(40)).apply { marginStart = ctx.dp(4) })
        root.addView(topBar, FrameLayout.LayoutParams(MATCH, WRAP, Gravity.TOP))

        val telemetryListener: (TelemetrySnapshot) -> Unit = { snap ->
            cluster.telemetry = snap
            cluster.navPreview = host.navPreview
            cluster.rangeVerdict = NavBridge.rangeVerdict
        }
        val artListener: (ArtworkSnapshot) -> Unit = { art ->
            cluster.artwork = art
        }
        cluster.onRideModeTapped = {
            val nextMode = when (AppTelemetryHub.manualRideMode) {
                "Eco" -> "Ride"
                "Ride" -> "Sports"
                else -> "Eco"
            }
            AppTelemetryHub.manualRideMode = nextMode
            cluster.telemetry = AppTelemetryHub.current.copy(rideModeName = nextMode)
            host.showSnackbar("Mode tag: $nextMode")
        }

        AppTelemetryHub.addListener(telemetryListener)
        MediaArtworkBridge.addListener(artListener)
        MediaArtworkBridge.start(ctx)
        applyMountFlags(act, cfg)

        dialog.setContentView(root)
        dialog.setOnDismissListener {
            AppTelemetryHub.removeListener(telemetryListener)
            MediaArtworkBridge.removeListener(artListener)
            cluster.release()
            resetMountFlags(act)
            if (activeClusterView === cluster) activeClusterView = null
            if (activeDialog === dialog) activeDialog = null
        }
        dialog.show()
        cluster.onResume()
    }

    /** Handles `onActivityResult` for gallery wallpapers, videos, fonts, and `.rutaskin` ZIPs. */
    fun handleActivityResult(activity: Activity, requestCode: Int, resultCode: Int, data: Intent?): Boolean {
        if (requestCode !in listOf(REQ_PICK_WALLPAPER, REQ_PICK_VIDEO, REQ_PICK_FONT, REQ_PICK_SKIN_ZIP)) return false
        if (resultCode != Activity.RESULT_OK) return true
        val uri: Uri = data?.data ?: return true
        val ctx = activity.applicationContext
        val cluster = activeClusterView
        val host = activeHost
        var cfg = activeConfig ?: ClusterThemeConfig.load(ctx)

        when (requestCode) {
            REQ_PICK_WALLPAPER -> {
                // Persist read permission so wallpaper survives phone restarts
                runCatching {
                    activity.contentResolver.takePersistableUriPermission(
                        uri, Intent.FLAG_GRANT_READ_URI_PERMISSION
                    )
                }
                val targetPreset = pendingWallpaperPreset ?: cfg.preset.id
                val existing = cfg.themeWallpapers[targetPreset] ?: ThemeWallpaperBinding()
                val updatedMap = cfg.themeWallpapers.toMutableMap().apply {
                    put(targetPreset, existing.copy(uriString = uri.toString()))
                }
                cfg = cfg.copy(themeWallpapers = updatedMap, genericMediaIsVideo = false)
                applyConfig(ctx, cfg, cluster)
                host?.showSnackbar("Wallpaper attached to ${GaugePreset.entries.firstOrNull { it.id == targetPreset }?.label ?: "theme"}")
            }
            REQ_PICK_VIDEO -> {
                runCatching {
                    activity.contentResolver.takePersistableUriPermission(
                        uri, Intent.FLAG_GRANT_READ_URI_PERMISSION
                    )
                }
                cfg = cfg.copy(genericMediaUri = uri.toString(), genericMediaIsVideo = true)
                applyConfig(ctx, cfg, cluster)
                host?.showSnackbar("Looping video backdrop attached")
            }
            REQ_PICK_FONT -> {
                val path = SkinPackManager.importFont(ctx, uri)
                if (path != null) {
                    cfg = cfg.copy(customFontPath = path)
                    applyConfig(ctx, cfg, cluster)
                    host?.showSnackbar("Custom font applied")
                } else {
                    host?.showSnackbar("Invalid font file (.ttf/.otf)")
                }
            }
            REQ_PICK_SKIN_ZIP -> {
                val (spec, importedCfg) = SkinPackManager.importSkinZip(ctx, uri)
                if (spec != null || importedCfg != null) {
                    cfg = (importedCfg ?: cfg).copy(activeSkinDir = spec?.dirPath ?: cfg.activeSkinDir)
                    applyConfig(ctx, cfg, cluster)
                    host?.showSnackbar("Imported skin: ${spec?.name ?: "Bundle"}")
                } else {
                    host?.showSnackbar("Could not import .rutaskin ZIP")
                }
            }
        }
        return true
    }

    private fun applyConfig(ctx: android.content.Context, cfg: ClusterThemeConfig, cluster: CustomClusterView?) {
        activeConfig = cfg
        ClusterThemeConfig.save(ctx, cfg)
        cluster?.config = cfg
        activeHost?.activity?.let { applyMountFlags(it, cfg) }
    }

    private fun applyMountFlags(act: Activity, cfg: ClusterThemeConfig) {
        if (cfg.keepScreenOn) act.window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        else act.window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        act.requestedOrientation = if (cfg.forceLandscapeLock || cfg.orientation == CockpitOrientation.LANDSCAPE_SMART_FIT) {
            ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
        } else {
            ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
        }

        val lp = act.window.attributes
        lp.screenBrightness = if (cfg.sunBoostBrightness) 1.0f else WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE
        act.window.attributes = lp
    }

    private fun resetMountFlags(act: Activity) {
        act.window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        act.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
        val lp = act.window.attributes
        lp.screenBrightness = WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE
        act.window.attributes = lp
    }

    private fun showEditorSheet(
        host: Host,
        cluster: CustomClusterView,
        getCfg: () -> ClusterThemeConfig,
        update: (ClusterThemeConfig) -> Unit
    ) {
        val ctx = host.context
        val act = host.activity
        val body = ctx.column().apply {
            setPadding(ctx.dp(Spacing.L), ctx.dp(Spacing.S), ctx.dp(Spacing.L), ctx.dp(Spacing.L))
        }

        // 1. Gauge Preset Picker (5 base + Crimson Rain + Inverted Neon)
        body.addView(ctx.textView("Gauge & Theme Preset", Typography.titleSmall, Theme.primary))
        val presetGroup = ListGroup(ctx)
        for (p in GaugePreset.entries) {
            val active = getCfg().preset == p
            presetGroup.addView(
                ListItem(ctx, p.label, p.subtitle, if (active) "check_circle" else "speed") {
                    update(getCfg().copy(preset = p))
                    host.showSnackbar("Theme: ${p.label}")
                }
            )
        }
        body.addView(presetGroup, ctx.params(Spacing.XS))

        // 2. Orientation Mode (Default: Portrait Cockpit)
        body.addView(ctx.textView("Cockpit Orientation", Typography.titleSmall, Theme.primary), ctx.params(Spacing.M))
        val orientRow = ctx.row()
        orientRow.addView(ctx.tonalButton("Portrait Cockpit") {
            update(getCfg().copy(orientation = CockpitOrientation.PORTRAIT_COCKPIT, forceLandscapeLock = false))
            host.showSnackbar("Portrait Cockpit mode")
        }, ctx.weighted())
        orientRow.addView(ctx.tonalButton("Landscape Smart-Fit") {
            update(getCfg().copy(orientation = CockpitOrientation.LANDSCAPE_SMART_FIT, forceLandscapeLock = true))
            host.showSnackbar("Landscape Smart-Fit mode")
        }, ctx.weighted(start = Spacing.S))
        body.addView(orientRow, ctx.params(Spacing.XS))

        // 3. Per-Theme Wallpaper & Media Pickers
        body.addView(ctx.textView("Wallpaper & Media Backdrop", Typography.titleSmall, Theme.primary), ctx.params(Spacing.M))
        val mediaGroup = ListGroup(ctx)
        mediaGroup.addView(ListItem(ctx, "Attach Photo / GIF to Crimson Rain", "Saved locally with persistable URI", "palette") {
            pickDocument(act, REQ_PICK_WALLPAPER, "image/*", GaugePreset.CRIMSON_RAIN.id)
        })
        mediaGroup.addView(ListItem(ctx, "Attach Photo / GIF to Inverted Neon", "Saved locally with persistable URI", "palette") {
            pickDocument(act, REQ_PICK_WALLPAPER, "image/*", GaugePreset.INVERTED_NEON.id)
        })
        mediaGroup.addView(ListItem(ctx, "Attach Photo / GIF to Active Theme", "Portrait/Smart-fit automatically", "palette") {
            pickDocument(act, REQ_PICK_WALLPAPER, "image/*", getCfg().preset.id)
        })
        mediaGroup.addView(ListItem(ctx, "Pick Looping Video Backdrop", "Muted TextureView loop", "play_arrow") {
            pickDocument(act, REQ_PICK_VIDEO, "video/*", null)
        })
        mediaGroup.addView(ListItem(ctx, "Clear Theme Wallpaper", "Revert to procedural gradient", "close") {
            val map = getCfg().themeWallpapers.toMutableMap().apply { remove(getCfg().preset.id) }
            update(getCfg().copy(themeWallpapers = map, genericMediaUri = null, genericMediaIsVideo = false))
            host.showSnackbar("Wallpaper cleared — gradient active")
        })
        body.addView(mediaGroup, ctx.params(Spacing.XS))

        // 4. Scrim & Blur Sliders
        body.addView(ctx.textView("Dark Scrim (0-85%) & Blur (0-25px)", Typography.titleSmall, Theme.primary), ctx.params(Spacing.M))
        val scrimLbl = ctx.textView("Scrim: ${getCfg().scrimPercent}%", Typography.bodySmall, Theme.onSurfaceVariant)
        val scrimSeek = SeekBar(ctx).apply {
            max = 85
            progress = getCfg().scrimPercent
            setOnSeekBarChangeListener(simpleSeek { v ->
                scrimLbl.text = "Scrim: $v%"
                update(getCfg().copy(scrimPercent = v))
            })
        }
        val blurLbl = ctx.textView("Blur: ${getCfg().blurPx} px (Android 11+ downsampled safe)", Typography.bodySmall, Theme.onSurfaceVariant)
        val blurSeek = SeekBar(ctx).apply {
            max = 25
            progress = getCfg().blurPx
            setOnSeekBarChangeListener(simpleSeek { v ->
                blurLbl.text = "Blur: $v px"
                update(getCfg().copy(blurPx = v))
            })
        }
        body.addView(scrimLbl, ctx.params(Spacing.XS))
        body.addView(scrimSeek)
        body.addView(blurLbl, ctx.params(Spacing.XS))
        body.addView(blurSeek)

        // 5. Visual, Cinematic & Mount Switches
        body.addView(ctx.textView("Effects, Spotify & Mount Tools", Typography.titleSmall, Theme.primary), ctx.params(Spacing.M))
        val swGroup = ListGroup(ctx)
        swGroup.addView(SwitchListItem(ctx, "Daylight Contrast Boost", "68%+ scrim, thick arc, no ghosting", "contrast", getCfg().daylightContrastBoost) {
            update(getCfg().copy(daylightContrastBoost = it))
        })
        swGroup.addView(SwitchListItem(ctx, "Crimson Landscape Dial on Right", "Flip focal photo side", "tune", getCfg().crimsonDialOnRight) {
            update(getCfg().copy(crimsonDialOnRight = it))
        })
        swGroup.addView(SwitchListItem(ctx, "Cinematic Rain / Halftone FX", "Speed-reactive Canvas effects", "bolt", getCfg().cinematicEffectsEnabled) {
            update(getCfg().copy(cinematicEffectsEnabled = it))
        })
        swGroup.addView(SwitchListItem(ctx, "Twin-Dial (Analog Classic)", "Speed left + Dual Battery right", "speed", getCfg().twinDialEnabled) {
            update(getCfg().copy(twinDialEnabled = it))
        })
        swGroup.addView(SwitchListItem(ctx, "Dynamic Album Art Backdrop", "Blur cover art behind dial while playing", "music_note", getCfg().mediaBackdropEnabled) {
            update(getCfg().copy(mediaBackdropEnabled = it))
        })
        swGroup.addView(SwitchListItem(ctx, "Spinning Vinyl Disc Style", "Otherwise rounded square card", "music_note", getCfg().albumCardStyle == AlbumCardStyle.SPINNING_VINYL) {
            update(getCfg().copy(albumCardStyle = if (it) AlbumCardStyle.SPINNING_VINYL else AlbumCardStyle.SQUARE_CARD))
        })
        swGroup.addView(SwitchListItem(ctx, "Navigation HUD Card", "Google Maps turn card on cluster", "navigation", getCfg().navHudVisible) {
            update(getCfg().copy(navHudVisible = it))
        })
        swGroup.addView(SwitchListItem(ctx, "Weather-Reactive Backdrop", "Sunset/night/rain tint via Open-Meteo", "schedule", getCfg().weatherReactiveBackdrop) {
            update(getCfg().copy(weatherReactiveBackdrop = it))
        })
        swGroup.addView(SwitchListItem(ctx, "Sun-Boost Max Brightness", "Handlebar daylight override", "visibility", getCfg().sunBoostBrightness) {
            update(getCfg().copy(sunBoostBrightness = it))
        })
        swGroup.addView(SwitchListItem(ctx, "OLED Anti-Burn-In Shift", "Subtle 1-3 px drift", "shield", getCfg().antiBurnInShift) {
            update(getCfg().copy(antiBurnInShift = it))
        })
        swGroup.addView(SwitchListItem(ctx, "Big-Number Mode", "Oversized speed numerals", "speed", getCfg().bigNumberMode) {
            update(getCfg().copy(bigNumberMode = it))
        })
        swGroup.addView(SwitchListItem(ctx, "Night Pure-Black Dim", "Extra dark overlay", "contrast", getCfg().nightPureBlackDim) {
            update(getCfg().copy(nightPureBlackDim = it))
        })
        swGroup.addView(SwitchListItem(ctx, "Drag Tiles to Reposition", "Move floating cockpit pills", "tune", cluster.dragTilesEnabled) {
            cluster.dragTilesEnabled = it
            cluster.onTileMoved = { id, nx, ny ->
                val map = getCfg().tilePositions.toMutableMap().apply { put(id, nx to ny) }
                update(getCfg().copy(tilePositions = map))
            }
            host.showSnackbar(if (it) "Drag any tile on the cluster" else "Tile positions locked")
        })
        body.addView(swGroup, ctx.params(Spacing.XS))

        // 6. Custom Font, .rutaskin Bundle & PiP
        body.addView(ctx.textView("Fonts, Skins & PiP", Typography.titleSmall, Theme.primary), ctx.params(Spacing.M))
        val tools = ListGroup(ctx)
        tools.addView(ListItem(ctx, "Import Custom Font (.ttf / .otf)", "Saved to filesDir/fonts/", "settings") {
            pickDocument(act, REQ_PICK_FONT, "*/*", null)
        })
        tools.addView(ListItem(ctx, "Import .rutaskin ZIP Pack", "Figma 1024x1024 dial + theme.json", "download") {
            pickDocument(act, REQ_PICK_SKIN_ZIP, "application/zip", null)
        })
        tools.addView(ListItem(ctx, "Export Current .rutaskin Bundle", "Share via Android Share Sheet", "share") {
            val file = SkinPackManager.exportSkinBundle(ctx, getCfg(), getCfg().preset.id)
            if (file != null) {
                val uri = RutaFileProvider.uriFor(ctx, file)
                val send = Intent(Intent.ACTION_SEND).setType("application/zip")
                    .putExtra(Intent.EXTRA_STREAM, uri)
                    .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                runCatching { act.startActivity(Intent.createChooser(send, "Share .rutaskin")) }
            } else host.showSnackbar("Failed to export skin")
        })
        tools.addView(ListItem(ctx, "Enter Picture-in-Picture (PiP)", "Mini speedometer over Google Maps", "navigation") {
            if (Build.VERSION.SDK_INT >= 26) {
                val params = PictureInPictureParams.Builder().setAspectRatio(Rational(1, 1)).build()
                runCatching { act.enterPictureInPictureMode(params) }
                    .onFailure { host.showSnackbar("PiP unavailable on this device") }
            }
        })
        body.addView(tools, ctx.params(Spacing.XS))

        val hint = ctx.textView(
            "Spotify tip: Enable Spotify -> Settings -> Apps and devices -> Device Broadcast Status.\n" +
                "Figma pack spec: 1024x1024 transparent PNGs (dial_plate.png, needle.png, center_cap.png, glass_overlay.png).",
            Typography.bodySmall, Theme.onSurfaceVariant
        )
        body.addView(hint, ctx.params(Spacing.M))

        val scroll = ScrollView(ctx).apply { addView(body) }
        host.showSheet(scroll, "Speedometer Studio")
    }

    private fun pickDocument(activity: Activity, reqCode: Int, mime: String, presetId: String?) {
        pendingWallpaperPreset = presetId
        val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = mime
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION)
        }
        runCatching {
            @Suppress("DEPRECATION")
            activity.startActivityForResult(intent, reqCode)
        }
    }

    private fun simpleSeek(onChange: (Int) -> Unit) = object : SeekBar.OnSeekBarChangeListener {
        override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
            if (fromUser) onChange(progress)
        }
        override fun onStartTrackingTouch(seekBar: SeekBar?) {}
        override fun onStopTrackingTouch(seekBar: SeekBar?) {}
    }
}
