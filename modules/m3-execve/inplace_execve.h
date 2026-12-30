#ifndef ARCHBOX_INPLACE_EXECVE_H
#define ARCHBOX_INPLACE_EXECVE_H

/*
 * FALLBACK DESIGN (not the primary skeleton): in-process guest execve
 * by replacing the mapped image in place, without re-exec'ing the
 * loader binary. execve_reentry.c is the primary implementation;
 * this header + inplace_execve.c document the alternative so the
 * mapper author can choose with full information. See README.md
 * "In-process fallback" for the pros/cons table and the step list.
 *
 * Contract assumed from the manual mapper:
 *   - every mapping the mapper creates for the guest image is
 *     recorded. With the map_load primitives this is a fixed small
 *     set -- main reservation (MappedImage.map_lo/map_len), interp
 *     reservation if any, guest stack reservation
 *     (ArchManualStack.map_base/map_len) -- carried here as a list
 *     so the teardown loop is uniform;
 *   - the launch trampoline establishes a sigsetjmp point before
 *     jumping to the guest entry point;
 *   - the mapper exposes its map-a-new-image core as a callable
 *     function usable in-place (not only during phase1/phase2).
 */

#include "execve_reentry.h"

#include <stddef.h>
#include <stdint.h>

#ifdef __cplusplus
extern "C" {
#endif

/* One recorded guest-image mapping (mapper-owned bookkeeping). */
typedef struct arch_recorded_range {
    uintptr_t lo;
    uintptr_t hi;
    int prot;               /* PROT_READ/WRITE/EXEC bits as mapped */
    int is_stack;           /* the guest stack reservation */
    struct arch_recorded_range *next;
} arch_recorded_range_t;

/*
 * In-place guest execve: resolve like the primary path (same
 * resolver, same shebang flattening), then
 *   1. save the guest mask (SIGSYS stripped) + ignored dispositions;
 *   2. munmap every recorded range of the old image (reverse order);
 *   3. close every mapper-internal fd (guest fds are untouched --
 *      identical numbers survive, CLOEXEC or not, because no execve
 *      happens in between; see README divergence note);
 *   4. reset the trap handler's cached state for the new image
 *      (ids unchanged unless the guest changed them; the SIGSYS
 *      handler inside this process is NOT reset -- it stays ours);
 *   5. map the new image with the mapper core, build its stack;
 *   6. siglongjmp back to the launch trampoline, which jumps to the
 *      new guest entry with the new stack/mask.
 * On any pre-unmap failure returns -1/errno and the old guest image
 * keeps running (the one-fill advantage). After step 2 starts there
 * is no going back: a mapping failure is fatal to the process.
 * Returns -ENOSYS in this skeleton: pseudocode in the .c file.
 */
int arch_inplace_execve_reenter(const arch_guest_exec_state_t *st,
                                const char *guest_path,
                                char *const argv[], char *const envp[]);

/* Mapper hook the in-place path needs (in addition to
 * arch_map_and_jump's phase1/2 core): map a new image into the
 * CURRENT process, replacing the recorded ranges, without jumping. */
int arch_map_image_inplace(const arch_guest_map_request_t *req,
                           arch_recorded_range_t **ranges_out);

#ifdef __cplusplus
}
#endif

#endif /* ARCHBOX_INPLACE_EXECVE_H */
