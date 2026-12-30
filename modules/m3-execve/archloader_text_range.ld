/* archloader-text-range.ld -- OPTIONAL linker-script fragment.
 *
 * Defines __arch_loader_text_start/__arch_loader_text_end around the
 * .text.archload input section (arch_loader_raw_execve* in
 * execve_reentry.c, compiled with -DARCHBOX_EXECVE_TEXT_SECTION=1).
 * execve_reentry.c reads these weak symbols in
 * arch_execve_state_capture_self() and unions them with the
 * /proc/self/maps-derived range, so this script is a cross-check /
 * fallback, not the only source of the range.
 *
 * Usage (GNU ld / lld -- INSERT is supported by recent lld; if your
 * lld rejects INSERT, drop this file and rely on the maps-derived
 * range alone, which is sufficient):
 *
 *   -Wl,-T,<path>/archloader_text_range.ld
 *
 * or in CMake: target_link_options(archloader-bin PRIVATE
 *                  "LINKER:-T${CMAKE_CURRENT_SOURCE_DIR}/archloader_text_range.ld")
 *
 * CAUTION: do not wrap ALL of .text: trap.c, bionic startup and the
 * mapper also end up in .text, and an over-broad range would ALLOW
 * guest execve calls whose svc merely lands in a shared page. The
 * range must cover only code whose execve svc is loader-intended:
 * the raw-svc helpers in .text.archload. Everything else is
 * classified by the handler-side LR check instead.
 */
SECTIONS {
  .text.archload : {
    __arch_loader_text_start = .;
    *(.text.archload)
    *(.text.archload.*)
    __arch_loader_text_end = .;
  }
} INSERT BEFORE .text;
