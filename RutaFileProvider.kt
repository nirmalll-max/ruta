package dev.codesurgen.ruta

import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.provider.OpenableColumns
import java.io.File
import java.io.FileNotFoundException

/**
 * Minimal zero-dependency read-only FileProvider replacement (no AndroidX required).
 * Exposes ONLY files inside approved subdirectories of [Context.getFilesDir] using canonical
 * path containment checks so no path traversal is possible.
 */
class RutaFileProvider : ContentProvider() {
    override fun onCreate(): Boolean = true

    override fun getType(uri: Uri): String {
        val file = resolve(uri) ?: return "application/octet-stream"
        return mimeFor(file.name)
    }

    override fun query(
        uri: Uri,
        projection: Array<out String>?,
        selection: String?,
        selectionArgs: Array<out String>?,
        sortOrder: String?
    ): Cursor? {
        val file = resolve(uri) ?: return null
        val cols = projection ?: arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE)
        val cursor = MatrixCursor(cols, 1)
        val row = Array<Any?>(cols.size) { i ->
            when (cols[i]) {
                OpenableColumns.DISPLAY_NAME -> file.name
                OpenableColumns.SIZE -> file.length()
                else -> null
            }
        }
        cursor.addRow(row)
        return cursor
    }

    override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor {
        if (mode != "r") throw SecurityException("RutaFileProvider is read-only")
        val file = resolve(uri) ?: throw FileNotFoundException("File not found: $uri")
        if (!file.isFile) throw FileNotFoundException("Not a file: $uri")
        return ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)
    }

    override fun insert(uri: Uri, values: ContentValues?): Uri? = throw UnsupportedOperationException("Read-only provider")
    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int = throw UnsupportedOperationException("Read-only provider")
    override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?): Int = throw UnsupportedOperationException("Read-only provider")

    private fun resolve(uri: Uri): File? {
        val ctx = context ?: return null
        val segments = uri.pathSegments
        if (segments.size < 2) return null
        val bucket = segments[0]
        if (bucket !in ALLOWED_BUCKETS) return null
        val baseDir = File(ctx.filesDir, bucket).canonicalFile
        val rel = segments.drop(1).joinToString(File.separator)
        val candidate = File(baseDir, rel).canonicalFile
        if (!candidate.path.startsWith(baseDir.path + File.separator)) return null
        return candidate
    }

    companion object {
        private val ALLOWED_BUCKETS = setOf(
            "diagnostics", "exports", "skins", "story", "backups", "vault", "places"
        )

        fun authority(context: Context): String = "${context.packageName}.fileprovider"

        /** Builds a content:// URI for a file inside an approved filesDir subdirectory. */
        fun uriFor(context: Context, file: File): Uri {
            val filesRoot = context.filesDir.canonicalFile
            val target = file.canonicalFile
            require(target.path.startsWith(filesRoot.path + File.separator)) {
                "File must reside under filesDir"
            }
            val rel = target.path.removePrefix(filesRoot.path + File.separator)
                .replace(File.separatorChar, '/')
            val bucket = rel.substringBefore('/')
            require(bucket in ALLOWED_BUCKETS) { "Unapproved file bucket: $bucket" }
            return Uri.Builder()
                .scheme("content")
                .authority(authority(context))
                .encodedPath("/$rel")
                .build()
        }

        private fun mimeFor(name: String): String {
            val lower = name.lowercase()
            return when {
                lower.endsWith(".csv") -> "text/csv"
                lower.endsWith(".gpx") -> "application/gpx+xml"
                lower.endsWith(".json") -> "application/json"
                lower.endsWith(".zip") || lower.endsWith(".rutaskin") -> "application/zip"
                lower.endsWith(".png") -> "image/png"
                lower.endsWith(".jpg") || lower.endsWith(".jpeg") -> "image/jpeg"
                lower.endsWith(".webp") -> "image/webp"
                lower.endsWith(".pdf") -> "application/pdf"
                lower.endsWith(".txt") || lower.endsWith(".log") -> "text/plain"
                else -> "application/octet-stream"
            }
        }
    }
}
