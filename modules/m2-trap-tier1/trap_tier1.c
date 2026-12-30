/*
 * trap_tier1.c -- PATCH-NOTES for the Tier-1 trap.c additions.
 *
 * This is NOT a translation unit to add to the build. It is an empty
 * TU (everything below the notes is inside "#if 0") whose only job is
 * to record, in reviewable form, exactly what changed in the full
 * staging copy trap.c sitting next to it, and where. The libraries
 * keep linking trap.c exactly as before (see app CMakeLists:
 * archshim = pathshim.c + trap.c, archloader/archpty = trap.c), so
 * no build change is needed: arch_trap_standin_path() is a new
 * exported symbol in trap.c, and handle_mknodat() is static inside
 * trap.c behind the existing __NR_mknod/__NR_mknodat filter entries.
 *
 * =====================================================================
 * DECISION (item 2): stand-in retry lives in pathshim.c, NOT in the
 * trap handler.
 * =====================================================================
 * Reason, verified against the integrated Tier-0 trap.c: kTrapNrs
 * contains no path syscall at all (no open/openat/stat/access/
 * newfstatat) and the handler performs no path translation -- the
 * filter sentinel machinery exists only for uname and
 * rt_sigprocmask pass-throughs. Adding handler-side openat retry
 * would mean: trapping four hot path syscalls for every guest,
 * inventing openat/newfstatat/access pass-through sentinels,
 * caching ARCHBOX_ROOT in handler-static state at install time,
 * and re-doing the dirfd/relative resolution the shim already
 * does. The brief's conditional ("only where current trap.c
 * already translates paths; if not, implement at PATHSHIM level
 * and say so") therefore resolves to the shim. What trap.c gains
 * is only the pure helper both layers can share:
 *
 *   Hunk T1 (trap.c, common region before "#if aarch64", and the
 *   declaration in trap.h): arch_trap_standin_path() +
 *   arch_path_is_or_under(). Pure strings, no globals, errno
 *   untouched; -1 unless guest_path is /proc|/sys at a boundary.
 *
 * Future handler integration, if wanted: add __NR_openat/
 * __NR_newfstatat/__NR_access (x86 names differ) to kTrapNrs with
 * per-syscall sentinel ALLOWs on a scratch path buffer, cache the
 * root string at arch_trap_install() next to g_log_fd, raw-svc the
 * first attempt, then retry with the stand-in path on -ENOENT/
 * -EACCES. Deliberately NOT done in Tier-1.
 *
 * =====================================================================
 * Hunk T2 (trap.c, aarch64 block): includes <fcntl.h>, <sys/stat.h>
 * alongside the existing headers; S_IF* fallback defines next to
 * the handler (values are the generic octal constants).
 * =====================================================================
 *
 * =====================================================================
 * Hunk T3 (trap.c, aarch64 block): handle_mknodat()/handle_mknod()/
 * create_regular_empty(), inserted just before the legacy
 * arch_trap_default_answer() table.
 * =====================================================================
 *  - char/block + fake-root (cached euid==0): raw
 *    svc openat(O_CREAT|O_EXCL|O_WRONLY|O_CLOEXEC, mode&07777),
 *    close, return 0. A regular empty file, NOT a device node.
 *  - char/block + non-root: -EPERM.
 *  - regular / no type bits: same raw creation for any guest.
 *  - fifo: -ENOSYS (Tier-0 answer kept). A faithful FIFO needs a
 *    raw mknodat pass-through, but mknodat is trapped, so it needs
 *    a filter sentinel ALLOW (nr==mknodat && arg1==&scratch_path,
 *    scratch holding a bounded copy of the guest path) + the
 *    t_in_passthrough guard. Out of Tier-1 scope; noted in README.
 *  - socket/other types: -EINVAL.
 *  - openat is not in kTrapNrs, so the raw creation svc cannot
 *    re-trap under our filter and needs no sentinel;
 *    t_in_passthrough is still set around it so a platform filter
 *    trapping openat into this handler answers -ENOSYS instead of
 *    recursing (same pattern as handle_uname). dev (a[3]) ignored.
 *  - mknod (old shape path,mode,dev) forwards with AT_FDCWD; the
 *    alias guard (#if __NR_mknod != __NR_mknodat) is reused, as in
 *    the legacy table.
 *
 * =====================================================================
 * Hunk T4 (trap.c): dispatcher + legacy table.
 * =====================================================================
 *  - arch_sigsys_handler(): else-if branches for __NR_mknodat /
 *    __NR_mknod calling the new handlers, before the default else.
 *  - arch_trap_default_answer(): code unchanged (-ENOSYS); comments
 *    now state the handler intercepts first and the table is the
 *    legacy nr-only API only. trap.h comment updated to match.
 *  - build_filter()/kTrapNrs: UNCHANGED -- mknod/mknodat were
 *    already trapped in Tier-0, so no filter edit (and no new
 *    sentinel) is needed for T3.
 *
 * =====================================================================
 * pathshim.c hunks (full file in staging; summary for reviewers)
 * =====================================================================
 *  P1 headers/typedefs: <limits.h> <stdio.h> <time.h>, PATH_MAX and
 *     AT_SYMLINK_FOLLOW/AT_EMPTY_PATH/AT_SYMLINK_NOFOLLOW fallbacks;
 *     RTLD_NEXT pointers for linkat, symlinkat, readlinkat,
 *     fstatat, lstat, utimensat, unlinkat.
 *  P2 helpers after rewrite_path(): make_standin_path(),
 *     standin_retry_wanted(), resolve_dirfd_abs() (/proc/self/fd/
 *     <dirfd> readlink, /proc/self/cwd for AT_FDCWD; refuses
 *     "(deleted)" and non-absolute targets), resolve_link_side(),
 *     copy_regular_file(), recreate_symlink().
 *  P3 open/openat/stat/access rewritten to the retry shape (first
 *     errno preserved if the stand-in retry also fails); new lstat
 *     and fstatat interposers with the same shape; CALL_REAL macro
 *     deleted.
 *  P4 linkat()/link() copy-fallback as described in pathshim.c.
 *
 * Build check (NDK r27, compile-only, from the loader dir):
 *   <ndk>/toolchains/llvm/prebuilt/windows-x86_64/bin/clang.exe \
 *     --target=aarch64-linux-android26 -c -Wall -Wextra \
 *     -I. trap.c pathshim.c trap_tier1.c
 * trap_tier1.c must still compile in that list (it is an empty TU).
 */

#if 0 /* ===== exact Tier-1 snippets as landed in trap.c (reference) ===== */

/* ---- Hunk T1: pure helper (trap.c common region, trap.h decl) ---- */
static int arch_path_is_or_under(const char *path, const char *prefix) {
    size_t plen = strlen(prefix);
    if (strncmp(path, prefix, plen) != 0) {
        return 0;
    }
    return path[plen] == '\0' || path[plen] == '/';
}

int arch_trap_standin_path(const char *archbox_root, const char *guest_path,
                           char *out, size_t out_cap) {
    static const char kMid[] = "/usr/lib/archbox-standin";
    if (!archbox_root || !guest_path || !out || out_cap == 0) {
        return -1;
    }
    if (archbox_root[0] == '\0' || guest_path[0] != '/') {
        return -1;
    }
    if (!arch_path_is_or_under(guest_path, "/proc") &&
        !arch_path_is_or_under(guest_path, "/sys")) {
        return -1;
    }
    size_t root_len = strlen(archbox_root);
    while (root_len > 1 && archbox_root[root_len - 1] == '/') {
        root_len--;
    }
    size_t root_part =
        (root_len == 1 && archbox_root[0] == '/') ? 0 : root_len;
    size_t guest_len = strlen(guest_path);
    size_t need = root_part + (sizeof(kMid) - 1) + guest_len + 1;
    if (need < root_part + guest_len || need > out_cap) {
        return -1;
    }
    char *p = out;
    memcpy(p, archbox_root, root_part);
    p += root_part;
    memcpy(p, kMid, sizeof(kMid) - 1);
    p += sizeof(kMid) - 1;
    memcpy(p, guest_path, guest_len + 1);
    return 0;
}

/* ---- Hunk T3: mknod/mknodat (trap.c aarch64 block) ---- */
static long create_regular_empty(int dirfd, const char *path,
                                 unsigned long mode) {
#ifndef __NR_openat
    (void)dirfd;
    (void)path;
    (void)mode;
    return -ENOSYS;
#else
    long perm = (long)(mode & 07777ul);
    t_in_passthrough = 1;
    long raw = arch_raw_syscall6(__NR_openat, (long)dirfd,
                                 (long)(uintptr_t)path,
                                 (long)(O_CREAT | O_EXCL | O_WRONLY | O_CLOEXEC),
                                 perm, 0, 0);
    t_in_passthrough = 0;
    if (raw < 0) {
        return raw;
    }
#ifdef __NR_close
    (void)arch_raw_syscall6(__NR_close, raw, 0, 0, 0, 0, 0);
#else
    close((int)raw);
#endif
    return 0;
#endif
}

static long handle_mknodat(unsigned long long a[6]) {
    const char *path = (const char *)(uintptr_t)a[1];
    unsigned long mode = (unsigned long)a[2];
    unsigned long type = mode & (unsigned long)S_IFMT;
    switch (type) {
    case 0:
    case S_IFREG:
        return create_regular_empty((int)a[0], path, mode);
    case S_IFCHR:
    case S_IFBLK:
        if (!id_privileged_uid()) {
            return -EPERM;
        }
        return create_regular_empty((int)a[0], path, mode);
    case S_IFIFO:
        return -ENOSYS;
    default:
        return -EINVAL;
    }
}

/* ---- Hunk T4: dispatcher (arch_sigsys_handler) ---- */
#ifdef __NR_mknodat
    } else if (nr == __NR_mknodat) {
        ret = handle_mknodat(a);
#endif
#if defined(__NR_mknod) && (!defined(__NR_mknodat) || __NR_mknod != __NR_mknodat)
    } else if (nr == __NR_mknod) {
        ret = handle_mknod(a);
#endif

#endif /* if 0 */
