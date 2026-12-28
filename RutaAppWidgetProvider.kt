package dev.codesurgen.ruta

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.widget.RemoteViews
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.roundToInt

/**
 * M1 Home-screen widget displaying cached Front/Rear battery %, estimated range km,
 * status (Parked / Riding / Charging), and last-parked time. Updates safely on telemetry
 * state changes and the periodic AppWidgetProvider interval.
 */
class RutaAppWidgetProvider : AppWidgetProvider() {
    override fun onUpdate(context: Context, appWidgetManager: AppWidgetManager, appWidgetIds: IntArray) {
        val snap = AppTelemetryHub.current
        cache(context, snap)
        for (id in appWidgetIds) updateOne(context, appWidgetManager, id)
    }

    override fun onReceive(context: Context, intent: Intent) {
        super.onReceive(context, intent)
        if (intent.action == ACTION_REFRESH) {
            updateAll(context)
        }
    }

    companion object {
        const val ACTION_REFRESH = "dev.codesurgen.ruta.ACTION_WIDGET_REFRESH"
        private const val PREFS = "ruta_widget"
        private val timeFmt = SimpleDateFormat("HH:mm", Locale.US)

        fun cache(context: Context, snap: TelemetrySnapshot) {
            val prefs = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            val ed = prefs.edit()
            snap.frontSoc?.let { ed.putInt("front", it.roundToInt()) }
            snap.rearSoc?.let { ed.putInt("rear", it.roundToInt()) }
            snap.rangeKm?.let { ed.putInt("range", it.roundToInt()) }
            ed.putString("status", snap.statusLabel)
            if (snap.parkedTimeMs > 0L) ed.putLong("parked_ms", snap.parkedTimeMs)
            ed.apply()
        }

        fun updateAll(context: Context) {
            runCatching {
                val app = context.applicationContext
                val mgr = AppWidgetManager.getInstance(app) ?: return
                val ids = mgr.getAppWidgetIds(ComponentName(app, RutaAppWidgetProvider::class.java))
                if (ids.isEmpty()) return
                cache(app, AppTelemetryHub.current)
                for (id in ids) updateOne(app, mgr, id)
            }
        }

        private fun updateOne(context: Context, mgr: AppWidgetManager, widgetId: Int) {
            val layoutId = context.resources.getIdentifier("ruta_widget", "layout", context.packageName)
            if (layoutId == 0) return
            val rv = RemoteViews(context.packageName, layoutId)
            val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

            val front = if (prefs.contains("front")) "${prefs.getInt("front", 0)}%" else "--"
            val rear = if (prefs.contains("rear")) "${prefs.getInt("rear", 0)}%" else "--"
            val range = if (prefs.contains("range")) "${prefs.getInt("range", 0)} km" else "-- km"
            val status = prefs.getString("status", "Parked") ?: "Parked"
            val parkedMs = prefs.getLong("parked_ms", 0L)
            val parkedTxt = if (parkedMs > 0L) {
                "Parked ${synchronized(timeFmt) { timeFmt.format(Date(parkedMs)) }}"
            } else "Last parked: --"

            fun id(name: String) = context.resources.getIdentifier(name, "id", context.packageName)
            id("widget_status").takeIf { it != 0 }?.let { rv.setTextViewText(it, status) }
            id("widget_range").takeIf { it != 0 }?.let { rv.setTextViewText(it, range) }
            id("widget_front").takeIf { it != 0 }?.let { rv.setTextViewText(it, "F $front") }
            id("widget_rear").takeIf { it != 0 }?.let { rv.setTextViewText(it, "R $rear") }
            id("widget_parked").takeIf { it != 0 }?.let { rv.setTextViewText(it, parkedTxt) }

            val launch = Intent(context, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP
            }
            val pi = PendingIntent.getActivity(
                context, widgetId, launch,
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
            )
            id("widget_root").takeIf { it != 0 }?.let { rv.setOnClickPendingIntent(it, pi) }

            mgr.updateAppWidget(widgetId, rv)
        }
    }
}
