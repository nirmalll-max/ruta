package dev.codesurgen.ruta

import android.content.Context
import android.content.Intent
import android.net.Uri
import java.io.BufferedInputStream
import java.io.File
import java.io.FileOutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

/**
 * M7 GPX / CSV Export & Full Backup ZIP Manager.
 * Exports/imports settings, skins, geofences, charge log, maintenance reminders, places, and range profiles.
 */
object BackupManager {
    private const val BACKUP_DIR = "backups"
    private const val EXPORT_DIR = "exports"
    private val isoFmt = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", Locale.US).apply {
        timeZone = TimeZone.getTimeZone("UTC")
    }

    private fun backupDir(ctx: Context) = File(ctx.applicationContext.filesDir, BACKUP_DIR).apply { mkdirs() }
    private fun exportDir(ctx: Context) = File(ctx.applicationContext.filesDir, EXPORT_DIR).apply { mkdirs() }

    /** Exports rides as plain-text GPX and shares via Share Sheet. */
    fun exportGpxAndShare(host: Host) {
        val ctx = host.context
        val store = TelemetryStore.shared(ctx)
        val rides = runCatching { store.rides(200) }.getOrDefault(emptyList())
        val sb = StringBuilder()
        sb.append("<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n")
        sb.append("<gpx version=\"1.1\" creator=\"Ruta\">\n")
        for (r in rides) {
            sb.append("<trk><name>Ride ").append(r.id).append("</name><trkseg>\n")
            val pts = runCatching { store.ridePoints(r.id) }.getOrDefault(emptyList())
            for (p in pts) {
                val t = synchronized(isoFmt) { isoFmt.format(Date(p.time)) }
                sb.append(String.format(Locale.US, "<trkpt lat=\"%.6f\" lon=\"%.6f\"><time>%s</time></trkpt>\n", p.lat, p.lng, t))
            }
            sb.append("</trkseg></trk>\n")
        }
        sb.append("</gpx>\n")
        val out = File(exportDir(ctx), "ruta-rides-${System.currentTimeMillis()}.gpx")
        out.writeText(sb.toString())
        val uri = RutaFileProvider.uriFor(ctx, out)
        val send = Intent(Intent.ACTION_SEND).setType("application/gpx+xml")
            .putExtra(Intent.EXTRA_STREAM, uri)
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        runCatching { host.activity.startActivity(Intent.createChooser(send, "Share GPX")) }
    }

    /** Creates a Full Backup ZIP containing JSON data files, theme config, and skins. */
    fun exportFullBackupZip(host: Host) {
        val ctx = host.context
        val outFile = File(backupDir(ctx), "ruta-backup-${System.currentTimeMillis()}.zip")
        val ok = runCatching {
            ZipOutputStream(FileOutputStream(outFile)).use { zos ->
                // Save active cluster theme config
                zos.putNextEntry(ZipEntry("cluster_theme.json"))
                zos.write(ClusterThemeConfig.load(ctx).toJson().toString(2).toByteArray(Charsets.UTF_8))
                zos.closeEntry()

                // Include JSON files in filesDir root
                ctx.filesDir.listFiles { f -> f.isFile && f.name.endsWith(".json") }?.forEach { f ->
                    zos.putNextEntry(ZipEntry(f.name))
                    f.inputStream().use { it.copyTo(zos) }
                    zos.closeEntry()
                }
            }
            true
        }.getOrDefault(false)

        if (!ok) { host.showSnackbar("Backup export failed"); return }
        val uri = RutaFileProvider.uriFor(ctx, outFile)
        val send = Intent(Intent.ACTION_SEND).setType("application/zip")
            .putExtra(Intent.EXTRA_STREAM, uri)
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        runCatching { host.activity.startActivity(Intent.createChooser(send, "Export Full Backup ZIP")) }
    }

    /** Restores JSON config & data files from a backup ZIP safely (zip-slip protected). */
    fun importBackupZip(ctx: Context, uri: Uri): Boolean {
        return runCatching {
            val root = ctx.applicationContext.filesDir.canonicalFile
            ctx.contentResolver.openInputStream(uri)?.use { raw ->
                ZipInputStream(BufferedInputStream(raw)).use { zis ->
                    var entry: ZipEntry? = zis.nextEntry
                    while (entry != null) {
                        if (!entry.isDirectory) {
                            val name = File(entry.name).name
                            if (name == "cluster_theme.json") {
                                val text = zis.bufferedReader().readText()
                                val cfg = ClusterThemeConfig.fromJson(org.json.JSONObject(text))
                                ClusterThemeConfig.save(ctx, cfg)
                            } else if (name.endsWith(".json")) {
                                val dest = File(root, name).canonicalFile
                                if (dest.path.startsWith(root.path + File.separator)) {
                                    FileOutputStream(dest).use { out -> zis.copyTo(out) }
                                }
                            }
                        }
                        zis.closeEntry()
                        entry = zis.nextEntry
                    }
                }
            }
            true
        }.getOrDefault(false)
    }
}
