/*
 * trap_execve_patch.inc -- integrator patch instructions for
 * app/src/main/cpp/loader/trap.c (and optionally pathshim.c).
 *
 * This file is NOT compiled. It is the exact set of insertions the
 * main session applies to the integrated trap.c so that guest
 * execve/execveat trap into arch_trap_handle_execve_entry()
 * (trap_execve_hook.c) instead of reaching the kernel. Line
 * references are to trap.c as read for this design (kTrapNrs
 * ~line 145, arch_sigsys_handler ~line 1130, build_filter
 * ~line 1267, arch_trap_install ~line 1495); re-locate by symbol,
 * not by number, if the file has moved.
 *
 * Prerequisite: trap.c, trap_execve_hook.c and execve_reentry.c are
 * linked into the SAME target (archloader-bin; optionally also
 * archshim for the pathshim fast path). All cross-calls below are
 * weak so existing targets that link trap.c alone (archpty today)
 * keep building unchanged.
 */

/* ==================================================================
 * 0. Includes + weak imports (top of trap.c, after trap.h include)
 * ==================================================================

#include "trap_execve_hook.h"   -- via target_include_directories PRIVATE <m3-execve dir>
   Fallback if the header is not on the include path: declare the
   three hook functions directly. Weak imports must be null-checked
   at every call site inserted below.

extern long arch_trap_handle_execve_entry(long nr,
                                          const unsigned long long a[6],
                                          const void *uc)
    __attribute__((weak));
extern void arch_trap_execve_set_state(const arch_guest_exec_state_t *st)
    __attribute__((weak));
extern arch_guest_exec_state_t *arch_guest_exec_state_global(void)
    __attribute__((weak));
extern int arch_execve_state_capture_self(arch_guest_exec_state_t *st)
    __attribute__((weak));
extern int arch_parse_state_value(const char *value,
                                  arch_guest_exec_state_t *out)
    __attribute__((weak));
extern char g_arch_execve_scratch_path[4096];
extern char *g_arch_execve_scratch_argv[34];
extern char *g_arch_execve_scratch_envp[34];
 */

/* ==================================================================
 * 1. arch_trap_current_ids_string() -- new function in trap.c.
 *    Lives here because it reads trap.c's static id cache. Uses only
 *    the existing static buf_add* helpers: handler-safe.
 * ==================================================================

int arch_trap_current_ids_string(char *buf, size_t cap) {
    if (!buf || cap == 0) {
        return -1;
    }
    int v[6];
    v[0] = (int)g_ruid; v[1] = (int)g_euid; v[2] = (int)g_suid;
    v[3] = (int)g_rgid; v[4] = (int)g_egid; v[5] = (int)g_sgid;
    size_t pos = 0;
    buf[0] = '\0';
    for (int i = 0; i < 6; i++) {
        if (i > 0) {
            buf_addn(buf, &pos, cap - 1, ",", 1);
        }
        buf_add_u64(buf, &pos, cap - 1,
                    (unsigned long long)(unsigned int)v[i]);
    }
    buf[pos] = '\0';
    return 0;
}
 */

/* ==================================================================
 * 2. Dispatcher: arch_sigsys_handler() in trap.c.
 *    Insert as the FIRST branch, before the t_in_passthrough check
 *    (the hook carries its own recursion guard; trap.c's generic
 *    pass-through guard must not eat a nested execve pass-through
 *    trap before the hook can answer -ENOSYS for it).
 * ==================================================================

    long ret;
    if ((nr == __NR_execve || nr == __NR_execveat) &&
        arch_trap_handle_execve_entry != NULL) {
        ret = arch_trap_handle_execve_entry(nr, a, uc);
    } else if (t_in_passthrough) {
        ... existing body ...
    } else if ...
   (guard the __NR_ names with #ifdef like every other case;
    on success the hook never returns -- the new loader image has
    replaced this one. On failure ret is planted in x0 and pc += 4
    by the existing epilogue, exactly like other trapped syscalls.)
 */

/* ==================================================================
 * 3. Filter: build_filter() in trap.c.
 *    Do NOT add __NR_execve/__NR_execveat to kTrapNrs[]: the scan
 *    there answers SECCOMP_RET_ERRNO|EPERM, which would break every
 *    loader-internal execve and turn guest execve into EPERM
 *    instead of a trap. Insert a dedicated execve block instead,
 *    following the existing chaining discipline (every failure exit
 *    goes to the NEXT block's label, never straight to LAB_SCAN;
 *    reload nr at block entry because A holds an arg word from the
 *    uname block). Add labels LAB_EXEC_NR / LAB_EXEC_SENTINEL to
 *    enum bf_label and extend the `need` worst-case estimate by
 *    ~40 instructions (IP range check) or ~30 (sentinel only).
 * ==================================================================

   Block logic (emit with bf_emit/bf_record like the uname block;
   labels resolved by the existing patch machinery):

     LAB_EXEC_NR:  LD nr
                   JEQ __NR_execve   -> execve IP check
                   JEQ __NR_execveat -> execveat IP check
                   else -> LAB_SA_NR (next existing block)

     IP range check (loader text [lo,hi), runtime values recorded
     at install -- build_filter() gains two uintptr_t parameters):
                   LD instruction_pointer.hi   (offsetof(seccomp_data,
                                                instruction_pointer)+4)
                     unsigned >= lo.hi ? continue : TRAP
                   if hi == lo.hi: must also have ip_lo >= lo.lo
                     (when hi > lo.hi the low word is irrelevant)
                   LD instruction_pointer.hi
                     unsigned < hi.hi ? ALLOW
                     if hi == hi.hi: ALLOW iff ip_lo < hi.lo
                     else TRAP
                   (classic BPF has JGE/JGT/JEQ only -- express
                    "<  hi" as NOT >=, "== hi" via JEQ fallthrough,
                    exactly like the hi/lo sentinel compares in the
                    existing uname/sigprocmask blocks.)
                   On ALLOW: continue in the kernel with the raw
                   svc in loader text -- no handler, no recursion.

     Sentinel fallback (only needed when the recorded range is
     0,0, i.e. capture_self() found nothing -- chain IP-check
     failures here before TRAP):
                   execve:   ALLOW iff arg0 == &g_arch_execve_scratch_path
                                       && arg1 == g_arch_execve_scratch_argv
                                       && arg2 == g_arch_execve_scratch_envp
                   execveat: ALLOW iff arg1/arg2/arg3 match the same
                                       three addresses (args shifted by dirfd)
                   else TRAP (-> handler decides guest vs loader by LR)

   Net effect: guest execve (svc in guest libc, LR in guest text)
   -> TRAP -> handler -> reenter. Loader raw execve (svc in
   .text.archload) -> ALLOW. Loader libc-wrapper execve (svc in
   bionic, LR in loader text) -> TRAP -> handler LR check ->
   sentinel pass-through.
 */

/* ==================================================================
 * 4. Handler-only install + altstack (new function in trap.c,
 *    next to arch_trap_install). Phase2 of archloader-bin calls
 *    this FIRST, before any other libc call that could hit a
 *    trapped nr on a handler-less SIGSYS: the filter survives
 *    execve, the handler does not.
 * ==================================================================

static unsigned char g_sigsys_altstack[512 * 1024]
    __attribute__((aligned(16)));

static int arch_trap_install_sigsys_handler(void) {
    /* Altstack first: execve reentry allocates tens of KB of stack
     * frames in the handler (resolver + resolved-program structs).
     * 512 KiB (not the customary 8-64 KiB) is deliberate. */
    stack_t ss;
    memset(&ss, 0, sizeof(ss));
    ss.ss_sp = g_sigsys_altstack;
    ss.ss_size = sizeof(g_sigsys_altstack);
    ss.ss_flags = 0;
    if (sigaltstack(&ss, NULL) != 0) {
        /* Non-fatal: handler still installs; reentry stack use then
         * depends on the interrupted thread's remaining stack. */
    }
    struct sigaction sa;
    memset(&sa, 0, sizeof(sa));
    sa.sa_sigaction = arch_sigsys_handler;
    sigemptyset(&sa.sa_mask);
    sa.sa_flags = SA_SIGINFO | SA_ONSTACK;  /* SA_ONSTACK: add vs today */
    return sigaction(SIGSYS, &sa, NULL) == 0 ? 0 : -1;
}

int arch_trap_install_handler_only(void) {
    return arch_trap_install_sigsys_handler();
}
   Also patch arch_trap_install() to call
   arch_trap_install_sigsys_handler() instead of its inline
   sigaction block, so the shim-constructor path gets the altstack
   too. Failure semantics unchanged (-1 on sigaction failure).
 */

/* ==================================================================
 * 5. arch_trap_install(): record execve state before build_filter.
 * ==================================================================

   Existing order is: log fd -> reload ids -> publish ids ->
   handler -> build_filter -> prctl/seccomp.
   Insert between "handler installed" and build_filter():

    if (arch_guest_exec_state_global != NULL) {
        arch_guest_exec_state_t *st = arch_guest_exec_state_global();
        const char *sv = getenv("ARCHBOX_STATE");
        if (sv && arch_parse_state_value != NULL &&
            arch_parse_state_value(sv, st) == 0) {
            // phase2 / shim-after-reexec: rootfs/guest/host/ids/
            // alreadyFiltered now describe the incoming program.
        } else {
            const char *root = getenv("ARCHBOX_ROOT");
            if (root && st->rootfs[0] == '\0' &&
                strlen(root) < sizeof(st->rootfs)) {
                memcpy(st->rootfs, root, strlen(root) + 1);
            }
        }
        if (arch_execve_state_capture_self != NULL) {
            (void)arch_execve_state_capture_self(st); // loader_bin + text range
        }
        // Fake ids from the just-reloaded cache (trap.c statics):
        if (st->fake_ids[0] == '\0' &&
            arch_trap_current_ids_string(st->fake_ids,
                                         sizeof(st->fake_ids)) != 0) {
            // keep parse result / defaults
        }
        st->already_filtered = 1;  // this call is about to install it
        st->trap_log_fd = (int)g_log_fd;
        if (arch_trap_execve_set_state != NULL) {
            arch_trap_execve_set_state(st);
        }
    }

   Then pass the recorded range to build_filter():
       build_filter(filter, cap, uname_scratch, sigmask_scratch,
                    text_lo, text_hi)   // st ? st->loader_text_lo : 0, ...
   When the range is 0,0 the IP block degenerates to TRAP-all with
   the sentinel fallback (section 3) -- still correct, just slower.
 */

/* ==================================================================
 * 6. pathshim.c (OPTIONAL fast path, not required for correctness).
 *    The trap is authoritative: syscall(SYS_execve, ...) from the
 *    guest bypasses libc interposition and must (and does) trap.
 *    An interposer only saves a trap round-trip for libc callers:
 *
 *      int execve(const char *path, char *const argv[],
 *                 char *const envp[]) {
 *          resolve real symbol once via dlsym(RTLD_NEXT);
 *          state = arch_guest_exec_state_global();   // filled lazily
 *          if (!state || arch_execve_state_capture_self(state) != 0
 *              || state->rootfs[0] == '\0') -> return real(path,argv,envp);
 *          if (arch_guest_execve_reenter(state, path, argv, envp) == 0)
 *              return 0;  // unreachable
 *          return -1;     // errno set by reenter; NEVER fall through
 *                         // to the kernel with a guest path (wrong
 *                         // interp on the host root). Same for
 *                         // execveat/execv/execvp wrappers in the shim.
 *      }
 *
 *    Caveat: bash calling execve through its own libc still traps
 *    even with the fast path absent -- by design. Do not ship the
 *    fast path in a shim that the loader binary itself loads.
 */

/* ==================================================================
 * 7. trap.h additions for the integrator:
 * ==================================================================

   int arch_trap_install_handler_only(void);
     -- handler (NULL filter change) install only; for phase2
        re-entry where ARCHBOX_STATE alreadyFiltered=1. Returns
        0 installed, -1 sigaction failure.
   int arch_trap_current_ids_string(char *buf, size_t cap);
     -- handler-safe "r,e,s,rg,eg,sg" render of the cached ids.
 */
