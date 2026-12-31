package com.archbox.installer

import org.apache.commons.compress.archivers.tar.TarArchiveEntry
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream
import org.apache.commons.compress.compressors.xz.XZCompressorInputStream
import java.io.BufferedInputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.MalformedURLException
import java.net.URL
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Paths
import java.nio.file.attribute.FileTime
import java.security.MessageDigest
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.cancellation.CancellationException

/**
 * Pinned ArchBox-built Arch Linux ARM aarch64 rootfs (kde edition:
 * lite + KDE Plasma, release `rootfs-202612311406-kde-arm24` of the
 * ArchBox-rootfs repo, built by GitHub Actions on a native ARM runner
 * via pacstrap; Mesa rebuilt with KGSL/freedreno Vulkan and KWin
 * rebuilt with nested-desktop patches).
 * Verified 2026-12-31: GitHub release-asset digest and the release's
 * CI-generated SHA256SUMS.txt agree; size cross-checked against a live
 * HEAD Content-Length (see modules/m1-rootfs-pin/PINNED_ROOTFS.md).
 * Never pin a moving "latest" URL.
 */
const val DEFAULT_ROOTFS_URL: String =
    "https://github.com/nnnnnnnnnn3773/ArchBox-rootfs/releases/download/rootfs-202612311406-kde-arm24/rootfs-kde.tar.xz"

/** SHA-256 (lowercase hex) of the exact asset at [DEFAULT_ROOTFS_URL]. */
const val PINNED_ROOTFS_SHA256_HEX: String =
    "c6ebcf27dfd72ee118b3ae9a8e8f5236f2def90dfa6bc056433aad4560ad1b29"

/** Exact byte size of that asset. */
const val PINNED_ROOTFS_SIZE_BYTES: Long = 925_795_592L

/**
 * Free-space headroom required before an install starts (~6 GiB). It must
 * cover the compressed download, the extracted rootfs (several times larger)
 * and this installer's temporary generation directory.
 */
// 8 GiB (the KDE edition archive is 883 MiB and extracts to several GiB,
// including the in-image Mesa/KWin build toolchains). (Was 2.5 GiB for the lite edition; originally
// 2500 * 1024^3 = 2.5 TiB — caught on-device 2026-12-30:
// "required=2684354560000" on a phone with ~49 GB free.)
const val MIN_FREE_SPACE_BYTES: Long = 8_589_934_592L

private val SHA256_HEX_REGEX = Regex("[0-9a-fA-F]{64}")

/** Per-chunk download progress: bytes downloaded so far and total (-1 = unknown). */
fun interface ProgressCallback {
    fun onProgress(downloadedBytes: Long, totalBytes: Long)
}

/**
 * Configuration for [RootfsInstaller]. All values are plain data so the
 * first-run UI can build them from settings without Android types.
 *
 * @property pinnedSha256Hex expected SHA-256 of the archive; null/blank means
 * "not pinned" and (unless [allowUnpinnedSha256]) fails closed before any
 * network traffic.
 * @property expectedSizeBytes exact archive size, or -1 when unknown. When
 * known it is enforced on the resumed/final file and via Range handling.
 * @property minFreeSpaceBytes free space required on the files volume before
 * downloading starts; see [MIN_FREE_SPACE_BYTES] (~6 GiB for the KDE edition).
 */
data class InstallerConfig(
    val url: String = DEFAULT_ROOTFS_URL,
    val pinnedSha256Hex: String? = PINNED_ROOTFS_SHA256_HEX.takeIf { it.isNotBlank() },
    val expectedSizeBytes: Long = PINNED_ROOTFS_SIZE_BYTES,
    val downloadFileName: String = "rootfs.tar.xz",
    val minFreeSpaceBytes: Long = MIN_FREE_SPACE_BYTES,
    val connectTimeoutMs: Int = 15_000,
    val readTimeoutMs: Int = 60_000,
    /** Development escape hatch only; never true in release builds. */
    val allowUnpinnedSha256: Boolean = false,
    /**
     * Paths (relative to the guest root) that must exist after extraction for
     * the generation to be considered complete. A path satisfied by a symlink
     * itself counts, because guest-absolute symlinks (e.g. bin -> usr/bin)
     * must not be resolved on the host.
     */
    val requiredRootfsPaths: List<String> = listOf("etc", "usr/bin", "etc/pacman.conf"),
    /** Run [Provisioner] file steps before switching the current generation. */
    val runProvisioning: Boolean = true,
    /**
     * Optional guest-side provisioning hook (Flow B, modules/m2-provision-hook):
     * runs INSIDE the guest (e.g. pacman-key init, useradd) after the file
     * steps above and BEFORE the generation marker flips. Returning false or
     * throwing discards the new generation and keeps the previous one current.
     * Null = old behaviour (marker flips without guest commands).
     */
    val guestProvisioningHook: (suspend (rootfs: File) -> Boolean)? = null,
    /**
     * Strip the single top-level directory inside the archive (ArchBox
     * release tarballs wrap everything under `rootfs-<edition>/`). Set
     * false for flat tarballs.
     */
    val stripFirstComponent: Boolean = true,
    /** Download progress is throttled to at most this cadence (plus a final call). */
    val downloadProgressMinIntervalMs: Long = 100L,
    val bufferSizeBytes: Int = 64 * 1024
) {
    init {
        require(url.isNotBlank()) { "InstallerConfig.url must not be blank" }
        require(!url.contains(' ') && !url.contains('\n')) { "InstallerConfig.url contains whitespace" }
        val pinned = pinnedSha256Hex
        require(pinned == null || pinned.isBlank() || SHA256_HEX_REGEX.matches(pinned.trim())) {
            "InstallerConfig.pinnedSha256Hex must be 64 hex characters"
        }
        require(expectedSizeBytes == -1L || expectedSizeBytes > 0L) {
            "InstallerConfig.expectedSizeBytes must be -1 (unknown) or > 0"
        }
        require(downloadFileName.isNotBlank() && '/' !in downloadFileName && '\\' !in downloadFileName) {
            "InstallerConfig.downloadFileName must be a plain file name"
        }
        require(downloadFileName != "." && downloadFileName != "..") {
            "InstallerConfig.downloadFileName must not be . or .."
        }
        require(minFreeSpaceBytes >= 0L) { "InstallerConfig.minFreeSpaceBytes must be >= 0" }
        require(connectTimeoutMs > 0 && readTimeoutMs > 0) { "InstallerConfig timeouts must be > 0" }
        require(downloadProgressMinIntervalMs >= 0L) { "downloadProgressMinIntervalMs must be >= 0" }
        require(bufferSizeBytes > 0) { "InstallerConfig.bufferSizeBytes must be > 0" }
        require(requiredRootfsPaths.all { it.isNotBlank() && !it.startsWith("/") && !it.startsWith("\\") }) {
            "requiredRootfsPaths must be non-blank relative guest paths"
        }
    }
}

/**
 * Minimal HTTP seam for downloading. Production uses [UrlHttpConnectionFactory]
 * (HttpURLConnection); unit tests supply an in-memory fake, so no test ever
 * touches the network.
 */
interface HttpConnectionFactory {
    /**
     * Opens a GET for [url]. When [rangeStart] is non-null and > 0 the request
     * carries `Range: bytes=<rangeStart>-` asking to resume an interrupted
     * download; implementations must still report a 200 response honestly if
     * the server ignores the range.
     */
    fun open(url: URL, rangeStart: Long?): HttpConnection
}

interface HttpConnection {
    val statusCode: Int

    /** Content-Length of this response body, or -1 when unknown. */
    val contentLength: Long

    /** Response body stream. Only valid once [statusCode] has been read. */
    val inputStream: InputStream

    fun header(name: String): String?

    fun disconnect()
}

/** Default [HttpConnectionFactory] backed by [HttpURLConnection] (GET, redirects on). */
class UrlHttpConnectionFactory(
    private val connectTimeoutMs: Int = 15_000,
    private val readTimeoutMs: Int = 60_000
) : HttpConnectionFactory {

    override fun open(url: URL, rangeStart: Long?): HttpConnection {
        val connection = url.openConnection() as? HttpURLConnection
            ?: throw DownloadException(
                EngineMessages.en(MessageKey.DOWNLOAD_UNSUPPORTED_SCHEME, url),
                messageKey = MessageKey.DOWNLOAD_UNSUPPORTED_SCHEME,
                messageArgs = listOf(url),
            )
        connection.requestMethod = "GET"
        connection.connectTimeout = connectTimeoutMs
        connection.readTimeout = readTimeoutMs
        connection.useCaches = false
        connection.instanceFollowRedirects = true
        if (rangeStart != null && rangeStart > 0L) {
            connection.setRequestProperty("Range", "bytes=$rangeStart-")
        }
        return UrlHttpConnection(connection)
    }

    private class UrlHttpConnection(
        private val connection: HttpURLConnection
    ) : HttpConnection {
        override val statusCode: Int
            get() = connection.responseCode

        override val contentLength: Long
            get() = try {
                connection.contentLengthLong
            } catch (e: IOException) {
                -1L
            }

        override val inputStream: InputStream
            get() = connection.inputStream

        override fun header(name: String): String? = connection.getHeaderField(name)

        override fun disconnect() = connection.disconnect()
    }
}

/** Outcome of a successful [RootfsInstaller.install]. Mirrored by [InstallerState.Ready]. */
data class InstallResult(
    val generation: Int,
    /** Extracted, provisioned rootfs directory for [generation]. */
    val rootfsDir: File,
    /** Verified archive retained in the downloads cache (reused on reinstall). */
    val downloadFile: File,
    val sha256Hex: String,
    val downloadedBytes: Long,
    val totalBytes: Long,
    val extractedEntries: Long,
    val skippedSpecialEntries: List<SkippedSpecialEntry>,
    val provisionReport: ProvisionReport?,
    val completedAtEpochMs: Long
)

/** A tar entry that cannot be materialised by an unprivileged app (device/fifo). */
data class SkippedSpecialEntry(
    val name: String,
    val kind: String
)

data class ExtractionResult(
    val entriesExtracted: Long,
    val bytesWritten: Long,
    val skippedSpecialEntries: List<SkippedSpecialEntry>
)

/**
 * First-run installer for the Arch Linux ARM (aarch64) rootfs.
 *
 * Layout under the caller-supplied app-private directory (pass the Android
 * `context.filesDir` as a plain [File] from the app layer):
 *
 * ```
 * <filesDir>/archroot/
 *   current            marker file: generation number, atomically replaced
 *   gen-1.meta         generation metadata (written before switching)
 *   gen-1/             extracted+provisioned rootfs (generation 1)
 *   gen-2/             next generation, built beside the live one
 *   downloads/
 *     rootfs.tar.xz    verified archive (reused across reinstall attempts)
 *     rootfs.tar.xz.part  in-progress download (resume point after cancel)
 * ```
 *
 * Guarantees:
 * - The archive is only used when its size (when pinned) and SHA-256 match;
 *   a mismatch deletes the offending file and aborts.
 * - `current` only ever points at a fully downloaded, verified, extracted
 *   and provisioned generation; the previous generation is kept untouched
 *   until the new one is validated (prune it explicitly afterwards).
 * - Tar-slip safe extraction: entries escaping the generation directory are
 *   rejected, guest symlinks are created as links and never followed on the
 *   host, and symlinks/exec bits are preserved (see README for the
 *   ownership/device-node caveats).
 * - Blocking and synchronous: call [install] from a background thread.
 *   Cancellation is cooperative via [CancellationToken].
 *
 * The logic follows the well-known proot-distro bootstrap flow (download a
 * pinned tarball, extract, provision, then record it as installed) but all
 * code here is original.
 */
class RootfsInstaller(
    private val filesDir: File,
    private val config: InstallerConfig = InstallerConfig(),
    private val provisioner: Provisioner = Provisioner(),
    private val httpConnectionFactory: HttpConnectionFactory =
        UrlHttpConnectionFactory(connectTimeoutMs = config.connectTimeoutMs, readTimeoutMs = config.readTimeoutMs),
    /** Seam for tests / unusual volumes; production uses [File.usableSpace]. */
    private val usableSpaceProvider: (File) -> Long = { it.usableSpace },
    private val clockMs: () -> Long = { System.currentTimeMillis() },
    private val stateListener: (InstallerState) -> Unit = {}
) {

    @Volatile
    var state: InstallerState = InstallerState.Idle
        private set

    private val running = AtomicBoolean(false)

    val archrootDir: File
        get() = File(filesDir, ROOTFS_DIR_NAME)

    val downloadsDir: File
        get() = File(archrootDir, DOWNLOADS_DIR_NAME)

    val currentMarkerFile: File
        get() = File(archrootDir, CURRENT_MARKER_NAME)

    fun downloadFile(): File = File(downloadsDir, config.downloadFileName)

    fun partFile(): File = File(downloadsDir, config.downloadFileName + PART_SUFFIX)

    /**
     * Downloads (resuming when possible), verifies, extracts and provisions a
     * new generation, then atomically switches `current` to it.
     *
     * On failure the partial generation is deleted, the previous generation
     * (if any) stays current, [InstallerState.Failed] is emitted and the
     * exception is rethrown. An interrupted download keeps its `.part` file
     * so the next call resumes with a Range request; a cancelled extraction
     * leaves no generation behind. A previously verified archive in the
     * downloads cache is re-verified and reused instead of re-downloaded.
     */
    fun install(
        cancellationToken: CancellationToken = NoOpCancellationToken,
        progressCallback: ProgressCallback? = null
    ): InstallResult {
        if (!running.compareAndSet(false, true)) {
            throw IllegalStateException("RootfsInstaller.install() is already running")
        }
        var generationDir: File? = null
        var generationNumber: Int? = null
        var switched = false
        var completedResult: InstallResult? = null
        try {
            ensureChecksumPinned()
            cancellationToken.throwIfCancelled()
            archrootDir.mkdirs()
            downloadsDir.mkdirs()
            checkFreeSpace(config.minFreeSpaceBytes)

            val archiveFile = downloadFile()
            val partFile = partFile()

            var sha256Hex: String? = null
            if (archiveFile.isFile && archiveFile.length() > 0L) {
                // Reuse a previously verified download, but never trust it
                // blindly: the pin may have changed with an app update.
                try {
                    val total = archiveFile.length()
                    emit(InstallerState.Verifying(verifiedBytes = 0L, totalBytes = total))
                    sha256Hex = verifyDownload(archiveFile, cancellationToken) { verified ->
                        emit(InstallerState.Verifying(verifiedBytes = verified, totalBytes = total))
                    }
                } catch (e: ChecksumMismatchException) {
                    archiveFile.delete()
                } catch (e: SizeMismatchException) {
                    archiveFile.delete()
                }
            }

            if (sha256Hex == null) {
                val downloaded = downloadToPart(partFile, cancellationToken, progressCallback)
                try {
                    emit(InstallerState.Verifying(verifiedBytes = 0L, totalBytes = downloaded))
                    sha256Hex = verifyDownload(partFile, cancellationToken) { verified ->
                        emit(InstallerState.Verifying(verifiedBytes = verified, totalBytes = downloaded))
                    }
                } catch (e: ChecksumMismatchException) {
                    partFile.delete()
                    throw e
                } catch (e: SizeMismatchException) {
                    partFile.delete()
                    throw e
                }
                moveAtomicallyReplace(partFile, archiveFile)
            }

            cancellationToken.throwIfCancelled()
            val allocatedDir = allocateGenerationDir()
            generationDir = allocatedDir
            val generation = parseGenerationNumber(allocatedDir.name)
                ?: throw ExtractionException(
                    EngineMessages.en(MessageKey.EXTRACTION_GENERATION_PARSE, allocatedDir.name),
                    messageKey = MessageKey.EXTRACTION_GENERATION_PARSE,
                    messageArgs = listOf(allocatedDir.name),
                )
            generationNumber = generation

            emit(InstallerState.Extracting(entriesExtracted = 0L, currentEntry = null))
            val extraction = extractTarXz(archiveFile, allocatedDir, cancellationToken) { entries, entryName, bytesWritten ->
                if (entries % EXTRACT_STATE_EMIT_EVERY == 0L || entries == 1L) {
                    emit(
                        InstallerState.Extracting(
                            entriesExtracted = entries,
                            currentEntry = entryName,
                            bytesWritten = bytesWritten,
                        ),
                    )
                }
            }
            validateExtractedRootfs(allocatedDir)

            var provisionReport: ProvisionReport? = null
            if (config.runProvisioning) {
                provisionReport = provisioner.apply(allocatedDir, cancellationToken) { step ->
                    emit(InstallerState.Provisioning(step))
                }
            }

            cancellationToken.throwIfCancelled()

            // Flow B guest provisioning: after Provisioner file steps, before
            // gen-N.meta/`current` are written. install() is blocking, so the
            // suspend hook is bridged with runBlocking. false/throw takes the
            // same cleanup path as any other pre-flip failure.
            config.guestProvisioningHook?.let { hook ->
                val guestOk = kotlinx.coroutines.runBlocking { hook(allocatedDir) }
                if (!guestOk) {
                    throw ProvisioningException(
                        "Guest provisioning hook returned false for ${allocatedDir.path}; " +
                            "discarding generation, previous generation remains current"
                    )
                }
            }
            cancellationToken.throwIfCancelled()

            // Validation is complete at this point. Record metadata first,
            // then flip the current marker with an atomic rename; until that
            // rename the previous generation remains the live one.
            val completedAt = clockMs()
            writeTextAtomically(
                generationMetadataFile(generation),
                buildString {
                    append("generation=").append(generation).append('\n')
                    append("sha256=").append(sha256Hex).append('\n')
                    append("url=").append(config.url).append('\n')
                    append("completedAtEpochMs=").append(completedAt).append('\n')
                }
            )
            writeTextAtomically(currentMarkerFile, generation.toString() + "\n")
            switched = true

            val result = InstallResult(
                generation = generation,
                rootfsDir = allocatedDir,
                downloadFile = archiveFile,
                sha256Hex = sha256Hex,
                downloadedBytes = archiveFile.length(),
                totalBytes = archiveFile.length(),
                extractedEntries = extraction.entriesExtracted,
                skippedSpecialEntries = extraction.skippedSpecialEntries,
                provisionReport = provisionReport,
                completedAtEpochMs = completedAt
            )
            completedResult = result
            emit(InstallerState.Ready(result))
            return result
        } catch (e: CancellationException) {
            completedResult?.let { return it }
            cleanupFailedGeneration(generationDir, generationNumber, switched)
            emit(InstallerState.Failed(e))
            throw e
        } catch (e: Throwable) {
            completedResult?.let { return it }
            cleanupFailedGeneration(generationDir, generationNumber, switched)
            emit(InstallerState.Failed(e))
            throw e
        } finally {
            running.set(false)
        }
    }

    /** Generation number recorded in the current marker, or null when none/stale. */
    fun currentGeneration(): Int? {
        val marker = currentMarkerFile
        if (!Files.isRegularFile(marker.toPath(), LinkOption.NOFOLLOW_LINKS)) return null
        val generation = try {
            marker.readText().trim().toIntOrNull()
        } catch (e: IOException) {
            null
        } ?: return null
        val dir = generationDir(generation)
        return if (dir.isDirectory) generation else null
    }

    /** Rootfs directory of the current generation, or null when not installed. */
    fun currentRootfsDir(): File? = currentGeneration()?.let { generationDir(it) }

    /** All generation numbers present on disk, ascending. */
    fun listGenerations(): List<Int> {
        val names = archrootDir.listFiles()?.map { it.name } ?: return emptyList()
        return names.mapNotNull { parseGenerationNumber(it) }.sorted()
    }

    /**
     * Deletes old generations, always retaining the current one plus the
     * [keepNewest] newest generation directories. Call after [install] has
     * succeeded and the new generation has been validated by the session
     * layer; until then the previous generation is your fallback.
     */
    fun pruneOldGenerations(keepNewest: Int = 1): List<Int> {
        require(keepNewest >= 1) { "keepNewest must be >= 1" }
        val current = currentGeneration()
        val generations = listGenerations().sortedDescending()
        val keep = generations.take(keepNewest).toMutableSet()
        if (current != null) keep += current
        val deleted = mutableListOf<Int>()
        for (generation in generations) {
            if (generation !in keep) {
                deleteGeneration(generation)
                deleted += generation
            }
        }
        return deleted.sorted()
    }

    /** Deletes one non-current generation. Refuses to delete the live generation. */
    fun deleteGeneration(generation: Int) {
        require(generation != currentGeneration()) {
            "Refusing to delete the current generation (gen-$generation); switch first"
        }
        val dir = generationDir(generation)
        if (dir.exists()) deleteTreeNoFollow(dir)
        generationMetadataFile(generation).delete()
    }

    /**
     * Fails with [InsufficientSpaceException] when the files volume has less
     * than [requiredBytes] usable. Callers should uphold the ~2.5 GiB default
     * ([MIN_FREE_SPACE_BYTES]) before invoking [install].
     */
    fun checkFreeSpace(requiredBytes: Long = config.minFreeSpaceBytes) {
        if (requiredBytes <= 0L) return
        archrootDir.mkdirs()
        val available = usableSpaceProvider(archrootDir)
        if (available < requiredBytes) {
            throw InsufficientSpaceException(requiredBytes = requiredBytes, availableBytes = available)
        }
    }

    /** Streaming SHA-256 of [file] as lowercase hex. Checks cancellation per chunk. */
    fun sha256Hex(
        file: File,
        cancellationToken: CancellationToken = NoOpCancellationToken,
        onProgress: (verifiedBytes: Long) -> Unit = {}
    ): String {
        if (!file.isFile) throw DownloadException(
            EngineMessages.en(MessageKey.HASH_FILE_MISSING, file.path),
            messageKey = MessageKey.HASH_FILE_MISSING,
            messageArgs = listOf(file.path),
        )
        val digest = MessageDigest.getInstance("SHA-256")
        var verified = 0L
        FileInputStream(file).use { input ->
            val buffer = ByteArray(config.bufferSizeBytes)
            while (true) {
                cancellationToken.throwIfCancelled()
                val read = input.read(buffer)
                if (read == -1) break
                if (read == 0) continue
                digest.update(buffer, 0, read)
                verified += read.toLong()
                onProgress(verified)
            }
        }
        onProgress(verified)
        return digest.digest().joinToString("") { byte ->
            (byte.toInt() and 0xff).toString(16).padStart(2, '0')
        }
    }

    /**
     * Extracts a .tar.xz [archiveFile] into [destinationDir] (created when
     * absent; normally a fresh generation directory), preserving symlinks
     * and Unix rwx bits, and returning per-entry counts. Directory modes are
     * applied after all children are written so read-only directories cannot
     * block their own contents. Device nodes and FIFOs cannot be created by
     * an unprivileged app process: they become empty placeholder files and
     * are reported in [ExtractionResult.skippedSpecialEntries] (the session
     * layer bind-mounts the host /dev over them via proot).
     */
    fun extractTarXz(
        archiveFile: File,
        destinationDir: File,
        cancellationToken: CancellationToken = NoOpCancellationToken,
        onEntryProgress: (entriesExtracted: Long, entryName: String, bytesWritten: Long) -> Unit = { _, _, _ -> }
    ): ExtractionResult {
        if (!archiveFile.isFile) {
            throw ExtractionException(
                EngineMessages.en(MessageKey.ARCHIVE_MISSING, archiveFile.path),
                messageKey = MessageKey.ARCHIVE_MISSING,
                messageArgs = listOf(archiveFile.path),
            )
        }
        destinationDir.mkdirs()
        val rootCanonical = destinationDir.canonicalFile
        val deferredDirs = mutableListOf<DeferredDir>()
        val skippedSpecial = mutableListOf<SkippedSpecialEntry>()
        val buffer = ByteArray(config.bufferSizeBytes)
        var entries = 0L
        var bytesWritten = 0L
        try {
            BufferedInputStream(FileInputStream(archiveFile)).use { rawInput ->
                XZCompressorInputStream(rawInput).use { xzInput ->
                    TarArchiveInputStream(xzInput).use { tar ->
                        while (true) {
                            cancellationToken.throwIfCancelled()
                            val entry = tar.getNextTarEntry() ?: break
                            entries++
                            bytesWritten += extractEntry(
                                tar = tar,
                                entry = entry,
                                rootCanonical = rootCanonical,
                                cancellationToken = cancellationToken,
                                deferredDirs = deferredDirs,
                                skippedSpecial = skippedSpecial,
                                buffer = buffer
                            )
                            onEntryProgress(entries, entry.getName(), bytesWritten)
                        }
                    }
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: InstallerException) {
            throw e
        } catch (e: Exception) {
            throw ExtractionException(
                EngineMessages.en(MessageKey.EXTRACTION_FAILED, archiveFile.path, e.message),
                e,
                messageKey = MessageKey.EXTRACTION_FAILED,
                messageArgs = listOf(archiveFile.path, e.message),
            )
        }
        // Deepest directories last-written-first: applying a parent mode or
        // mtime must not be disturbed by later child creation.
        try {
            for (dir in deferredDirs.sortedByDescending { it.file.path.count { c -> c == File.separatorChar } }) {
                applyUnixMode(dir.file.toPath(), dir.mode)
                dir.modifiedEpochMs?.let { millis ->
                    // Best-effort metadata: never abort extraction for a timestamp.
                    try {
                        Files.setLastModifiedTime(dir.file.toPath(), FileTime.fromMillis(millis))
                    } catch (e: Exception) {
                        // ignore — mtime is cosmetic for the guest rootfs
                    }
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            throw ExtractionException(
                EngineMessages.en(MessageKey.EXTRACTION_METADATA_FAILED, archiveFile.path, e.message),
                e,
                messageKey = MessageKey.EXTRACTION_METADATA_FAILED,
                messageArgs = listOf(archiveFile.path, e.message),
            )
        }
        return ExtractionResult(
            entriesExtracted = entries,
            bytesWritten = bytesWritten,
            skippedSpecialEntries = skippedSpecial.toList()
        )
    }

    // ------------------------------------------------------------------
    // Download
    // ------------------------------------------------------------------

    private fun downloadToPart(
        partFile: File,
        cancellationToken: CancellationToken,
        progressCallback: ProgressCallback?
    ): Long {
        ensureChecksumPinned()
        downloadsDir.mkdirs()
        val url = try {
            URL(config.url)
        } catch (e: MalformedURLException) {
            throw InstallerConfigurationException(
                EngineMessages.en(MessageKey.INVALID_ROOTFS_URL, config.url, e.message),
                messageKey = MessageKey.INVALID_ROOTFS_URL,
                messageArgs = listOf(config.url, e.message),
            )
        }
        val expectedSize = config.expectedSizeBytes
        var downloaded = if (partFile.isFile) partFile.length() else 0L
        emit(InstallerState.Downloading(downloaded, expectedSize))
        progressCallback?.onProgress(downloaded, expectedSize)

        var restarted = false
        while (true) {
            cancellationToken.throwIfCancelled()
            val rangeStart = if (downloaded > 0L) downloaded else null
            val connection = try {
                httpConnectionFactory.open(url, rangeStart)
            } catch (e: CancellationException) {
                throw e
            } catch (e: DownloadException) {
                throw e
            } catch (e: IOException) {
                throw DownloadException(
                    EngineMessages.en(MessageKey.DOWNLOAD_OPEN_FAILED, url, downloaded),
                    e,
                    messageKey = MessageKey.DOWNLOAD_OPEN_FAILED,
                    messageArgs = listOf(url, downloaded),
                )
            }
            try {
                when (connection.statusCode) {
                    HTTP_PARTIAL_CONTENT -> {
                        val start = parseContentRangeStart(connection.header("Content-Range"))
                        if (rangeStart == null || start == null || start != rangeStart) {
                            // The server's 206 does not continue our .part file;
                            // appending would corrupt it. Restart from zero.
                            if (restarted) {
                                throw DownloadException(
                                    EngineMessages.en(MessageKey.DOWNLOAD_CONTENT_RANGE, rangeStart),
                                    messageKey = MessageKey.DOWNLOAD_CONTENT_RANGE,
                                    messageArgs = listOf(rangeStart),
                                )
                            }
                            partFile.delete()
                            downloaded = 0L
                            restarted = true
                            emit(InstallerState.Downloading(0L, expectedSize))
                            progressCallback?.onProgress(0L, expectedSize)
                            continue
                        }
                        val rangeTotal = parseContentRangeTotal(connection.header("Content-Range"))
                        val total = when {
                            rangeTotal != null && rangeTotal > 0L -> rangeTotal
                            connection.contentLength >= 0L -> downloaded + connection.contentLength
                            else -> expectedSize
                        }
                        downloaded = copyDownloadBody(
                            input = connection.inputStream,
                            destFile = partFile,
                            append = true,
                            initialBytes = downloaded,
                            totalBytes = total,
                            cancellationToken = cancellationToken,
                            progressCallback = progressCallback
                        )
                        checkCompletedDownload(downloaded, total, partFile)
                        return downloaded
                    }

                    HTTP_OK -> {
                        // Fresh download, or the server ignored our Range header
                        // and is sending the whole body: truncate and take it all.
                        val total = if (connection.contentLength >= 0L) {
                            connection.contentLength
                        } else {
                            expectedSize
                        }
                        downloaded = copyDownloadBody(
                            input = connection.inputStream,
                            destFile = partFile,
                            append = false,
                            initialBytes = 0L,
                            totalBytes = total,
                            cancellationToken = cancellationToken,
                            progressCallback = progressCallback
                        )
                        checkCompletedDownload(downloaded, total, partFile)
                        return downloaded
                    }

                    HTTP_RANGE_NOT_SATISFIABLE -> {
                        if (expectedSize > 0L && downloaded == expectedSize) {
                            // The .part file already holds the complete body.
                            return downloaded
                        }
                        if (restarted) {
                            throw DownloadException(
                                EngineMessages.en(MessageKey.DOWNLOAD_RANGE_REJECTED, downloaded),
                                messageKey = MessageKey.DOWNLOAD_RANGE_REJECTED,
                                messageArgs = listOf(downloaded),
                            )
                        }
                        // Stale .part (e.g. the pinned asset changed): start over.
                        partFile.delete()
                        downloaded = 0L
                        restarted = true
                        emit(InstallerState.Downloading(0L, expectedSize))
                        progressCallback?.onProgress(0L, expectedSize)
                        continue
                    }

                    else -> throw DownloadException(
                        EngineMessages.en(
                            MessageKey.DOWNLOAD_UNEXPECTED_HTTP, connection.statusCode, url
                        ),
                        messageKey = MessageKey.DOWNLOAD_UNEXPECTED_HTTP,
                        messageArgs = listOf(connection.statusCode, url),
                    )
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: DownloadException) {
                throw e
            } catch (e: InstallerException) {
                throw e
            } catch (e: IOException) {
                // Keep the .part file: the next attempt resumes from its length.
                throw DownloadException(
                    EngineMessages.en(MessageKey.DOWNLOAD_INTERRUPTED, downloaded, e.message),
                    e,
                    messageKey = MessageKey.DOWNLOAD_INTERRUPTED,
                    messageArgs = listOf(downloaded, e.message),
                )
            } finally {
                connection.disconnect()
            }
        }
    }

    /**
     * After a body is fully read: an incomplete transfer keeps the .part file
     * for resume, while a complete body whose size contradicts the pinned
     * size is a wrong/stale asset and is deleted.
     */
    private fun checkCompletedDownload(downloadedBytes: Long, totalBytes: Long, partFile: File) {
        if (totalBytes > 0L && downloadedBytes != totalBytes) {
            throw DownloadException(
                EngineMessages.en(MessageKey.DOWNLOAD_INCOMPLETE, downloadedBytes, totalBytes),
                messageKey = MessageKey.DOWNLOAD_INCOMPLETE,
                messageArgs = listOf(downloadedBytes, totalBytes),
            )
        }
        val expected = config.expectedSizeBytes
        if (expected > 0L && downloadedBytes != expected) {
            partFile.delete()
            throw SizeMismatchException(expectedBytes = expected, actualBytes = downloadedBytes)
        }
    }

    private fun copyDownloadBody(
        input: InputStream,
        destFile: File,
        append: Boolean,
        initialBytes: Long,
        totalBytes: Long,
        cancellationToken: CancellationToken,
        progressCallback: ProgressCallback?
    ): Long {
        destFile.parentFile?.mkdirs()
        var downloaded = initialBytes
        var lastNotifiedAtMs = clockMs()
        emit(InstallerState.Downloading(downloaded, totalBytes))
        progressCallback?.onProgress(downloaded, totalBytes)
        FileOutputStream(destFile, append).use { rawOutput ->
            java.io.BufferedOutputStream(rawOutput).use { output ->
                val buffer = ByteArray(config.bufferSizeBytes)
                while (true) {
                    cancellationToken.throwIfCancelled()
                    val read = input.read(buffer)
                    if (read == -1) break
                    if (read == 0) continue
                    output.write(buffer, 0, read)
                    downloaded += read.toLong()
                    val now = clockMs()
                    if (now - lastNotifiedAtMs >= config.downloadProgressMinIntervalMs) {
                        lastNotifiedAtMs = now
                        emit(InstallerState.Downloading(downloaded, totalBytes))
                        progressCallback?.onProgress(downloaded, totalBytes)
                    }
                }
                output.flush()
                // Sync BEFORE the buffered stream closes rawOutput (on-device
                // 2026-12-30: sync-after-close failed a complete download).
                rawOutput.fd.sync()
            }
        }
        emit(InstallerState.Downloading(downloaded, totalBytes))
        progressCallback?.onProgress(downloaded, totalBytes)
        return downloaded
    }

    // ------------------------------------------------------------------
    // Verification
    // ------------------------------------------------------------------

    private fun verifyDownload(
        file: File,
        cancellationToken: CancellationToken,
        onProgress: (verifiedBytes: Long) -> Unit
    ): String {
        val expectedSize = config.expectedSizeBytes
        if (expectedSize > 0L && file.length() != expectedSize) {
            throw SizeMismatchException(expectedBytes = expectedSize, actualBytes = file.length())
        }
        val actual = sha256Hex(file, cancellationToken, onProgress)
        val pinned = config.pinnedSha256Hex?.trim()?.lowercase()
        if (pinned != null) {
            val matches = MessageDigest.isEqual(
                pinned.toByteArray(Charsets.UTF_8),
                actual.toByteArray(Charsets.UTF_8)
            )
            if (!matches) {
                throw ChecksumMismatchException(expectedSha256Hex = pinned, actualSha256Hex = actual)
            }
        } else {
            ensureChecksumPinned()
        }
        return actual
    }

    private fun ensureChecksumPinned() {
        if (config.allowUnpinnedSha256) return
        val pinned = config.pinnedSha256Hex?.trim()
        if (pinned.isNullOrBlank() || !SHA256_HEX_REGEX.matches(pinned)) {
            throw UnpinnedChecksumException()
        }
    }

    // ------------------------------------------------------------------
    // Extraction
    // ------------------------------------------------------------------

    private data class DeferredDir(
        val file: File,
        val mode: Int,
        val modifiedEpochMs: Long?
    )

    private fun stripFirstComponentIfNeeded(normalizedName: String): String =
        if (config.stripFirstComponent) stripFirstComponent(normalizedName) else normalizedName

    private fun extractEntry(
        tar: TarArchiveInputStream,
        entry: TarArchiveEntry,
        rootCanonical: File,
        cancellationToken: CancellationToken,
        deferredDirs: MutableList<DeferredDir>,
        skippedSpecial: MutableList<SkippedSpecialEntry>,
        buffer: ByteArray
    ): Long {
        val normalizedName = stripFirstComponentIfNeeded(normalizeArchiveName(entry.getName()))
        if (normalizedName.isEmpty()) return 0L

        val destFile = File(rootCanonical, normalizedName)
        val canonicalDest = destFile.canonicalFile
        if (!isInside(rootCanonical, canonicalDest)) {
            throw ExtractionException(
                EngineMessages.en(MessageKey.TAR_ENTRY_ESCAPES, entry.getName()),
                messageKey = MessageKey.TAR_ENTRY_ESCAPES,
                messageArgs = listOf(entry.getName()),
            )
        }

        return when {
            entry.isDirectory() -> {
                if (Files.isSymbolicLink(canonicalDest.toPath()) && !canonicalDest.isDirectory) {
                    throw ExtractionException(
                        EngineMessages.en(MessageKey.TAR_DIR_SYMLINK_CONFLICT, entry.getName()),
                        messageKey = MessageKey.TAR_DIR_SYMLINK_CONFLICT,
                        messageArgs = listOf(entry.getName()),
                    )
                }
                destFile.mkdirs()
                if (!canonicalDest.isDirectory) {
                    throw ExtractionException(
                        EngineMessages.en(MessageKey.TAR_DIR_CREATE_FAILED, entry.getName()),
                        messageKey = MessageKey.TAR_DIR_CREATE_FAILED,
                        messageArgs = listOf(entry.getName()),
                    )
                }
                deferredDirs += DeferredDir(
                    file = canonicalDest,
                    mode = entry.getMode(),
                    modifiedEpochMs = entry.getModTime()?.time
                )
                0L
            }

            entry.isSymbolicLink() -> {
                val target = entry.getLinkName()
                if (target.isNullOrBlank()) {
                    throw ExtractionException(
                        EngineMessages.en(MessageKey.TAR_SYMLINK_NO_TARGET, entry.getName()),
                        messageKey = MessageKey.TAR_SYMLINK_NO_TARGET,
                        messageArgs = listOf(entry.getName()),
                    )
                }
                ensureSafeParent(destFile, rootCanonical, entry.getName()).mkdirs()
                checkInside(rootCanonical, destFile.canonicalFile, entry.getName())
                removeExistingLeaf(canonicalDest, entry.getName())
                // The link is stored verbatim (guest-absolute targets stay
                // guest-absolute); nothing on the host resolves it.
                Files.createSymbolicLink(canonicalDest.toPath(), Paths.get(target))
                0L
            }

            entry.isLink() -> extractHardLink(entry, rootCanonical, destFile, canonicalDest, cancellationToken)

            entry.isFIFO() || entry.isCharacterDevice() || entry.isBlockDevice() -> {
                ensureSafeParent(destFile, rootCanonical, entry.getName()).mkdirs()
                checkInside(rootCanonical, destFile.canonicalFile, entry.getName())
                removeExistingLeaf(canonicalDest, entry.getName())
                // Placeholder only: proot bind-mounts the real /dev at session
                // start. An empty regular file still satisfies existence checks.
                FileOutputStream(canonicalDest).use { }
                val kind = when {
                    entry.isFIFO() -> "fifo"
                    entry.isCharacterDevice() -> "character device"
                    else -> "block device"
                }
                skippedSpecial += SkippedSpecialEntry(name = normalizedName, kind = kind)
                0L
            }

            else -> extractRegularFile(tar, entry, rootCanonical, destFile, canonicalDest, cancellationToken, buffer)
        }
    }

    private fun extractRegularFile(
        tar: TarArchiveInputStream,
        entry: TarArchiveEntry,
        rootCanonical: File,
        destFile: File,
        canonicalDest: File,
        cancellationToken: CancellationToken,
        buffer: ByteArray
    ): Long {
        ensureSafeParent(destFile, rootCanonical, entry.getName()).mkdirs()
        checkInside(rootCanonical, destFile.canonicalFile, entry.getName())
        removeExistingLeaf(canonicalDest, entry.getName())
        var written = 0L
        FileOutputStream(canonicalDest).use { output ->
            while (true) {
                cancellationToken.throwIfCancelled()
                val read = tar.read(buffer)
                if (read == -1) break
                if (read == 0) continue
                output.write(buffer, 0, read)
                written += read.toLong()
            }
        }
        // getRealSize() (not getSize()) so sparse entries compare against the
        // expanded byte count this loop actually writes.
        val declaredSize = entry.getRealSize()
        if (declaredSize >= 0L && written != declaredSize) {
            throw ExtractionException(
                EngineMessages.en(MessageKey.TAR_ENTRY_TRUNCATED, entry.getName(), written, declaredSize),
                messageKey = MessageKey.TAR_ENTRY_TRUNCATED,
                messageArgs = listOf(entry.getName(), written, declaredSize),
            )
        }
        applyUnixMode(canonicalDest.toPath(), entry.getMode())
        entry.getModTime()?.let { modTime ->
            try {
                Files.setLastModifiedTime(canonicalDest.toPath(), FileTime.fromMillis(modTime.time))
            } catch (e: Exception) {
                // ignore — mtime is cosmetic for the guest rootfs
            }
        }
        return written
    }

    private fun extractHardLink(
        entry: TarArchiveEntry,
        rootCanonical: File,
        destFile: File,
        canonicalDest: File,
        cancellationToken: CancellationToken
    ): Long {
        val rawTarget = entry.getLinkName()
            ?: throw ExtractionException(
                EngineMessages.en(MessageKey.TAR_HARDLINK_NO_TARGET, entry.getName()),
                messageKey = MessageKey.TAR_HARDLINK_NO_TARGET,
                messageArgs = listOf(entry.getName()),
            )
        val normalizedTarget = stripFirstComponentIfNeeded(normalizeArchiveName(rawTarget))
        if (normalizedTarget.isEmpty()) {
            throw ExtractionException(
                EngineMessages.en(MessageKey.TAR_HARDLINK_EMPTY_TARGET, entry.getName()),
                messageKey = MessageKey.TAR_HARDLINK_EMPTY_TARGET,
                messageArgs = listOf(entry.getName()),
            )
        }
        val targetFile = File(rootCanonical, normalizedTarget).canonicalFile
        if (!isInside(rootCanonical, targetFile)) {
            throw ExtractionException(
                EngineMessages.en(MessageKey.TAR_HARDLINK_TARGET_ESCAPES, entry.getName(), rawTarget),
                messageKey = MessageKey.TAR_HARDLINK_TARGET_ESCAPES,
                messageArgs = listOf(entry.getName(), rawTarget),
            )
        }
        ensureSafeParent(destFile, rootCanonical, entry.getName()).mkdirs()
        checkInside(rootCanonical, destFile.canonicalFile, entry.getName())
        removeExistingLeaf(canonicalDest, entry.getName())

        if (!Files.isRegularFile(targetFile.toPath(), LinkOption.NOFOLLOW_LINKS)) {
            throw ExtractionException(
                EngineMessages.en(MessageKey.TAR_HARDLINK_TARGET_MISSING, entry.getName(), rawTarget),
                messageKey = MessageKey.TAR_HARDLINK_TARGET_MISSING,
                messageArgs = listOf(entry.getName(), rawTarget),
            )
        }
        val written: Long = try {
            Files.createLink(canonicalDest.toPath(), targetFile.toPath())
            entry.getSize().coerceAtLeast(0L)
        } catch (e: IOException) {
            // Cross-filesystem or link() unsupported: copy the bytes instead.
            // Content is preserved; only the shared-inode property is lost.
            var copied = 0L
            Files.newInputStream(targetFile.toPath()).use { input ->
                FileOutputStream(canonicalDest).use { output ->
                    val buffer = ByteArray(config.bufferSizeBytes)
                    while (true) {
                        cancellationToken.throwIfCancelled()
                        val read = input.read(buffer)
                        if (read == -1) break
                        if (read == 0) continue
                        output.write(buffer, 0, read)
                        copied += read.toLong()
                    }
                }
            }
            copied
        }
        applyUnixMode(canonicalDest.toPath(), entry.getMode())
        entry.getModTime()?.let { modTime ->
            try {
                Files.setLastModifiedTime(canonicalDest.toPath(), FileTime.fromMillis(modTime.time))
            } catch (e: Exception) {
                // ignore — mtime is cosmetic for the guest rootfs
            }
        }
        return written
    }

    /** Parent dir of [destFile]; callers re-check its canonical path before writing. */
    private fun ensureSafeParent(destFile: File, rootCanonical: File, entryName: String): File {
        val parent = destFile.parentFile
            ?: throw ExtractionException(
                EngineMessages.en(MessageKey.TAR_ENTRY_NO_PARENT, entryName),
                messageKey = MessageKey.TAR_ENTRY_NO_PARENT,
                messageArgs = listOf(entryName),
            )
        if (!isInside(rootCanonical, parent.canonicalFile)) {
            throw ExtractionException(
                EngineMessages.en(MessageKey.TAR_ENTRY_ESCAPES, entryName),
                messageKey = MessageKey.TAR_ENTRY_ESCAPES,
                messageArgs = listOf(entryName),
            )
        }
        return parent
    }

    private fun checkInside(rootCanonical: File, candidate: File, entryName: String) {
        if (!isInside(rootCanonical, candidate)) {
            throw ExtractionException(
                EngineMessages.en(MessageKey.TAR_ENTRY_ESCAPES, entryName),
                messageKey = MessageKey.TAR_ENTRY_ESCAPES,
                messageArgs = listOf(entryName),
            )
        }
    }

    private fun isInside(rootCanonical: File, candidate: File): Boolean {
        val rootPath = rootCanonical.path
        val candidatePath = candidate.path
        return candidatePath == rootPath || candidatePath.startsWith(rootPath + File.separator)
    }

    /**
     * Removes a leaf occupying an entry's destination. Deletes the leaf
     * itself (never following a symlink). A non-empty directory in the way of
     * a file/symlink entry is an archive error, not something to recurse into.
     */
    private fun removeExistingLeaf(canonicalDest: File, entryName: String) {
        val path = canonicalDest.toPath()
        if (!Files.exists(path, LinkOption.NOFOLLOW_LINKS)) return
        if (Files.isDirectory(path, LinkOption.NOFOLLOW_LINKS)) {
            val children = canonicalDest.listFiles()
            if (children != null && children.isNotEmpty()) {
                throw ExtractionException(
                    EngineMessages.en(MessageKey.TAR_ENTRY_DIR_CONFLICT, entryName),
                    messageKey = MessageKey.TAR_ENTRY_DIR_CONFLICT,
                    messageArgs = listOf(entryName),
                )
            }
        }
        deleteTreeNoFollow(canonicalDest)
    }

    private fun validateExtractedRootfs(rootDir: File) {
        val missing = config.requiredRootfsPaths.filter { relativePath ->
            val candidate = File(rootDir, relativePath)
            // Lexical existence only: a guest symlink counts even though its
            // (guest-absolute) target must not be resolved on the host.
            !Files.exists(candidate.toPath(), LinkOption.NOFOLLOW_LINKS) &&
                !Files.isSymbolicLink(candidate.toPath())
        }
        if (missing.isNotEmpty()) {
            val missingJoined = missing.joinToString(", ")
            throw ExtractionException(
                EngineMessages.en(MessageKey.ROOTFS_INCOMPLETE, missingJoined),
                messageKey = MessageKey.ROOTFS_INCOMPLETE,
                messageArgs = listOf(missingJoined),
            )
        }
    }

    // ------------------------------------------------------------------
    // Generations / marker
    // ------------------------------------------------------------------

    private fun generationDir(generation: Int): File = File(archrootDir, "gen-$generation")

    private fun generationMetadataFile(generation: Int): File =
        File(archrootDir, "gen-$generation.meta")

    private fun allocateGenerationDir(): File {
        var next = (listGenerations().maxOrNull() ?: 0) + 1
        while (true) {
            val candidate = generationDir(next)
            if (!candidate.exists() && !Files.exists(candidate.toPath(), LinkOption.NOFOLLOW_LINKS)) {
                candidate.mkdirs()
                return candidate
            }
            next++
        }
    }

    private fun cleanupFailedGeneration(dir: File?, generation: Int?, switched: Boolean) {
        if (switched) return
        try {
            if (dir != null && dir.exists()) deleteTreeNoFollow(dir)
            if (generation != null) generationMetadataFile(generation).delete()
        } catch (e: Exception) {
            // Best-effort cleanup only; the original failure is what matters.
            // An orphaned gen-N-… directory remains visible to listGenerations().
        } catch (e: Error) {
            // Never mask the original failure while cleaning up.
        }
    }

    private fun emit(newState: InstallerState) {
        state = newState
        stateListener(newState)
    }

    companion object {
        const val ROOTFS_DIR_NAME = "archroot"
        const val DOWNLOADS_DIR_NAME = "downloads"
        const val CURRENT_MARKER_NAME = "current"
        const val PART_SUFFIX = ".part"

        private const val HTTP_OK = 200
        private const val HTTP_PARTIAL_CONTENT = 206
        private const val HTTP_RANGE_NOT_SATISFIABLE = 416
        private const val EXTRACT_STATE_EMIT_EVERY = 100L

        private val GENERATION_REGEX = Regex("gen-(\\d+)")

        internal fun parseGenerationNumber(name: String): Int? =
            GENERATION_REGEX.matchEntire(name)?.groupValues?.get(1)?.toIntOrNull()
    }
}

/**
 * Strips a tar entry name to a relative, root-contained form: backslashes
 * become separators, leading `./` and `/` are removed. `..` segments are
 * left in place; the canonical-path containment check in the extractor is
 * the authority that rejects escapes.
 */
/** Drops the first path segment when [InstallerConfig.stripFirstComponent] is set. */
internal fun stripFirstComponent(name: String): String {
    val idx = name.indexOf('/')
    return if (idx < 0) "" else name.substring(idx + 1)
}

internal fun normalizeArchiveName(rawName: String): String {
    var normalized = rawName.replace('\\', '/')
    while (normalized.startsWith("./")) normalized = normalized.substring(2)
    normalized = normalized.trim('/')
    while (normalized.startsWith("./")) normalized = normalized.substring(2)
    return normalized
}

/** Parses `bytes <start>-<end>/<total>` Content-Range headers (also `*` forms). */
internal fun parseContentRangeStart(headerValue: String?): Long? {
    val range = headerValue?.substringAfter(' ', "")?.substringBefore('/')?.trim()
    if (range.isNullOrEmpty() || range == "*") return null
    return range.substringBefore('-').trim().toLongOrNull()
}

internal fun parseContentRangeTotal(headerValue: String?): Long? {
    val total = headerValue?.substringAfter('/', "")?.trim()
    if (total.isNullOrEmpty() || total == "*") return null
    val parsed = total.toLongOrNull()
    return if (parsed != null && parsed >= 0L) parsed else null
}
