#ifndef ARCHBOX_TRAP_EXECVE_HOOK_H
#define ARCHBOX_TRAP_EXECVE_HOOK_H

/*
 * Bridge between loader/trap.c's SIGSYS handler and
 * execve_reentry.c. trap.c itself is NOT edited by this module;
 * trap_execve_patch.inc lists the exact insertions the integrator
 * makes there. This translation unit provides:
 *
 *   arch_trap_handle_execve_entry() -- called from
 *       arch_sigsys_handler() for __NR_execve/__NR_execveat.
 *       Decides guest-vs-loader by caller PC/LR range and either
 *       re-enters the loader binary (guest call) or performs a
 *       pass-through raw execve (loader call that somehow trapped,
 *       e.g. via the libc wrapper). Returns a planted x0 value
 *       (-errno) on failure; never returns on a successful exec.
 *
 *   arch_trap_current_ids_string() is defined by the trap.c patch
 *       (it needs trap.c's static id cache), declared in
 *       execve_reentry.h.
 *
 * The filter-level decision lives in trap.c's build_filter():
 * execve/execveat with instruction_pointer inside the loader text
 * range are ALLOWed before they ever reach the handler; everything
 * else traps here. The handler-side PC/LR check below is the second
 * line of defence for (a) stacked platform filters, (b) loader code
 * calling the libc execve wrapper (svc in bionic libc, LR inside
 * loader text), and (c) builds where the filter IP range could not
 * be baked (recorded range 0,0).
 */

#include "execve_reentry.h"

#include <stddef.h>
#include <stdint.h>

#ifdef __cplusplus
extern "C" {
#endif

/* Return sentinel from the hook: unreachable in normal flow (both
 * guest re-entry and pass-through either exec or return -errno),
 * reserved so a future "let the kernel do it" path can be added
 * without changing the dispatcher ABI. */
#define ARCH_TRAP_EXECVE_RETURNS_VALUE 0

/*
 * Handler entry for trapped execve/execveat.
 *   nr: __NR_execve or __NR_execveat
 *   a:  trapped syscall args x0..x5 (execve: path, argv, envp;
 *       execveat: dirfd, path, argv, envp, flags)
 *   uc: the handler's ucontext_t* (aarch64: uc_mcontext.regs[],
 *       .pc, uc_sigmask) or NULL on other ABIs.
 * Returns -errno to plant in x0 (the dispatcher then does pc += 4,
 * exactly like every other trapped syscall in trap.c).
 * Async-signal-safe by the same rules as execve_reentry.c: no
 * malloc/stdio/locks; the one thread-local it may touch is errno
 * on the failure path.
 */
long arch_trap_handle_execve_entry(long nr,
                                   const unsigned long long a[6],
                                   const void *uc);

/* Register the live arch_guest_exec_state_t the hook should use in
 * the handler. Called at install time (trap_install patch) and by
 * archloader_main phase1/phase2 after capture. Copies the struct;
 * handler reads its own TU-static copy. Normal context only. */
void arch_trap_execve_set_state(const arch_guest_exec_state_t *st);

/* Loader-originated pass-through used when a loader-text caller
 * nonetheless trapped (no filter IP ALLOW). Copies the (small,
 * loader-internal) argv/envp pointer arrays into static scratch
 * slots whose addresses trap.c's filter sentinel ALLOWs, then raw
 * execs. Returns -errno on failure; never returns on success.
 * Limits: 32 entries per vector; loader-internal execs (phase
 * launches) are far below that. Guest execve never goes here. */
long arch_trap_execve_passthrough(long nr, const unsigned long long a[6]);

#ifdef __cplusplus
}
#endif

#endif /* ARCHBOX_TRAP_EXECVE_HOOK_H */
