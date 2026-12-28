package dev.codesurgen.ruta

import android.content.Context
import org.json.JSONObject

/** First-class speedometer architectures & cinematic themes (M2 + Feature Add-On). */
enum class GaugePreset(val id: String, val label: String, val subtitle: String) {
    ANALOG_CLASSIC("analog_classic", "Analog Classic", "240° dial, ticks, needle & ghost peak"),
    RETRO_RIBBON("retro_ribbon", "Retro Ribbon", "1980s illuminated horizontal sweep bar"),
    SPORT_F1_ARC("sport_f1_arc", "Sport / F1 Arc", "Teal / amber / red curved tach arc"),
    MINIMAL_OLED("minimal_oled", "Minimal OLED", "Giant matte-black numerals + dual bars"),
    CYBERPUNK_HUD("cyberpunk_hud", "Cyberpunk HUD", "Reticle rings & corner telemetry brackets"),
    CRIMSON_RAIN("crimson_rain", "Crimson Rain", "Angular crimson arc & speed-reactive rain"),
    INVERTED_NEON("inverted_neon", "Inverted Neon", "Cyan-violet-magenta split ring & halftone")
}

/** Cockpit layout orientation preference (default: Portrait Cockpit per guardrail). */
enum class CockpitOrientation(val id: String, val label: String) {
    PORTRAIT_COCKPIT("portrait", "Portrait Cockpit"),
    LANDSCAPE_SMART_FIT("landscape", "Landscape Smart-Fit")
}

enum class NavHudPosition(val id: String, val label: String) {
    TOP_STRIP("top_strip", "Top Strip"),
    TOP_LEFT("top_left", "Top Left"),
    TOP_RIGHT("top_right", "Top Right"),
    BOTTOM_STRIP("bottom_strip", "Bottom Strip")
}

enum class AlbumCardStyle(val id: String, val label: String) {
    SQUARE_CARD("square", "Square Card"),
    SPINNING_VINYL("vinyl", "Spinning Vinyl")
}

/** Draggable / toggleable floating telemetry tile IDs. */
enum class CockpitTile(val id: String, val label: String, val defaultX: Float, val defaultY: Float) {
    BATTERY_FRONT("bat_front", "Front %", 0.16f, 0.72f),
    BATTERY_REAR("bat_rear", "Rear %", 0.84f, 0.72f),
    BALANCE_GAP("balance", "Balance Gap", 0.50f, 0.76f),
    RANGE_KM("range", "Range km", 0.22f, 0.62f),
    ODOMETER("odo", "Odometer*", 0.78f, 0.62f),
    RIDE_MODE("mode", "Ride Mode*", 0.50f, 0.58f),
    PACK_TEMP("temp", "Pack Temp", 0.18f, 0.52f),
    HEALTH_PCT("health", "Health %", 0.82f, 0.52f),
    EFFICIENCY("eff", "km/1%", 0.20f, 0.20f),
    CLOCK("clock", "Clock", 0.82f, 0.18f),
    G_FORCE_DOT("gdot", "G-Force Dot", 0.16f, 0.34f),
    LEAN_ANGLE("lean", "Lean Angle", 0.84f, 0.34f),
    SLOPE_PCT("slope", "Slope %", 0.84f, 0.43f)
}

/** Persisted per-theme wallpaper binding & focal offset so vertical photos never crop harshly. */
data class ThemeWallpaperBinding(
    val uriString: String? = null,
    val focalOffsetX: Float = 0.5f,
    val focalOffsetY: Float = 0.42f,
    val zoom: Float = 1.0f
)

/** Figma PNG dial pack manifest (`skin.json`, 1024x1024 master canvas spec). */
data class CustomDialSkinSpec(
    val name: String = "Custom Skin",
    val dirPath: String = "",
    val dialPlate: String = "dial_plate.png",
    val needle: String = "needle.png",
    val centerCap: String = "center_cap.png",
    val glassOverlay: String? = null,
    val maxSpeedKmh: Float = 100f,
    val startAngleDeg: Float = -120f,
    val endAngleDeg: Float = 120f,
    val needlePivotX: Float = 0.5f,
    val needlePivotY: Float = 0.5f,
    val capSizeRatio: Float = 0.16f,
    val drawDynamicNeedleShadow: Boolean = true,
    val shadowOffsetPx: Float = 6f
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("name", name)
        put("dialPlate", dialPlate)
        put("needle", needle)
        put("centerCap", centerCap)
        glassOverlay?.let { put("glassOverlay", it) }
        put("maxSpeedKmh", maxSpeedKmh.toDouble())
        put("startAngleDeg", startAngleDeg.toDouble())
        put("endAngleDeg", endAngleDeg.toDouble())
        put("needlePivotX", needlePivotX.toDouble())
        put("needlePivotY", needlePivotY.toDouble())
        put("capSizeRatio", capSizeRatio.toDouble())
        put("drawDynamicNeedleShadow", drawDynamicNeedleShadow)
        put("shadowOffsetPx", shadowOffsetPx.toDouble())
    }

    companion object {
        fun fromJson(json: JSONObject, dirPath: String): CustomDialSkinSpec = CustomDialSkinSpec(
            name = json.optString("name", "Custom Skin"),
            dirPath = dirPath,
            dialPlate = json.optString("dialPlate", "dial_plate.png"),
            needle = json.optString("needle", "needle.png"),
            centerCap = json.optString("centerCap", "center_cap.png"),
            glassOverlay = json.optString("glassOverlay", "").takeIf { it.isNotBlank() },
            maxSpeedKmh = json.optDouble("maxSpeedKmh", 100.0).toFloat().coerceIn(40f, 180f),
            startAngleDeg = json.optDouble("startAngleDeg", -120.0).toFloat(),
            endAngleDeg = json.optDouble("endAngleDeg", 120.0).toFloat(),
            needlePivotX = json.optDouble("needlePivotX", 0.5).toFloat().coerceIn(0f, 1f),
            needlePivotY = json.optDouble("needlePivotY", 0.5).toFloat().coerceIn(0f, 1f),
            capSizeRatio = json.optDouble("capSizeRatio", 0.16).toFloat().coerceIn(0.05f, 0.45f),
            drawDynamicNeedleShadow = json.optBoolean("drawDynamicNeedleShadow", true),
            shadowOffsetPx = json.optDouble("shadowOffsetPx", 6.0).toFloat().coerceIn(0f, 24f)
        )
    }
}

/**
 * Full custom speedometer studio configuration persisted in SharedPreferences (`cluster_studio`).
 * Additional guardrails:
 *  - Defaults to `Portrait Cockpit` orientation.
 *  - High-speed glow / redline cue starts at `70 km/h` (dial range `0-100 km/h`).
 *  - Chromatic aberration digit offset starts at `55 km/h` (disabled under Daylight Contrast Boost).
 */
data class ClusterThemeConfig(
    val preset: GaugePreset = GaugePreset.CRIMSON_RAIN,
    val orientation: CockpitOrientation = CockpitOrientation.PORTRAIT_COCKPIT,
    val accentColor: Int = 0xFFFF1F2A.toInt(),
    val twinDialEnabled: Boolean = false,
    val daylightContrastBoost: Boolean = false,
    val crimsonDialOnRight: Boolean = false,
    val cinematicEffectsEnabled: Boolean = true,
    val rainEffectsEnabled: Boolean = true,
    val halftoneEffectsEnabled: Boolean = true,
    val gpuGlowEnabled: Boolean = true,
    val weatherReactiveBackdrop: Boolean = true,
    val mediaBackdropEnabled: Boolean = true,
    val albumCardVisible: Boolean = true,
    val albumCardStyle: AlbumCardStyle = AlbumCardStyle.SQUARE_CARD,
    val navHudVisible: Boolean = true,
    val navHudPosition: NavHudPosition = NavHudPosition.TOP_STRIP,
    val navHudOpacity: Float = 0.88f,
    val scrimPercent: Int = 25,
    val blurPx: Int = 8,
    val vignetteEnabled: Boolean = true,
    val bgZoom: Float = 1.0f,
    val bgPanX: Float = 0.5f,
    val bgPanY: Float = 0.45f,
    val genericMediaUri: String? = null,
    val genericMediaIsVideo: Boolean = false,
    val customFontPath: String? = null,
    val activeSkinDir: String? = null,
    val keepScreenOn: Boolean = true,
    val forceLandscapeLock: Boolean = false,
    val sunBoostBrightness: Boolean = false,
    val nightPureBlackDim: Boolean = false,
    val antiBurnInShift: Boolean = true,
    val bigNumberMode: Boolean = false,
    val tileScale: Float = 1.0f,
    val visibleTiles: Set<String> = setOf(
        CockpitTile.BATTERY_FRONT.id,
        CockpitTile.BATTERY_REAR.id,
        CockpitTile.RANGE_KM.id,
        CockpitTile.PACK_TEMP.id,
        CockpitTile.CLOCK.id,
        CockpitTile.RIDE_MODE.id
    ),
    val tilePositions: Map<String, Pair<Float, Float>> = CockpitTile.entries.associate {
        it.id to (it.defaultX to it.defaultY)
    },
    val themeWallpapers: Map<String, ThemeWallpaperBinding> = emptyMap(),
    val modeRules: Map<String, String> = mapOf(
        ClusterContextMode.LOW_BATTERY.name to GaugePreset.CRIMSON_RAIN.id
    ),
    val modeRulesEnabled: Boolean = false
) {
    /** Effective wallpaper binding for the active preset, falling back to generic gallery pick. */
    fun activeWallpaperUri(): String? =
        themeWallpapers[preset.id]?.uriString?.takeIf { it.isNotBlank() }
            ?: genericMediaUri?.takeIf { it.isNotBlank() }

    fun activeWallpaperBinding(): ThemeWallpaperBinding =
        themeWallpapers[preset.id] ?: ThemeWallpaperBinding(
            uriString = genericMediaUri,
            focalOffsetX = bgPanX,
            focalOffsetY = bgPanY,
            zoom = bgZoom
        )

    /** Effective preset considering optional mode-reactive rules. */
    fun effectivePreset(mode: ClusterContextMode): GaugePreset {
        if (!modeRulesEnabled) return preset
        val targetId = modeRules[mode.name] ?: return preset
        return GaugePreset.entries.firstOrNull { it.id == targetId } ?: preset
    }

    /** Effective scrim opacity (0..1), boosted to 65-75% when Daylight Contrast Boost is ON. */
    fun effectiveScrimAlpha(): Float {
        val base = scrimPercent.coerceIn(0, 85) / 100f
        return if (daylightContrastBoost) maxOf(base, 0.68f) else base
    }

    fun toJson(): JSONObject = JSONObject().apply {
        put("preset", preset.id)
        put("orientation", orientation.id)
        put("accentColor", accentColor)
        put("twinDialEnabled", twinDialEnabled)
        put("daylightContrastBoost", daylightContrastBoost)
        put("crimsonDialOnRight", crimsonDialOnRight)
        put("cinematicEffectsEnabled", cinematicEffectsEnabled)
        put("rainEffectsEnabled", rainEffectsEnabled)
        put("halftoneEffectsEnabled", halftoneEffectsEnabled)
        put("gpuGlowEnabled", gpuGlowEnabled)
        put("weatherReactiveBackdrop", weatherReactiveBackdrop)
        put("mediaBackdropEnabled", mediaBackdropEnabled)
        put("albumCardVisible", albumCardVisible)
        put("albumCardStyle", albumCardStyle.id)
        put("navHudVisible", navHudVisible)
        put("navHudPosition", navHudPosition.id)
        put("navHudOpacity", navHudOpacity.toDouble())
        put("scrimPercent", scrimPercent)
        put("blurPx", blurPx)
        put("vignetteEnabled", vignetteEnabled)
        put("bgZoom", bgZoom.toDouble())
        put("bgPanX", bgPanX.toDouble())
        put("bgPanY", bgPanY.toDouble())
        genericMediaUri?.let { put("genericMediaUri", it) }
        put("genericMediaIsVideo", genericMediaIsVideo)
        customFontPath?.let { put("customFontPath", it) }
        activeSkinDir?.let { put("activeSkinDir", it) }
        put("keepScreenOn", keepScreenOn)
        put("forceLandscapeLock", forceLandscapeLock)
        put("sunBoostBrightness", sunBoostBrightness)
        put("nightPureBlackDim", nightPureBlackDim)
        put("antiBurnInShift", antiBurnInShift)
        put("bigNumberMode", bigNumberMode)
        put("tileScale", tileScale.toDouble())
        put("visibleTiles", org.json.JSONArray(visibleTiles.toList()))
        val posObj = JSONObject()
        tilePositions.forEach { (k, v) -> posObj.put(k, "${v.first},${v.second}") }
        put("tilePositions", posObj)
        val wpObj = JSONObject()
        themeWallpapers.forEach { (k, v) ->
            wpObj.put(k, JSONObject().apply {
                v.uriString?.let { put("uri", it) }
                put("fx", v.focalOffsetX.toDouble())
                put("fy", v.focalOffsetY.toDouble())
                put("z", v.zoom.toDouble())
            })
        }
        put("themeWallpapers", wpObj)
        val rulesObj = JSONObject()
        modeRules.forEach { (k, v) -> rulesObj.put(k, v) }
        put("modeRules", rulesObj)
        put("modeRulesEnabled", modeRulesEnabled)
    }

    companion object {
        const val DIAL_MAX_KMH = 100f
        const val HIGH_SPEED_GLOW_KMH = 70f
        const val CHROMATIC_START_KMH = 55f
        private const val PREFS = "cluster_studio"
        private const val KEY_JSON = "config_json"

        fun load(context: Context): ClusterThemeConfig {
            val raw = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .getString(KEY_JSON, null) ?: return ClusterThemeConfig()
            return runCatching { fromJson(JSONObject(raw)) }.getOrDefault(ClusterThemeConfig())
        }

        fun save(context: Context, config: ClusterThemeConfig) {
            context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .edit().putString(KEY_JSON, config.toJson().toString()).apply()
        }

        fun fromJson(o: JSONObject): ClusterThemeConfig {
            val presetId = o.optString("preset", GaugePreset.CRIMSON_RAIN.id)
            val orientId = o.optString("orientation", CockpitOrientation.PORTRAIT_COCKPIT.id)
            val navPosId = o.optString("navHudPosition", NavHudPosition.TOP_STRIP.id)
            val cardId = o.optString("albumCardStyle", AlbumCardStyle.SQUARE_CARD.id)
            val visArr = o.optJSONArray("visibleTiles")
            val visSet = if (visArr != null) {
                buildSet { for (i in 0 until visArr.length()) add(visArr.optString(i)) }
            } else ClusterThemeConfig().visibleTiles
            val posMap = mutableMapOf<String, Pair<Float, Float>>()
            CockpitTile.entries.forEach { posMap[it.id] = it.defaultX to it.defaultY }
            o.optJSONObject("tilePositions")?.let { p ->
                val keys = p.keys()
                while (keys.hasNext()) {
                    val k = keys.next()
                    val parts = p.optString(k).split(",")
                    if (parts.size == 2) {
                        val x = parts[0].toFloatOrNull()
                        val y = parts[1].toFloatOrNull()
                        if (x != null && y != null) posMap[k] = x.coerceIn(0.06f, 0.94f) to y.coerceIn(0.06f, 0.94f)
                    }
                }
            }
            val wpMap = mutableMapOf<String, ThemeWallpaperBinding>()
            o.optJSONObject("themeWallpapers")?.let { w ->
                val keys = w.keys()
                while (keys.hasNext()) {
                    val k = keys.next()
                    val jo = w.optJSONObject(k) ?: continue
                    wpMap[k] = ThemeWallpaperBinding(
                        uriString = jo.optString("uri", "").takeIf { it.isNotBlank() },
                        focalOffsetX = jo.optDouble("fx", 0.5).toFloat().coerceIn(0f, 1f),
                        focalOffsetY = jo.optDouble("fy", 0.42).toFloat().coerceIn(0f, 1f),
                        zoom = jo.optDouble("z", 1.0).toFloat().coerceIn(0.5f, 3.0f)
                    )
                }
            }
            val rulesMap = mutableMapOf<String, String>()
            o.optJSONObject("modeRules")?.let { r ->
                val keys = r.keys()
                while (keys.hasNext()) {
                    val k = keys.next()
                    rulesMap[k] = r.optString(k)
                }
            }
            return ClusterThemeConfig(
                preset = GaugePreset.entries.firstOrNull { it.id == presetId } ?: GaugePreset.CRIMSON_RAIN,
                orientation = CockpitOrientation.entries.firstOrNull { it.id == orientId } ?: CockpitOrientation.PORTRAIT_COCKPIT,
                accentColor = o.optInt("accentColor", 0xFFFF1F2A.toInt()),
                twinDialEnabled = o.optBoolean("twinDialEnabled", false),
                daylightContrastBoost = o.optBoolean("daylightContrastBoost", false),
                crimsonDialOnRight = o.optBoolean("crimsonDialOnRight", false),
                cinematicEffectsEnabled = o.optBoolean("cinematicEffectsEnabled", true),
                rainEffectsEnabled = o.optBoolean("rainEffectsEnabled", true),
                halftoneEffectsEnabled = o.optBoolean("halftoneEffectsEnabled", true),
                gpuGlowEnabled = o.optBoolean("gpuGlowEnabled", true),
                weatherReactiveBackdrop = o.optBoolean("weatherReactiveBackdrop", true),
                mediaBackdropEnabled = o.optBoolean("mediaBackdropEnabled", true),
                albumCardVisible = o.optBoolean("albumCardVisible", true),
                albumCardStyle = AlbumCardStyle.entries.firstOrNull { it.id == cardId } ?: AlbumCardStyle.SQUARE_CARD,
                navHudVisible = o.optBoolean("navHudVisible", true),
                navHudPosition = NavHudPosition.entries.firstOrNull { it.id == navPosId } ?: NavHudPosition.TOP_STRIP,
                navHudOpacity = o.optDouble("navHudOpacity", 0.88).toFloat().coerceIn(0.3f, 1f),
                scrimPercent = o.optInt("scrimPercent", 25).coerceIn(0, 85),
                blurPx = o.optInt("blurPx", 8).coerceIn(0, 25),
                vignetteEnabled = o.optBoolean("vignetteEnabled", true),
                bgZoom = o.optDouble("bgZoom", 1.0).toFloat().coerceIn(0.6f, 3.0f),
                bgPanX = o.optDouble("bgPanX", 0.5).toFloat().coerceIn(0f, 1f),
                bgPanY = o.optDouble("bgPanY", 0.45).toFloat().coerceIn(0f, 1f),
                genericMediaUri = o.optString("genericMediaUri", "").takeIf { it.isNotBlank() },
                genericMediaIsVideo = o.optBoolean("genericMediaIsVideo", false),
                customFontPath = o.optString("customFontPath", "").takeIf { it.isNotBlank() },
                activeSkinDir = o.optString("activeSkinDir", "").takeIf { it.isNotBlank() },
                keepScreenOn = o.optBoolean("keepScreenOn", true),
                forceLandscapeLock = o.optBoolean("forceLandscapeLock", false),
                sunBoostBrightness = o.optBoolean("sunBoostBrightness", false),
                nightPureBlackDim = o.optBoolean("nightPureBlackDim", false),
                antiBurnInShift = o.optBoolean("antiBurnInShift", true),
                bigNumberMode = o.optBoolean("bigNumberMode", false),
                tileScale = o.optDouble("tileScale", 1.0).toFloat().coerceIn(0.75f, 1.4f),
                visibleTiles = visSet,
                tilePositions = posMap,
                themeWallpapers = wpMap,
                modeRules = rulesMap,
                modeRulesEnabled = o.optBoolean("modeRulesEnabled", false)
            )
        }
    }
}
