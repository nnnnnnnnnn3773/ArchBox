package com.archbox.resolver

import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.IOException

/**
 * Outcome of resolving one guest program path against a rootfs.
 *
 * Successful outcomes are [ElfAarch64], [ScriptWithInterpreter] and
 * [FoundInOverlay] (a wrapper: the program was absent from the primary
 * rootfs and was found in the pkg overlay instead). Failures are always
 * [Error] wrapping a [ResolverError] with a Russian user-facing message.
 */
sealed class Resolution {

    /** Normalized guest path that was asked for (for [Error]: the offending path from the error). */
    abstract val guestPath: String

    /** Strips every [FoundInOverlay] layer. Launcher code should match on this. */
    fun unwrapped(): Resolution =
        if (this is FoundInOverlay) inner.unwrapped() else this

    /**
     * An ELF AARCH64 executable.
     *
     * @param guestPath normalized guest path as requested (e.g. `/bin/bash`).
     * @param hostFile canonical host file inside the rootfs, symlinks already
     *   followed (e.g. `<rootfs>/usr/bin/bash` for `/bin/bash` -> `usr/bin`).
     * @param execGuestPath guest path to pass to `NativeLoader.execGuest(...)`
     *   as `programAbsPathInGuest`: the canonical host file re-expressed
     *   relative to the rootfs (`/usr/bin/bash` above; for an overlay hit
     *   `/home/archbox/.local/pkg/usr/bin/<name>`). Never pass [guestPath]
     *   there for overlay hits — the loader rebuilds the host path as
     *   `<rootfs><programAbsPathInGuest>`, which only exists under the
     *   overlay spelling.
     * @param fromOverlay true when the file came from the pkg overlay
     *   (see also the [FoundInOverlay] wrapper returned by `resolve`).
     */
    data class ElfAarch64(
        override val guestPath: String,
        val hostFile: File,
        val execGuestPath: String,
        val fromOverlay: Boolean = false,
    ) : Resolution()

    /**
     * A shebang script whose interpreter chain ends in an ELF AARCH64 binary.
     *
     * The interpreter may itself be a script (nested shebangs): the chain is
     * flattened kernel-style into [interpHost] (the ultimate ELF) and
     * [interpGuestArgs]. For a chain `S0 -> S1 -> ELF` where S1's shebang is
     * `#!/bin/sh -e` and S0's is `#!/path/to/S1 -x`, the arguments the ELF
     * ultimately receives before the script are `[-e, <host path of S1>, -x]`
     * — innermost script first, exactly like repeated Linux `binfmt_script`
     * rewriting. For the common single-level case [interpGuestArgs] is just
     * the one optional shebang argument (or empty).
     *
     * @param interpHost canonical host file of the ultimate ELF interpreter.
     * @param interpGuestArgs arguments to pass to the interpreter BEFORE the
     *   script argument: shebang optional arguments (one per script level,
     *   verbatim, spaces included) interleaved with host paths of
     *   intermediate scripts in chain order. See KDoc above.
     * @param scriptHost canonical host file of this script (the file the
     *   interpreter must open). The launcher passes
     *   `scriptHost.absolutePath` as a plain argv element — NOT a guest
     *   path: the guest runs without chroot, so the interpreter opens the
     *   host path directly (a guest path would only work behind the
     *   shim's partial prefix rewriting).
     * @param guestPath normalized guest path of this script.
     * @param interpreterGuestPath normalized guest path of the ultimate
     *   interpreter as requested through the shebang chain (before canonical
     *   symlink spelling; usually identical to [interpreterExecGuestPath]
     *   for primary hits, different for merged-symlink and overlay hits).
     * @param interpreterExecGuestPath guest path to pass to `execGuest` as
     *   `programAbsPathInGuest` for the interpreter (overlay-aware).
     * @param fromOverlay true when THIS script (not its interpreter) came
     *   from the pkg overlay.
     */
    data class ScriptWithInterpreter(
        val interpHost: File,
        val interpGuestArgs: List<String>,
        val scriptHost: File,
        override val guestPath: String,
        val interpreterGuestPath: String,
        val interpreterExecGuestPath: String,
        val fromOverlay: Boolean = false,
    ) : Resolution()

    /**
     * The program does not exist in the primary rootfs and was found in the
     * pkg overlay `<rootfs>/home/archbox/.local/pkg` + guest path.
     * [inner] is an [ElfAarch64] or [ScriptWithInterpreter], never an
     * [Error] and never another [FoundInOverlay]; [hostFile] is the host
     * file of the found program (`ElfAarch64.hostFile` /
     * `ScriptWithInterpreter.scriptHost` of [inner]).
     */
    data class FoundInOverlay(
        override val guestPath: String,
        val hostFile: File,
        val inner: Resolution,
    ) : Resolution() {
        init {
            require(inner !is Resolution.FoundInOverlay && inner !is Resolution.Error) {
                "FoundInOverlay.inner must be ElfAarch64 or ScriptWithInterpreter"
            }
        }
    }

    /** Resolution failed; [error] carries the Russian user-facing message. */
    data class Error(val error: ResolverError) : Resolution() {
        override val guestPath: String get() = error.guestPath
    }
}

/**
 * Why a resolution failed. Every variant exposes [messageRu] — a complete,
 * user-readable Russian sentence suitable for logs and UI — built from the
 * structured fields, so callers never need to format messages themselves.
 */
sealed class ResolverError {

    /** Guest path that caused the failure (may itself be malformed for [NotAbsolutePath]). */
    abstract val guestPath: String

    /** Russian, user-facing explanation of this failure. */
    abstract val messageRu: String

    /** The supplied guest path is not absolute (or blank). Guest paths must start with `/`. */
    data class NotAbsolutePath(override val guestPath: String) : ResolverError() {
        override val messageRu: String
            get() = "Путь гостя «$guestPath» не является абсолютным: " +
                "программы гостя нужно запускать по абсолютному пути, например /usr/bin/bash."
    }

    /**
     * The path escapes the rootfs: either lexically (`..` above the guest
     * root, [canonicalAttempt] is null) or through a symlink whose canonical
     * host path lands outside the rootfs canonical path ([canonicalAttempt]
     * is that host path).
     */
    data class EscapesRootfs(
        override val guestPath: String,
        val canonicalAttempt: String? = null,
        val detail: String? = null,
    ) : ResolverError() {
        override val messageRu: String
            get() = buildString {
                append("Путь «$guestPath» выходит за пределы rootfs")
                if (canonicalAttempt != null) append(" (канонический путь на хосте: $canonicalAttempt)")
                if (detail != null) append(" — $detail")
                append(": доступ разрешён только внутрь rootfs, «..» и симлинки не должны выводить наружу.")
            }
    }

    /** Neither the primary rootfs nor the pkg overlay contains this program. */
    data class NotFound(
        override val guestPath: String,
        val primaryHostPath: String,
        val overlayHostPath: String,
    ) : ResolverError() {
        override val messageRu: String
            get() = "Программа «$guestPath» не найдена ни в rootfs ($primaryHostPath), " +
                "ни в пакете-переопределении ($overlayHostPath)."
    }

    /** The resolved host file is a directory, not a program. */
    data class IsDirectory(
        override val guestPath: String,
        val hostPath: String,
    ) : ResolverError() {
        override val messageRu: String
            get() = "«$guestPath» ($hostPath) — это каталог, а не программа: запускать нужно файл внутри него."
    }

    /**
     * The resolved file has no executable permission for the current user.
     *
     * @param mode permission triplet synthesized from `java.io.File`
     *   predicates (`r`/`w`/`x` positions, `-` when absent), e.g. `r--`.
     *   `java.io.File` exposes no Unix mode bits (no owner/group/other
     *   split and no octal mode), so this triplet — which on Android/Linux
     *   comes from real `access(X_OK)`-style checks — is all that a pure
     *   `java.io.File` resolver can honestly report.
     */
    data class NotExecutable(
        override val guestPath: String,
        val hostPath: String,
        val mode: String,
    ) : ResolverError() {
        override val messageRu: String
            get() = "Файл «$guestPath» ($hostPath) не исполняемый: права доступа $mode " +
                "(триплет rwx по java.io.File) — текущему пользователю нужен бит x."
    }

    /** The rootfs argument itself is missing, not a directory, or has no canonical path. */
    data class InvalidRootfs(
        override val guestPath: String,
        val rootfsPath: String,
        val detail: String,
    ) : ResolverError() {
        override val messageRu: String
            get() = "Корневая папка гостя «$rootfsPath» недоступна ($detail): " +
                "проверьте, что rootfs распакован, прежде чем запускать «$guestPath»."
    }

    /**
     * Malformed shebang line: empty interpreter, or an interpreter that is
     * not guest-absolute (relative `#\!python3`-style interpreters are
     * rejected: in this no-chroot launcher they would resolve against the
     * Android host working directory, never the guest).
     */
    data class BadShebang(
        override val guestPath: String,
        val line: String,
        val reason: String,
    ) : ResolverError() {
        override val messageRu: String
            get() = "Некорректная строка shebang в «$guestPath»: «$line» — $reason. " +
                "Ожидается формат: #!/абсолютный/путь/интерпретатора [один необязательный аргумент]."
    }

    /** Interpreter chain loops back to a script already in the chain. [chain] is the full visit order. */
    data class InterpreterLoop(
        override val guestPath: String,
        val chain: List<String>,
    ) : ResolverError() {
        override val messageRu: String
            get() = "Цепочка интерпретаторов shebang зациклена: ${chain.joinToString(" -> ")} " +
                "(последняя ссылка ведёт к «$guestPath»): проверьте скрипты на взаимные ссылки."
    }

    /** Interpreter chain is longer than [maxDepth] script levels. */
    data class InterpreterTooDeep(
        override val guestPath: String,
        val chain: List<String>,
        val maxDepth: Int = GuestProgramResolver.MAX_SHEBANG_DEPTH,
    ) : ResolverError() {
        override val messageRu: String
            get() = "Цепочка интерпретаторов shebang длиннее ${maxDepth} уровней: " +
                "${chain.joinToString(" -> ")}: глубокие цепочки почти всегда означают ошибку в скриптах."
    }

    /** ELF file whose `e_machine` is not AARCH64 (183). */
    data class ElfWrongArch(
        override val guestPath: String,
        val hostPath: String,
        val machine: Int,
    ) : ResolverError() {
        override val messageRu: String
            get() = "ELF-программа «$guestPath» ($hostPath) собрана под архитектуру $machine " +
                "(${elfMachineName(machine)}), а гость поддерживает только AARCH64 (e_machine=183)."
    }

    /** File is neither an ELF binary nor a shebang script (see [detail] for the exact reason). */
    data class NotElf(
        override val guestPath: String,
        val hostPath: String,
        val detail: String,
    ) : ResolverError() {
        override val messageRu: String
            get() = "Файл «$guestPath» ($hostPath) не является ни ELF, ни скриптом с shebang: $detail. " +
                "Через execGuest запускаются только ELF AARCH64 и скрипты с абсолютным интерпретатором."
    }

    /** Reading the resolved file failed (I/O error, permissions, …). */
    data class IoError(
        override val guestPath: String,
        val hostPath: String,
        val detail: String,
    ) : ResolverError() {
        override val messageRu: String
            get() = "Не удалось прочитать «$guestPath» ($hostPath): $detail."
    }
}

/** Human-readable names for the `e_machine` values a launcher is likely to meet. */
private fun elfMachineName(machine: Int): String = when (machine) {
    3 -> "x86"
    40 -> "ARM"
    62 -> "x86-64"
    183 -> "AArch64"
    243 -> "RISC-V"
    else -> "неизвестная архитектура"
}

/**
 * Resolves a guest-absolute program path to the host file that the launcher
 * must ultimately exec, inside one guest rootfs.
 *
 * Pure JVM: only `java.io.File` (plus the Kotlin standard library). No
 * Android APIs, no state — thread-safe. All I/O is blocking file reads;
 * call off the main thread.
 *
 * Resolution pipeline for `resolve(rootfs, guestPath)`:
 * 1. [guestPath] must be guest-absolute; it is normalized lexically by
 *    [GuestPathNormalizer] (`..` above the guest root -> [ResolverError.EscapesRootfs]).
 * 2. Primary candidate `File(rootfs, normalized)` is canonicalized.
 *    Usr-merged symlinks (`/bin -> usr/bin`) are followed naturally by
 *    canonicalization; a canonical path outside the rootfs canonical path
 *    -> [ResolverError.EscapesRootfs]. (Consequence: symlinks stored as
 *    guest-absolute targets, e.g. `bin -> /usr/bin`, also look like escapes
 *    on the host and are rejected — rootfs extraction must keep the usual
 *    relative usrmerge links.)
 * 3. If the primary candidate does not exist, the pkg overlay
 *    `<rootfs>/home/archbox/.local/pkg` + guest path is tried (same
 *    canonical confinement) -> success is wrapped in
 *    [Resolution.FoundInOverlay]; absent in both -> [ResolverError.NotFound].
 * 4. Directory -> [ResolverError.IsDirectory]; not executable
 *    (`File.canExecute()`) -> [ResolverError.NotExecutable].
 * 5. A leading `#!` makes it a script: the interpreter token and ONE
 *    optional argument (the rest of the line, spaces included, passed as a
 *    single argv element — kernel `binfmt_script` semantics) are parsed,
 *    and the interpreter is resolved recursively inside the same rootfs
 *    (overlay included), max [MAX_SHEBANG_DEPTH] script levels, with loop
 *    detection. Result: [Resolution.ScriptWithInterpreter].
 * 6. Otherwise the file must be ELF: magic `0x7F 'E' 'L' 'F'` and
 *    `e_machine == 183` (AARCH64) -> [Resolution.ElfAarch64];
 *    other machine -> [ResolverError.ElfWrongArch]; no ELF magic ->
 *    [ResolverError.NotElf].
 */
object GuestProgramResolver {

    /** ELF `e_machine` value for AArch64. */
    const val EM_AARCH64: Int = 183

    /** Maximum number of nested shebang script levels followed for one program. */
    const val MAX_SHEBANG_DEPTH: Int = 3

    /** Guest-visible prefix of the pkg overlay inside the rootfs. */
    const val OVERLAY_GUEST_PREFIX: String = "/home/archbox/.local/pkg"

    private const val OVERLAY_RELATIVE: String = "home/archbox/.local/pkg"

    /** Bytes read from the head of a candidate file (shebang line + ELF header live there). */
    private const val HEADER_READ_LIMIT: Int = 8192

    /** Minimum size needed to read `e_machine` (offset 18, 2 bytes). */
    private const val ELF_MIN_HEADER: Int = 20

    /**
     * Resolves [guestPath] (guest-absolute, e.g. `/bin/bash`) inside [rootfs].
     * Never throws for guest-controlled input or ordinary I/O failures:
     * every failure is a [Resolution.Error] with a Russian message.
     */
    fun resolve(rootfs: File, guestPath: String): Resolution {
        val rootCanon = try {
            rootfs.canonicalFile
        } catch (e: IOException) {
            return Resolution.Error(
                ResolverError.InvalidRootfs(guestPath, rootfs.path, "не удалось получить канонический путь: ${e.message}")
            )
        }
        if (!rootCanon.isDirectory) {
            val detail = if (rootfs.exists()) "это не каталог" else "каталог отсутствует"
            return Resolution.Error(ResolverError.InvalidRootfs(guestPath, rootfs.path, detail))
        }
        if (!GuestPathNormalizer.isAbsolute(guestPath)) {
            return Resolution.Error(ResolverError.NotAbsolutePath(guestPath))
        }
        return resolveNode(rootCanon, guestPath, depth = 0, seen = emptyList())
    }

    /**
     * One node of the resolution: a single guest path (top-level program or
     * one shebang interpreter). [seen] holds the normalized guest paths of
     * the scripts above this node, in visit order, for loop detection.
     */
    private fun resolveNode(
        rootCanon: File,
        rawGuestPath: String,
        depth: Int,
        seen: List<String>,
    ): Resolution {
        val normalized = GuestPathNormalizer.normalize(rawGuestPath)
            ?: return Resolution.Error(
                if (!GuestPathNormalizer.isAbsolute(rawGuestPath)) {
                    ResolverError.NotAbsolutePath(rawGuestPath)
                } else {
                    ResolverError.EscapesRootfs(
                        guestPath = rawGuestPath,
                        detail = "лексическая нормализация встретила «..» выше корня гостя или NUL-символ",
                    )
                }
            )

        if (normalized in seen) {
            return Resolution.Error(ResolverError.InterpreterLoop(normalized, seen + normalized))
        }

        val overlayRoot = File(rootCanon, OVERLAY_RELATIVE)
        val relative = normalized.drop(1) // "" for "/"
        val primary = fileUnder(rootCanon, relative)
        val primaryCanon = try {
            primary.canonicalFile
        } catch (e: IOException) {
            return Resolution.Error(ResolverError.IoError(normalized, primary.path, ioDetail(e)))
        }
        if (!isUnder(rootCanon, primaryCanon)) {
            return Resolution.Error(
                ResolverError.EscapesRootfs(
                    guestPath = normalized,
                    canonicalAttempt = primaryCanon.path,
                    detail = "канонический путь в primary-rootfs выходит за rootfs (симлинк ведёт наружу)",
                )
            )
        }

        val hostCanon: File
        var fromOverlay = false
        if (primaryCanon.exists()) {
            hostCanon = primaryCanon
        } else {
            val overlay = fileUnder(overlayRoot, relative)
            val overlayCanon = try {
                overlay.canonicalFile
            } catch (e: IOException) {
                return Resolution.Error(ResolverError.IoError(normalized, overlay.path, ioDetail(e)))
            }
            if (!isUnder(rootCanon, overlayCanon)) {
                return Resolution.Error(
                    ResolverError.EscapesRootfs(
                        guestPath = normalized,
                        canonicalAttempt = overlayCanon.path,
                        detail = "канонический путь в overlay выходит за rootfs (симлинк ведёт наружу)",
                    )
                )
            }
            if (!overlayCanon.exists()) {
                return Resolution.Error(
                    ResolverError.NotFound(normalized, primaryCanon.path, overlayCanon.path)
                )
            }
            hostCanon = overlayCanon
            fromOverlay = true
        }

        if (hostCanon.isDirectory) {
            return Resolution.Error(ResolverError.IsDirectory(normalized, hostCanon.path))
        }
        if (!hostCanon.canExecute()) {
            return Resolution.Error(
                ResolverError.NotExecutable(normalized, hostCanon.path, modeString(hostCanon))
            )
        }

        val prefix = try {
            readPrefix(hostCanon)
        } catch (e: IOException) {
            return Resolution.Error(ResolverError.IoError(normalized, hostCanon.path, ioDetail(e)))
        }

        return when (val shebang = parseShebang(prefix)) {
            is ShebangParse.NotScript -> classifyElf(rootCanon, normalized, hostCanon, fromOverlay, prefix)
            is ShebangParse.Bad -> Resolution.Error(
                ResolverError.BadShebang(normalized, shebang.line, shebang.reason)
            )
            is ShebangParse.Script -> resolveScript(
                rootCanon = rootCanon,
                normalizedScriptGuest = normalized,
                scriptHost = hostCanon,
                scriptFromOverlay = fromOverlay,
                shebang = shebang,
                depth = depth,
                seen = seen,
            )
        }
    }

    /** Handles the `#!...` case: validates and recursively resolves the interpreter. */
    private fun resolveScript(
        rootCanon: File,
        normalizedScriptGuest: String,
        scriptHost: File,
        scriptFromOverlay: Boolean,
        shebang: ShebangParse.Script,
        depth: Int,
        seen: List<String>,
    ): Resolution {
        val interpreterRaw = shebang.interpreter
        if (!GuestPathNormalizer.isAbsolute(interpreterRaw)) {
            return Resolution.Error(
                ResolverError.BadShebang(
                    guestPath = normalizedScriptGuest,
                    line = shebang.line,
                    reason = "интерпретатор «$interpreterRaw» не абсолютный " +
                        "(относительные интерпретаторы вида #!python3 здесь не поддерживаются)",
                )
            )
        }
        if (depth >= MAX_SHEBANG_DEPTH) {
            val chain = seen + normalizedScriptGuest + interpreterRaw
            return Resolution.Error(
                ResolverError.InterpreterTooDeep(
                    guestPath = GuestPathNormalizer.normalize(interpreterRaw) ?: interpreterRaw,
                    chain = chain,
                    maxDepth = MAX_SHEBANG_DEPTH,
                )
            )
        }

        // `seen + this script`: resolveNode reports InterpreterLoop if the
        // interpreter path is already in that list, before touching the FS.
        val sub = resolveNode(rootCanon, interpreterRaw, depth + 1, seen + normalizedScriptGuest)
        return when (val target = sub.unwrapped()) {
            is Resolution.Error -> target // propagate interpreter failure as-is (its guestPath names the interpreter)
            is Resolution.ElfAarch64 -> wrapOverlay(
                result = Resolution.ScriptWithInterpreter(
                    interpHost = target.hostFile,
                    interpGuestArgs = listOfNotNull(shebang.arg),
                    scriptHost = scriptHost,
                    guestPath = normalizedScriptGuest,
                    interpreterGuestPath = target.guestPath,
                    interpreterExecGuestPath = target.execGuestPath,
                    fromOverlay = scriptFromOverlay,
                ),
                fromOverlay = scriptFromOverlay,
                normalizedGuest = normalizedScriptGuest,
                hostCanon = scriptHost,
            )
            is Resolution.ScriptWithInterpreter -> wrapOverlay(
                result = Resolution.ScriptWithInterpreter(
                    interpHost = target.interpHost,
                    // Kernel-style flattening: [inner pre-args..., inner script host, this level's arg?]
                    interpGuestArgs = target.interpGuestArgs + target.scriptHost.absolutePath + listOfNotNull(shebang.arg),
                    scriptHost = scriptHost,
                    guestPath = normalizedScriptGuest,
                    interpreterGuestPath = target.interpreterGuestPath,
                    interpreterExecGuestPath = target.interpreterExecGuestPath,
                    fromOverlay = scriptFromOverlay,
                ),
                fromOverlay = scriptFromOverlay,
                normalizedGuest = normalizedScriptGuest,
                hostCanon = scriptHost,
            )
            is Resolution.FoundInOverlay -> error("unwrapped() must not return FoundInOverlay")
        }
    }

    /** ELF classification for a non-script file. */
    private fun classifyElf(
        rootCanon: File,
        normalized: String,
        hostCanon: File,
        fromOverlay: Boolean,
        prefix: ByteArray,
    ): Resolution {
        if (prefix.size < 4 || !hasElfMagic(prefix)) {
            val detail = if (prefix.size < 4) {
                "файл короче сигнатуры ELF (получено ${prefix.size} байт)"
            } else {
                "отсутствует сигнатура 0x7F 'E' 'L' 'F'"
            }
            return Resolution.Error(ResolverError.NotElf(normalized, hostCanon.path, detail))
        }
        if (prefix.size < ELF_MIN_HEADER) {
            val detail = "ELF-обрезанный: есть сигнатура, но нет поля e_machine " +
                "(нужно минимум $ELF_MIN_HEADER байт, получено ${prefix.size})"
            return Resolution.Error(ResolverError.NotElf(normalized, hostCanon.path, detail))
        }
        // EI_DATA (byte 5): 1 = little-endian, 2 = big-endian; anything else is read as little-endian.
        val bigEndian = prefix[5].toInt() == 2
        val machine = readU16(prefix, offset = 18, bigEndian = bigEndian)
        if (machine != EM_AARCH64) {
            return Resolution.Error(ResolverError.ElfWrongArch(normalized, hostCanon.path, machine))
        }
        val elf = Resolution.ElfAarch64(
            guestPath = normalized,
            hostFile = hostCanon,
            execGuestPath = guestPathFromCanonical(rootCanon, hostCanon),
            fromOverlay = fromOverlay,
        )
        return wrapOverlay(elf, fromOverlay, normalized, hostCanon)
    }

    private fun wrapOverlay(result: Resolution, fromOverlay: Boolean, normalizedGuest: String, hostCanon: File): Resolution =
        if (fromOverlay && result !is Resolution.Error) {
            Resolution.FoundInOverlay(normalizedGuest, hostCanon, result)
        } else {
            result
        }

    // ------------------------------------------------------------------
    // File helpers (java.io.File only)
    // ------------------------------------------------------------------

    private fun fileUnder(base: File, relative: String): File =
        if (relative.isEmpty()) base else File(base, relative)

    /** True iff [candidateCanon] is [rootCanon] itself or lives under it. */
    private fun isUnder(rootCanon: File, candidateCanon: File): Boolean {
        val rootPath = rootCanon.path
        val path = candidateCanon.path
        if (path == rootPath) return true
        val prefix = if (rootPath.endsWith(File.separator)) rootPath else rootPath + File.separator
        return path.startsWith(prefix)
    }

    /** Re-expresses a canonical host path inside [rootCanon] as a guest path (`/usr/bin/bash`). */
    private fun guestPathFromCanonical(rootCanon: File, fileCanon: File): String {
        val relative = fileCanon.path
            .removePrefix(rootCanon.path)
            .trimStart(File.separatorChar, '/', '\\')
        val guestRelative = relative.replace(File.separatorChar, '/')
        return if (guestRelative.isEmpty()) "/" else "/$guestRelative"
    }

    /**
     * `rwx` triplet synthesized from `java.io.File` access predicates —
     * the most a pure-`java.io.File` resolver can report (no Unix mode bits).
     */
    private fun modeString(file: File): String = buildString(3) {
        append(if (file.canRead()) 'r' else '-')
        append(if (file.canWrite()) 'w' else '-')
        append(if (file.canExecute()) 'x' else '-')
    }

    private fun ioDetail(e: IOException): String = e.message ?: e.javaClass.simpleName

    /** Reads up to [HEADER_READ_LIMIT] bytes from the head of [file]. */
    private fun readPrefix(file: File): ByteArray {
        FileInputStream(file).use { input ->
            val out = ByteArrayOutputStream()
            val buffer = ByteArray(1024)
            var remaining = HEADER_READ_LIMIT
            while (remaining > 0) {
                val read = input.read(buffer, 0, minOf(buffer.size, remaining))
                if (read < 0) break
                if (read == 0) continue
                out.write(buffer, 0, read)
                remaining -= read
            }
            return out.toByteArray()
        }
    }

    // ------------------------------------------------------------------
    // Shebang / ELF parsing on the already-read prefix
    // ------------------------------------------------------------------

    private fun hasElfMagic(prefix: ByteArray): Boolean =
        prefix.size >= 4 &&
            prefix[0] == 0x7F.toByte() &&
            prefix[1] == 'E'.code.toByte() &&
            prefix[2] == 'L'.code.toByte() &&
            prefix[3] == 'F'.code.toByte()

    private fun readU16(bytes: ByteArray, offset: Int, bigEndian: Boolean): Int {
        val b0 = bytes[offset].toInt() and 0xFF
        val b1 = bytes[offset + 1].toInt() and 0xFF
        return if (bigEndian) (b0 shl 8) or b1 else (b1 shl 8) or b0
    }

    /**
     * Parses a kernel-style shebang from [prefix].
     *
     * Kernel semantics implemented here: after `#!`, blanks are skipped,
     * the next token (up to blank/tab/end of line) is the interpreter, and
     * the REST of the line, trimmed of surrounding blanks, is a single
     * optional argument — `#!/bin/bash -e -x` passes `-e -x` as ONE argv
     * element. A trailing CR (CRLF files) and anything after a NUL byte
     * are cut, as is the trailing newline.
     */
    private fun parseShebang(prefix: ByteArray): ShebangParse {
        if (prefix.size < 2 || prefix[0] != '#'.code.toByte() || prefix[1] != '!'.code.toByte()) {
            return ShebangParse.NotScript
        }
        val newlineAt = prefix.indexOf('\n'.code.toByte())
        val lineBytes = if (newlineAt < 0) prefix else prefix.copyOf(newlineAt)
        val rawLine = String(lineBytes, Charsets.UTF_8)
            .substringBefore(Char(0)) // kernel stops the line at NUL too
            .trimEnd('\r')
        val line = rawLine

        val rest = line.substring(2).trimStart(' ', '\t')
        if (rest.isEmpty()) {
            return ShebangParse.Bad(line, "после #! нет интерпретатора")
        }
        val separatorAt = rest.indexOfFirst { it == ' ' || it == '\t' }
        val interpreter = if (separatorAt < 0) rest else rest.substring(0, separatorAt)
        val arg = if (separatorAt < 0) {
            null
        } else {
            rest.substring(separatorAt + 1).trim(' ', '\t').takeIf { it.isNotEmpty() }
        }
        if (interpreter.isEmpty()) {
            return ShebangParse.Bad(line, "пустой интерпретатор")
        }
        return ShebangParse.Script(interpreter = interpreter, arg = arg, line = line)
    }
}

/** Result of parsing the first line of a candidate file. */
private sealed interface ShebangParse {
    object NotScript : ShebangParse

    data class Bad(val line: String, val reason: String) : ShebangParse

    /** @param arg the single optional shebang argument (rest of line), or null when absent. */
    data class Script(val interpreter: String, val arg: String?, val line: String) : ShebangParse
}
