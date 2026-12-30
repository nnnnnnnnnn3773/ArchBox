#define _GNU_SOURCE 1

#include "execve_reentry.h"
#include "trap_execve_hook.h"

#include <errno.h>
#include <fcntl.h>
#include <signal.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <unistd.h>

/*
 * archloader-bin: standalone PIE executable (libarchloader-bin.so in
 * jniLibs; see CMakeLists.snippet.cmake). Two phases, one binary:
 *
 * PHASE 1 (no ARCHBOX_STATE in env) -- first launch, from
 * libarchloader.so's fork child instead of today's ld.so execve:
 *   argv = [loader_bin, "--archbox-launch",
 *           <rootfs>, <guestExe>, <hostExe>, <fakeIds>, "--",
 *           <guest argv[1]... flattened by the Kotlin resolver>]
 *   guest argv[0] is guestExe (the mapper synthesizes it; phase1
 *   argv carries argv[1..] only, mirroring today's execGuest args).
 *   Steps: capture self (loader_bin + text range) -> install trap
 *   handler+filter (this binary's text range baked into the filter,
 *   so its own raw execve ALLOWs) -> publish state -> map & jump.
 *
 * PHASE 2 (ARCHBOX_STATE present, FIRST env entry) -- re-entry after
 * a guest execve trapped by trap.c and re-exec'd by
 * arch_guest_execve_reenter():
 *   argv = [loader_bin, "--archbox-reexec", <guest argv[0]>, "--",
 *           <guest argv[1]... kernel-flattened by reenter>]
 *   env  = [ARCHBOX_STATE=... (first), ARCHBOX_IDS=..., ARCHBOX_ROOT=...,
 *           guest env...]
 *   Steps, IN THIS ORDER:
 *   1. install SIGSYS handler ONLY (arch_trap_install_handler_only):
 *      the seccomp filter survived execve (alreadyFiltered=1) but
 *      signal handlers reset. Until this lands, any trapped syscall
 *      (e.g. the loader's own early libc calls hitting a trapped nr)
 *      would take the default SIGSYS action and kill the process.
 *      Handler first, exactly like arch_trap_install() today.
 *   2. Unblock SIGSYS + strip its bit from the inherited kernel
 *      mask (the mask survives execve; the guest must never block
 *      the trap signal -- same rule as trap.c rt_sigprocmask).
 *      Other mask bits are the guest's intended mask and are handed
 *      to the mapper untouched.
 *   3. Snapshot SIG_IGN dispositions (ignored signals survive
 *      execve; caught signals already reset to SIG_DFL, which is
 *      what a fresh guest image wants). Passed to the mapper.
 *   4. Parse+validate ARCHBOX_STATE; verify the filter really is
 *      present (/proc/self/status "Seccomp:\t2"). If
 *      alreadyFiltered=1 but no filter is found (kernel dropped it,
 *      manual test invocation), install the full filter now --
 *      before mapping -- rather than jumping unprotected.
 *   5. Capture self + publish state (loader_bin from
 *      /proc/self/exe -- still this binary, see README) -> map & jump.
 *
 * The mapper itself (arch_map_and_jump, weak) is the manual-map
 * loader's deliverable; without it this binary parses everything,
 * installs the handler, logs, and exits 127 -- a safe failure.
 */

/* trap.c entry points (weak: builds without trap.c still link and
 * degrade to "mapper only, no trap"). */
extern int arch_trap_install(int log_fd) __attribute__((weak));
extern int arch_trap_install_handler_only(void) __attribute__((weak));
extern int arch_trap_reload_ids_from_env(void) __attribute__((weak));
extern void arch_trap_publish_ids_to_env(void) __attribute__((weak));

static int copy_bounded_local(char *dst, size_t cap, const char *src);

static void log_msg(const char *tag, const char *msg) {
    /* Phase code is normal context (except the ordering caveats
     * above), so plain write() to stderr is fine and cannot be
     * trapped/blocked by guest state. */
    (void)!write(STDERR_FILENO, "archloader-bin: ", 17);
    (void)!write(STDERR_FILENO, tag, strlen(tag));
    (void)!write(STDERR_FILENO, ": ", 2);
    (void)!write(STDERR_FILENO, msg, strlen(msg));
    (void)!write(STDERR_FILENO, "\n", 1);
}

static const char *find_state_value(char *const envp[]) {
    for (int i = 0; envp && envp[i]; i++) {
        if (strncmp(envp[i], ARCHBOX_STATE_PREFIX,
                    sizeof(ARCHBOX_STATE_PREFIX) - 1) == 0) {
            return envp[i] + (sizeof(ARCHBOX_STATE_PREFIX) - 1);
        }
    }
    return NULL;
}

/* Build the guest envp: every entry except ARCHBOX_STATE, verbatim.
 * ARCHBOX_IDS/ARCHBOX_ROOT were forced by reenter (phase2) or set by
 * the phase1 launcher; they pass through. Malloc: normal context. */
static char **build_guest_envp(char *const envp[]) {
    size_t n = 0;
    while (envp && envp[n]) {
        n++;
    }
    char **out = (char **)malloc(sizeof(char *) * (n + 1));
    if (!out) {
        return NULL;
    }
    size_t k = 0;
    for (size_t i = 0; i < n; i++) {
        if (strncmp(envp[i], ARCHBOX_STATE_PREFIX,
                    sizeof(ARCHBOX_STATE_PREFIX) - 1) == 0) {
            continue;
        }
        out[k++] = envp[i];
    }
    out[k] = NULL;
    return out;
}

/* Kernel sigset helpers on glibc/bionic sigset_t via sigprocmask. */
static uint64_t current_kernel_mask_lo(void) {
    sigset_t cur;
    if (sigprocmask(SIG_BLOCK, NULL, &cur) != 0) {
        return 0;
    }
    uint64_t lo = 0;
    memcpy(&lo, &cur, sizeof(lo) < sizeof(cur) ? sizeof(lo) : sizeof(cur));
    return lo;
}

static void apply_kernel_mask_lo(uint64_t lo) {
    sigset_t s;
    memset(&s, 0, sizeof(s));
    memcpy(&s, &lo, sizeof(lo) < sizeof(s) ? sizeof(lo) : sizeof(s));
    (void)sigprocmask(SIG_SETMASK, &s, NULL);
}

static uint64_t snapshot_ignored_signals(void) {
    uint64_t ignored = 0;
    for (int sig = 1; sig <= 64; sig++) {
        struct sigaction olda;
        memset(&olda, 0, sizeof(olda));
        if (sigaction(sig, NULL, &olda) == 0 && olda.sa_handler == SIG_IGN) {
            ignored |= (1ULL << (sig - 1));
        }
    }
    /* Reported raw: if SIGSYS was SIG_IGN it cannot have been the
     * guest's choice (our handler owns it); the mapper applies
     * arch_execve_sanitize_sigmask() to its working mask copy. */
    return ignored;
}

static int seccomp_filter_present(void) {
    /* /proc/self/status "Seccomp:\t2" means a filter is installed. */
    FILE *f = fopen("/proc/self/status", "r");
    if (!f) {
        return -1;
    }
    char line[256];
    int found = -1;
    while (fgets(line, sizeof(line), f)) {
        if (strncmp(line, "Seccomp:", 8) == 0) {
            found = (strstr(line, "\t2") != NULL) ? 1 : 0;
            break;
        }
    }
    fclose(f);
    return found;
}

static int run_mapper(arch_guest_exec_state_t *st, char *const *guest_argv,
                      char *const *guest_envp) {
    uint64_t mask = arch_execve_sanitize_sigmask(current_kernel_mask_lo());
    arch_guest_map_request_t req;
    memset(&req, 0, sizeof(req));
    req.rootfs = st->rootfs;
    req.guest_exe = st->guest_exe;
    req.host_exe = st->host_exe;
    req.loader_bin = st->loader_bin;
    req.fake_ids = st->fake_ids;
    req.already_filtered = st->already_filtered;
    req.trap_log_fd = st->trap_log_fd;
    req.guest_argv = guest_argv;
    req.guest_envp = guest_envp;
    req.sigmask = mask;
    req.ignored_signals = snapshot_ignored_signals();

    if (&arch_map_and_jump == NULL) {
        log_msg("mapper", "arch_map_and_jump not linked; cannot map guest");
        return 127;
    }
    int rc = arch_map_and_jump(&req);
    if (rc != 0) {
        char buf[64];
        snprintf(buf, sizeof(buf), "arch_map_and_jump returned %d (errno=%d)",
                 rc, errno);
        log_msg("mapper", buf);
        return 127;
    }
    /* Mapper contract: never returns on success. */
    log_msg("mapper", "arch_map_and_jump returned 0 unexpectedly");
    return 127;
}

static int phase_reexec(int argc, char *argv[], char *const envp[],
                        const char *state_value) {
    arch_guest_exec_state_t st;
    if (arch_parse_state_value(state_value, &st) != 0) {
        log_msg("phase2", "invalid ARCHBOX_STATE");
        return 127;
    }
    if (st.rootfs[0] != '/' || st.guest_exe[0] != '/' ||
        st.host_exe[0] != '/') {
        log_msg("phase2", "ARCHBOX_STATE paths must be absolute");
        return 127;
    }
    /* (1) Handler first -- before fopen/sigprocmask/etc. below whose
     *     libc paths could touch a trapped nr on some builds. */
    if (arch_trap_install_handler_only != NULL) {
        if (arch_trap_install_handler_only() != 0) {
            log_msg("phase2", "handler-only install failed");
            return 127;
        }
    } else {
        log_msg("phase2", "arch_trap_install_handler_only not linked");
    }
    /* (2) Mask: strip SIGSYS (bit 30), keep the guest's other bits. */
    {
        uint64_t cleaned =
            arch_execve_sanitize_sigmask(current_kernel_mask_lo());
        apply_kernel_mask_lo(cleaned);
        sigset_t sys;
        sigemptyset(&sys);
        sigaddset(&sys, SIGSYS);
        (void)sigprocmask(SIG_UNBLOCK, &sys, NULL);
    }
    /* (4) Filter reality check before mapping. */
    int filtered = seccomp_filter_present();
    if (st.already_filtered == 1 && filtered == 0) {
        log_msg("phase2",
                "ARCHBOX_STATE claims a filter but none is installed; "
                "installing a fresh one before mapping");
        if (arch_trap_install == NULL ||
            arch_trap_install(st.trap_log_fd) != 0) {
            log_msg("phase2", "fresh trap install failed");
            return 127;
        }
    } else if (st.already_filtered == 0 && filtered == 1) {
        /* Filter present but state said otherwise (manual invocation
         * under an already-filtered parent): handler-only above is
         * already the right posture; keep it. */
        st.already_filtered = 1;
    }
    /* (5) Self capture + publish. Fake ids: prefer the state field;
     *     trap.c reloads from ARCHBOX_IDS in env, which reenter
     *     forced to the same snapshot -- publish after handler. */
    (void)arch_execve_state_capture_self(&st);
    arch_trap_execve_set_state(&st);
    if (arch_trap_reload_ids_from_env != NULL &&
        arch_trap_reload_ids_from_env() == 0) {
        /* reload fell back to ARCHBOX_FAKE_*; the state's fake_ids is
         * authoritative for the mapper request. Re-publish so the
         * guest env carries the snapshot, not a stale fake. */
        if (arch_trap_publish_ids_to_env != NULL) {
            arch_trap_publish_ids_to_env();
        }
    }

    /* Guest argv: [argv0, "--", tail...] with argv0 preserved by
     * reenter as our argv[2]. Guest argv for the mapper is
     * [saved_argv0, tail...]. */
    if (argc < 4 || strcmp(argv[3], ARCHBOX_GUEST_SEP) != 0) {
        log_msg("phase2", "expected argv: bin --archbox-reexec <argv0> -- <tail>");
        return 127;
    }
    char **guest_argv = argv + 2; /* argv0 at [2], then "--" must be
                                    skipped: build a shifted view by
                                    replacing the separator slot. */
    /* argv layout: [0]=bin [1]=marker [2]=guest0 [3]="--" [4..]=tail.
     * The mapper wants a contiguous NULL-terminated vector starting
     * at guest0 with index 3 removed. Slide pointers in a copy --
     * main's argv array is writable scratch copied by the kernel,
     * but guest strings are borrowed read-only: only the pointer
     * array is shifted, never the strings. */
    int tail_n = argc - 4;
    char **gargv = (char **)malloc(sizeof(char *) * (size_t)(tail_n + 2));
    if (!gargv) {
        return 127;
    }
    gargv[0] = argv[2];
    for (int i = 0; i < tail_n; i++) {
        gargv[1 + i] = argv[4 + i];
    }
    gargv[tail_n + 1] = NULL;
    (void)guest_argv;

    char **genvp = build_guest_envp(envp);
    if (!genvp) {
        free(gargv);
        return 127;
    }
    int rc = run_mapper(&st, gargv, genvp);
    free(gargv);
    free(genvp);
    return rc;
}

static int phase_launch(int argc, char *argv[], char *const envp[]) {
    /* argv: [0]=bin [1]=--archbox-launch [2]=rootfs [3]=guestExe
     *       [4]=hostExe [5]=fakeIds [6]="--" [7..]=guest argv[1..] */
    if (argc < 7 || strcmp(argv[6], ARCHBOX_GUEST_SEP) != 0) {
        log_msg("phase1",
                "expected argv: bin --archbox-launch <rootfs> <guestExe> "
                "<hostExe> <fakeIds> -- <guest argv[1..]>");
        return 127;
    }
    arch_guest_exec_state_t st;
    memset(&st, 0, sizeof(st));
    st.trap_log_fd = STDERR_FILENO;
    if (copy_bounded_local(st.rootfs, sizeof(st.rootfs), argv[2]) != 0 ||
        copy_bounded_local(st.guest_exe, sizeof(st.guest_exe), argv[3]) != 0 ||
        copy_bounded_local(st.host_exe, sizeof(st.host_exe), argv[4]) != 0 ||
        copy_bounded_local(st.fake_ids, sizeof(st.fake_ids), argv[5]) != 0) {
        log_msg("phase1", "argument too long");
        return 127;
    }
    if (st.rootfs[0] != '/' || st.guest_exe[0] != '/' ||
        st.host_exe[0] != '/') {
        log_msg("phase1", "rootfs/guestExe/hostExe must be absolute");
        return 127;
    }
    /* Self first: the trap filter must bake in THIS binary's text
     * range (raw execve ALLOW) before it is installed. */
    if (arch_execve_state_capture_self(&st) != 0) {
        log_msg("phase1", "cannot determine loader binary path");
        return 127;
    }
    /* Full trap install (handler + filter). arch_trap_install reads
     * ARCHBOX_IDS from env (the phase1 launcher sets it to fakeIds);
     * publish state for the execve hook. */
    if (arch_trap_install != NULL) {
        const char *v = getenv("ARCHBOX_TRAP_LOG_FD");
        int log_fd = STDERR_FILENO;
        if (v && *v) {
            char *end = NULL;
            long n = strtol(v, &end, 10);
            if (end != v && *end == '\0' && n >= 0 && n <= 65535) {
                log_fd = (int)n;
            }
        }
        st.trap_log_fd = log_fd;
        if (arch_trap_install(log_fd) != 0) {
            log_msg("phase1", "arch_trap_install failed");
            return 127;
        }
    } else {
        log_msg("phase1", "arch_trap_install not linked; continuing untrapped");
    }
    st.already_filtered = (arch_trap_install != NULL) ? 1 : 0;
    arch_trap_execve_set_state(&st);

    int tail_n = argc - 7;
    char **gargv = (char **)malloc(sizeof(char *) * (size_t)(tail_n + 2));
    if (!gargv) {
        return 127;
    }
    gargv[0] = st.guest_exe; /* synthesize argv[0] (see header) */
    for (int i = 0; i < tail_n; i++) {
        gargv[1 + i] = argv[7 + i];
    }
    gargv[tail_n + 1] = NULL;

    char **genvp = build_guest_envp(envp);
    if (!genvp) {
        free(gargv);
        return 127;
    }
    int rc = run_mapper(&st, gargv, genvp);
    free(gargv);
    free(genvp);
    return rc;
}

/* Small local bounded copy (execve_reentry.c's is static). */
static int copy_bounded_local(char *dst, size_t cap, const char *src) {
    size_t n = strlen(src);
    if (n >= cap) {
        return -1;
    }
    memcpy(dst, src, n + 1);
    return 0;
}

int main(int argc, char *argv[], char *envp[]) {
    (void)argc; (void)argv;
    extern char **environ;
    char *const *use_env = envp ? envp : environ;
    const char *state_value = find_state_value(use_env);

    if (state_value != NULL) {
        /* Phase2 is keyed on the env marker per the format spec --
         * but require the argv marker too, so a stray ARCHBOX_STATE
         * inherited by an unrelated exec cannot misroute launch. */
        if (argc >= 2 && strcmp(argv[1], ARCHBOX_REEXEC_MARKER) == 0) {
            return phase_reexec(argc, argv, use_env, state_value);
        }
        if (argc >= 2 && strcmp(argv[1], ARCHBOX_LAUNCH_MARKER) == 0) {
            log_msg("main",
                    "ARCHBOX_STATE present on a phase1 launch; refusing "
                    "(strip it in the launcher)");
            return 127;
        }
        log_msg("main",
                "ARCHBOX_STATE present but argv marker missing; refusing");
        return 127;
    }
    if (argc >= 2 && strcmp(argv[1], ARCHBOX_LAUNCH_MARKER) == 0) {
        return phase_launch(argc, argv, use_env);
    }
    log_msg("main",
            "usage: libarchloader-bin.so --archbox-launch <rootfs> "
            "<guestExe> <hostExe> <fakeIds> -- <args...>   (launcher)  OR "
            "ARCHBOX_STATE=... libarchloader-bin.so --archbox-reexec "
            "<argv0> -- <args...>   (guest execve re-entry)");
    return 127;
}
