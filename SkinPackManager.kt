package dev.codesurgen.ruta

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Typeface
import android.net.Uri
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.File
import java.io.FileOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

/** Loaded bitmaps for a Figma 1024x1024 PNG dial pack; recycles cleanly on replacement/release. */
data class LoadedDialSkin(
    val spec: CustomDialSkinSpec,
    val dialPlate: Bitmap?,
    val needle: Bitmap?,
    val centerCap: Bitmap?,
    val glassOverlay: Bitmap?
) {
    fun recycle() {
        listOfNotNull(dialPlate, needle, centerCap, glassOverlay).forEach {
            if (!it.isRecycled) it.recycle()
        }
    }
}

/**
 * M2 Skin Pack & Custom Font Manager:
 *  - Imports/exports `.rutaskin` ZIP bundles (`skin.json` + PNG layers + theme config JSON).
 *  - Imports individual Figma PNG dial layers (`dial_plate.png`, `needle.png`, `center_cap.png`, `glass_overlay.png`).
 *  - Imports custom `.ttf` / `.otf` fonts into `filesDir/fonts/`.
 *  - Safely downsamples bitmaps and prevents zip-slip attacks during extraction.
 */
object SkinPackManager {
    private const val SKINS_DIR = "skins"
    private const val FONTS_DIR = "fonts"

    fun skinsRoot(context: Context): File = File(context.applicationContext.filesDir, SKINS_DIR).apply { mkdirs() }
    fun fontsRoot(context: Context): File = File(context.applicationContext.filesDir, FONTS_DIR).apply { mkdirs() }

    /** Imports a `.ttf` or `.otf` font URI into `filesDir/fonts/` and returns the saved path. */
    fun importFont(context: Context, uri: Uri, suggestedName: String = "custom_font.ttf"): String? {
        return runCatching {
            val safeName = suggestedName.replace(Regex("[^a-zA-Z0-9._-]"), "_").ifBlank { "custom_font.ttf" }
            val ext = if (safeName.lowercase().endsWith(".otf")) ".otf" else ".ttf"
            val target = File(fontsRoot(context), "font_${System.currentTimeMillis()}$ext")
            context.contentResolver.openInputStream(uri)?.use { input ->
                FileOutputStream(target).use { out -> input.copyTo(out) }
            } ?: return null
            // Verify Typeface loads cleanly before keeping
            val tf = runCatching { Typeface.createFromFile(target) }.getOrNull()
            if (tf == null) {
                target.delete()
                return null
            }
            target.absolutePath
        }.getOrNull()
    }

    fun loadCustomFont(path: String?): Typeface? {
        if (path.isNullOrBlank()) return null
        val f = File(path)
        if (!f.isFile) return null
        return runCatching { Typeface.createFromFile(f) }.getOrNull()
    }

    /** Imports a `.rutaskin` ZIP bundle safely into `filesDir/skins/<id>/` with zip-slip protection. */
    fun importSkinZip(context: Context, uri: Uri): Pair<CustomDialSkinSpec?, ClusterThemeConfig?> {
        val skinDir = File(skinsRoot(context), "skin_${System.currentTimeMillis()}").apply { mkdirs() }
        val canonicalRoot = skinDir.canonicalFile
        var extracted = false
        runCatching {
            context.contentResolver.openInputStream(uri)?.use { raw ->
                ZipInputStream(BufferedInputStream(raw)).use { zis ->
                    var entry: ZipEntry? = zis.nextEntry
                    while (entry != null) {
                        if (!entry.isDirectory) {
                            val cleanName = File(entry.name).name
                            val dest = File(canonicalRoot, cleanName).canonicalFile
                            if (dest.path.startsWith(canonicalRoot.path + File.separator)) {
                                FileOutputStream(dest).use { out -> zis.copyTo(out) }
                                extracted = true
                            }
                        }
                        zis.closeEntry()
                        entry = zis.nextEntry
                    }
                }
            }
        }
        if (!extracted) {
            skinDir.deleteRecursively()
            return null to null
        }
        val skinJsonFile = File(skinDir, "skin.json")
        val spec = if (skinJsonFile.isFile) {
            runCatching { CustomDialSkinSpec.fromJson(JSONObject(skinJsonFile.readText()), skinDir.absolutePath) }.getOrNull()
        } else null
        val themeJsonFile = File(skinDir, "theme.json")
        val cfg = if (themeJsonFile.isFile) {
            runCatching { ClusterThemeConfig.fromJson(JSONObject(themeJsonFile.readText())) }.getOrNull()
        } else null
        return spec to cfg
    }

    /** Imports an individual PNG layer (`dial_plate.png`, `needle.png`, etc.) into the active custom skin folder. */
    fun importLayerPng(context: Context, currentDir: String?, layerFilename: String, uri: Uri): String? {
        return runCatching {
            val dir = if (!currentDir.isNullOrBlank() && File(currentDir).isDirectory) {
                File(currentDir)
            } else {
                File(skinsRoot(context), "figma_pack").apply { mkdirs() }
            }
            val dest = File(dir, layerFilename)
            context.contentResolver.openInputStream(uri)?.use { input ->
                FileOutputStream(dest).use { out -> input.copyTo(out) }
            } ?: return null
            val jsonFile = File(dir, "skin.json")
            if (!jsonFile.isFile) {
                jsonFile.writeText(CustomDialSkinSpec(name = "Figma Dial Pack").toJson().toString(2))
            }
            dir.absolutePath
        }.getOrNull()
    }

    /** Loads downsampled bitmaps for a custom dial pack (never crashes on missing layers). */
    fun loadSkinBitmaps(dirPath: String?, maxDim: Int = 1024): LoadedDialSkin? {
        if (dirPath.isNullOrBlank()) return null
        val dir = File(dirPath)
        if (!dir.isDirectory) return null
        val jsonFile = File(dir, "skin.json")
        val spec = if (jsonFile.isFile) {
            runCatching { CustomDialSkinSpec.fromJson(JSONObject(jsonFile.readText()), dir.absolutePath) }.getOrNull()
                ?: CustomDialSkinSpec(dirPath = dir.absolutePath)
        } else CustomDialSkinSpec(dirPath = dir.absolutePath)

        fun decode(name: String?): Bitmap? {
            if (name.isNullOrBlank()) return null
            val f = File(dir, name)
            if (!f.isFile) return null
            return runCatching {
                val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                BitmapFactory.decodeFile(f.absolutePath, opts)
                var sample = 1
                while (opts.outWidth / sample > maxDim || opts.outHeight / sample > maxDim) sample *= 2
                val loadOpts = BitmapFactory.Options().apply { inSampleSize = sample }
                BitmapFactory.decodeFile(f.absolutePath, loadOpts)
            }.getOrNull()
        }

        val plate = decode(spec.dialPlate)
        val needle = decode(spec.needle)
        val cap = decode(spec.centerCap)
        val glass = decode(spec.glassOverlay)
        if (plate == null && needle == null && cap == null && glass == null) return null
        return LoadedDialSkin(spec, plate, needle, cap, glass)
    }

    /** Exports current theme config + optional active skin files as a `.rutaskin` ZIP in `filesDir/skins/`. */
    fun exportSkinBundle(context: Context, config: ClusterThemeConfig, skinName: String = "ruta-custom"): File? {
        return runCatching {
            val safe = skinName.replace(Regex("[^a-zA-Z0-9_-]"), "_").ifBlank { "ruta-custom" }
            val outFile = File(skinsRoot(context), "$safe.rutaskin")
            ZipOutputStream(FileOutputStream(outFile)).use { zos ->
                zos.putNextEntry(ZipEntry("theme.json"))
                zos.write(config.toJson().toString(2).toByteArray(Charsets.UTF_8))
                zos.closeEntry()

                val dir = config.activeSkinDir?.let(::File)?.takeIf { it.isDirectory }
                if (dir != null) {
                    dir.listFiles()?.filter { it.isFile }?.forEach { file ->
                        zos.putNextEntry(ZipEntry(file.name))
                        file.inputStream().use { it.copyTo(zos) }
                        zos.closeEntry()
                    }
                } else {
                    zos.putNextEntry(ZipEntry("skin.json"))
                    zos.write(CustomDialSkinSpec(name = config.preset.label).toJson().toString(2).toByteArray(Charsets.UTF_8))
                    zos.closeEntry()
                }
            }
            outFile
        }.getOrNull()
    }
}
