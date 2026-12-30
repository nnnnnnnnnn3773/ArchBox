package com.archbox.desktop.turnip

import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption

/**
 * Read-only source of packaged driver bytes, abstracted for testability.
 *
 * Contract: [open] receives a plain basename ([TurnipChoice.driverFileName],
 * never a path) and returns a stream positioned at the first byte of the
 * **`.so` itself** — if the packaged form is compressed (recommended
 * `assets/turnip/<name>.xz`), the implementation must decompress and
 * return the inner `.so` stream. Return `null` when the entry is absent
 * (do not throw for "not found"); the caller ([DriverStager]) closes the
 * stream. Android asset example (xz-decompressing wrapper; the app
 * already depends on commons-compress — see README-INTEGRATION.md):
 *
 * ```kotlin
 * val source = DriverSource { name ->
 *     try {
 *         XZInputStream(context.assets.open("turnip/$name.xz"))
 *     } catch (e: java.io.FileNotFoundException) {
 *         null
 *     }
 * }
 * ```
 *
 * Unit tests use a fake that serves in-memory bytes, and plain read-only
 * directories use [DriverSources.fromDirectory].
 */
fun interface DriverSource {
    fun open(name: String): InputStream?
}

/** Ready-made [DriverSource] factories (pure JVM, no Android APIs). */
object DriverSources {

    /**
     * Serves `<dir>/<name>` as a [FileInputStream], or `null` when that
     * file does not exist or is not a regular file. [dir] is treated as
     * read-only: nothing is written to it.
     */
    fun fromDirectory(dir: File): DriverSource = DriverSource { name ->
        if (!isPlainBasename(name)) {
            null
        } else {
            val file = File(dir, name)
            if (file.isFile) FileInputStream(file) else null
        }
    }
}

/** Why [DriverStager.stage] failed; carried alongside a Russian message. */
enum class StageFailure {
    /** Choice needs no driver ([TurnipChoice.Kind.SOFTWARE_FALLBACK]). */
    NO_DRIVER_REQUIRED,

    /** Driver/library name is blank or not a plain basename. */
    INVALID_NAME,

    /** Source returned `null` for the chosen driver file. */
    SOURCE_MISSING,

    /** Source stream produced zero bytes. */
    SOURCE_EMPTY,

    /** Copied bytes are not an ELF64 AArch64 image (bad/truncated header). */
    NOT_ELF_AARCH64,

    /** Target directory under `filesDir` could not be created/used. */
    TARGET_DIR_FAILED,

    /** Reading the source or writing the target failed with an I/O error. */
    IO_ERROR,
}

/**
 * Result of staging one host Turnip driver.
 *
 * On success [driverPath]/[libraryName] are ready to pass verbatim to
 * `DesktopHost(driverPath = ..., libraryName = ...)` (and from there to
 * `WaylandSession.Config`). On failure both are `""` — the exact pair the
 * caller must use to get the documented system-Vulkan fallback, so the
 * integrator cannot accidentally pass one half of a pair.
 */
sealed class StageResult {
    /** Directory path for the compositor; always ends with `/` on success, `""` on failure. */
    abstract val driverPath: String

    /** Staged `.so` basename on success, `""` on failure. */
    abstract val libraryName: String

    data class Success(val driver: StagedDriver) : StageResult() {
        override val driverPath: String get() = driver.path
        override val libraryName: String get() = driver.libraryName
    }

    data class Failure(val failure: StageFailure, val reasonRu: String) : StageResult() {
        override val driverPath: String get() = ""
        override val libraryName: String get() = ""
    }
}

/**
 * A staged, verified host driver.
 *
 * @property path the compositor `driverPath`: absolute path of
 *   `filesDir/turnip/` **with a trailing `/`** — not the file path. The
 *   trailing slash is load-bearing: `vk_loader.c` builds `"%stemp"` from
 *   it and adrenotools stats/opens `driverPath + libraryName` by string
 *   concatenation, so a slashless path silently loads nothing.
 * @property libraryName staged `.so` basename (compositor `libraryName`).
 * @property file the staged file itself (`File(path, libraryName)`).
 * @property sizeBytes staged file size; always `> 0` on success.
 */
data class StagedDriver(
    val path: String,
    val libraryName: String,
    val file: File,
    val sizeBytes: Long,
)

/**
 * Copies the chosen host Turnip `.so` into `filesDir/turnip/`, where the
 * native compositor can `dlopen` it through adrenotools (`customDriverDir`
 * must be an internal, app-writable path — never sdcard/storage).
 *
 * Pure JVM (`java.io`/`java.nio` only): no Android APIs, no logging —
 * failures return a Russian [StageResult.Failure.reasonRu] for the caller
 * to log/show. All work is blocking I/O; call off the main thread,
 * before the first `DesktopHost` attach (driver config is captured at
 * attach time; restaging afterwards needs a session restart).
 *
 * Semantics:
 * - A previously staged file that still verifies (size `> 0`, ELF64
 *   AArch64 header) is reused without touching the source — the
 *   "decompress on first use" path. Pass [stage] with
 *   `forceRestage = true` after a packaging update ships a new driver
 *   build under the same basename, or delete `filesDir/turnip/`.
 * - New bytes are copied to a `.<libraryName>.part` sibling, verified,
 *   and only then moved over the destination, so a failed/interrupted
 *   copy never leaves a truncated `.so` at the real name and no `.part`
 *   file is left behind on failure.
 * - Ordinary problems (missing source, empty stream, wrong ELF, I/O
 *   errors) never throw; they return [StageResult.Failure].
 */
object DriverStager {

    /** Directory name under `filesDir` holding the staged host driver. */
    const val TURNIP_DIR_NAME: String = "turnip"

    /** ELF `e_machine` value for AArch64. */
    const val EM_AARCH64: Int = 183

    /** Minimum bytes needed to check ELF magic + class/data + `e_machine`. */
    private const val ELF_MIN_HEADER: Int = 20

    /**
     * Stages [choice]'s driver from [source] into `File(filesDir, "turnip")`.
     *
     * @param choice from [selectTurnip]; `SOFTWARE_FALLBACK` choices fail
     *   with [StageFailure.NO_DRIVER_REQUIRED] (do not call staging then).
     * @param source packaged-bytes provider; see [DriverSource] contract.
     * @param filesDir app `filesDir` (host tests: a temp directory).
     * @param forceRestage copy from [source] even if a valid staged file
     *   already exists (use after the packaged driver build changes).
     */
    @Synchronized
    fun stage(
        choice: TurnipChoice,
        source: DriverSource,
        filesDir: File,
        forceRestage: Boolean = false,
    ): StageResult {
        if (choice.kind == TurnipChoice.Kind.SOFTWARE_FALLBACK ||
            choice.driverFileName.isEmpty() || choice.libraryName.isEmpty()
        ) {
            return StageResult.Failure(
                StageFailure.NO_DRIVER_REQUIRED,
                "Хостовый драйвер Turnip не требуется (программный запасной " +
                    "режим): ${choice.notesRu}",
            )
        }
        if (!isPlainBasename(choice.driverFileName) || !isPlainBasename(choice.libraryName)) {
            return StageResult.Failure(
                StageFailure.INVALID_NAME,
                "Недопустимое имя файла драйвера «${choice.driverFileName}» / " +
                    "«${choice.libraryName}»: имя должно быть только именем файла без пути.",
            )
        }

        val targetDir = File(filesDir, TURNIP_DIR_NAME)
        if (!targetDir.isDirectory && !targetDir.mkdirs() && !targetDir.isDirectory) {
            return StageResult.Failure(
                StageFailure.TARGET_DIR_FAILED,
                "Не удалось создать каталог драйвера «${targetDir.absolutePath}»: " +
                    "хостовый Turnip не установлен, будет системный Vulkan.",
            )
        }
        val driverPath = toDriverPath(targetDir)
        val dest = File(targetDir, choice.libraryName)

        if (!forceRestage && dest.isFile && dest.length() > 0L &&
            elfProblem(dest) == null
        ) {
            return StageResult.Success(
                StagedDriver(
                    path = driverPath,
                    libraryName = choice.libraryName,
                    file = dest,
                    sizeBytes = dest.length(),
                )
            )
        }

        val input: InputStream = try {
            source.open(choice.driverFileName)
        } catch (e: Exception) {
            return ioFailure(e)
        } ?: return StageResult.Failure(
            StageFailure.SOURCE_MISSING,
            "Файл драйвера «${choice.driverFileName}» не найден в источнике " +
                "(например, отсутствует упакованный файл " +
                "assets/turnip/${choice.driverFileName}.xz): хостовый Turnip " +
                "не установлен, будет системный Vulkan.",
        )

        val tmp = File(targetDir, ".${choice.libraryName}.part")
        var copied = 0L
        try {
            input.use { ins ->
                FileOutputStream(tmp).use { out ->
                    val buffer = ByteArray(8192)
                    while (true) {
                        val n = ins.read(buffer)
                        if (n < 0) break
                        if (n == 0) continue
                        out.write(buffer, 0, n)
                        copied += n
                    }
                }
            }
        } catch (e: IOException) {
            tmp.delete()
            return ioFailure(e)
        } catch (e: Exception) {
            tmp.delete()
            return ioFailure(e)
        }

        if (copied <= 0L) {
            tmp.delete()
            return StageResult.Failure(
                StageFailure.SOURCE_EMPTY,
                "Источник драйвера «${choice.driverFileName}» вернул пустой " +
                    "поток (0 байт): хостовый Turnip не установлен, будет " +
                    "системный Vulkan.",
            )
        }

        elfProblem(tmp)?.let { problem ->
            tmp.delete()
            return StageResult.Failure(
                StageFailure.NOT_ELF_AARCH64,
                "Файл «${choice.driverFileName}» не является ELF64 AArch64 " +
                    "($problem): версия для гостевой ОС или повреждённая " +
                    "распаковка хосту не подойдёт, будет системный Vulkan.",
            )
        }

        try {
            try {
                Files.move(
                    tmp.toPath(), dest.toPath(),
                    StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING,
                )
            } catch (e: AtomicMoveNotSupportedException) {
                Files.move(tmp.toPath(), dest.toPath(), StandardCopyOption.REPLACE_EXISTING)
            }
        } catch (e: IOException) {
            tmp.delete()
            return ioFailure(e)
        }

        val size = dest.length()
        if (size <= 0L) {
            return StageResult.Failure(
                StageFailure.IO_ERROR,
                "Записанный драйвер «${dest.absolutePath}» оказался пустым: " +
                    "хостовый Turnip не установлен, будет системный Vulkan.",
            )
        }
        return StageResult.Success(
            StagedDriver(
                path = driverPath,
                libraryName = choice.libraryName,
                file = dest,
                sizeBytes = size,
            )
        )
    }

    private fun ioFailure(e: Exception): StageResult.Failure =
        StageResult.Failure(
            StageFailure.IO_ERROR,
            "Ошибка ввода-вывода при подготовке хостового Turnip " +
                "(${e.message ?: e.javaClass.simpleName}): будет системный Vulkan.",
        )

    /** Compositor `driverPath`: absolute, forward slashes, exactly one trailing `/`. */
    private fun toDriverPath(dir: File): String {
        val normalized = dir.absolutePath.replace('\\', '/')
        return if (normalized.endsWith("/")) normalized else "$normalized/"
    }

    /**
     * Returns `null` when [file] is an ELF64 AArch64 image, otherwise a
     * short Russian detail string. Checks magic, `ELFCLASS64`, data
     * encoding and `e_machine == 183` (AARCH64) in the first 20 bytes —
     * enough to reject text files, truncated copies and guest
     * (glibc/32-bit/x86) builds before the compositor tries to load them.
     */
    internal fun elfProblem(file: File): String? {
        val header: ByteArray = try {
            FileInputStream(file).use { input ->
                val buf = ByteArray(ELF_MIN_HEADER)
                var off = 0
                while (off < buf.size) {
                    val n = input.read(buf, off, buf.size - off)
                    if (n < 0) break
                    off += n
                }
                buf.copyOf(off)
            }
        } catch (e: IOException) {
            return "файл не читается: ${e.message}"
        }
        if (header.size < 4) {
            return "файл короче сигнатуры ELF (получено ${header.size} байт)"
        }
        if (header[0] != 0x7F.toByte() || header[1] != 'E'.code.toByte() ||
            header[2] != 'L'.code.toByte() || header[3] != 'F'.code.toByte()
        ) {
            return "отсутствует сигнатура ELF"
        }
        if (header.size < ELF_MIN_HEADER) {
            return "ELF обрезан: нет поля e_machine (получено ${header.size} байт)"
        }
        if (header[4] != 2.toByte()) {
            return "не ELF64 (EI_CLASS=${header[4].toInt() and 0xFF})"
        }
        val bigEndian = when (header[5].toInt()) {
            1 -> false
            2 -> true
            else -> return "неизвестная кодировка EI_DATA=${header[5].toInt() and 0xFF}"
        }
        val machine = readU16(header, offset = 18, bigEndian = bigEndian)
        if (machine != EM_AARCH64) {
            return "e_machine=$machine, нужен AArch64 ($EM_AARCH64)"
        }
        return null
    }

    private fun readU16(bytes: ByteArray, offset: Int, bigEndian: Boolean): Int {
        val b0 = bytes[offset].toInt() and 0xFF
        val b1 = bytes[offset + 1].toInt() and 0xFF
        return if (bigEndian) (b0 shl 8) or b1 else (b1 shl 8) or b0
    }
}

/** True iff [name] is a single safe basename: no separators, traversal or NUL. */
internal fun isPlainBasename(name: String): Boolean =
    name.isNotBlank() &&
        name != "." && name != ".." &&
        name.none { it == '/' || it == '\\' || it == '\u0000' } &&
        !name.contains("..")
