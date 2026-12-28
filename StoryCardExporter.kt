package dev.codesurgen.ruta

import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import java.io.File
import java.io.FileOutputStream
import java.util.Locale
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * M7 Story / Reel Ride-Card PNG Exporter.
 * Renders a sleek 1080×1920 **transparent-background PNG overlay** (route silhouette, max speed,
 * distance, efficiency km/1%, battery used, duration, custom accent color) shareable via ACTION_SEND.
 */
object StoryCardExporter {
    private const val DIR_NAME = "story"

    fun renderAndShare(host: Host, ride: Ride?, points: List<RidePoint>, accentColor: Int = 0xFFFF1F2A.toInt()) {
        val ctx = host.context
        val file = renderTransparentPng(ctx, ride, points, accentColor)
        if (file == null) {
            host.showSnackbar("Failed to generate Story Card")
            return
        }
        val uri = RutaFileProvider.uriFor(ctx, file)
        val send = Intent(Intent.ACTION_SEND)
            .setType("image/png")
            .putExtra(Intent.EXTRA_STREAM, uri)
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        runCatching { host.activity.startActivity(Intent.createChooser(send, "Share Story Overlay PNG")) }
            .onFailure { host.showSnackbar("No app available to share image") }
    }

    fun renderTransparentPng(ctx: Context, ride: Ride?, points: List<RidePoint>, accentColor: Int): File? {
        return runCatching {
            val w = 1080
            val h = 1920
            val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
            val canvas = Canvas(bmp)
            // Transparent background for Reel/Story overlay!
            canvas.drawColor(Color.TRANSPARENT)

            val cardPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                style = Paint.Style.FILL
                color = Color.argb(175, 10, 12, 18)
            }
            val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                style = Paint.Style.STROKE
                strokeWidth = 4f
                color = accentColor
            }
            val cardRect = RectF(72f, 1180f, w - 72f, 1780f)
            canvas.drawRoundRect(cardRect, 42f, 42f, cardPaint)
            canvas.drawRoundRect(cardRect, 42f, 42f, borderPaint)

            // Route silhouette on top half of card
            if (points.size >= 2) {
                val minLat = points.minOf { it.lat }
                val maxLat = points.maxOf { it.lat }
                val minLng = points.minOf { it.lng }
                val maxLng = points.maxOf { it.lng }
                val spanLat = max(0.0001, maxLat - minLat)
                val spanLng = max(0.0001, maxLng - minLng)
                val routePath = Path()
                val boxL = 130f; val boxT = 1230f; val boxW = 820f; val boxH = 220f
                val scale = min(boxW / spanLng, boxH / spanLat)
                points.forEachIndexed { idx, p ->
                    val x = boxL + ((p.lng - minLng) * scale).toFloat()
                    val y = boxT + boxH - ((p.lat - minLat) * scale).toFloat()
                    if (idx == 0) routePath.moveTo(x, y) else routePath.lineTo(x, y)
                }
                val rp = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                    style = Paint.Style.STROKE
                    strokeWidth = 10f
                    color = accentColor
                    strokeCap = Paint.Cap.ROUND
                    strokeJoin = Paint.Join.ROUND
                }
                canvas.drawPath(routePath, rp)
            }

            val titleP = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = accentColor
                textSize = 36f
                typeface = Fonts.bold
            }
            val valP = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = Color.WHITE
                textSize = 58f
                typeface = Fonts.bold
            }
            val lblP = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = 0xFFBFC8DC.toInt()
                textSize = 28f
                typeface = Fonts.medium
            }

            val distKm = ride?.let { it.distanceM / 1000.0 } ?: 14.8
            val maxSpd = ride?.peakKmh ?: 76.0
            val durMin = ride?.let { it.durationS / 60 } ?: 28L
            val batUsed = if (ride?.socStart != null && ride.socEnd != null) (ride.socStart - ride.socEnd).coerceAtLeast(0.0) else 13.0
            val eff = if (batUsed > 0.5) distKm / batUsed else 1.14

            canvas.drawText("HERO VIDA VX2 PLUS · RUTA", 120f, 1515f, titleP)
            canvas.drawText(String.format(Locale.US, "%.1f km", distKm), 120f, 1595f, valP)
            canvas.drawText("DISTANCE", 120f, 1632f, lblP)

            canvas.drawText("${maxSpd.roundToInt()} km/h", 440f, 1595f, valP)
            canvas.drawText("TOP SPEED", 440f, 1632f, lblP)

            canvas.drawText("$durMin min", 760f, 1595f, valP)
            canvas.drawText("DURATION", 760f, 1632f, lblP)

            canvas.drawText(String.format(Locale.US, "%.2f km/1%%  ·  %.0f%% battery used", eff, batUsed), 120f, 1720f, lblP)

            val dir = File(ctx.applicationContext.filesDir, DIR_NAME).apply { mkdirs() }
            val out = File(dir, "ruta-story-${System.currentTimeMillis()}.png")
            FileOutputStream(out).use { fos -> bmp.compress(Bitmap.CompressFormat.PNG, 100, fos) }
            bmp.recycle()
            out
        }.getOrNull()
    }
}
