#define _GNU_SOURCE 1

#include "inplace_execve.h"

#include <errno.h>

/*
 * In-process fallback -- PSEUDOCODE ONLY (the re-exec path in
 * execve_reentry.c is the implemented skeleton). Kept as a separate
 * translation unit so the integrator can compile the stub today and
 * fill in the steps below when the manual mapper exposes them.
 *
 * Step-by-step (handler context constraints identical to the
 * primary path: resolver + argv/envp handling reuse
 * arch_resolve_guest_program() verbatim):
 *
 *   int arch_inplace_execve_reenter(st, path, argv, envp) {
 *       arch_resolved_program_t r;
 *       resolve(st, path, &r);                 // ENOENT/EACCES/...
 *       if (r.host_exe == st->loader_bin) return EACCES;
 *
 *       uint64_t mask = guest_mask_from_uc_or_query();
 *       mask &= ~SIGSYS_BIT;
 *       uint64_t ignored = snapshot_ignored(); // SIG_IGN survives
 *
 *       // point of no return begins here:
 *       for (range = recorded_ranges; range; range = next)
 *           munmap(range->lo, range->hi - range->lo);
 *       recorded_ranges = NULL;
 *       close_all_mapper_fds();   // image fds, ld cache fds, ...
 *                                // guest fds: DO NOT TOUCH (numbers
 *                                // and CLOEXEC bits carry over,
 *                                // unlike a real execve -- divergence
 *                                // D1 in README).
 *
 *       build guest argv/envp (same flattening as reenter_core,
 *       minus ARCHBOX_STATE: no new image exists to parse it);
 *
 *       arch_map_image_inplace(&req, &recorded_ranges);
 *       // lays PT_LOADs, loads interp/libs, builds the new stack
 *       // and auxv (AT_EXECFN = r.guest_path), records NEW ranges
 *
 *       siglongjmp(launch_trampoline_env, 1);
 *       // trampoline: set sigmask, reapply ignored dispositions for
 *       // the mapper's bookkeeping, restore sp/x30/entry from the
 *       // new-image record, jump. The SIGSYS handler and seccomp
 *       // filter never went away (no execve happened) -- phase2's
 *       // handler-reinstall problem simply does not exist here.
 *       return -1/EIO;  // unreachable
 *   }
 *
 * Why this is only the fallback: it needs the mapper to be fully
 * re-entrant and to record/restore every mapping (the primary path
 * gets a clean address space from the kernel for free); it corrupts
 * CLOEXEC semantics (D1); other threads are not stopped while the
 * image is torn down (the fault window is far larger than the
 * re-exec window); and a half-mapped failure leaves a zombie
 * process with no image at all. See README pros/cons table.
 */

int arch_inplace_execve_reenter(const arch_guest_exec_state_t *st,
                                const char *guest_path,
                                char *const argv[], char *const envp[]) {
    (void)st;
    (void)guest_path;
    (void)argv;
    (void)envp;
    errno = ENOSYS; /* pseudocode above; use execve_reentry.c */
    return -1;
}
