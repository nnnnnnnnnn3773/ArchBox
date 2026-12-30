package com.archbox.desktop.turnip

/**
 * Host-side Turnip variant selection for the embedded Wayland compositor.
 *
 * Two different Turnips exist in this app, and they must not be confused:
 *
 * - **Host Turnip (this file).** The native compositor (`libwnwayland`,
 *   `vk_loader.c` -> `adrenotools_open_libvulkan`) loads an Android
 *   aarch64 Turnip `.so` from `filesDir/turnip/` to import guest dmabufs.
 *   [selectTurnip] decides which packaged host build the caller must stage
 *   there ([DriverStager]) and hand to the compositor as
 *   `driverPath` + `libraryName`.
 * - **Guest Turnip (not this file).** Inside the Arch rootfs, Mesa provides
 *   its own freedreno driver, found by the guest through the default ICD
 *   manifest `/usr/share/vulkan/icd.d/freedreno_icd.json`. No host code
 *   touches it: staging a host `.so` says nothing about the guest driver,
 *   and neither `.so` can substitute for the other (different libc/linker).
 *
 * Variant logic follows CronyX `WaylandGameDriver.variantForRenderer`
 * exactly for the model->variant mapping (only models 710/720/722 get the
 * `a7xx` build, 3-digit `8xx` get `a8xx`, every other Adreno — including
 * flagship 7xx such as 750 — gets the plain build), with one deliberate
 * difference: CronyX returns "plain" for unknown/non-Adreno renderers
 * because its caller is already gated on `isAdrenoDevice`. Here an
 * unknown or non-Adreno GPU yields [TurnipChoice.Kind.SOFTWARE_FALLBACK]
 * (no driver at all), because the caller has no such gate.
 *
 * File names below are the packaging contract: the integrator builds the
 * host Turnip `.so` files under exactly these basenames (see
 * README-INTEGRATION.md). They are host-side names, not the CronyX guest
 * names (`libvulkan_freedreno_wayland*.so` are Proton guest builds and
 * must not be copied host-side without proving they load there).
 */

/** Host Turnip build for Adreno 710 / 720 / 722 (CronyX `a7xx` variant). */
const val TURNIP_FILE_A7XX: String = "turnip_a7xx.so"

/** Host Turnip build for 3-digit Adreno 8xx models (CronyX `a8xx` variant). */
const val TURNIP_FILE_A8XX: String = "turnip_a8xx.so"

/** Host Turnip plain build: every other recognized Adreno model. */
const val TURNIP_FILE_PLAIN: String = "turnip_plain.so"

/**
 * What [selectTurnip] decided, and which file (if any) implements it.
 *
 * @property driverFileName basename of the `.so` to obtain from the
 *   packaging source (e.g. `assets/turnip/<driverFileName>.xz`, decompressed
 *   by the caller's [DriverSource]). Empty iff no host driver is used.
 * @property libraryName basename the staged file is stored under in
 *   `filesDir/turnip/` and passed to the compositor as `libraryName`.
 *   Empty iff no host driver is used. May differ from [driverFileName]
 *   if a future packaging renames the file; today they are equal.
 * @property notesRu Russian, user/log readable explanation of the choice.
 * @property kind variant bucket; [Kind.SOFTWARE_FALLBACK] iff both file
 *   names are empty (compositor gets `driverPath = ""`, `libraryName = ""`
 *   and falls back to the system Vulkan driver).
 */
data class TurnipChoice(
    val driverFileName: String,
    val libraryName: String,
    val notesRu: String,
    val kind: Kind,
) {
    enum class Kind {
        /** Adreno 710/720/722 — CronyX `a7xx` variant. */
        A7XX,

        /** Adreno 8xx (3-digit) — CronyX `a8xx` variant. */
        A8XX,

        /**
         * Any other recognized Adreno (including 730-750, 6xx and older,
         * and "Adreno" with no parseable model) — CronyX plain variant.
         */
        PLAIN_ADRENO,

        /**
         * No Adreno detected: unknown/empty renderer, Mali, PowerVR, etc.
         * No host driver is staged; the compositor uses the system Vulkan
         * driver and GPU/dmabuf clients will likely show a black screen.
         */
        SOFTWARE_FALLBACK,
    }

    /** True when a host `.so` must be staged before the session starts. */
    val requiresDriver: Boolean get() = kind != Kind.SOFTWARE_FALLBACK

    init {
        require((driverFileName.isEmpty() == libraryName.isEmpty())) {
            "driverFileName and libraryName must be both empty (no driver) or both set"
        }
        require((kind == Kind.SOFTWARE_FALLBACK) == driverFileName.isEmpty()) {
            "SOFTWARE_FALLBACK requires empty file names; real variants require file names"
        }
    }
}

private val ADRENO_MODEL_REGEX: Regex =
    Regex("""(?i)adreno[^0-9]{0,16}?(\d{2,4})(?!\d)""")

/**
 * Extracts the numeric Adreno model from a free-form GPU/SoC string, or
 * `null` if there is no `Adreno ... <number>` fragment.
 *
 * Tolerates the shapes seen in `GL_RENDERER` / Vulkan `deviceName` and in
 * human-readable SoC strings: `"Adreno (TM) 750"`, `"Adreno(TM)722"`,
 * `"ADRENO750"`, `"Qualcomm Adreno 730"`, `"Adreno-660"`. Anything between
 * "Adreno" and the digits (trademark marks, spaces, dashes) is skipped,
 * up to 16 non-digit characters. SoC codenames without the word "Adreno"
 * (e.g. `"SM8650"`, `"Kalama"`) intentionally do **not** parse: this
 * function does not guess models from SoC codes.
 */
fun parseAdrenoModel(text: String): Int? =
    ADRENO_MODEL_REGEX.find(text)?.groupValues?.get(1)?.toIntOrNull()

private fun mentionsAdreno(text: String): Boolean =
    text.contains("adreno", ignoreCase = true)

/**
 * Pure selector: picks the host Turnip variant for this device.
 *
 * [gpuRenderer] is the primary source (e.g. `GL_RENDERER` /
 * Vulkan deviceName, typically `"Adreno (TM) 750"`). [socModel] is only
 * consulted when the renderer carries no Adreno information at all, and
 * only through the same `Adreno <model>` parsing — pass `""` when
 * unknown, and do not expect `Build.SOC_MODEL` values such as `"SM8650"`
 * to decode (they contain no "Adreno", so they land in the fallback).
 * Java callers without a string pass `""` (never `null`).
 *
 * Mapping (CronyX `WaylandGameDriver.variantForRenderer`, plus fallback):
 *
 * | Input | Kind | driverFileName |
 * |---|---|---|
 * | `Adreno (TM) 710` / `720` / `722` | `A7XX` | `turnip_a7xx.so` |
 * | `Adreno (TM) 830`, `Adreno 835` | `A8XX` | `turnip_a8xx.so` |
 * | `Adreno (TM) 750`, `Adreno 650`, bare `Adreno` | `PLAIN_ADRENO` | `turnip_plain.so` |
 * | `Mali-G710`, `PowerVR ...`, `unknown`, `""`/`""` | `SOFTWARE_FALLBACK` | `""` |
 *
 * Note the CronyX quirk preserved here: Adreno 750 is **plain**, not
 * `a7xx` — in CronyX only 710/720/722 select the `a7xx` guest build.
 * Examples (assert these in unit tests):
 *
 * ```
 * selectTurnip("Adreno (TM) 750", "").kind        == PLAIN_ADRENO
 * selectTurnip("Adreno(TM)722", "").driverFileName == "turnip_a7xx.so"
 * selectTurnip("ADRENO830", "").libraryName        == "turnip_a8xx.so"
 * selectTurnip("", "Adreno (TM) 710").kind         == A7XX
 * selectTurnip("", "SM8650").kind                  == SOFTWARE_FALLBACK
 * selectTurnip("Mali-G710 MC10", "").kind          == SOFTWARE_FALLBACK
 * selectTurnip("Adreno", "").kind                  == PLAIN_ADRENO
 * ```
 */
fun selectTurnip(gpuRenderer: String, socModel: String): TurnipChoice {
    // Renderer wins; SoC text is only a fallback when the renderer says
    // nothing about Adreno at all (e.g. probe ran before a Vulkan device
    // existed and returned an empty string).
    val source = when {
        mentionsAdreno(gpuRenderer) -> gpuRenderer
        mentionsAdreno(socModel) -> socModel
        else -> null
    } ?: return softwareFallback(gpuRenderer, socModel)

    val model = parseAdrenoModel(source)
    return when {
        model == 710 || model == 720 || model == 722 -> TurnipChoice(
            driverFileName = TURNIP_FILE_A7XX,
            libraryName = TURNIP_FILE_A7XX,
            notesRu = "Adreno $model: нужен хостовый Turnip варианта a7xx " +
                "($TURNIP_FILE_A7XX). Гостевой Mesa в rootfs выбирается сам, " +
                "хостовый драйвер нужен только композитору для импорта dmabuf.",
            kind = TurnipChoice.Kind.A7XX,
        )
        model != null && model in 800..899 -> TurnipChoice(
            driverFileName = TURNIP_FILE_A8XX,
            libraryName = TURNIP_FILE_A8XX,
            notesRu = "Adreno $model: нужен хостовый Turnip варианта a8xx " +
                "($TURNIP_FILE_A8XX). Гостевой Mesa в rootfs выбирается сам, " +
                "хостовый драйвер нужен только композитору для импорта dmabuf.",
            kind = TurnipChoice.Kind.A8XX,
        )
        model != null -> TurnipChoice(
            driverFileName = TURNIP_FILE_PLAIN,
            libraryName = TURNIP_FILE_PLAIN,
            notesRu = "Adreno $model: хостовый Turnip основного (plain) варианта " +
                "($TURNIP_FILE_PLAIN), как в CronyX для всех Adreno, кроме " +
                "710/720/722 и 8xx (например, Adreno 750 идёт в plain, а не в a7xx).",
            kind = TurnipChoice.Kind.PLAIN_ADRENO,
        )
        else -> TurnipChoice(
            driverFileName = TURNIP_FILE_PLAIN,
            libraryName = TURNIP_FILE_PLAIN,
            notesRu = "GPU семейства Adreno, но модель не распознана: выбран " +
                "хостовый Turnip основного (plain) варианта ($TURNIP_FILE_PLAIN), " +
                "как в CronyX при отсутствии номера модели.",
            kind = TurnipChoice.Kind.PLAIN_ADRENO,
        )
    }
}

private fun softwareFallback(gpuRenderer: String, socModel: String): TurnipChoice {
    val isMali = (gpuRenderer + " " + socModel).contains("mali", ignoreCase = true)
    val shown = gpuRenderer.ifBlank { socModel }.ifBlank { "(пусто)" }
    return TurnipChoice(
        driverFileName = "",
        libraryName = "",
        notesRu = if (isMali) {
            "GPU Mali («$shown»): Turnip хоста не применяется, драйвер не ставится " +
                "(driverPath и libraryName пустые). Композитор перейдёт на системный " +
                "Vulkan хоста; у GPU-клиентов импорт dmabuf, вероятно, не заработает " +
                "и экран будет чёрным, программные (wl_shm) клиенты могут работать."
        } else {
            "GPU не Adreno или не определён («$shown»): Turnip хоста не применяется, " +
                "драйвер не ставится (driverPath и libraryName пустые). Композитор " +
                "перейдёт на системный Vulkan хоста; у GPU-клиентов импорт dmabuf, " +
                "вероятно, не заработает и экран будет чёрным, программные (wl_shm) " +
                "клиенты могут работать."
        },
        kind = TurnipChoice.Kind.SOFTWARE_FALLBACK,
    )
}
