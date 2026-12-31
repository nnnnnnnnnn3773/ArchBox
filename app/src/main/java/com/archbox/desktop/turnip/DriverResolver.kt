package com.archbox.desktop.turnip

import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL

/** One downloadable driver archive (zip) from a GitHub release, as listed by [DriverResolver]. */
data class DriverInfo(
    val name: String,
    val version: String,
    val downloadUrl: String,
    val repoName: String,
    val size: Long = 0L,
    val publishedAt: String = "",
)

/**
 * Port of CronyX `DriverResolver` (read-only reference, GPL-3.0): lists driver
 * archives from the same GitHub driver repositories and downloads a chosen zip
 * to the app cache. Trimmed to the parts the host Wayland compositor needs:
 * no UI cache, no custom-repo prefs, HttpURLConnection instead of OkHttp.
 */
class DriverResolver(private val cacheDir: File) {

    /** Same repositories as CronyX, K11MCH1 first: its Turnip builds carry the unsupported-GPU hacks. */
    val repositories: List<String> = listOf(
        "K11MCH1/AdrenoToolsDrivers",
        "MrPurple666/purple-turnip",
        "crueter/GameHub-8Elite-Drivers",
        "Weab-chan/freedreno_turnip-CI",
        "StevenMXZ/Adreno-Tools-Drivers",
    )

    /** All zip assets from all repositories, newest releases first per repository. */
    @Throws(IOException::class)
    fun listCandidates(): List<DriverInfo> {
        val out = ArrayList<DriverInfo>()
        var lastError: IOException? = null
        for (repo in repositories) {
            try {
                out.addAll(fetchRepo(repo))
            } catch (e: IOException) {
                lastError = e
            }
        }
        if (out.isEmpty() && lastError != null) throw lastError
        return out
    }

    /** Drivers of one repository (all zip assets of its releases), blocking network call. */
    @Throws(IOException::class)
    fun fetchDrivers(repo: String): List<DriverInfo> = fetchRepo(repo)

    fun displayName(repo: String): String = when (repo) {
        "K11MCH1/AdrenoToolsDrivers" -> "KIMCHI Turnip (AdrenoToolsDrivers)"
        "MrPurple666/purple-turnip" -> "Mr. Purple Turnip"
        "crueter/GameHub-8Elite-Drivers" -> "GameHub 8 Elite Drivers"
        "Weab-chan/freedreno_turnip-CI" -> "Weab-chan Turnip CI"
        "StevenMXZ/Adreno-Tools-Drivers" -> "Adreno Tools Drivers"
        else -> repo
    }

    private fun fetchRepo(repo: String): List<DriverInfo> {
        val url = "https://api.github.com/repos/$repo/releases?per_page=100"
        val body = httpGet(url) ?: throw IOException("HTTP error for $url")
        val releases = JSONArray(body)
        val result = ArrayList<DriverInfo>()
        for (i in 0 until releases.length()) {
            val rel = releases.getJSONObject(i)
            if (rel.optBoolean("draft")) continue
            val tag = rel.optString("tag_name", "")
            val relName = rel.optString("name", tag)
            val assets = rel.optJSONArray("assets") ?: continue
            for (j in 0 until assets.length()) {
                val a = assets.getJSONObject(j)
                val fileName = a.optString("name", "")
                if (!fileName.endsWith(".zip", ignoreCase = true)) continue
                result.add(
                    DriverInfo(
                        name = cleanName(fileName),
                        version = tag,
                        downloadUrl = a.optString("browser_download_url", ""),
                        repoName = repo,
                        size = a.optLong("size", 0L),
                        publishedAt = rel.optString("published_at", ""),
                    )
                )
            }
        }
        return result
    }

    private fun cleanName(fileName: String): String {
        val base = fileName.substringBeforeLast('.')
        return base.replace(Regex("[^A-Za-z0-9._-]"), "_")
    }

    private fun httpGet(url: String): String? {
        val conn = URL(url).openConnection() as HttpURLConnection
        conn.connectTimeout = 15_000
        conn.readTimeout = 30_000
        conn.setRequestProperty("Accept", "application/vnd.github+json")
        conn.setRequestProperty("User-Agent", "ArchBox")
        try {
            if (conn.responseCode != 200) return null
            return conn.inputStream.bufferedReader().use { it.readText() }
        } finally {
            conn.disconnect()
        }
    }

    /** Downloads [driver]'s zip into the cache dir; returns the file. Blocking, reports 0..100. */
    @Throws(IOException::class)
    fun download(driver: DriverInfo, onProgress: (Int) -> Unit = {}): File {
        if (!cacheDir.isDirectory && !cacheDir.mkdirs()) throw IOException("no cache dir")
        val dest = File(cacheDir, "${driver.name}.zip")
        var lastError: Exception? = null
        val urls = listOf(driver.downloadUrl) // direct GitHub asset (redirects followed)
        for (u in urls) {
            try {
                val conn = URL(u).openConnection() as HttpURLConnection
                conn.connectTimeout = 20_000
                conn.readTimeout = 60_000
                conn.instanceFollowRedirects = true
                conn.setRequestProperty("User-Agent", "ArchBox")
                try {
                    val code = conn.responseCode
                    if (code != 200) throw IOException("HTTP $code")
                    val total = conn.contentLengthLong.takeIf { it > 0L } ?: driver.size.takeIf { it > 0L } ?: 0L
                    var done = 0L
                    var lastPct = -1
                    conn.inputStream.use { input ->
                        FileOutputStream(dest).use { out ->
                            val buf = ByteArray(64 * 1024)
                            while (true) {
                                val n = input.read(buf)
                                if (n < 0) break
                                if (n == 0) continue
                                out.write(buf, 0, n)
                                done += n
                                if (total > 0L) {
                                    val pct = ((done * 100L) / total).toInt().coerceIn(0, 100)
                                    if (pct != lastPct) {
                                        lastPct = pct
                                        onProgress(pct)
                                    }
                                }
                            }
                            out.fd.sync()
                        }
                    }
                } finally {
                    conn.disconnect()
                }
                return dest
            } catch (e: Exception) {
                dest.delete()
                lastError = e
            }
        }
        throw IOException("download failed: ${lastError?.message}")
    }
}
