package com.archbox.installer

import java.util.Locale

/**
 * Localizable user-presentable messages for the pure-Kotlin engine packages
 * (installer + provision). This file is pure Kotlin: no Android types, so the
 * installer/provision code stays unit-testable off-device (see README.md in
 * modules/m2-ru-engine for the one localization approach used everywhere).
 *
 * EN templates are the single source for the EN fallback text: exceptions
 * build their `message` from [EngineMessages.en] so logs/tests see exactly
 * the original English. The same templates are mirrored as `engine_*`
 * entries in `res/values/strings.xml` / `res/values-ru/strings.xml` for the
 * Android-aware layers (host resolves a [MessageKey] to `R.string` at the
 * UI boundary). Keep the three copies in sync — see MANIFEST.md.
 *
 * Templates use positional placeholders (`%1$s`, `%2$d`, ...) so the RU word
 * order may differ from EN. Nullable arguments must use `%s` (a `%d` with a
 * null argument throws in [String.format]).
 */
enum class MessageKey {
    UNPINNED_CHECKSUM,
    INSUFFICIENT_SPACE,
    CHECKSUM_MISMATCH,
    SIZE_MISMATCH,
    INVALID_ROOTFS_URL,
    DOWNLOAD_UNSUPPORTED_SCHEME,
    DOWNLOAD_OPEN_FAILED,
    DOWNLOAD_CONTENT_RANGE,
    DOWNLOAD_RANGE_REJECTED,
    DOWNLOAD_UNEXPECTED_HTTP,
    DOWNLOAD_INTERRUPTED,
    DOWNLOAD_INCOMPLETE,
    HASH_FILE_MISSING,
    ARCHIVE_MISSING,
    EXTRACTION_FAILED,
    EXTRACTION_METADATA_FAILED,
    EXTRACTION_GENERATION_PARSE,
    TAR_ENTRY_ESCAPES,
    TAR_DIR_SYMLINK_CONFLICT,
    TAR_DIR_CREATE_FAILED,
    TAR_SYMLINK_NO_TARGET,
    TAR_ENTRY_TRUNCATED,
    TAR_HARDLINK_NO_TARGET,
    TAR_HARDLINK_EMPTY_TARGET,
    TAR_HARDLINK_TARGET_ESCAPES,
    TAR_HARDLINK_TARGET_MISSING,
    TAR_ENTRY_NO_PARENT,
    TAR_ENTRY_DIR_CONFLICT,
    ROOTFS_INCOMPLETE,
    WRITE_NO_PARENT,
    PROVISION_ROOTFS_MISSING,
    PROVISION_STEP_FAILED,
    PROVISION_PACMAN_CONF_NOT_REGULAR,
    PROVISION_PACMAN_CONF_MISSING,
    PROVISION_HWDB_NOT_FOUND,
    PROVISION_HWDB_NONE_MASKED,
    PROVISION_ARCHBOX_ROOT_OVERRIDDEN,
    PROVISION_WORKDIR_ESCAPES,
    PROVISION_EXECUTOR_TIMEOUT,
    PROVISION_NO_RESULT,
}

/**
 * A [MessageKey] plus its format arguments: the localizable form of one
 * warning/error. [en] is byte-identical to the historical hardcoded string
 * (so `toString()`/logs/tests are unchanged); [ru] / [format] resolve for
 * Russian. Used where a plain `String` field cannot carry a key (warning
 * lists); exceptions carry the same pair as separate fields instead.
 */
data class EngineMessage(
    val key: MessageKey,
    val args: List<Any?> = emptyList(),
) {
    val en: String
        get() = EngineMessages.format(key, isRussian = false, args = args)

    val ru: String
        get() = EngineMessages.format(key, isRussian = true, args = args)

    fun format(isRussian: Boolean): String =
        EngineMessages.format(key, isRussian = isRussian, args = args)

    /** EN fallback: interpolating an [EngineMessage] stays unchanged. */
    override fun toString(): String = en
}

/** EN/RU template tables + formatting for [MessageKey]. Pure Kotlin. */
object EngineMessages {

    private val EN: Map<MessageKey, String> = mapOf(
        MessageKey.UNPINNED_CHECKSUM to
            "Rootfs SHA-256 is not pinned. Set InstallerConfig.pinnedSha256Hex to the " +
            "SHA-256 of the exact release asset (and expectedSizeBytes), or explicitly " +
            "set allowUnpinnedSha256=true for development only.",
        MessageKey.INSUFFICIENT_SPACE to
            "Not enough free space for rootfs installation: " +
            "required=%1\$d bytes, available=%2\$d bytes",
        MessageKey.CHECKSUM_MISMATCH to
            "Rootfs SHA-256 mismatch: expected=%1\$s actual=%2\$s; refusing to use archive",
        MessageKey.SIZE_MISMATCH to
            "Rootfs size mismatch: expected=%1\$d bytes actual=%2\$d bytes",
        MessageKey.INVALID_ROOTFS_URL to
            "Invalid rootfs URL '%1\$s': %2\$s",
        MessageKey.DOWNLOAD_UNSUPPORTED_SCHEME to
            "Only http/https URLs are supported: %1\$s",
        MessageKey.DOWNLOAD_OPEN_FAILED to
            "Failed to open %1\$s (resume from %2\$d bytes)",
        MessageKey.DOWNLOAD_CONTENT_RANGE to
            "Server sent inconsistent Content-Range for resume at %1\$s bytes",
        MessageKey.DOWNLOAD_RANGE_REJECTED to
            "Server rejected Range resume at %1\$d bytes (HTTP 416)",
        MessageKey.DOWNLOAD_UNEXPECTED_HTTP to
            "Unexpected HTTP %1\$d downloading %2\$s",
        MessageKey.DOWNLOAD_INTERRUPTED to
            "Download interrupted at %1\$d bytes: %2\$s",
        MessageKey.DOWNLOAD_INCOMPLETE to
            "Incomplete download: received %1\$d of %2\$d bytes; will resume from .part",
        MessageKey.HASH_FILE_MISSING to
            "File to hash does not exist: %1\$s",
        MessageKey.ARCHIVE_MISSING to
            "Archive does not exist: %1\$s",
        MessageKey.EXTRACTION_FAILED to
            "Failed to extract %1\$s: %2\$s",
        MessageKey.EXTRACTION_METADATA_FAILED to
            "Failed to apply directory metadata in %1\$s: %2\$s",
        MessageKey.EXTRACTION_GENERATION_PARSE to
            "Internal error: cannot parse generation from %1\$s",
        MessageKey.TAR_ENTRY_ESCAPES to
            "Tar entry escapes the destination directory: %1\$s",
        MessageKey.TAR_DIR_SYMLINK_CONFLICT to
            "Tar directory entry conflicts with existing symlink: %1\$s",
        MessageKey.TAR_DIR_CREATE_FAILED to
            "Failed to create directory for tar entry: %1\$s",
        MessageKey.TAR_SYMLINK_NO_TARGET to
            "Tar symlink without target: %1\$s",
        MessageKey.TAR_ENTRY_TRUNCATED to
            "Truncated tar entry %1\$s: wrote %2\$d of %3\$d bytes",
        MessageKey.TAR_HARDLINK_NO_TARGET to
            "Tar hard link without target: %1\$s",
        MessageKey.TAR_HARDLINK_EMPTY_TARGET to
            "Tar hard link with empty target: %1\$s",
        MessageKey.TAR_HARDLINK_TARGET_ESCAPES to
            "Tar hard link target escapes the destination: %1\$s -> %2\$s",
        MessageKey.TAR_HARDLINK_TARGET_MISSING to
            "Tar hard link target was not extracted before %1\$s: %2\$s",
        MessageKey.TAR_ENTRY_NO_PARENT to
            "Tar entry has no parent directory: %1\$s",
        MessageKey.TAR_ENTRY_DIR_CONFLICT to
            "Tar entry conflicts with non-empty directory: %1\$s",
        MessageKey.ROOTFS_INCOMPLETE to
            "Extracted rootfs is incomplete; missing required paths: %1\$s",
        MessageKey.WRITE_NO_PARENT to
            "Cannot write %1\$s: no parent directory",
        MessageKey.PROVISION_ROOTFS_MISSING to
            "Rootfs directory does not exist: %1\$s",
        MessageKey.PROVISION_STEP_FAILED to
            "Provisioning step '%1\$s' failed: %2\$s",
        MessageKey.PROVISION_PACMAN_CONF_NOT_REGULAR to
            "%1\$s exists but is not a regular file; replacing it with a regular file",
        MessageKey.PROVISION_PACMAN_CONF_MISSING to
            "%1\$s was missing from the bootstrap; creating a minimal file",
        MessageKey.PROVISION_HWDB_NOT_FOUND to
            "HWDB hook not found at %1\$s; nothing masked there " +
            "(bootstrap uses a different systemd hook path)",
        MessageKey.PROVISION_HWDB_NONE_MASKED to
            "No systemd hwdb hook was masked; package installs may invoke " +
            "systemd-hwdb helpers that are unavailable under proot",
        MessageKey.PROVISION_ARCHBOX_ROOT_OVERRIDDEN to
            "ARCHBOX_ROOT in supplied env ('%1\$s') overridden " +
            "with the rootfs being provisioned ('%2\$s')",
        MessageKey.PROVISION_WORKDIR_ESCAPES to
            "[%1\$d] %2\$s: guest workingDirectory '%3\$s' escapes the rootfs; ignoring it " +
            "(executor default cwd will be used)",
        MessageKey.PROVISION_EXECUTOR_TIMEOUT to
            "executor did not return within %1\$d ms " +
            "(timeout %2\$d ms + grace); guest process may still be running",
        MessageKey.PROVISION_NO_RESULT to
            "GuestSessionManager returned no result for %1\$s",
    )

    private val RU: Map<MessageKey, String> = mapOf(
        MessageKey.UNPINNED_CHECKSUM to
            "SHA-256 образа rootfs не закреплена. Укажите в InstallerConfig.pinnedSha256Hex " +
            "SHA-256 именно этого файла релиза (и expectedSizeBytes) или явно задайте " +
            "allowUnpinnedSha256=true только для разработки.",
        MessageKey.INSUFFICIENT_SPACE to
            "Недостаточно свободного места для установки rootfs: " +
            "требуется %1\$d байт, доступно %2\$d байт",
        MessageKey.CHECKSUM_MISMATCH to
            "Несовпадение SHA-256 rootfs: ожидался %1\$s, получен %2\$s; " +
            "архив использоваться не будет",
        MessageKey.SIZE_MISMATCH to
            "Несовпадение размера rootfs: ожидался %1\$d байт, получен %2\$d байт",
        MessageKey.INVALID_ROOTFS_URL to
            "Недопустимый URL rootfs '%1\$s': %2\$s",
        MessageKey.DOWNLOAD_UNSUPPORTED_SCHEME to
            "Поддерживаются только URL http/https: %1\$s",
        MessageKey.DOWNLOAD_OPEN_FAILED to
            "Не удалось открыть %1\$s (возобновление с %2\$d байт)",
        MessageKey.DOWNLOAD_CONTENT_RANGE to
            "Сервер прислал некорректный Content-Range для возобновления с %1\$s байт",
        MessageKey.DOWNLOAD_RANGE_REJECTED to
            "Сервер отклонил возобновление с %1\$d байт (HTTP 416)",
        MessageKey.DOWNLOAD_UNEXPECTED_HTTP to
            "Неожиданный HTTP %1\$d при загрузке %2\$s",
        MessageKey.DOWNLOAD_INTERRUPTED to
            "Загрузка прервана на %1\$d байт: %2\$s",
        MessageKey.DOWNLOAD_INCOMPLETE to
            "Загрузка не завершена: получено %1\$d из %2\$d байт; " +
            "продолжение будет с .part",
        MessageKey.HASH_FILE_MISSING to
            "Файл для вычисления хеша не существует: %1\$s",
        MessageKey.ARCHIVE_MISSING to
            "Архив не существует: %1\$s",
        MessageKey.EXTRACTION_FAILED to
            "Не удалось извлечь %1\$s: %2\$s",
        MessageKey.EXTRACTION_METADATA_FAILED to
            "Не удалось применить метаданные каталогов в %1\$s: %2\$s",
        MessageKey.EXTRACTION_GENERATION_PARSE to
            "Внутренняя ошибка: не удаётся определить поколение из %1\$s",
        MessageKey.TAR_ENTRY_ESCAPES to
            "Элемент tar выходит за пределы каталога назначения: %1\$s",
        MessageKey.TAR_DIR_SYMLINK_CONFLICT to
            "Элемент каталога tar конфликтует с существующей сим-ссылкой: %1\$s",
        MessageKey.TAR_DIR_CREATE_FAILED to
            "Не удалось создать каталог для элемента tar: %1\$s",
        MessageKey.TAR_SYMLINK_NO_TARGET to
            "Сим-ссылка tar без целевого объекта: %1\$s",
        MessageKey.TAR_ENTRY_TRUNCATED to
            "Обрезанный элемент tar %1\$s: записано %2\$d из %3\$d байт",
        MessageKey.TAR_HARDLINK_NO_TARGET to
            "Жёсткая ссылка tar без целевого объекта: %1\$s",
        MessageKey.TAR_HARDLINK_EMPTY_TARGET to
            "Жёсткая ссылка tar с пустым целевым объектом: %1\$s",
        MessageKey.TAR_HARDLINK_TARGET_ESCAPES to
            "Целевой объект жёсткой ссылки tar выходит за пределы назначения: %1\$s -> %2\$s",
        MessageKey.TAR_HARDLINK_TARGET_MISSING to
            "Целевой объект жёсткой ссылки tar не был извлечён до %1\$s: %2\$s",
        MessageKey.TAR_ENTRY_NO_PARENT to
            "У элемента tar нет родительского каталога: %1\$s",
        MessageKey.TAR_ENTRY_DIR_CONFLICT to
            "Элемент tar конфликтует с непустым каталогом: %1\$s",
        MessageKey.ROOTFS_INCOMPLETE to
            "Извлечённый rootfs неполон; отсутствуют обязательные пути: %1\$s",
        MessageKey.WRITE_NO_PARENT to
            "Не удаётся записать %1\$s: нет родительского каталога",
        MessageKey.PROVISION_ROOTFS_MISSING to
            "Каталог rootfs не существует: %1\$s",
        MessageKey.PROVISION_STEP_FAILED to
            "Шаг provisioning «%1\$s» завершился с ошибкой: %2\$s",
        MessageKey.PROVISION_PACMAN_CONF_NOT_REGULAR to
            "%1\$s существует, но не является обычным файлом; замена обычным файлом",
        MessageKey.PROVISION_PACMAN_CONF_MISSING to
            "%1\$s отсутствовал в bootstrap; создаётся минимальный файл",
        MessageKey.PROVISION_HWDB_NOT_FOUND to
            "Хук HWDB не найден по пути %1\$s; там ничего не маскируется " +
            "(в bootstrap другой путь хука systemd)",
        MessageKey.PROVISION_HWDB_NONE_MASKED to
            "Ни один хук hwdb systemd не был замаскирован; установка пакетов может " +
            "вызывать помощники systemd-hwdb, недоступные под proot",
        MessageKey.PROVISION_ARCHBOX_ROOT_OVERRIDDEN to
            "ARCHBOX_ROOT из переданного окружения ('%1\$s') заменён " +
            "на провизионируемый rootfs ('%2\$s')",
        MessageKey.PROVISION_WORKDIR_ESCAPES to
            "[%1\$d] %2\$s: гостевой рабочий каталог '%3\$s' выходит за пределы rootfs; " +
            "игнорируется (будет использован каталог исполнителя по умолчанию)",
        MessageKey.PROVISION_EXECUTOR_TIMEOUT to
            "исполнитель не завершился за %1\$d мс " +
            "(тайм-аут %2\$d мс + запас); гостевой процесс может всё ещё работать",
        MessageKey.PROVISION_NO_RESULT to
            "GuestSessionManager не вернул результат для %1\$s",
    )

    init {
        require(EN.keys == MessageKey.entries.toSet()) {
            "EngineMessages EN table must cover every MessageKey"
        }
        require(RU.keys == MessageKey.entries.toSet()) {
            "EngineMessages RU table must cover every MessageKey"
        }
    }

    /** Formats [key] in EN (`isRussian = false`) or RU, applying [args]. */
    fun format(key: MessageKey, isRussian: Boolean, vararg args: Any?): String =
        format(key, isRussian, args.toList())

    /** Formats [key] applying [args] (may contain nulls for `%s` slots). */
    fun format(key: MessageKey, isRussian: Boolean, args: List<Any?>): String {
        val template = (if (isRussian) RU else EN).getValue(key)
        return if (args.isEmpty()) template else String.format(Locale.ROOT, template, *args.toTypedArray())
    }

    /** EN template formatted with [args] — the historical fallback text. */
    fun en(key: MessageKey, vararg args: Any?): String = format(key, isRussian = false, *args)

    /** RU template formatted with [args]. */
    fun ru(key: MessageKey, vararg args: Any?): String = format(key, isRussian = true, *args)

    /** True when [locale] is Russian (language `ru`, incl. `ru-RU`). */
    fun isRussian(locale: Locale = Locale.getDefault()): Boolean =
        locale.language == Locale.forLanguageTag("ru").language

    /** Raw unformatted template for [key] in the requested language. */
    fun template(key: MessageKey, isRussian: Boolean): String =
        (if (isRussian) RU else EN).getValue(key)
}
