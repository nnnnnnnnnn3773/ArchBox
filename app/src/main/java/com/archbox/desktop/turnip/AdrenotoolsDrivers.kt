package com.archbox.desktop.turnip

import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.util.zip.ZipInputStream

/** Driver ready to hand to the embedded compositor (`libwnwayland` -> adrenotools). */
data class HostTurnipDriver(
    val id: String,
    val driverPath: String,
    val libraryName: String,
    val name: String,
    val version: String,
)

/**
 * Port of CronyX `AdrenotoolsManager` + `XServerDisplayActivity.resolveCompositorDriver`
 * (read-only reference, GPL-3.0), trimmed for the embedded Wayland compositor:
 *
 *  - drivers live in `<filesDir>/turnip/<id>/` with `meta.json` + library `.so`
 *    (same layout as CronyX `files/imagefs/contents/adrenotools/<id>/`);
 *  - [installDriver] unpacks a GitHub driver zip: finds `meta.json` (root or
 *    first subfolder), takes `name` as the id and `libraryName` as the `.so`;
 *  - [resolveCompositorDriver] returns the first installed Turnip driver as
 *    `driverPath` (directory with trailing `/`) + `libraryName`, exactly what
 *    `WaylandSession.Config` / `vk_loader.c` expect.
 *
 * Auto mode ([ensureAuto]): when nothing usable is installed, list candidates
 * through [DriverResolver] (same GitHub repositories as CronyX), download the
 * first Turnip zip that installs cleanly, and use it. Nothing is bundled in
 * the APK.
 */
class AdrenotoolsDrivers(private val filesDir: File) {

    val rootDir: File = File(filesDir, DIR_NAME)

    fun enumerateInstalled(): List<String> {
        val dirs = rootDir.listFiles() ?: return emptyList()
        return dirs.filter { it.isDirectory && isTurnipDriver(it.name) }.map { it.name }.sorted()
    }

    fun isTurnipDriver(id: String): Boolean {
        if (id.isBlank() || id.contains('/') || id.contains("..")) return false
        val dir = File(rootDir, id)
        val meta = readMeta(dir) ?: return false
        val lib = meta.optString("libraryName", "")
        if (lib.isEmpty() || !File(dir, lib).isFile) return false
        val identity = (lib + " " + meta.optString("name", "") + " " + meta.optString("driverVersion", "")).lowercase()
        return identity.contains("turnip") || identity.contains("freedreno")
    }

    fun getLibraryName(id: String): String = readMeta(File(rootDir, id))?.optString("libraryName", "") ?: ""

    fun getDriverName(id: String): String = readMeta(File(rootDir, id))?.optString("name", id) ?: id

    fun getDriverPath(id: String): String {
        val p = File(rootDir, id).absolutePath.replace('\\', '/')
        return if (p.endsWith("/")) p else "$p/"
    }

    private fun readMeta(dir: File): JSONObject? {
        val meta = File(dir, META_NAME)
        if (!meta.isFile) return null
        return try {
            JSONObject(meta.readText())
        } catch (e: Exception) {
            null
        }
    }

    /** First installed Turnip driver as (driverPath, libraryName), like CronyX resolveCompositorDriver(). */
    fun resolveCompositorDriver(): HostTurnipDriver? {
        for (id in enumerateInstalled()) {
            val lib = getLibraryName(id)
            if (lib.isEmpty() || DriverStager.elfProblem(File(File(rootDir, id), lib)) != null) continue
            return HostTurnipDriver(
                id = id,
                driverPath = getDriverPath(id),
                libraryName = lib,
                name = getDriverName(id),
                version = readMeta(File(rootDir, id))?.optString("driverVersion", "") ?: "",
            )
        }
        return null
    }

    /**
     * Installs a driver zip (CronyX AdrenotoolsManager.installDriver logic): unpack
     * into a temp dir, locate `meta.json` (root or first subfolder holding one),
     * adopt its `name` as id and `libraryName` as the library file, verify the
     * library is ELF64 AArch64. Returns the new id, or null when the zip is not
     * a valid driver package.
     */
    fun installDriver(zipFile: File, displayName: String = ""): String? {
        val tmp = File(rootDir, ".tmp-" + System.nanoTime())
        if (!rootDir.isDirectory && !rootDir.mkdirs()) return null
        tmp.deleteRecursively()
        if (!tmp.mkdirs()) return null
        var keep = false
        try {
            ZipInputStream(zipFile.inputStream().buffered()).use { zis ->
                while (true) {
                    val entry = zis.nextEntry ?: break
                    if (entry.isDirectory) continue
                    val base = File(entry.name).name
                    if (base.isEmpty() || base == "." || base == "..") continue
                    if (!(base == META_NAME || base.endsWith(".so") || base.endsWith(".json"))) continue
                    val dest = File(tmp, base)
                    FileOutputStream(dest).use { out -> zis.copyTo(out) }
                }
            }
            // meta.json in root or in a subfolder (CronyX supports both layouts)
            var metaFile = File(tmp, META_NAME)
            var driverRoot = tmp
            if (!metaFile.isFile) {
                tmp.listFiles()?.firstOrNull { it.isDirectory && File(it, META_NAME).isFile }?.let {
                    driverRoot = it
                    metaFile = File(it, META_NAME)
                }
            }
            if (!metaFile.isFile) return null
            val meta = try {
                JSONObject(metaFile.readText())
            } catch (e: Exception) {
                return null
            }
            val libName = meta.optString("libraryName", "")
            val libFile = File(driverRoot, libName)
            if (libName.isEmpty() || !libFile.isFile) return null
            if (DriverStager.elfProblem(libFile) != null) return null
            var name = meta.optString("name", "")
            if (name.isBlank()) name = displayName.ifBlank { zipFile.nameWithoutExtension }
            val id = uniqueId(sanitizeId(name))
            val dst = File(rootDir, id)
            if (!driverRoot.renameTo(dst)) {
                // fall back to copy-then-delete when rename across dirs fails
                driverRoot.copyRecursively(dst, overwrite = true)
                driverRoot.deleteRecursively()
            }
            keep = true
            meta.optString("name", "")
            return id
        } catch (e: Exception) {
            return null
        } finally {
            if (!keep) tmp.deleteRecursively()
        }
    }

    /**
     * Returns a usable host Turnip driver: an already installed one, or the
     * first zip from [DriverResolver] repositories that installs cleanly.
     * Blocking network I/O; call from a background thread.
     */
    @Throws(IOException::class)
    fun ensureAuto(cacheDir: File, onProgress: (String, Int) -> Unit = { _, _ -> }): HostTurnipDriver {
        resolveCompositorDriver()?.let { return it }
        val resolver = DriverResolver(cacheDir)
        val all = resolver.listCandidates()
        // Prefer plain Turnip builds (skip Qualcomm proprietary / unrelated
        // zips and device-specific variants: a7xx/a8xx/draft/8g2/...).
        val variantWords = listOf("a7xx", "a8xx", "draft", "8g2", "8elite", "oneui", "experimental")
        val turnip = all.filter {
            val n = it.name.lowercase()
            (n.contains("turnip") || n.contains("freedreno")) &&
                variantWords.none { w -> n.contains(w) }
        }
        val candidates = (turnip + all).distinctBy { it.downloadUrl }
        if (candidates.isEmpty()) throw IOException("no driver archives found in repositories")
        var lastError: String? = null
        for (c in candidates) {
            try {
                onProgress("${c.version}: ${c.name}", 0)
                val zip = resolver.download(c) { pct -> onProgress("${c.version}: ${c.name}", pct) }
                val id = installDriver(zip, c.name)
                zip.delete()
                if (id != null) {
                    resolveCompositorDriver()?.let { return it }
                }
                lastError = "invalid driver archive ${c.name}"
            } catch (e: Exception) {
                lastError = e.message
            }
        }
        throw IOException("no installable Turnip driver (${lastError ?: "unknown error"})")
    }

    private fun sanitizeId(s: String): String =
        s.replace(Regex("[^A-Za-z0-9._-]"), "_").trim('_').take(60).ifBlank { "driver" }

    private fun uniqueId(base: String): String {
        var id = base
        var n = 2
        while (File(rootDir, id).exists()) {
            id = "$base-$n"
            n++
        }
        return id
    }

    companion object {
        const val DIR_NAME = "turnip"
        const val META_NAME = "meta.json"
    }
}
