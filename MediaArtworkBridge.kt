package dev.codesurgen.ruta

import android.app.Notification
import android.content.ComponentName
import android.content.Context
import android.graphics.Bitmap
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.Icon
import android.media.MediaMetadata
import android.media.session.MediaController
import android.media.session.MediaSession
import android.media.session.MediaSessionManager
import android.media.session.PlaybackState
import android.os.Build
import android.os.SystemClock
import android.service.notification.StatusBarNotification
import kotlin.math.max

/** Cached album artwork & track metadata for the Custom Speedometer (M3). */
data class ArtworkSnapshot(
    val packageName: String = "",
    val appLabel: String = "",
    val title: String = "",
    val artist: String = "",
    val album: String = "",
    val playing: Boolean = false,
    val positionMs: Long = 0L,
    val positionAt: Long = 0L,
    val durationMs: Long = 0L,
    val speed: Float = 1f,
    val coverBitmap: Bitmap? = null,
    val blurredBackdrop: Bitmap? = null,
    val isLiveSpotify: Boolean = false,
    val hasSession: Boolean = false
) {
    fun currentPosition(nowElapsed: Long = SystemClock.elapsedRealtime()): Long {
        if (!playing || positionAt <= 0L) return positionMs.coerceAtLeast(0L)
        val extrapolated = positionMs + ((nowElapsed - positionAt) * speed).toLong()
        return if (durationMs > 0L) extrapolated.coerceIn(0L, durationMs) else extrapolated.coerceAtLeast(0L)
    }

    fun progressFraction(nowElapsed: Long = SystemClock.elapsedRealtime()): Float =
        if (durationMs <= 0L) 0f else (currentPosition(nowElapsed).toFloat() / durationMs.toFloat()).coerceIn(0f, 1f)
}

/**
 * M3 Spotify Album Cover & Now Playing bridge.
 * Reuses the app's existing [MapsNavigationListener] component with [MediaSessionManager].
 * Prioritizes Spotify (`com.spotify.music`) if active, falling back to any playing media session.
 * Extracts artwork via METADATA_KEY_ALBUM_ART -> METADATA_KEY_ART -> notification large icon fallback,
 * downsampled cleanly (512x512 card + 160x160 downsampled blurred backdrop cache).
 */
object MediaArtworkBridge {
    const val SPOTIFY_PKG = "com.spotify.music"
    private const val CARD_SIZE = 512
    private const val BACKDROP_SIZE = 160

    @Volatile var current: ArtworkSnapshot = ArtworkSnapshot()
        private set

    /** When true in Demo Mode, pulls live Spotify / media cover art instead of mock track. */
    @Volatile var pullLiveInDemo: Boolean = false

    private val listeners = linkedSetOf<(ArtworkSnapshot) -> Unit>()
    private var app: Context? = null
    private var sessionManager: MediaSessionManager? = null
    private val tracked = HashMap<MediaSession.Token, Pair<MediaController, MediaController.Callback>>()
    private var sessionOrder: List<MediaSession.Token> = emptyList()
    private var activeController: MediaController? = null
    private var fallbackNotifArt: HashMap<String, Bitmap> = HashMap()
    private var lastArtKey = ""
    private var cachedCover: Bitmap? = null
    private var cachedBlur: Bitmap? = null
    private var accessDenied = false

    private val sessionsChanged = MediaSessionManager.OnActiveSessionsChangedListener { list ->
        Ui.run { onSessions(list.orEmpty()) }
    }

    fun addListener(l: (ArtworkSnapshot) -> Unit) { Ui.run { listeners += l } }
    fun removeListener(l: (ArtworkSnapshot) -> Unit) { Ui.run { listeners -= l } }

    fun start(context: Context) {
        val ctx = context.applicationContext
        app = ctx
        if (sessionManager != null) {
            refresh()
            return
        }
        val mgr = ctx.getSystemService(MediaSessionManager::class.java) ?: return
        val component = ComponentName(ctx, MapsNavigationListener::class.java)
        try {
            mgr.addOnActiveSessionsChangedListener(sessionsChanged, component, Ui.handler)
            sessionManager = mgr
            accessDenied = false
            onSessions(mgr.getActiveSessions(component).orEmpty())
        } catch (_: SecurityException) {
            accessDenied = true
            publish(ArtworkSnapshot())
        }
    }

    fun stop() {
        sessionManager?.let { runCatching { it.removeOnActiveSessionsChangedListener(sessionsChanged) } }
        sessionManager = null
        tracked.values.forEach { (c, cb) -> runCatching { c.unregisterCallback(cb) } }
        tracked.clear()
        sessionOrder = emptyList()
        activeController = null
    }

    fun isAccessDenied(): Boolean = accessDenied

    /** Called by MapsNavigationListener when notifications post so we can cache large icons as fallback art. */
    fun onNotificationPosted(context: Context, sbn: StatusBarNotification) {
        val extras = sbn.notification.extras ?: return
        val isMedia = extras.containsKey(Notification.EXTRA_MEDIA_SESSION) ||
            sbn.packageName == SPOTIFY_PKG ||
            sbn.notification.category == Notification.CATEGORY_TRANSPORT
        if (!isMedia) return
        val raw = extractNotificationBitmap(context, sbn.notification) ?: return
        val scaled = scaleSquareOrFit(raw, CARD_SIZE)
        fallbackNotifArt[sbn.packageName]?.let { if (it !== scaled && !it.isRecycled) it.recycle() }
        fallbackNotifArt[sbn.packageName] = scaled
        if (activeController?.packageName == sbn.packageName) refresh()
    }

    fun onNotificationRemoved(sbn: StatusBarNotification) {
        // Keep cached briefly unless replaced or cleared on disconnect
    }

    /** Sends Prev / Play-Pause / Next directly to the active MediaController. */
    fun control(action: MediaAction): Boolean {
        if (Demo.active && !pullLiveInDemo) {
            return Demo.mediaAction(action)
        }
        val ctrl = activeController ?: return PhoneBridge.mediaAction(action)
        val controls = ctrl.transportControls
        val isPlaying = ctrl.playbackState?.state == PlaybackState.STATE_PLAYING
        return runCatching {
            when (action) {
                MediaAction.PLAY_PAUSE -> if (isPlaying) controls.pause() else controls.play()
                MediaAction.PLAY -> controls.play()
                MediaAction.PAUSE -> controls.pause()
                MediaAction.NEXT -> controls.skipToNext()
                MediaAction.PREVIOUS -> controls.skipToPrevious()
                else -> return PhoneBridge.mediaAction(action)
            }
            true
        }.getOrDefault(false)
    }

    fun refresh() {
        if (Demo.active && !pullLiveInDemo) {
            val dm = Demo.media()
            if (dm != null) {
                publish(
                    ArtworkSnapshot(
                        packageName = dm.packageName,
                        appLabel = dm.appLabel,
                        title = dm.title,
                        artist = dm.artist,
                        album = dm.album,
                        playing = dm.playing,
                        positionMs = dm.positionMs,
                        positionAt = dm.positionAt,
                        durationMs = dm.durationMs,
                        speed = dm.speed,
                        coverBitmap = null,
                        blurredBackdrop = null,
                        isLiveSpotify = false,
                        hasSession = true
                    )
                )
            } else {
                publish(
                    ArtworkSnapshot(
                        packageName = "demo.spotify",
                        appLabel = "Demo Music",
                        title = "Night Drive",
                        artist = "Kavi",
                        album = "Vida Sessions",
                        playing = true,
                        positionMs = 72_000L,
                        positionAt = SystemClock.elapsedRealtime(),
                        durationMs = 214_000L,
                        coverBitmap = null,
                        blurredBackdrop = null,
                        isLiveSpotify = false,
                        hasSession = true
                    )
                )
            }
            return
        }

        val ctrl = pickBestController()
        activeController = ctrl
        if (ctrl == null) {
            val fallback = PhoneBridge.media
            if (fallback != null) {
                publish(
                    ArtworkSnapshot(
                        packageName = fallback.packageName,
                        appLabel = fallback.appLabel,
                        title = fallback.title,
                        artist = fallback.artist,
                        album = fallback.album,
                        playing = fallback.playing,
                        positionMs = fallback.positionMs,
                        positionAt = fallback.positionAt,
                        durationMs = fallback.durationMs,
                        speed = fallback.speed,
                        coverBitmap = cachedCover,
                        blurredBackdrop = cachedBlur,
                        isLiveSpotify = fallback.packageName == SPOTIFY_PKG,
                        hasSession = true
                    )
                )
            } else {
                publish(ArtworkSnapshot())
            }
            return
        }

        val meta = ctrl.metadata
        val pb = ctrl.playbackState
        val pkg = ctrl.packageName
        val title = firstNonBlank(meta, MediaMetadata.METADATA_KEY_TITLE, MediaMetadata.METADATA_KEY_DISPLAY_TITLE)
        val artist = firstNonBlank(meta, MediaMetadata.METADATA_KEY_ARTIST, MediaMetadata.METADATA_KEY_ALBUM_ARTIST, MediaMetadata.METADATA_KEY_DISPLAY_SUBTITLE)
        val album = firstNonBlank(meta, MediaMetadata.METADATA_KEY_ALBUM)
        val state = pb?.state ?: PlaybackState.STATE_NONE
        val playing = state == PlaybackState.STATE_PLAYING || state == PlaybackState.STATE_BUFFERING
        val artKey = "$pkg|$title|$artist|$album"

        val rawArt = meta?.let {
            runCatching { it.getBitmap(MediaMetadata.METADATA_KEY_ALBUM_ART) }.getOrNull()
                ?: runCatching { it.getBitmap(MediaMetadata.METADATA_KEY_ART) }.getOrNull()
        } ?: fallbackNotifArt[pkg]

        if (artKey != lastArtKey || (rawArt != null && cachedCover == null)) {
            lastArtKey = artKey
            updateArtworkBitmaps(rawArt)
        }

        val label = app?.let { ctx ->
            runCatching {
                val pm = ctx.packageManager
                pm.getApplicationLabel(pm.getApplicationInfo(pkg, 0)).toString()
            }.getOrNull()
        } ?: pkg.substringAfterLast('.').replaceFirstChar { it.uppercase() }

        publish(
            ArtworkSnapshot(
                packageName = pkg,
                appLabel = label,
                title = title,
                artist = artist,
                album = album,
                playing = playing,
                positionMs = pb?.position ?: 0L,
                positionAt = pb?.lastPositionUpdateTime ?: 0L,
                durationMs = meta?.getLong(MediaMetadata.METADATA_KEY_DURATION)?.coerceAtLeast(0L) ?: 0L,
                speed = pb?.playbackSpeed ?: 1f,
                coverBitmap = cachedCover,
                blurredBackdrop = cachedBlur,
                isLiveSpotify = pkg == SPOTIFY_PKG,
                hasSession = true
            )
        )
    }

    private fun updateArtworkBitmaps(raw: Bitmap?) {
        val oldCover = cachedCover
        val oldBlur = cachedBlur
        if (raw == null || raw.isRecycled) {
            cachedCover = null
            cachedBlur = null
        } else {
            val cover = scaleSquareOrFit(raw, CARD_SIZE)
            val blur = fastDownscaledBlur(cover, BACKDROP_SIZE, radius = 6)
            cachedCover = cover
            cachedBlur = blur
        }
        if (oldCover != null && oldCover !== cachedCover && !oldCover.isRecycled) oldCover.recycle()
        if (oldBlur != null && oldBlur !== cachedBlur && !oldBlur.isRecycled) oldBlur.recycle()
    }

    private fun onSessions(list: List<MediaController>) {
        if (sessionManager == null) return
        val tokens = list.map { it.sessionToken }
        (tracked.keys - tokens.toSet()).forEach { tok ->
            tracked.remove(tok)?.let { (c, cb) -> runCatching { c.unregisterCallback(cb) } }
        }
        for (ctrl in list) {
            if (ctrl.sessionToken in tracked) continue
            val tok = ctrl.sessionToken
            val cb = object : MediaController.Callback() {
                override fun onPlaybackStateChanged(state: PlaybackState?) = refresh()
                override fun onMetadataChanged(metadata: MediaMetadata?) = refresh()
                override fun onSessionDestroyed() {
                    tracked.remove(tok)?.let { (c, cbb) -> runCatching { c.unregisterCallback(cbb) } }
                    sessionOrder = sessionOrder - tok
                    refresh()
                }
            }
            ctrl.registerCallback(cb, Ui.handler)
            tracked[tok] = ctrl to cb
        }
        sessionOrder = tokens
        refresh()
    }

    /** Prioritizes Spotify if active, else any playing session, else newest active session. */
    private fun pickBestController(): MediaController? {
        val controllers = sessionOrder.mapNotNull { tracked[it]?.first }
        val spotify = controllers.firstOrNull { it.packageName == SPOTIFY_PKG }
        if (spotify != null && spotify.playbackState?.state == PlaybackState.STATE_PLAYING) return spotify
        val playing = controllers.firstOrNull { it.playbackState?.state == PlaybackState.STATE_PLAYING }
        if (playing != null) return playing
        return spotify ?: controllers.firstOrNull()
    }

    private fun firstNonBlank(meta: MediaMetadata?, vararg keys: String): String =
        keys.firstNotNullOfOrNull { k -> meta?.getString(k)?.trim()?.takeIf { it.isNotEmpty() } }.orEmpty()

    @Suppress("DEPRECATION")
    private fun extractNotificationBitmap(context: Context, notification: Notification): Bitmap? {
        val largeIcon: Icon? = notification.getLargeIcon()
        if (largeIcon != null) {
            val d = runCatching { largeIcon.loadDrawable(context) }.getOrNull()
            if (d is BitmapDrawable && d.bitmap != null && !d.bitmap.isRecycled) return d.bitmap
        }
        val extra = notification.extras?.getParcelable<Bitmap>(Notification.EXTRA_LARGE_ICON)
        if (extra != null && !extra.isRecycled) return extra
        return null
    }

    private fun scaleSquareOrFit(src: Bitmap, maxDim: Int): Bitmap {
        val w = src.width
        val h = src.height
        if (w <= 0 || h <= 0) return src
        val ratio = minOf(maxDim.toFloat() / w, maxDim.toFloat() / h, 1f)
        val nw = max(1, (w * ratio).toInt())
        val nh = max(1, (h * ratio).toInt())
        return if (nw == w && nh == h) src.copy(Bitmap.Config.ARGB_8888, false)
        else Bitmap.createScaledBitmap(src, nw, nh, true)
    }

    /** Android 11+ safe fast downsampled box blur (zero RenderEffect dependency). */
    fun fastDownscaledBlur(src: Bitmap, maxDim: Int, radius: Int): Bitmap {
        val w = src.width
        val h = src.height
        if (w <= 0 || h <= 0) return src
        val scale = minOf(maxDim.toFloat() / w, maxDim.toFloat() / h, 1f)
        val bw = max(16, (w * scale).toInt())
        val bh = max(16, (h * scale).toInt())
        val small = Bitmap.createScaledBitmap(src, bw, bh, true)
        val out = small.copy(Bitmap.Config.ARGB_8888, true)
        if (small !== out && !small.isRecycled) small.recycle()
        val r = radius.coerceIn(1, 16)
        val pixels = IntArray(bw * bh)
        val tmp = IntArray(bw * bh)
        out.getPixels(pixels, 0, bw, 0, 0, bw, bh)

        // Two fast separable horizontal + vertical box-blur passes
        repeat(2) {
            for (y in 0 until bh) {
                val rowOff = y * bw
                for (x in 0 until bw) {
                    var rs = 0; var gs = 0; var bs = 0; var cnt = 0
                    val x0 = max(0, x - r)
                    val x1 = minOf(bw - 1, x + r)
                    for (xx in x0..x1) {
                        val c = pixels[rowOff + xx]
                        rs += (c ushr 16) and 0xFF
                        gs += (c ushr 8) and 0xFF
                        bs += c and 0xFF
                        cnt++
                    }
                    tmp[rowOff + x] = (0xFF shl 24) or ((rs / cnt) shl 16) or ((gs / cnt) shl 8) or (bs / cnt)
                }
            }
            for (x in 0 until bw) {
                for (y in 0 until bh) {
                    var rs = 0; var gs = 0; var bs = 0; var cnt = 0
                    val y0 = max(0, y - r)
                    val y1 = minOf(bh - 1, y + r)
                    for (yy in y0..y1) {
                        val c = tmp[yy * bw + x]
                        rs += (c ushr 16) and 0xFF
                        gs += (c ushr 8) and 0xFF
                        bs += c and 0xFF
                        cnt++
                    }
                    pixels[y * bw + x] = (0xFF shl 24) or ((rs / cnt) shl 16) or ((gs / cnt) shl 8) or (bs / cnt)
                }
            }
        }
        out.setPixels(pixels, 0, bw, 0, 0, bw, bh)
        return out
    }

    private fun publish(snap: ArtworkSnapshot) {
        current = snap
        Ui.post { listeners.toList().forEach { it(snap) } }
    }
}
