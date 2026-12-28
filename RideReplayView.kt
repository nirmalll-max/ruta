package dev.codesurgen.ruta

import android.app.Dialog
import android.content.Context
import android.graphics.Color
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.SeekBar
import android.widget.TextView
import java.util.Locale
import kotlin.math.roundToInt

/**
 * M7 Ride Replay Scrubber dialog: replays any recorded ride (or a generated demo ride)
 * at 1x, 2x, or 5x speed animating the active CustomClusterView dial, speed, battery %, and lean angle.
 */
object RideReplayDialog {
    fun show(host: Host, ride: Ride?, points: List<RidePoint>) {
        val ctx = host.context
        val act = host.activity
        val track = if (points.size >= 2) points else sampleDemoTrack()
        val dialog = Dialog(act, android.R.style.Theme_Black_NoTitleBar_Fullscreen)
        val root = FrameLayout(ctx).apply { setBackgroundColor(Color.BLACK) }
        val cluster = CustomClusterView(ctx).apply {
            config = ClusterThemeConfig.load(ctx)
        }
        root.addView(cluster, FrameLayout.LayoutParams(MATCH, MATCH))

        val handler = Handler(Looper.getMainLooper())
        var idx = 0
        var speedMult = 1
        var playing = true

        val bar = ctx.column().apply {
            setBackgroundColor(Color.argb(190, 8, 10, 14))
            setPadding(ctx.dp(14), ctx.dp(10), ctx.dp(14), ctx.dp(14))
        }
        val infoLbl = TextView(ctx).apply {
            setTextColor(Color.WHITE)
            textSize = 13f
        }
        val seek = SeekBar(ctx).apply {
            max = track.size - 1
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(sb: SeekBar?, p: Int, fromUser: Boolean) {
                    if (fromUser) idx = p
                }
                override fun onStartTrackingTouch(sb: SeekBar?) {}
                override fun onStopTrackingTouch(sb: SeekBar?) {}
            })
        }
        val btnRow = ctx.row().apply { gravity = Gravity.CENTER_VERTICAL }
        val playBtn = ctx.filledButton("Pause") {
            playing = !playing
        }
        btnRow.addView(playBtn)
        for (m in listOf(1, 2, 5)) {
            btnRow.addView(ctx.tonalButton("${m}x") { speedMult = m }, LinearLayout.LayoutParams(WRAP, WRAP).apply { marginStart = ctx.dp(6) })
        }
        btnRow.addView(FrameLayout(ctx), LinearLayout.LayoutParams(0, 1, 1f))
        btnRow.addView(ctx.tonalButton("Close") { dialog.dismiss() })

        bar.addView(infoLbl)
        bar.addView(seek, ctx.params(Spacing.XS))
        bar.addView(btnRow, ctx.params(Spacing.XS))
        root.addView(bar, FrameLayout.LayoutParams(MATCH, WRAP, Gravity.BOTTOM))

        val tick = object : Runnable {
            override fun run() {
                if (!dialog.isShowing) return
                val pt = track[idx]
                val frac = idx.toDouble() / (track.size - 1).coerceAtLeast(1)
                val socStart = ride?.socStart ?: 82.0
                val socEnd = ride?.socEnd ?: 68.0
                val socNow = socStart + (socEnd - socStart) * frac
                cluster.telemetry = TelemetrySnapshot(
                    timestampMs = pt.time,
                    demo = true,
                    linkPhase = LinkPhase.READY,
                    linkLive = true,
                    speedKmh = pt.speedKmh,
                    hasSpeed = true,
                    frontSoc = (socNow + 0.5).coerceIn(0.0, 100.0),
                    rearSoc = (socNow - 0.5).coerceIn(0.0, 100.0),
                    totalSoc = socNow.coerceIn(0.0, 100.0),
                    rangeKm = socNow * 1.12,
                    tempC = 29.0 + frac * 3.0,
                    riding = true,
                    leanAngleDeg = (kotlin.math.sin(idx * 0.35) * 14.0).toFloat()
                )
                seek.progress = idx
                infoLbl.text = String.format(Locale.US, "Replay %dx · %.0f km/h · %.1f km · SOC %.0f%%", speedMult, pt.speedKmh, pt.distanceM / 1000.0, socNow)
                playBtn.text = if (playing) "Pause" else "Play"
                if (playing) {
                    idx = (idx + speedMult) % track.size
                }
                handler.postDelayed(this, 180L)
            }
        }

        dialog.setContentView(root)
        dialog.setOnDismissListener {
            handler.removeCallbacksAndMessages(null)
            cluster.release()
        }
        dialog.show()
        cluster.onResume()
        handler.post(tick)
    }

    private fun sampleDemoTrack(): List<RidePoint> {
        val now = System.currentTimeMillis()
        var dist = 0.0
        return (0 until 60).map { i ->
            val spd = (kotlin.math.sin(i * 0.14).coerceAtLeast(0.0) * 78.0) + 12.0 * (if (i in 10..48) 1.0 else 0.0)
            dist += (spd / 3.6) * 2.0
            RidePoint(now + i * 2_000L, 12.9716 + i * 0.0002, 77.5946 + kotlin.math.sin(i * 0.2) * 0.001, spd, dist, 5.0)
        }
    }
}
