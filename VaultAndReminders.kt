package dev.codesurgen.ruta

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream

data class VaultDoc(
    val id: String,
    val title: String,
    val fileName: String,
    val expiryDate: String
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("id", id)
        put("title", title)
        put("file", fileName)
        put("expiry", expiryDate)
    }

    companion object {
        fun fromJson(o: JSONObject) = VaultDoc(
            id = o.optString("id"),
            title = o.optString("title"),
            fileName = o.optString("file"),
            expiryDate = o.optString("expiry")
        )
    }
}

data class MaintenanceReminder(
    val id: String,
    val title: String,
    val dueDateIso: String,
    val dueOdoKm: Int,
    val done: Boolean = false
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("id", id)
        put("title", title)
        put("date", dueDateIso)
        put("odo", dueOdoKm)
        put("done", done)
    }

    companion object {
        fun fromJson(o: JSONObject) = MaintenanceReminder(
            id = o.optString("id"),
            title = o.optString("title"),
            dueDateIso = o.optString("date"),
            dueOdoKm = o.optInt("odo", 0),
            done = o.optBoolean("done", false)
        )
    }
}

/**
 * M6 Local Document Vault & Maintenance Reminders.
 *  - Securely copies RC / DL / Insurance / PUC / Warranty PDFs & images into `filesDir/vault/`.
 *  - Opens docs via `RutaFileProvider` read-only URI grant.
 *  - Schedules date reminders via `AlarmManager` with graceful non-exact fallback on Android 12+.
 */
object VaultAndReminders {
    private const val VAULT_DIR = "vault"
    private const val DOCS_INDEX = "vault_docs.json"
    private const val REMINDERS_FILE = "maintenance_reminders.json"

    private fun vaultDir(ctx: Context): File = File(ctx.applicationContext.filesDir, VAULT_DIR).apply { mkdirs() }
    private fun docsFile(ctx: Context) = File(ctx.applicationContext.filesDir, DOCS_INDEX)
    private fun remindersFile(ctx: Context) = File(ctx.applicationContext.filesDir, REMINDERS_FILE)

    fun loadDocs(ctx: Context): List<VaultDoc> {
        val f = docsFile(ctx)
        if (!f.isFile) return emptyList()
        return runCatching {
            val arr = JSONArray(f.readText())
            buildList { for (i in 0 until arr.length()) add(VaultDoc.fromJson(arr.getJSONObject(i))) }
        }.getOrDefault(emptyList())
    }

    fun importDoc(ctx: Context, title: String, expiry: String, uri: Uri, ext: String = "pdf"): VaultDoc? {
        return runCatching {
            val id = "doc_${System.currentTimeMillis()}"
            val cleanExt = ext.trimStart('.').ifBlank { "pdf" }
            val name = "$id.$cleanExt"
            val dest = File(vaultDir(ctx), name)
            ctx.contentResolver.openInputStream(uri)?.use { input ->
                FileOutputStream(dest).use { out -> input.copyTo(out) }
            } ?: return null
            val doc = VaultDoc(id, title.ifBlank { "Document" }, name, expiry)
            val all = loadDocs(ctx) + doc
            val arr = JSONArray()
            all.forEach { arr.put(it.toJson()) }
            docsFile(ctx).writeText(arr.toString(2))
            doc
        }.getOrNull()
    }

    fun openDoc(host: Host, doc: VaultDoc) {
        val file = File(vaultDir(host.context), doc.fileName)
        if (!file.isFile) { host.showSnackbar("Document file missing"); return }
        val uri = RutaFileProvider.uriFor(host.context, file)
        val mime = if (doc.fileName.endsWith(".pdf")) "application/pdf" else "image/*"
        val intent = Intent(Intent.ACTION_VIEW).setDataAndType(uri, mime)
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        runCatching { host.activity.startActivity(intent) }
            .onFailure { host.showSnackbar("No viewer app installed") }
    }

    fun loadReminders(ctx: Context): List<MaintenanceReminder> {
        val f = remindersFile(ctx)
        if (!f.isFile) {
            return listOf(
                MaintenanceReminder("r1", "Tyre Pressure Check (F/R)", "Every 2 weeks", 0),
                MaintenanceReminder("r2", "Brake Pad Inspection", "2027-03-01", 5000),
                MaintenanceReminder("r3", "First Scheduled Service", "2027-06-01", 10000),
                MaintenanceReminder("r4", "Insurance Renewal", "2027-12-01", 0)
            )
        }
        return runCatching {
            val arr = JSONArray(f.readText())
            buildList { for (i in 0 until arr.length()) add(MaintenanceReminder.fromJson(arr.getJSONObject(i))) }
        }.getOrDefault(emptyList())
    }

    fun saveReminders(ctx: Context, list: List<MaintenanceReminder>) {
        val arr = JSONArray()
        list.forEach { arr.put(it.toJson()) }
        runCatching { remindersFile(ctx).writeText(arr.toString(2)) }
    }

    fun scheduleAlarm(ctx: Context, triggerAtMs: Long, reqCode: Int) {
        val mgr = ctx.getSystemService(AlarmManager::class.java) ?: return
        val pi = PendingIntent.getActivity(
            ctx, reqCode,
            Intent(ctx, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        runCatching {
            if (Build.VERSION.SDK_INT >= 31 && mgr.canScheduleExactAlarms()) {
                mgr.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, triggerAtMs, pi)
            } else {
                mgr.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, triggerAtMs, pi)
            }
        }
    }
}
