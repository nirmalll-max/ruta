package dev.codesurgen.ruta

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ImageDecoder
import android.graphics.LinearGradient
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RadialGradient
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.RuntimeShader
import android.graphics.Shader
import android.graphics.SurfaceTexture
import android.graphics.SweepGradient
import android.graphics.Typeface
import android.graphics.drawable.AnimatedImageDrawable
import android.graphics.drawable.Drawable
import android.media.MediaPlayer
import android.net.Uri
import android.os.Build
import android.os.SystemClock
import android.view.MotionEvent
import android.view.Surface
import android.view.TextureView
import android.widget.FrameLayout
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin

/**
 * M2 + M3 + Feature Add-On: Layered Hardware-Accelerated Custom Speedometer View.
 * Hosts an optional muted looping TextureView video background underneath a crisp Canvas HUD
 * supporting 5 preset architectures, `CRIMSON_RAIN`, `INVERTED_NEON`, Figma PNG dial packs,
 * dynamic Spotify album cover card/backdrop, Google Maps Navigation HUD, draggable telemetry
 * tiles, Android 11+ safe downsampled blur fallback, OLED anti-burn-in shift, and PiP mode.
 */
class CustomClusterView(context: Context) : FrameLayout(context) {
    private val density = resources.displayMetrics.density
    private fun dp(v: Float) = v * density

    var config: ClusterThemeConfig = ClusterThemeConfig.load(context)
        set(value) {
            val mediaChanged = field.activeWallpaperUri() != value.activeWallpaperUri() ||
                field.genericMediaIsVideo != value.genericMediaIsVideo ||
                field.blurPx != value.blurPx
            val fontChanged = field.customFontPath != value.customFontPath
            val skinChanged = field.activeSkinDir != value.activeSkinDir
            field = value
            if (fontChanged) reloadFont()
            if (skinChanged) reloadSkin()
            if (mediaChanged) reloadWallpaperAsync()
            canvasView.invalidate()
        }

    var telemetry: TelemetrySnapshot = AppTelemetryHub.current
        set(value) {
            field = value
            if (value.speedKmh > peakSpeed) peakSpeed = value.speedKmh.toFloat()
        }

    var navPreview: NavPreview = NavPreview()
    var rangeVerdict: RangeVerdict? = null
    var artwork: ArtworkSnapshot = MediaArtworkBridge.current
    var dragTilesEnabled: Boolean = false
    var inPipMode: Boolean = false
        set(value) { field = value; canvasView.invalidate() }
    var onTileMoved: ((String, Float, Float) -> Unit)? = null
    var onRideModeTapped: (() -> Unit)? = null
    var onOpenStudio: (() -> Unit)? = null

    private val videoView = TextureView(context)
    private val canvasView = ClusterCanvas(context)
    private var mediaPlayer: MediaPlayer? = null
    private var videoSurface: Surface? = null
    private var activeVideoUri: String? = null

    private var wallpaperBitmap: Bitmap? = null
    private var wallpaperBlurred: Bitmap? = null
    private var animatedDrawable: Drawable? = null
    private var loadedWallpaperKey: String? = null
    private var loadedSkin: LoadedDialSkin? = null
    private var customTypeface: Typeface? = null
    private var halftoneBitmap: Bitmap? = null

    private var smoothedSpeed = 0f
    private var peakSpeed = 0f
    private var vinylAngle = 0f
    private var rainPhase = 0f
    private var pulsePhase = 0f
    private var lastFrameMs = 0L
    private var running = false
    private var dragTileId: String? = null
    private val clockFmt = SimpleDateFormat("HH:mm", Locale.getDefault())

    // Precomputed ~55 lightweight rain streak seeds for CRIMSON_RAIN
    private val rainDrops = Array(55) { i ->
        RainDrop(
            x = ((i * 73) % 100) / 100f,
            y = ((i * 37) % 100) / 100f,
            len = 0.05f + ((i * 19) % 10) * 0.008f,
            speed = 0.65f + ((i * 29) % 10) * 0.06f,
            alpha = 60 + ((i * 41) % 120)
        )
    }

    private data class RainDrop(var x: Float, var y: Float, val len: Float, val speed: Float, val alpha: Int)

    private val hitPrev = RectF()
    private val hitPlay = RectF()
    private val hitNext = RectF()
    private val hitRideMode = RectF()
    private val tileRects = HashMap<String, RectF>()

    private val frameTick = object : Runnable {
        override fun run() {
            if (!running) return
            val now = SystemClock.uptimeMillis()
            val dt = ((now - lastFrameMs).coerceIn(1L, 64L)) / 1000f
            lastFrameMs = now
            val targetSpeed = telemetry.speedKmh.toFloat().coerceIn(0f, 120f)
            smoothedSpeed += (targetSpeed - smoothedSpeed) * (1f - kotlin.math.exp(-7.5f * dt))
            if (artwork.playing && config.albumCardStyle == AlbumCardStyle.SPINNING_VINYL) {
                vinylAngle = (vinylAngle + 52f * dt) % 360f
            }
            pulsePhase = (pulsePhase + dt * (1.8f + smoothedSpeed * 0.03f)) % (2f * PI.toFloat())
            rainPhase = (rainPhase + dt)
            stepRain(dt)
            canvasView.invalidate()
            postDelayed(this, 16L)
        }
    }

    init {
        setBackgroundColor(Color.BLACK)
        videoView.visibility = GONE
        videoView.surfaceTextureListener = object : TextureView.SurfaceTextureListener {
            override fun onSurfaceTextureAvailable(surface: SurfaceTexture, width: Int, height: Int) {
                videoSurface = Surface(surface)
                startVideoIfConfigured()
            }
            override fun onSurfaceTextureSizeChanged(surface: SurfaceTexture, width: Int, height: Int) {}
            override fun onSurfaceTextureDestroyed(surface: SurfaceTexture): Boolean {
                stopVideo()
                videoSurface?.release()
                videoSurface = null
                return true
            }
            override fun onSurfaceTextureUpdated(surface: SurfaceTexture) {}
        }
        addView(videoView, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
        addView(canvasView, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
        reloadFont()
        reloadSkin()
        reloadWallpaperAsync()
    }

    fun onResume() {
        running = true
        lastFrameMs = SystemClock.uptimeMillis()
        (animatedDrawable as? AnimatedImageDrawable)?.start()
        startVideoIfConfigured()
        removeCallbacks(frameTick)
        post(frameTick)
    }

    fun onPause() {
        running = false
        removeCallbacks(frameTick)
        (animatedDrawable as? AnimatedImageDrawable)?.stop()
        runCatching { mediaPlayer?.pause() }
    }

    fun release() {
        onPause()
        stopVideo()
        recycleWallpaper()
        loadedSkin?.recycle()
        loadedSkin = null
        halftoneBitmap?.let { if (!it.isRecycled) it.recycle() }
        halftoneBitmap = null
    }

    fun resetPeakSpeed() {
        peakSpeed = telemetry.speedKmh.toFloat()
        canvasView.invalidate()
    }

    private fun reloadFont() {
        customTypeface = SkinPackManager.loadCustomFont(config.customFontPath)
    }

    private fun reloadSkin() {
        val old = loadedSkin
        loadedSkin = SkinPackManager.loadSkinBitmaps(config.activeSkinDir)
        old?.recycle()
    }

    private fun recycleWallpaper() {
        val oldBmp = wallpaperBitmap
        val oldBlur = wallpaperBlurred
        wallpaperBitmap = null
        wallpaperBlurred = null
        if (oldBmp != null && !oldBmp.isRecycled) oldBmp.recycle()
        if (oldBlur != null && !oldBlur.isRecycled) oldBlur.recycle()
        (animatedDrawable as? AnimatedImageDrawable)?.stop()
        animatedDrawable?.callback = null
        animatedDrawable = null
    }

    private fun reloadWallpaperAsync() {
        val uriStr = config.activeWallpaperUri()
        val blur = config.blurPx
        val isVideo = config.genericMediaIsVideo && uriStr == config.genericMediaUri
        val key = "$uriStr|$blur|$isVideo"
        if (key == loadedWallpaperKey) return
        loadedWallpaperKey = key

        if (isVideo && !uriStr.isNullOrBlank()) {
            recycleWallpaper()
            videoView.visibility = VISIBLE
            startVideoIfConfigured()
            return
        } else {
            stopVideo()
            videoView.visibility = GONE
        }

        if (uriStr.isNullOrBlank()) {
            recycleWallpaper()
            canvasView.invalidate()
            return
        }

        val ctx = context.applicationContext
        Thread({
            val uri = runCatching { Uri.parse(uriStr) }.getOrNull()
            if (uri == null) {
                Ui.post { recycleWallpaper(); canvasView.invalidate() }
                return@Thread
            }
            // Use ImageDecoder (always available on minSdk 30) with safe downsampling.
            val decoded = runCatching {
                val src = ImageDecoder.createSource(ctx.contentResolver, uri)
                val drawable = ImageDecoder.decodeDrawable(src) { decoder, info, _ ->
                    val maxDim = 1280
                    val w = info.size.width
                    val h = info.size.height
                    if (w > maxDim || h > maxDim) {
                        val scale = minOf(maxDim.toFloat() / w, maxDim.toFloat() / h)
                        decoder.setTargetSize(max(1, (w * scale).toInt()), max(1, (h * scale).toInt()))
                    }
                    decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
                }
                drawable
            }.getOrNull()

            if (decoded is AnimatedImageDrawable) {
                Ui.post {
                    recycleWallpaper()
                    animatedDrawable = decoded
                    decoded.callback = canvasView
                    decoded.repeatCount = AnimatedImageDrawable.REPEAT_INFINITE
                    if (running) decoded.start()
                    canvasView.invalidate()
                }
                return@Thread
            }

            val bmp = runCatching {
                val src = ImageDecoder.createSource(ctx.contentResolver, uri)
                ImageDecoder.decodeBitmap(src) { decoder, info, _ ->
                    val maxDim = 1280
                    val w = info.size.width
                    val h = info.size.height
                    if (w > maxDim || h > maxDim) {
                        val scale = minOf(maxDim.toFloat() / w, maxDim.toFloat() / h)
                        decoder.setTargetSize(max(1, (w * scale).toInt()), max(1, (h * scale).toInt()))
                    }
                    decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
                }
            }.getOrNull()

            val blurred = if (bmp != null) {
                val radius = max(3, (blur.coerceIn(0, 25) * 0.55f).roundToInt())
                MediaArtworkBridge.fastDownscaledBlur(bmp, 180, radius)
            } else null

            Ui.post {
                val old = wallpaperBitmap
                val oldB = wallpaperBlurred
                wallpaperBitmap = bmp
                wallpaperBlurred = blurred
                (animatedDrawable as? AnimatedImageDrawable)?.stop()
                animatedDrawable = null
                if (old != null && old !== bmp && !old.isRecycled) old.recycle()
                if (oldB != null && oldB !== blurred && !oldB.isRecycled) oldB.recycle()
                canvasView.invalidate()
            }
        }, "RutaWallpaper").apply { isDaemon = true }.start()
    }

    private fun startVideoIfConfigured() {
        val uriStr = config.genericMediaUri
        if (!config.genericMediaIsVideo || uriStr.isNullOrBlank()) return
        val surf = videoSurface ?: return
        if (mediaPlayer != null && activeVideoUri == uriStr) {
            runCatching { if (running) mediaPlayer?.start() }
            return
        }
        stopVideo()
        activeVideoUri = uriStr
        runCatching {
            val mp = MediaPlayer().apply {
                setSurface(surf)
                setDataSource(context, Uri.parse(uriStr))
                isLooping = true
                setVolume(0f, 0f)
                setOnPreparedListener {
                    if (running) runCatching { it.start() }
                }
                setOnErrorListener { _, _, _ ->
                    stopVideo()
                    true
                }
                prepareAsync()
            }
            mediaPlayer = mp
        }
    }

    private fun stopVideo() {
        runCatching {
            mediaPlayer?.stop()
            mediaPlayer?.release()
        }
        mediaPlayer = null
        activeVideoUri = null
    }

    private fun stepRain(dt: Float) {
        if (!config.cinematicEffectsEnabled || !config.rainEffectsEnabled) return
        val speedFactor = 1f + (smoothedSpeed / 100f) * 1.45f
        val slantX = 0.22f + (smoothedSpeed / 100f) * 0.14f
        for (d in rainDrops) {
            d.y += d.speed * speedFactor * dt
            d.x -= slantX * d.speed * speedFactor * dt
            if (d.y > 1.08f || d.x < -0.1f) {
                d.y = -0.06f
                d.x = ((d.x + 1.25f) % 1.15f)
            }
        }
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        val x = event.x
        val y = event.y
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                if (config.albumCardVisible && !inPipMode) {
                    if (hitPrev.contains(x, y)) { MediaArtworkBridge.control(MediaAction.PREVIOUS); return true }
                    if (hitPlay.contains(x, y)) { MediaArtworkBridge.control(MediaAction.PLAY_PAUSE); return true }
                    if (hitNext.contains(x, y)) { MediaArtworkBridge.control(MediaAction.NEXT); return true }
                }
                if (hitRideMode.contains(x, y) && !dragTilesEnabled) {
                    onRideModeTapped?.invoke()
                    return true
                }
                if (dragTilesEnabled) {
                    val found = tileRects.entries.firstOrNull { it.value.contains(x, y) }?.key
                    if (found != null) {
                        dragTileId = found
                        parent?.requestDisallowInterceptTouchEvent(true)
                        return true
                    }
                }
            }
            MotionEvent.ACTION_MOVE -> {
                val id = dragTileId ?: return super.onTouchEvent(event)
                if (width > 0 && height > 0) {
                    val nx = (x / width).coerceIn(0.08f, 0.92f)
                    val ny = (y / height).coerceIn(0.08f, 0.92f)
                    onTileMoved?.invoke(id, nx, ny)
                    canvasView.invalidate()
                    return true
                }
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                if (dragTileId != null) {
                    dragTileId = null
                    parent?.requestDisallowInterceptTouchEvent(false)
                    return true
                }
            }
        }
        return super.onTouchEvent(event)
    }

    private fun ensureHalftoneBitmap(): Bitmap {
        halftoneBitmap?.let { if (!it.isRecycled) return it }
        val size = 256
        val bmp = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
        val c = Canvas(bmp)
        val p = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
        val step = 12f
        var y = 0f
        var row = 0
        while (y < size) {
            var x = if (row % 2 == 0) 0f else step / 2f
            while (x < size) {
                val fy = (y / size) // stronger toward bottom
                val distEdge = max(0f, abs(x / size - 0.5f) * 2f)
                val strength = (fy * (0.45f + distEdge * 0.65f)).coerceIn(0f, 1f)
                if (strength > 0.12f) {
                    val rad = (1.1f + strength * 3.1f)
                    p.color = if (x < size / 2f) 0xFF29E8D9.toInt() else 0xFFF046A8.toInt()
                    p.alpha = (strength * 95).toInt()
                    c.drawCircle(x, y, rad, p)
                }
                x += step
            }
            y += step
            row++
        }
        halftoneBitmap = bmp
        return bmp
    }

    private inner class ClusterCanvas(context: Context) : android.view.View(context) {
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
        private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG)
        private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
        private val path = Path()
        private val rect = RectF()
        private val srcRect = Rect()
        private val dstRect = RectF()
        private val matrix = Matrix()
        private var agslShader: Any? = null

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            val w = width.toFloat()
            val h = height.toFloat()
            if (w <= 0f || h <= 0f) return

            val effectivePreset = config.effectivePreset(telemetry.clusterContextMode)
            val isLandscapeView = w > h || config.orientation == CockpitOrientation.LANDSCAPE_SMART_FIT

            // OLED subtle anti-burn-in pixel shift (1-3 px periodically)
            val shiftSec = (SystemClock.uptimeMillis() / 12_000L)
            val burnX = if (config.antiBurnInShift) ((shiftSec % 5L) - 2L).toFloat() else 0f
            val burnY = if (config.antiBurnInShift) (((shiftSec / 5L) % 3L) - 1L).toFloat() else 0f

            // Layer 1: Backdrop (Dynamic album art -> Video transparent -> Wallpaper/Smart-fit -> Procedural gradient)
            drawBackdrop(canvas, w, h, effectivePreset, isLandscapeView)

            // Layer 2: Weather/time tint + Scrim + Vignette
            drawAtmosphereAndScrim(canvas, w, h, effectivePreset)

            // Layer 3: Theme-specific live atmospheric effects (Rain / Halftone / Optional AGSL glow)
            if (config.cinematicEffectsEnabled && !inPipMode) {
                if (effectivePreset == GaugePreset.CRIMSON_RAIN && config.rainEffectsEnabled) {
                    drawCrimsonRain(canvas, w, h)
                }
                if (effectivePreset == GaugePreset.INVERTED_NEON && config.halftoneEffectsEnabled) {
                    drawNeonHalftone(canvas, w, h)
                }
            }
            if (config.gpuGlowEnabled && !config.daylightContrastBoost && !inPipMode) {
                drawSpeedGlow(canvas, w, h, effectivePreset)
            }

            canvas.save()
            canvas.translate(burnX, burnY)

            if (inPipMode) {
                drawPipCompact(canvas, w, h, effectivePreset)
                canvas.restore()
                return
            }

            // Compute safe dial anchor based on preset & Portrait Cockpit (default) vs Landscape Smart-Fit
            val (dialCx, dialCy, dialR) = computeDialGeometry(w, h, effectivePreset, isLandscapeView)

            // Layer 4: Speedometer Dial (Figma custom pack if set, else preset architecture)
            val skin = loadedSkin
            if (skin != null && skin.dialPlate != null) {
                drawFigmaSkin(canvas, skin, dialCx, dialCy, dialR)
            } else {
                when (effectivePreset) {
                    GaugePreset.CRIMSON_RAIN -> drawCrimsonRainGauge(canvas, dialCx, dialCy, dialR)
                    GaugePreset.INVERTED_NEON -> drawInvertedNeonGauge(canvas, dialCx, dialCy, dialR)
                    GaugePreset.ANALOG_CLASSIC -> drawAnalogClassic(canvas, dialCx, dialCy, dialR, isLandscapeView, w)
                    GaugePreset.RETRO_RIBBON -> drawRetroRibbon(canvas, w, h, dialCx, dialCy)
                    GaugePreset.SPORT_F1_ARC -> drawSportF1Arc(canvas, dialCx, dialCy, dialR)
                    GaugePreset.MINIMAL_OLED -> drawMinimalOled(canvas, dialCx, dialCy, dialR, w, h)
                    GaugePreset.CYBERPUNK_HUD -> drawCyberpunkHud(canvas, dialCx, dialCy, dialR, w, h)
                }
            }

            // Layer 5: Floating Telemetry Tiles
            drawFloatingTiles(canvas, w, h, effectivePreset)

            // Layer 6: Navigation HUD Card (Google Maps / Demo cue)
            if (config.navHudVisible && navPreview.hasRoute) {
                drawNavHud(canvas, w, h, effectivePreset)
            }

            // Layer 7: Spotify Album Cover / Now Playing Card
            if (config.albumCardVisible && artwork.hasSession) {
                drawAlbumCard(canvas, w, h, effectivePreset)
            }

            canvas.restore()

            // Night-mode pure black extra dimming overlay
            if (config.nightPureBlackDim) {
                paint.shader = null
                paint.style = Paint.Style.FILL
                paint.color = Color.argb(120, 0, 0, 0)
                canvas.drawRect(0f, 0f, w, h, paint)
            }
        }

        private fun drawBackdrop(canvas: Canvas, w: Float, h: Float, preset: GaugePreset, isLandscape: Boolean) {
            // Dynamic album art backdrop while playing
            if (config.mediaBackdropEnabled && artwork.playing && artwork.blurredBackdrop != null) {
                val b = artwork.blurredBackdrop!!
                if (!b.isRecycled) {
                    drawCoverBitmap(canvas, b, w, h, 1f, 0.5f, 0.5f)
                    return
                }
            }
            if (config.genericMediaIsVideo && videoView.visibility == VISIBLE && mediaPlayer != null) {
                // Leave transparent so TextureView shows cleanly behind HUD
                return
            }
            val anim = animatedDrawable
            if (anim != null) {
                anim.setBounds(0, 0, w.toInt(), h.toInt())
                anim.draw(canvas)
                return
            }
            val bmp = wallpaperBitmap
            if (bmp != null && !bmp.isRecycled) {
                val bind = config.activeWallpaperBinding()
                if (isLandscape && bmp.height > bmp.width) {
                    // Landscape Smart-Fit: blurred color-matched fill across width + crisp focal image
                    val bg = wallpaperBlurred ?: bmp
                    drawCoverBitmap(canvas, bg, w, h, 1.08f, 0.5f, 0.5f)
                    paint.shader = null
                    paint.style = Paint.Style.FILL
                    paint.color = Color.argb(90, 0, 0, 0)
                    canvas.drawRect(0f, 0f, w, h, paint)

                    val fitH = h * bind.zoom.coerceIn(0.8f, 1.5f)
                    val fitW = fitH * (bmp.width.toFloat() / bmp.height.toFloat())
                    val centerX = when (preset) {
                        GaugePreset.CRIMSON_RAIN -> if (config.crimsonDialOnRight) w * 0.28f else w * 0.72f
                        GaugePreset.INVERTED_NEON -> w * 0.34f
                        else -> w * bind.focalOffsetX
                    }
                    val left = centerX - fitW / 2f
                    val top = (h - fitH) * bind.focalOffsetY
                    dstRect.set(left, top, left + fitW, top + fitH)
                    canvas.drawBitmap(bmp, null, dstRect, paint)
                } else {
                    drawCoverBitmap(canvas, bmp, w, h, bind.zoom, bind.focalOffsetX, bind.focalOffsetY)
                }
                return
            }
            // Clean procedural fallback gradients (no committed copyrighted art required!)
            paint.style = Paint.Style.FILL
            when (preset) {
                GaugePreset.CRIMSON_RAIN -> {
                    paint.shader = LinearGradient(
                        0f, 0f, 0f, h,
                        intArrayOf(0xFFC4141B.toInt(), 0xFF7D080D.toInt(), 0xFF0E0304.toInt()),
                        floatArrayOf(0f, 0.52f, 1f),
                        Shader.TileMode.CLAMP
                    )
                }
                GaugePreset.INVERTED_NEON -> {
                    paint.shader = LinearGradient(
                        0f, 0f, 0f, h,
                        intArrayOf(0xFF1C2344.toInt(), 0xFF6B77B3.toInt(), 0xFF4B5489.toInt()),
                        floatArrayOf(0f, 0.55f, 1f),
                        Shader.TileMode.CLAMP
                    )
                }
                GaugePreset.MINIMAL_OLED -> {
                    paint.shader = null
                    paint.color = Color.BLACK
                }
                GaugePreset.CYBERPUNK_HUD -> {
                    paint.shader = LinearGradient(
                        0f, 0f, w, h,
                        intArrayOf(0xFF07131B.toInt(), 0xFF10192D.toInt(), 0xFF1D0D25.toInt()),
                        null, Shader.TileMode.CLAMP
                    )
                }
                else -> {
                    paint.shader = LinearGradient(
                        0f, 0f, 0f, h,
                        intArrayOf(0xFF141B18.toInt(), 0xFF0D1110.toInt(), 0xFF050706.toInt()),
                        null, Shader.TileMode.CLAMP
                    )
                }
            }
            canvas.drawRect(0f, 0f, w, h, paint)
            paint.shader = null
        }

        private fun drawCoverBitmap(canvas: Canvas, bmp: Bitmap, w: Float, h: Float, zoom: Float, fx: Float, fy: Float) {
            val bw = bmp.width.toFloat()
            val bh = bmp.height.toFloat()
            val scale = max(w / bw, h / bh) * zoom.coerceIn(0.6f, 3f)
            val dw = bw * scale
            val dh = bh * scale
            val left = -(dw - w) * fx.coerceIn(0f, 1f)
            val top = -(dh - h) * fy.coerceIn(0f, 1f)
            dstRect.set(left, top, left + dw, top + dh)
            srcRect.set(0, 0, bmp.width, bmp.height)
            paint.alpha = 255
            paint.shader = null
            canvas.drawBitmap(bmp, srcRect, dstRect, paint)
        }

        private fun drawAtmosphereAndScrim(canvas: Canvas, w: Float, h: Float, preset: GaugePreset) {
            // Optional Time & Weather-Reactive Backdrop tint
            if (config.weatherReactiveBackdrop && preset != GaugePreset.MINIMAL_OLED) {
                val hour = Calendar.getInstance().get(Calendar.HOUR_OF_DAY)
                val wx = WeatherClient.latest
                val tint = when {
                    wx != null && wx.rainChancePct >= 55 -> Color.argb(45, 22, 42, 72)
                    hour in 17..19 -> Color.argb(38, 255, 110, 48) // sunset warmth
                    hour >= 20 || hour <= 5 -> Color.argb(55, 8, 12, 24) // night deepening
                    else -> Color.TRANSPARENT
                }
                if (tint != Color.TRANSPARENT) {
                    paint.shader = null
                    paint.style = Paint.Style.FILL
                    paint.color = tint
                    canvas.drawRect(0f, 0f, w, h, paint)
                }
            }

            // Readability scrim (boosted to >=68% when Daylight Contrast Boost is ON)
            val scrimA = (config.effectiveScrimAlpha() * 255).roundToInt()
            if (scrimA > 0) {
                paint.shader = null
                paint.style = Paint.Style.FILL
                paint.color = Color.argb(scrimA, 0, 0, 0)
                canvas.drawRect(0f, 0f, w, h, paint)
            }

            // Soft radial vignette
            if (config.vignetteEnabled) {
                paint.style = Paint.Style.FILL
                paint.shader = RadialGradient(
                    w / 2f, h * 0.48f, max(w, h) * 0.68f,
                    intArrayOf(Color.TRANSPARENT, Color.argb(150, 0, 0, 0)),
                    floatArrayOf(0.55f, 1f),
                    Shader.TileMode.CLAMP
                )
                canvas.drawRect(0f, 0f, w, h, paint)
                paint.shader = null
            }
        }

        private fun drawCrimsonRain(canvas: Canvas, w: Float, h: Float) {
            val slant = dp(18f) + (smoothedSpeed / 100f) * dp(24f)
            strokePaint.strokeCap = Paint.Cap.ROUND
            strokePaint.strokeWidth = dp(1.35f)
            for (d in rainDrops) {
                val x1 = d.x * w
                val y1 = d.y * h
                val lenPx = d.len * h * (1f + smoothedSpeed / 180f)
                strokePaint.color = Color.argb(d.alpha, 255, 225, 226)
                canvas.drawLine(x1, y1, x1 - slant * (lenPx / max(h * 0.1f, 1f)), y1 + lenPx, strokePaint)
            }
        }

        private fun drawNeonHalftone(canvas: Canvas, w: Float, h: Float) {
            val bmp = ensureHalftoneBitmap()
            val stripH = h * 0.34f
            dstRect.set(0f, h - stripH, w, h)
            paint.shader = null
            paint.alpha = 185
            canvas.drawBitmap(bmp, null, dstRect, paint)
            paint.alpha = 255
        }

        private fun drawSpeedGlow(canvas: Canvas, w: Float, h: Float, preset: GaugePreset) {
            val highSpeed = smoothedSpeed >= ClusterThemeConfig.HIGH_SPEED_GLOW_KMH
            val lowBat = (telemetry.totalSoc ?: 100.0) < 20.0
            val pulse = 0.55f + 0.45f * sin(pulsePhase)
            val baseColor = when {
                lowBat -> 0xFFFF1F2A.toInt()
                preset == GaugePreset.CRIMSON_RAIN -> 0xFFFF1F2A.toInt()
                preset == GaugePreset.INVERTED_NEON -> if (highSpeed) 0xFFE62028.toInt() else 0xFF7B4BFF.toInt()
                else -> config.accentColor
            }
            // Optional AGSL RuntimeShader edge glow on Android 13+ (API 33+)
            if (Build.VERSION.SDK_INT >= 33 && (highSpeed || lowBat)) {
                val shader = (agslShader as? RuntimeShader) ?: runCatching {
                    RuntimeShader(
                        """
                        uniform float2 size;
                        uniform float intensity;
                        uniform float4 glowColor;
                        half4 main(float2 coord) {
                            float2 uv = coord / size;
                            float edge = min(min(uv.x, 1.0 - uv.x), min(uv.y, 1.0 - uv.y));
                            float g = smoothstep(0.16, 0.0, edge) * intensity;
                            return half4(glowColor.rgb * g, g * 0.45);
                        }
                        """.trimIndent()
                    )
                }.getOrNull()?.also { agslShader = it }
                if (shader != null) {
                    shader.setFloatUniform("size", w, h)
                    shader.setFloatUniform("intensity", if (lowBat) 0.85f * pulse else 0.55f + 0.35f * pulse)
                    shader.setFloatUniform(
                        "glowColor",
                        Color.red(baseColor) / 255f,
                        Color.green(baseColor) / 255f,
                        Color.blue(baseColor) / 255f,
                        1f
                    )
                    paint.shader = shader
                    paint.style = Paint.Style.FILL
                    canvas.drawRect(0f, 0f, w, h, paint)
                    paint.shader = null
                    return
                }
            }
            // Smooth radial gradient fallback on Android 11–12
            if (highSpeed || lowBat) {
                paint.style = Paint.Style.FILL
                val a = ((if (lowBat) 55 else 42) * pulse).toInt().coerceIn(0, 90)
                paint.shader = RadialGradient(
                    w / 2f, h * 0.42f, max(w, h) * 0.58f,
                    intArrayOf(Color.TRANSPARENT, Color.argb(a, Color.red(baseColor), Color.green(baseColor), Color.blue(baseColor))),
                    floatArrayOf(0.55f, 1f),
                    Shader.TileMode.CLAMP
                )
                canvas.drawRect(0f, 0f, w, h, paint)
                paint.shader = null
            }
        }

        private fun computeDialGeometry(w: Float, h: Float, preset: GaugePreset, isLandscape: Boolean): Triple<Float, Float, Float> {
            val baseR = min(w, h) * if (isLandscape) 0.34f else 0.35f
            return when (preset) {
                GaugePreset.CRIMSON_RAIN -> {
                    if (isLandscape) {
                        val cx = if (config.crimsonDialOnRight) w * 0.72f else w * 0.28f
                        Triple(cx, h * 0.48f, baseR)
                    } else {
                        // Portrait Cockpit: upper 45% open rain zone
                        Triple(w * 0.5f, h * 0.30f, min(w * 0.34f, h * 0.19f))
                    }
                }
                GaugePreset.INVERTED_NEON -> {
                    if (isLandscape) {
                        Triple(w * 0.70f, h * 0.48f, baseR)
                    } else {
                        // Portrait Cockpit: keep top skyline clear; ring in middle/lower sky above Spotify card
                        Triple(w * 0.5f, h * 0.52f, min(w * 0.36f, h * 0.20f))
                    }
                }
                else -> {
                    if (isLandscape) Triple(w * 0.5f, h * 0.49f, baseR)
                    else Triple(w * 0.5f, h * 0.40f, min(w * 0.36f, h * 0.21f))
                }
            }
        }

        private fun drawPipCompact(canvas: Canvas, w: Float, h: Float, preset: GaugePreset) {
            val accent = when (preset) {
                GaugePreset.CRIMSON_RAIN -> 0xFFFF1F2A.toInt()
                GaugePreset.INVERTED_NEON -> 0xFF29E8D9.toInt()
                else -> config.accentColor
            }
            val cx = w / 2f
            val cy = h / 2f
            val r = min(w, h) * 0.42f
            rect.set(cx - r, cy - r, cx + r, cy + r)
            strokePaint.strokeWidth = dp(5f)
            strokePaint.strokeCap = Paint.Cap.ROUND
            strokePaint.color = Color.argb(90, 255, 255, 255)
            canvas.drawArc(rect, 150f, 240f, false, strokePaint)
            strokePaint.color = if (smoothedSpeed >= ClusterThemeConfig.HIGH_SPEED_GLOW_KMH) 0xFFE62028.toInt() else accent
            canvas.drawArc(rect, 150f, 240f * (smoothedSpeed / ClusterThemeConfig.DIAL_MAX_KMH).coerceIn(0f, 1f), false, strokePaint)

            textPaint.typeface = customTypeface ?: Fonts.bold
            textPaint.textAlign = Paint.Align.CENTER
            textPaint.textSize = min(w, h) * 0.34f
            textPaint.color = Color.WHITE
            canvas.drawText(smoothedSpeed.roundToInt().toString(), cx, cy + textPaint.textSize * 0.28f, textPaint)
            textPaint.textSize = min(w, h) * 0.11f
            textPaint.color = Color.argb(200, 220, 220, 220)
            val bat = telemetry.totalSoc?.roundToInt()?.let { "$it%" } ?: "--"
            canvas.drawText("km/h · $bat", cx, cy + r * 0.72f, textPaint)
        }

        // ------------------------------------------------------------------ THEME A: CRIMSON_RAIN
        private fun drawCrimsonRainGauge(canvas: Canvas, cx: Float, cy: Float, r: Float) {
            val strokeBoost = if (config.daylightContrastBoost) 1.35f else 1f
            val highSpeed = smoothedSpeed >= ClusterThemeConfig.HIGH_SPEED_GLOW_KMH
            val lowBat = (telemetry.totalSoc ?: 100.0) < 20.0
            val pulse = 0.6f + 0.4f * sin(pulsePhase)

            // Breathing crimson glow halo behind speed readout
            if (!config.daylightContrastBoost || highSpeed || lowBat) {
                val glowA = ((if (highSpeed || lowBat) 115 else 58) * pulse).toInt().coerceIn(0, 145)
                paint.style = Paint.Style.FILL
                paint.shader = RadialGradient(
                    cx, cy, r * 1.15f,
                    intArrayOf(Color.argb(glowA, 255, 31, 42), Color.TRANSPARENT),
                    null, Shader.TileMode.CLAMP
                )
                canvas.drawCircle(cx, cy, r * 1.15f, paint)
                paint.shader = null
            }

            // Glass backing disc
            paint.style = Paint.Style.FILL
            paint.color = Color.argb(178, 15, 3, 4)
            canvas.drawCircle(cx, cy, r * 1.03f, paint)

            // Angular tactical 240° sweep arc (0-100 km/h)
            val start = 150f
            val sweep = 240f
            rect.set(cx - r, cy - r, cx + r, cy + r)
            strokePaint.strokeWidth = dp(8f) * strokeBoost
            strokePaint.strokeCap = Paint.Cap.BUTT
            strokePaint.color = 0x554D0E12
            canvas.drawArc(rect, start, sweep, false, strokePaint)

            // Redline zone (>= 70 km/h)
            strokePaint.strokeWidth = dp(4f) * strokeBoost
            strokePaint.color = 0xCCFF1F2A.toInt()
            canvas.drawArc(rect, start + sweep * 0.70f, sweep * 0.30f, false, strokePaint)

            // Active speed arc
            val frac = (smoothedSpeed / ClusterThemeConfig.DIAL_MAX_KMH).coerceIn(0f, 1f)
            strokePaint.strokeWidth = dp(8.5f) * strokeBoost
            strokePaint.color = 0xFFFF1F2A.toInt()
            canvas.drawArc(rect, start, sweep * frac, false, strokePaint)

            // Crisp major ticks every 10 km/h + minor every 5 km/h
            for (v in 0..100 step 5) {
                val major = v % 10 == 0
                val ang = Math.toRadians((start + sweep * (v / 100f)).toDouble())
                val c = cos(ang).toFloat()
                val s = sin(ang).toFloat()
                val rOut = r - dp(10f)
                val rIn = rOut - if (major) dp(12f) else dp(6f)
                strokePaint.strokeWidth = if (major) dp(2.2f) else dp(1.2f)
                strokePaint.color = if (v >= 70) 0xFFFF1F2A.toInt() else if (v <= smoothedSpeed) 0xFFFFF2F2.toInt() else 0x88DDA0A3.toInt()
                canvas.drawLine(cx + c * rOut, cy + s * rOut, cx + c * rIn, cy + s * rIn, strokePaint)
                if (major && v % 20 == 0) {
                    val nr = rIn - dp(16f)
                    textPaint.typeface = customTypeface ?: Fonts.semibold
                    textPaint.textSize = dp(11f)
                    textPaint.textAlign = Paint.Align.CENTER
                    textPaint.color = if (v >= 70) 0xFFFF1F2A.toInt() else 0xFFDDA0A3.toInt()
                    canvas.drawText(v.toString(), cx + c * nr, cy + s * nr + dp(4f), textPaint)
                }
            }

            // Razor needle with screen-space drop shadow
            val nAngle = start + sweep * frac
            drawNeedleWithShadow(canvas, cx, cy, nAngle, r * 0.86f, 0xFFFF1F2A.toInt(), dp(3.5f))

            // Speed readout with dark shadow #140203
            val digitsSize = if (config.bigNumberMode) r * 0.72f else r * 0.58f
            textPaint.typeface = customTypeface ?: Fonts.bold
            textPaint.textAlign = Paint.Align.CENTER
            textPaint.textSize = digitsSize
            val speedStr = smoothedSpeed.roundToInt().toString()
            textPaint.color = 0xFF140203.toInt()
            canvas.drawText(speedStr, cx + dp(2f), cy + r * 0.24f + dp(3f), textPaint)
            textPaint.color = 0xFFFFF2F2.toInt()
            canvas.drawText(speedStr, cx, cy + r * 0.24f, textPaint)

            textPaint.textSize = dp(12f)
            textPaint.color = 0xFFDDA0A3.toInt()
            canvas.drawText("KM/H", cx, cy + r * 0.41f, textPaint)

            // Front / Rear battery bars (#FF2430 / #FF7043) inside lower rim
            drawDualBatteryBars(canvas, cx - r * 0.62f, cy + r * 0.56f, r * 1.24f, dp(6f), 0xFFFF2430.toInt(), 0xFFFF7043.toInt(), 0xFFDDA0A3.toInt())
        }

        // ------------------------------------------------------------------ THEME B: INVERTED_NEON
        private fun drawInvertedNeonGauge(canvas: Canvas, cx: Float, cy: Float, r: Float) {
            val strokeBoost = if (config.daylightContrastBoost) 1.35f else 1f
            val highSpeed = smoothedSpeed >= ClusterThemeConfig.HIGH_SPEED_GLOW_KMH
            val frac = (smoothedSpeed / ClusterThemeConfig.DIAL_MAX_KMH).coerceIn(0f, 1f)

            // Glass card circle rgba(19, 22, 48, 0.65)
            paint.style = Paint.Style.FILL
            paint.color = Color.argb(166, 19, 22, 48)
            canvas.drawCircle(cx, cy, r * 1.04f, paint)

            val start = 150f
            val sweep = 240f
            rect.set(cx - r, cy - r, cx + r, cy + r)

            // Base split track
            strokePaint.strokeWidth = dp(10f) * strokeBoost
            strokePaint.strokeCap = Paint.Cap.ROUND
            strokePaint.shader = null
            strokePaint.color = 0x5529E8D9
            canvas.drawArc(rect, start, sweep, false, strokePaint)

            // Multi-stop SweepGradient (cyan -> violet -> magenta)
            val neonSweep = SweepGradient(
                cx, cy,
                intArrayOf(0xFF29E8D9.toInt(), 0xFF7B4BFF.toInt(), 0xFFF046A8.toInt(), 0xFFE62028.toInt(), 0xFF29E8D9.toInt()),
                floatArrayOf(0f, 0.32f, 0.58f, 0.78f, 1f)
            )
            matrix.setRotate(start - 20f, cx, cy)
            neonSweep.setLocalMatrix(matrix)
            strokePaint.shader = neonSweep
            strokePaint.strokeWidth = dp(11f) * strokeBoost
            canvas.drawArc(rect, start, sweep * frac, false, strokePaint)
            strokePaint.shader = null

            // Redline accent above 70 km/h
            strokePaint.strokeWidth = dp(3.5f) * strokeBoost
            strokePaint.color = if (highSpeed) 0xFFE62028.toInt() else 0x88E62028.toInt()
            val innerR = r - dp(12f)
            rect.set(cx - innerR, cy - innerR, cx + innerR, cy + innerR)
            canvas.drawArc(rect, start + sweep * 0.70f, sweep * 0.30f, false, strokePaint)

            // Speed tip indicator dot
            val tipRad = Math.toRadians((start + sweep * frac).toDouble())
            paint.style = Paint.Style.FILL
            paint.color = if (highSpeed) 0xFFE62028.toInt() else 0xFF29E8D9.toInt()
            canvas.drawCircle(cx + cos(tipRad).toFloat() * r, cy + sin(tipRad).toFloat() * r, dp(6.5f), paint)

            // Speed digits with subtle RGB chromatic aberration >= 55 km/h (off when Daylight Contrast Boost is ON)
            val speedStr = smoothedSpeed.roundToInt().toString()
            val digitsSize = if (config.bigNumberMode) r * 0.76f else r * 0.62f
            textPaint.typeface = customTypeface ?: Fonts.bold
            textPaint.textAlign = Paint.Align.CENTER
            textPaint.textSize = digitsSize
            val yBase = cy + r * 0.19f
            if (!config.daylightContrastBoost && smoothedSpeed >= ClusterThemeConfig.CHROMATIC_START_KMH) {
                textPaint.color = Color.argb(185, 41, 232, 217) // cyan -2px
                canvas.drawText(speedStr, cx - dp(2f), yBase, textPaint)
                textPaint.color = Color.argb(185, 240, 70, 168) // magenta +2px
                canvas.drawText(speedStr, cx + dp(2f), yBase, textPaint)
            }
            textPaint.color = 0xFFF8F9FF.toInt()
            canvas.drawText(speedStr, cx, yBase, textPaint)

            textPaint.textSize = dp(12f)
            textPaint.color = 0xFF29E8D9.toInt()
            canvas.drawText("KM/H", cx, cy + r * 0.36f, textPaint)

            // Crisp rounded dual battery bars (cyan = Front, magenta = Rear)
            drawDualBatteryBars(canvas, cx - r * 0.62f, cy + r * 0.54f, r * 1.24f, dp(7f), 0xFF29E8D9.toInt(), 0xFFF046A8.toInt(), 0xFFF8F9FF.toInt())
        }

        // ------------------------------------------------------------------ 5 BASE PRESETS
        private fun drawAnalogClassic(canvas: Canvas, cx: Float, cy: Float, r: Float, isLandscape: Boolean, w: Float) {
            val useTwin = config.twinDialEnabled && isLandscape
            val leftCx = if (useTwin) w * 0.33f else cx
            val dialR = if (useTwin) r * 0.86f else r
            val start = 150f
            val sweep = 240f
            paint.style = Paint.Style.FILL
            paint.color = Color.argb(180, 12, 14, 16)
            canvas.drawCircle(leftCx, cy, dialR * 1.04f, paint)

            rect.set(leftCx - dialR, cy - dialR, leftCx + dialR, cy + dialR)
            strokePaint.strokeCap = Paint.Cap.ROUND
            strokePaint.strokeWidth = dp(4f)
            strokePaint.color = Color.argb(110, 255, 255, 255)
            canvas.drawArc(rect, start, sweep, false, strokePaint)
            strokePaint.color = 0xFFE53935.toInt()
            canvas.drawArc(rect, start + sweep * 0.70f, sweep * 0.30f, false, strokePaint)

            for (v in 0..100 step 5) {
                val major = v % 10 == 0
                val ang = Math.toRadians((start + sweep * (v / 100f)).toDouble())
                val c = cos(ang).toFloat(); val s = sin(ang).toFloat()
                val r1 = dialR - dp(8f)
                val r2 = r1 - if (major) dp(12f) else dp(6f)
                strokePaint.strokeWidth = if (major) dp(2f) else dp(1f)
                strokePaint.color = if (v >= 70) 0xFFE53935.toInt() else Color.WHITE
                canvas.drawLine(leftCx + c * r1, cy + s * r1, leftCx + c * r2, cy + s * r2, strokePaint)
                if (major) {
                    val nr = r2 - dp(15f)
                    textPaint.typeface = customTypeface ?: Fonts.medium
                    textPaint.textSize = dp(10.5f)
                    textPaint.textAlign = Paint.Align.CENTER
                    textPaint.color = if (v >= 70) 0xFFE53935.toInt() else 0xFFDDE2DC.toInt()
                    canvas.drawText(v.toString(), leftCx + c * nr, cy + s * nr + dp(4f), textPaint)
                }
            }

            // Peak-speed ghost marker
            val peakFrac = (peakSpeed / 100f).coerceIn(0f, 1f)
            val pa = Math.toRadians((start + sweep * peakFrac).toDouble())
            paint.color = 0x88FFFFFF.toInt()
            canvas.drawCircle(leftCx + cos(pa).toFloat() * (dialR - dp(2f)), cy + sin(pa).toFloat() * (dialR - dp(2f)), dp(4f), paint)

            // Damped needle with screen-space shadow
            val nAngle = start + sweep * (smoothedSpeed / 100f).coerceIn(0f, 1f)
            drawNeedleWithShadow(canvas, leftCx, cy, nAngle, dialR * 0.85f, config.accentColor, dp(3.5f))

            textPaint.typeface = customTypeface ?: Fonts.bold
            textPaint.textAlign = Paint.Align.CENTER
            textPaint.textSize = dialR * 0.42f
            textPaint.color = Color.WHITE
            canvas.drawText(smoothedSpeed.roundToInt().toString(), leftCx, cy + dialR * 0.50f, textPaint)
            textPaint.textSize = dp(11f)
            textPaint.color = Color.LTGRAY
            canvas.drawText("km/h", leftCx, cy + dialR * 0.65f, textPaint)

            if (useTwin) {
                val rCx = w * 0.67f
                paint.style = Paint.Style.FILL
                paint.color = Color.argb(180, 12, 14, 16)
                canvas.drawCircle(rCx, cy, dialR * 1.04f, paint)
                val fPct = (telemetry.frontSoc ?: 0.0).toFloat() / 100f
                val bPct = (telemetry.rearSoc ?: 0.0).toFloat() / 100f
                rect.set(rCx - dialR * 0.88f, cy - dialR * 0.88f, rCx + dialR * 0.88f, cy + dialR * 0.88f)
                strokePaint.strokeWidth = dp(10f)
                strokePaint.color = 0x33FFFFFF
                canvas.drawArc(rect, 150f, 100f, false, strokePaint)
                canvas.drawArc(rect, 30f, -100f, false, strokePaint)
                strokePaint.color = Theme.batteryColor(telemetry.frontSoc)
                canvas.drawArc(rect, 150f, 100f * fPct, false, strokePaint)
                strokePaint.color = Theme.batteryColor(telemetry.rearSoc)
                canvas.drawArc(rect, 30f, -100f * bPct, false, strokePaint)
                textPaint.textSize = dialR * 0.30f
                textPaint.color = Color.WHITE
                canvas.drawText("${telemetry.rangeKm?.roundToInt() ?: "--"} km", rCx, cy + dp(6f), textPaint)
                textPaint.textSize = dp(12f)
                textPaint.color = Color.LTGRAY
                canvas.drawText("${telemetry.tempC?.let { String.format(Locale.US, "%.1f°C", it) } ?: "--°C"}", rCx, cy + dp(28f), textPaint)
            }
        }

        private fun drawRetroRibbon(canvas: Canvas, w: Float, h: Float, cx: Float, cy: Float) {
            val barW = min(w * 0.86f, dp(540f))
            val barH = dp(48f)
            val left = cx - barW / 2f
            val top = cy - barH / 2f
            paint.style = Paint.Style.FILL
            paint.color = Color.argb(190, 12, 16, 18)
            rect.set(left - dp(14f), top - dp(54f), left + barW + dp(14f), top + barH + dp(34f))
            canvas.drawRoundRect(rect, dp(14f), dp(14f), paint)

            val segs = 25
            val gap = dp(3f)
            val segW = (barW - gap * (segs - 1)) / segs
            val activeSegs = ((smoothedSpeed / 100f) * segs).roundToInt().coerceIn(0, segs)
            for (i in 0 until segs) {
                val x = left + i * (segW + gap)
                val segColor = when {
                    i >= activeSegs -> 0x28FFFFFF
                    i >= 18 -> 0xFFFF3D3D.toInt()
                    i >= 12 -> 0xFFFFC107.toInt()
                    else -> config.accentColor
                }
                paint.color = segColor
                rect.set(x, top, x + segW, top + barH)
                canvas.drawRoundRect(rect, dp(3f), dp(3f), paint)
            }
            textPaint.typeface = customTypeface ?: Fonts.bold
            textPaint.textAlign = Paint.Align.CENTER
            textPaint.textSize = dp(42f)
            textPaint.color = Color.WHITE
            canvas.drawText("${smoothedSpeed.roundToInt()} km/h", cx, top - dp(14f), textPaint)
            drawDualBatteryBars(canvas, left, top + barH + dp(14f), barW, dp(7f), 0xFF4DD0E1.toInt(), 0xFFB7F36B.toInt(), Color.LTGRAY)
        }

        private fun drawSportF1Arc(canvas: Canvas, cx: Float, cy: Float, r: Float) {
            val start = 145f
            val sweep = 250f
            rect.set(cx - r, cy - r, cx + r, cy + r)
            strokePaint.strokeCap = Paint.Cap.BUTT
            strokePaint.strokeWidth = dp(18f)
            // Teal 0-40, Amber 40-70, Red 70-100
            strokePaint.color = 0x3326C6DA; canvas.drawArc(rect, start, sweep * 0.40f, false, strokePaint)
            strokePaint.color = 0x33FFB300; canvas.drawArc(rect, start + sweep * 0.40f, sweep * 0.30f, false, strokePaint)
            strokePaint.color = 0x44FF1744; canvas.drawArc(rect, start + sweep * 0.70f, sweep * 0.30f, false, strokePaint)

            val frac = (smoothedSpeed / 100f).coerceIn(0f, 1f)
            val s1 = min(frac, 0.40f)
            if (s1 > 0f) { strokePaint.color = 0xFF26C6DA.toInt(); canvas.drawArc(rect, start, sweep * s1, false, strokePaint) }
            val s2 = (min(frac, 0.70f) - 0.40f).coerceAtLeast(0f)
            if (s2 > 0f) { strokePaint.color = 0xFFFFB300.toInt(); canvas.drawArc(rect, start + sweep * 0.40f, sweep * s2, false, strokePaint) }
            val s3 = (frac - 0.70f).coerceAtLeast(0f)
            if (s3 > 0f) { strokePaint.color = 0xFFFF1744.toInt(); canvas.drawArc(rect, start + sweep * 0.70f, sweep * s3, false, strokePaint) }

            // Peak ghost tick
            val pa = Math.toRadians((start + sweep * (peakSpeed / 100f).coerceIn(0f, 1f)).toDouble())
            strokePaint.strokeWidth = dp(3f); strokePaint.color = Color.WHITE
            canvas.drawLine(cx + cos(pa).toFloat() * (r - dp(12f)), cy + sin(pa).toFloat() * (r - dp(12f)), cx + cos(pa).toFloat() * (r + dp(12f)), cy + sin(pa).toFloat() * (r + dp(12f)), strokePaint)

            textPaint.typeface = customTypeface ?: Fonts.bold
            textPaint.textAlign = Paint.Align.CENTER
            textPaint.textSize = r * 0.70f
            textPaint.color = Color.WHITE
            canvas.drawText(smoothedSpeed.roundToInt().toString(), cx, cy + r * 0.22f, textPaint)
            textPaint.textSize = dp(13f); textPaint.color = 0xFFFFB300.toInt()
            canvas.drawText("KM/H · PEAK ${peakSpeed.roundToInt()}", cx, cy + r * 0.40f, textPaint)
        }

        private fun drawMinimalOled(canvas: Canvas, cx: Float, cy: Float, r: Float, w: Float, h: Float) {
            textPaint.typeface = customTypeface ?: Fonts.bold
            textPaint.textAlign = Paint.Align.CENTER
            textPaint.textSize = if (config.bigNumberMode) min(w, h) * 0.42f else min(w, h) * 0.34f
            textPaint.color = if (smoothedSpeed >= ClusterThemeConfig.HIGH_SPEED_GLOW_KMH) 0xFFFF453A.toInt() else Color.WHITE
            canvas.drawText(smoothedSpeed.roundToInt().toString(), cx, cy + textPaint.textSize * 0.24f, textPaint)
            textPaint.textSize = dp(14f)
            textPaint.color = 0xFF8E9599.toInt()
            canvas.drawText("KM/H", cx, cy + textPaint.textSize * 2.2f, textPaint)
            val bw = min(w * 0.70f, dp(320f))
            drawDualBatteryBars(canvas, cx - bw / 2f, cy + r * 0.65f, bw, dp(6f), 0xFFB7F36B.toInt(), 0xFF64D2FF.toInt(), 0xFF8E9599.toInt())
        }

        private fun drawCyberpunkHud(canvas: Canvas, cx: Float, cy: Float, r: Float, w: Float, h: Float) {
            val cyan = 0xFF00F0FF.toInt()
            val pink = 0xFFFF2A85.toInt()
            strokePaint.strokeWidth = dp(1.5f)
            strokePaint.color = alpha(cyan, 0.55f)
            // Reticle rings
            canvas.drawCircle(cx, cy, r * 1.05f, strokePaint)
            rect.set(cx - r * 0.88f, cy - r * 0.88f, cx + r * 0.88f, cy + r * 0.88f)
            strokePaint.strokeWidth = dp(7f)
            strokePaint.color = cyan
            canvas.drawArc(rect, 150f, 240f * (smoothedSpeed / 100f).coerceIn(0f, 1f), false, strokePaint)
            strokePaint.strokeWidth = dp(2f)
            strokePaint.color = pink
            canvas.drawArc(rect, -30f, 120f, false, strokePaint)

            // Corner telemetry brackets
            val m = dp(18f); val b = dp(24f)
            strokePaint.color = cyan; strokePaint.strokeWidth = dp(2f)
            canvas.drawLine(m, m, m + b, m, strokePaint); canvas.drawLine(m, m, m, m + b, strokePaint)
            canvas.drawLine(w - m, m, w - m - b, m, strokePaint); canvas.drawLine(w - m, m, w - m, m + b, strokePaint)
            canvas.drawLine(m, h - m, m + b, h - m, strokePaint); canvas.drawLine(m, h - m, m, h - m - b, strokePaint)
            canvas.drawLine(w - m, h - m, w - m - b, h - m, strokePaint); canvas.drawLine(w - m, h - m, w - m, h - m - b, strokePaint)

            textPaint.typeface = Typeface.MONOSPACE
            textPaint.textAlign = Paint.Align.CENTER
            textPaint.textSize = r * 0.56f
            textPaint.color = 0xFFEAFDFF.toInt()
            canvas.drawText(String.format(Locale.US, "%02d", smoothedSpeed.roundToInt()), cx, cy + r * 0.19f, textPaint)
            textPaint.textSize = dp(11f)
            textPaint.color = pink
            canvas.drawText("SYS//${telemetry.rideModeName.uppercase(Locale.US)}//KMH", cx, cy + r * 0.36f, textPaint)
        }

        // ------------------------------------------------------------------ FIGMA PNG DIAL PACK
        private fun drawFigmaSkin(canvas: Canvas, skin: LoadedDialSkin, cx: Float, cy: Float, r: Float) {
            val spec = skin.spec
            val size = r * 2.1f
            dstRect.set(cx - size / 2f, cy - size / 2f, cx + size / 2f, cy + size / 2f)
            skin.dialPlate?.let { if (!it.isRecycled) canvas.drawBitmap(it, null, dstRect, paint) }

            val frac = (smoothedSpeed / spec.maxSpeedKmh.coerceAtLeast(1f)).coerceIn(0f, 1f)
            val deg = spec.startAngleDeg + (spec.endAngleDeg - spec.startAngleDeg) * frac
            val needleBmp = skin.needle
            if (needleBmp != null && !needleBmp.isRecycled) {
                val px = needleBmp.width * spec.needlePivotX
                val py = needleBmp.height * spec.needlePivotY
                val scale = size / max(needleBmp.width, needleBmp.height).coerceAtLeast(1)
                if (spec.drawDynamicNeedleShadow) {
                    // Fixed screen-space drop shadow (never baked rotating shadow!)
                    canvas.save()
                    canvas.translate(cx + spec.shadowOffsetPx, cy + spec.shadowOffsetPx)
                    canvas.rotate(deg)
                    canvas.scale(scale, scale)
                    paint.colorFilter = android.graphics.PorterDuffColorFilter(0x88000000.toInt(), android.graphics.PorterDuff.Mode.SRC_IN)
                    canvas.drawBitmap(needleBmp, -px, -py, paint)
                    paint.colorFilter = null
                    canvas.restore()
                }
                canvas.save()
                canvas.translate(cx, cy)
                canvas.rotate(deg)
                canvas.scale(scale, scale)
                canvas.drawBitmap(needleBmp, -px, -py, paint)
                canvas.restore()
            } else {
                drawNeedleWithShadow(canvas, cx, cy, deg - 90f, r * 0.85f, config.accentColor, dp(3.5f))
            }

            skin.centerCap?.let {
                if (!it.isRecycled) {
                    val capR = size * spec.capSizeRatio / 2f
                    dstRect.set(cx - capR, cy - capR, cx + capR, cy + capR)
                    canvas.drawBitmap(it, null, dstRect, paint)
                }
            }
            skin.glassOverlay?.let {
                if (!it.isRecycled) {
                    dstRect.set(cx - size / 2f, cy - size / 2f, cx + size / 2f, cy + size / 2f)
                    canvas.drawBitmap(it, null, dstRect, paint)
                }
            }
        }

        private fun drawNeedleWithShadow(canvas: Canvas, cx: Float, cy: Float, angleDeg: Float, len: Float, color: Int, widthPx: Float) {
            val rad = Math.toRadians(angleDeg.toDouble())
            val tx = cx + cos(rad).toFloat() * len
            val ty = cy + sin(rad).toFloat() * len
            // Fixed screen-space drop shadow
            strokePaint.strokeWidth = widthPx + dp(1.5f)
            strokePaint.strokeCap = Paint.Cap.ROUND
            strokePaint.color = Color.argb(115, 0, 0, 0)
            canvas.drawLine(cx + dp(3f), cy + dp(4f), tx + dp(3f), ty + dp(4f), strokePaint)
            // Razor needle
            strokePaint.strokeWidth = widthPx
            strokePaint.color = color
            canvas.drawLine(cx, cy, tx, ty, strokePaint)
            paint.style = Paint.Style.FILL
            paint.color = color
            canvas.drawCircle(cx, cy, dp(7f), paint)
            paint.color = Color.BLACK
            canvas.drawCircle(cx, cy, dp(3f), paint)
        }

        private fun drawDualBatteryBars(canvas: Canvas, left: Float, top: Float, width: Float, h: Float, frontColor: Int, rearColor: Int, labelColor: Int) {
            val gap = dp(10f)
            val bw = (width - gap) / 2f
            val fPct = ((telemetry.frontSoc ?: 0.0).toFloat() / 100f).coerceIn(0f, 1f)
            val rPct = ((telemetry.rearSoc ?: 0.0).toFloat() / 100f).coerceIn(0f, 1f)
            paint.style = Paint.Style.FILL
            paint.shader = null
            // Tracks
            paint.color = 0x44FFFFFF
            rect.set(left, top, left + bw, top + h); canvas.drawRoundRect(rect, h / 2f, h / 2f, paint)
            rect.set(left + bw + gap, top, left + width, top + h); canvas.drawRoundRect(rect, h / 2f, h / 2f, paint)
            // Fills
            paint.color = frontColor
            rect.set(left, top, left + bw * fPct, top + h); canvas.drawRoundRect(rect, h / 2f, h / 2f, paint)
            paint.color = rearColor
            rect.set(left + bw + gap, top, left + bw + gap + bw * rPct, top + h); canvas.drawRoundRect(rect, h / 2f, h / 2f, paint)
            // Labels
            textPaint.typeface = Fonts.semibold
            textPaint.textSize = dp(10f)
            textPaint.color = labelColor
            textPaint.textAlign = Paint.Align.LEFT
            canvas.drawText("F ${telemetry.frontSoc?.roundToInt() ?: "--"}%", left, top - dp(3f), textPaint)
            textPaint.textAlign = Paint.Align.RIGHT
            canvas.drawText("R ${telemetry.rearSoc?.roundToInt() ?: "--"}%", left + width, top - dp(3f), textPaint)
        }

        // ------------------------------------------------------------------ GLASS CARD HELPER
        private fun drawGlassCard(canvas: Canvas, bounds: RectF, radius: Float, preset: GaugePreset) {
            paint.style = Paint.Style.FILL
            paint.shader = null
            paint.color = when (preset) {
                GaugePreset.CRIMSON_RAIN -> Color.argb(178, 15, 3, 4) // rgba(15,3,4,0.70)
                GaugePreset.INVERTED_NEON -> Color.argb(166, 19, 22, 48) // rgba(19,22,48,0.65)
                else -> Color.argb(178, 12, 14, 18)
            }
            canvas.drawRoundRect(bounds, radius, radius, paint)

            strokePaint.strokeWidth = dp(1.5f)
            if (preset == GaugePreset.INVERTED_NEON) {
                strokePaint.shader = LinearGradient(
                    bounds.left, bounds.top, bounds.right, bounds.bottom,
                    0xFF29E8D9.toInt(), 0xFFF046A8.toInt(), Shader.TileMode.CLAMP
                )
            } else if (preset == GaugePreset.CRIMSON_RAIN) {
                strokePaint.shader = null
                strokePaint.color = 0xFFFF1F2A.toInt()
            } else {
                strokePaint.shader = null
                strokePaint.color = alpha(Color.WHITE, 0.22f)
            }
            canvas.drawRoundRect(bounds, radius, radius, strokePaint)
            strokePaint.shader = null
        }

        // ------------------------------------------------------------------ FLOATING TILES
        private fun drawFloatingTiles(canvas: Canvas, w: Float, h: Float, preset: GaugePreset) {
            tileRects.clear()
            hitRideMode.setEmpty()
            val scale = config.tileScale.coerceIn(0.75f, 1.4f)
            val cardW = dp(86f) * scale
            val cardH = dp(40f) * scale
            val labelCol = if (preset == GaugePreset.CRIMSON_RAIN) 0xFFDDA0A3.toInt() else 0xFFB8C2D4.toInt()
            val valCol = if (preset == GaugePreset.INVERTED_NEON) 0xFFF8F9FF.toInt() else Color.WHITE

            for (tile in CockpitTile.entries) {
                if (tile.id !in config.visibleTiles) continue
                val textVal = when (tile) {
                    CockpitTile.BATTERY_FRONT -> telemetry.frontSoc?.let { "${it.roundToInt()}%" } ?: "--%"
                    CockpitTile.BATTERY_REAR -> telemetry.rearSoc?.let { "${it.roundToInt()}%" } ?: "--%"
                    CockpitTile.BALANCE_GAP -> telemetry.balanceGapPct?.let { String.format(Locale.US, "%.1f%%", it) } ?: "--"
                    CockpitTile.RANGE_KM -> telemetry.rangeKm?.let { "${it.roundToInt()} km" } ?: "-- km"
                    CockpitTile.ODOMETER -> telemetry.odometerKm?.let { String.format(Locale.US, "%.0f km", it) } ?: continue
                    CockpitTile.RIDE_MODE -> telemetry.rideModeName
                    CockpitTile.PACK_TEMP -> telemetry.tempC?.let { String.format(Locale.US, "%.1f°C", it) } ?: "--°C"
                    CockpitTile.HEALTH_PCT -> telemetry.healthPct?.let { "${it.roundToInt()}%" } ?: "--%"
                    CockpitTile.EFFICIENCY -> String.format(Locale.US, "%.2f", telemetry.efficiencyKmPerPct)
                    CockpitTile.CLOCK -> synchronized(clockFmt) { clockFmt.format(Date()) }
                    CockpitTile.G_FORCE_DOT -> String.format(Locale.US, "%.1fG", kotlin.math.sqrt(telemetry.gForceX * telemetry.gForceX + telemetry.gForceY * telemetry.gForceY))
                    CockpitTile.LEAN_ANGLE -> String.format(Locale.US, "%.0f°", telemetry.leanAngleDeg)
                    CockpitTile.SLOPE_PCT -> String.format(Locale.US, "%.1f%%", telemetry.slopePct)
                }
                val (px, py) = config.tilePositions[tile.id] ?: (tile.defaultX to tile.defaultY)
                val cx = px * w
                val cy = py * h
                val b = RectF(cx - cardW / 2f, cy - cardH / 2f, cx + cardW / 2f, cy + cardH / 2f)
                tileRects[tile.id] = b
                if (tile == CockpitTile.RIDE_MODE) hitRideMode.set(b)
                drawGlassCard(canvas, b, dp(10f), preset)
                textPaint.typeface = Fonts.medium
                textPaint.textAlign = Paint.Align.CENTER
                textPaint.textSize = dp(9.5f) * scale
                textPaint.color = labelCol
                canvas.drawText(tile.label, cx, b.top + dp(13f) * scale, textPaint)
                textPaint.typeface = customTypeface ?: Fonts.bold
                textPaint.textSize = dp(13.5f) * scale
                textPaint.color = valCol
                canvas.drawText(textVal, cx, b.bottom - dp(9f) * scale, textPaint)
            }
        }

        // ------------------------------------------------------------------ M3: NAVIGATION HUD
        private fun drawNavHud(canvas: Canvas, w: Float, h: Float, preset: GaugePreset) {
            val frame = navPreview.frame ?: return
            val pad = dp(12f)
            val cardW = when (config.navHudPosition) {
                NavHudPosition.TOP_STRIP, NavHudPosition.BOTTOM_STRIP -> w - pad * 2f
                else -> min(w * 0.56f, dp(260f))
            }
            val cardH = dp(68f)
            val left = when (config.navHudPosition) {
                NavHudPosition.TOP_RIGHT -> w - pad - cardW
                else -> pad
            }
            val top = when (config.navHudPosition) {
                NavHudPosition.BOTTOM_STRIP -> h - pad - cardH - (if (config.albumCardVisible && artwork.hasSession) dp(84f) else 0f)
                else -> pad + dp(6f)
            }
            rect.set(left, top, left + cardW, top + cardH)
            canvas.saveLayerAlpha(rect, (config.navHudOpacity * 255).roundToInt())
            drawGlassCard(canvas, rect, dp(16f), preset)

            // Vector turn arrow
            val ax = left + dp(28f)
            val ay = top + cardH / 2f
            drawTurnArrow(canvas, frame.turn, ax, ay, dp(18f), if (preset == GaugePreset.CRIMSON_RAIN) 0xFFFF1F2A.toInt() else 0xFF29E8D9.toInt())

            // Distance countdown
            val distTxt = if (frame.distanceMeters >= 1000) String.format(Locale.US, "%.1f km", frame.distanceMeters / 1000.0) else "${frame.distanceMeters} m"
            textPaint.typeface = Fonts.bold
            textPaint.textAlign = Paint.Align.LEFT
            textPaint.textSize = dp(18f)
            textPaint.color = Color.WHITE
            canvas.drawText(distTxt, left + dp(54f), top + dp(28f), textPaint)

            // Road name
            val road = (navPreview.road?.takeIf { it.isNotBlank() } ?: frame.road).take(26)
            textPaint.typeface = Fonts.medium
            textPaint.textSize = dp(12.5f)
            textPaint.color = 0xFFE0E5EE.toInt()
            canvas.drawText(road, left + dp(54f), top + dp(47f), textPaint)

            // Secondary "Then [L/R]" pill
            navPreview.thenTurn?.let { then ->
                val pillTxt = "Then ${if (then == NavTurn.LEFT || then == NavTurn.KEEP_LEFT || then == NavTurn.SLIGHT_LEFT) "Left" else "Right"}"
                textPaint.textSize = dp(10f)
                textPaint.color = 0xFF29E8D9.toInt()
                canvas.drawText(pillTxt, left + dp(54f), top + dp(60f), textPaint)
            }

            // Right side: ETA + Remaining + Range Check badge
            textPaint.textAlign = Paint.Align.RIGHT
            textPaint.typeface = Fonts.semibold
            textPaint.textSize = dp(11.5f)
            textPaint.color = Color.WHITE
            val eta = String.format(Locale.US, "%02d:%02d", frame.arrivalHour24, frame.arrivalMinute)
            canvas.drawText(eta, rect.right - dp(12f), top + dp(25f), textPaint)
            val remKm = String.format(Locale.US, "%.1f km", frame.remainingMeters / 1000.0)
            textPaint.textSize = dp(10.5f)
            textPaint.color = Color.LTGRAY
            canvas.drawText(remKm, rect.right - dp(12f), top + dp(41f), textPaint)

            rangeVerdict?.let { rv ->
                val badgeCol = when (rv.level) {
                    RangeLevel.OK -> 0xFF4CAF50.toInt()
                    RangeLevel.TIGHT -> 0xFFFFB300.toInt()
                    RangeLevel.SHORT -> 0xFFFF3D3D.toInt()
                }
                val badgeTxt = when (rv.level) {
                    RangeLevel.OK -> "${rv.spareWholeKm}km spare"
                    RangeLevel.TIGHT -> "TIGHT"
                    RangeLevel.SHORT -> "SHORT"
                }
                textPaint.color = badgeCol
                textPaint.textSize = dp(10.5f)
                canvas.drawText(badgeTxt, rect.right - dp(12f), top + dp(58f), textPaint)
            }
            canvas.restore()
        }

        private fun drawTurnArrow(canvas: Canvas, turn: Int, cx: Float, cy: Float, size: Float, color: Int) {
            strokePaint.color = color
            strokePaint.strokeWidth = dp(3.2f)
            strokePaint.strokeCap = Paint.Cap.ROUND
            strokePaint.strokeJoin = Paint.Join.ROUND
            path.reset()
            when (turn) {
                NavTurn.LEFT, NavTurn.KEEP_LEFT, NavTurn.SHARP_LEFT -> {
                    path.moveTo(cx + size * 0.25f, cy + size * 0.6f)
                    path.lineTo(cx + size * 0.25f, cy - size * 0.1f)
                    path.lineTo(cx - size * 0.55f, cy - size * 0.1f)
                    canvas.drawPath(path, strokePaint)
                    canvas.drawLine(cx - size * 0.55f, cy - size * 0.1f, cx - size * 0.25f, cy - size * 0.4f, strokePaint)
                    canvas.drawLine(cx - size * 0.55f, cy - size * 0.1f, cx - size * 0.25f, cy + size * 0.2f, strokePaint)
                }
                NavTurn.RIGHT, NavTurn.KEEP_RIGHT, NavTurn.SHARP_RIGHT -> {
                    path.moveTo(cx - size * 0.25f, cy + size * 0.6f)
                    path.lineTo(cx - size * 0.25f, cy - size * 0.1f)
                    path.lineTo(cx + size * 0.55f, cy - size * 0.1f)
                    canvas.drawPath(path, strokePaint)
                    canvas.drawLine(cx + size * 0.55f, cy - size * 0.1f, cx + size * 0.25f, cy - size * 0.4f, strokePaint)
                    canvas.drawLine(cx + size * 0.55f, cy - size * 0.1f, cx + size * 0.25f, cy + size * 0.2f, strokePaint)
                }
                NavTurn.SLIGHT_LEFT -> {
                    canvas.drawLine(cx + size * 0.2f, cy + size * 0.6f, cx - size * 0.35f, cy - size * 0.5f, strokePaint)
                    canvas.drawLine(cx - size * 0.35f, cy - size * 0.5f, cx - size * 0.5f, cy - size * 0.05f, strokePaint)
                    canvas.drawLine(cx - size * 0.35f, cy - size * 0.5f, cx + size * 0.05f, cy - size * 0.35f, strokePaint)
                }
                NavTurn.SLIGHT_RIGHT -> {
                    canvas.drawLine(cx - size * 0.2f, cy + size * 0.6f, cx + size * 0.35f, cy - size * 0.5f, strokePaint)
                    canvas.drawLine(cx + size * 0.35f, cy - size * 0.5f, cx + size * 0.5f, cy - size * 0.05f, strokePaint)
                    canvas.drawLine(cx + size * 0.35f, cy - size * 0.5f, cx - size * 0.05f, cy - size * 0.35f, strokePaint)
                }
                NavTurn.U_TURN_LEFT, NavTurn.U_TURN_RIGHT -> {
                    path.moveTo(cx + size * 0.35f, cy + size * 0.6f)
                    path.lineTo(cx + size * 0.35f, cy - size * 0.15f)
                    rect.set(cx - size * 0.35f, cy - size * 0.6f, cx + size * 0.35f, cy + size * 0.1f)
                    path.arcTo(rect, 0f, -180f)
                    path.lineTo(cx - size * 0.35f, cy + size * 0.45f)
                    canvas.drawPath(path, strokePaint)
                    canvas.drawLine(cx - size * 0.35f, cy + size * 0.45f, cx - size * 0.6f, cy + size * 0.15f, strokePaint)
                    canvas.drawLine(cx - size * 0.35f, cy + size * 0.45f, cx - size * 0.1f, cy + size * 0.15f, strokePaint)
                }
                NavTurn.ROUNDABOUT_LEFT, NavTurn.ROUNDABOUT_RIGHT -> {
                    canvas.drawCircle(cx, cy - size * 0.05f, size * 0.32f, strokePaint)
                    canvas.drawLine(cx, cy + size * 0.27f, cx, cy + size * 0.65f, strokePaint)
                    canvas.drawLine(cx + size * 0.22f, cy - size * 0.27f, cx + size * 0.55f, cy - size * 0.55f, strokePaint)
                }
                NavTurn.DESTINATION -> {
                    paint.style = Paint.Style.FILL
                    paint.color = color
                    canvas.drawCircle(cx, cy - size * 0.1f, size * 0.36f, paint)
                    paint.color = Color.BLACK
                    canvas.drawCircle(cx, cy - size * 0.1f, size * 0.14f, paint)
                }
                else -> {
                    canvas.drawLine(cx, cy + size * 0.6f, cx, cy - size * 0.55f, strokePaint)
                    canvas.drawLine(cx, cy - size * 0.55f, cx - size * 0.35f, cy - size * 0.2f, strokePaint)
                    canvas.drawLine(cx, cy - size * 0.55f, cx + size * 0.35f, cy - size * 0.2f, strokePaint)
                }
            }
        }

        // ------------------------------------------------------------------ M3: SPOTIFY ALBUM CARD
        private fun drawAlbumCard(canvas: Canvas, w: Float, h: Float, preset: GaugePreset) {
            val pad = dp(12f)
            val cardH = dp(70f)
            val top = h - pad - cardH
            rect.set(pad, top, w - pad, h - pad)
            drawGlassCard(canvas, rect, dp(16f), preset)

            // Artwork thumbnail (Square Rounded OR Spinning Vinyl Disc)
            val artSize = dp(48f)
            val artLeft = rect.left + dp(11f)
            val artTop = top + (cardH - artSize) / 2f
            val artCx = artLeft + artSize / 2f
            val artCy = artTop + artSize / 2f
            val cover = artwork.coverBitmap

            if (config.albumCardStyle == AlbumCardStyle.SPINNING_VINYL) {
                canvas.save()
                canvas.rotate(vinylAngle, artCx, artCy)
                paint.style = Paint.Style.FILL
                paint.color = 0xFF141418.toInt()
                canvas.drawCircle(artCx, artCy, artSize / 2f, paint)
                if (cover != null && !cover.isRecycled) {
                    path.reset()
                    path.addCircle(artCx, artCy, artSize * 0.42f, Path.Direction.CW)
                    canvas.save()
                    canvas.clipPath(path)
                    dstRect.set(artLeft, artTop, artLeft + artSize, artTop + artSize)
                    canvas.drawBitmap(cover, null, dstRect, paint)
                    canvas.restore()
                } else {
                    paint.color = if (preset == GaugePreset.INVERTED_NEON) 0xFF29E8D9.toInt() else 0xFFFF1F2A.toInt()
                    canvas.drawCircle(artCx, artCy, artSize * 0.25f, paint)
                }
                paint.color = Color.BLACK
                canvas.drawCircle(artCx, artCy, dp(4f), paint)
                canvas.restore()
            } else {
                dstRect.set(artLeft, artTop, artLeft + artSize, artTop + artSize)
                if (cover != null && !cover.isRecycled) {
                    path.reset()
                    path.addRoundRect(dstRect, dp(10f), dp(10f), Path.Direction.CW)
                    canvas.save()
                    canvas.clipPath(path)
                    canvas.drawBitmap(cover, null, dstRect, paint)
                    canvas.restore()
                } else {
                    paint.style = Paint.Style.FILL
                    paint.color = if (preset == GaugePreset.INVERTED_NEON) 0xFF29E8D9.toInt() else 0xFFFF1F2A.toInt()
                    canvas.drawRoundRect(dstRect, dp(10f), dp(10f), paint)
                    textPaint.typeface = Fonts.bold
                    textPaint.textSize = dp(20f)
                    textPaint.textAlign = Paint.Align.CENTER
                    textPaint.color = Color.BLACK
                    canvas.drawText("♪", artCx, artCy + dp(7f), textPaint)
                }
            }

            // Title & artist
            val textX = artLeft + artSize + dp(12f)
            val controlsLeft = rect.right - dp(122f)
            textPaint.textAlign = Paint.Align.LEFT
            textPaint.typeface = Fonts.bold
            textPaint.textSize = dp(13.5f)
            textPaint.color = Color.WHITE
            val maxChars = max(10, ((controlsLeft - textX) / dp(7.4f)).toInt())
            val title = artwork.title.ifBlank { artwork.appLabel.ifBlank { "Now Playing" } }.take(maxChars)
            canvas.drawText(title, textX, top + dp(26f), textPaint)

            textPaint.typeface = Fonts.regular
            textPaint.textSize = dp(11f)
            textPaint.color = if (preset == GaugePreset.CRIMSON_RAIN) 0xFFDDA0A3.toInt() else 0xFFBFC8DC.toInt()
            val sub = artwork.artist.ifBlank { artwork.appLabel }.take(maxChars + 4)
            canvas.drawText(sub, textX, top + dp(43f), textPaint)

            // Progress bar
            val pbW = (controlsLeft - textX - dp(8f)).coerceAtLeast(dp(40f))
            val pbY = top + dp(55f)
            paint.style = Paint.Style.FILL
            paint.color = 0x44FFFFFF
            dstRect.set(textX, pbY, textX + pbW, pbY + dp(3.5f))
            canvas.drawRoundRect(dstRect, dp(2f), dp(2f), paint)
            paint.color = when (preset) {
                GaugePreset.CRIMSON_RAIN -> 0xFFFF1F2A.toInt()
                GaugePreset.INVERTED_NEON -> 0xFF29E8D9.toInt()
                else -> config.accentColor
            }
            dstRect.set(textX, pbY, textX + pbW * artwork.progressFraction(), pbY + dp(3.5f))
            canvas.drawRoundRect(dstRect, dp(2f), dp(2f), paint)

            // Prev / Play-Pause / Next buttons
            val btnY = top + cardH / 2f
            val btnR = dp(18f)
            val prevX = rect.right - dp(96f)
            val playX = rect.right - dp(60f)
            val nextX = rect.right - dp(24f)
            hitPrev.set(prevX - btnR, btnY - btnR, prevX + btnR, btnY + btnR)
            hitPlay.set(playX - btnR, btnY - btnR, playX + btnR, btnY + btnR)
            hitNext.set(nextX - btnR, btnY - btnR, nextX + btnR, btnY + btnR)

            textPaint.textAlign = Paint.Align.CENTER
            textPaint.typeface = Fonts.bold
            textPaint.textSize = dp(16f)
            textPaint.color = Color.WHITE
            canvas.drawText("⏮", prevX, btnY + dp(6f), textPaint)
            canvas.drawText(if (artwork.playing) "⏸" else "▶", playX, btnY + dp(6f), textPaint)
            canvas.drawText("⏭", nextX, btnY + dp(6f), textPaint)
        }
    }
}
