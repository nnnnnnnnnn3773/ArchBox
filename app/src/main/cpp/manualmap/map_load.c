#define _GNU_SOURCE 1

#include "map_load.h"

#include "trap.h" /* arch_trap_install() -- same directory at integration */

#include <elf.h>
#include <errno.h>
#include <fcntl.h>
#include <inttypes.h>
#include <jni.h>
#include <limits.h>
#include <signal.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/auxv.h>
#include <sys/ioctl.h>
#include <sys/mman.h>
#include <sys/stat.h>
#include <sys/syscall.h>
#include <sys/types.h>
#include <sys/wait.h>
#include <time.h>
#include <ucontext.h>
#include <unistd.h>

/*
 * Manual ELF mapper: see map_load.h and README-INTEGRATION.md.
 * Clean-room implementation from the ELF64 program-header ABI and the
 * aarch64 initial-process-stack ABI (binfmt_elf auxv layout). The
 * env/argv pre-fork preparation mirrors loader.c's arch_exec_guest()
 * discipline: the parent does every allocation, the fork child only
 * installs the trap and jumps.
 */

/* ------------------------------------------------------------------ */
/* Fallback constants (upstream uapi values; headers win when present) */
/* ------------------------------------------------------------------ */
#ifndef EM_AARCH64
#define EM_AARCH64 183
#endif
#ifndef PN_XNUM
#define PN_XNUM 0xffff
#endif
#ifndef MAP_NORESERVE
#define MAP_NORESERVE 0x4000
#endif
#ifndef MAP_FIXED_NOREPLACE
#define MAP_FIXED_NOREPLACE 0x100000
#endif
#ifndef AT_PHDR
#define AT_PHDR 3
#endif
#ifndef AT_PHENT
#define AT_PHENT 4
#endif
#ifndef AT_PHNUM
#define AT_PHNUM 5
#endif
#ifndef AT_PAGESZ
#define AT_PAGESZ 6
#endif
#ifndef AT_BASE
#define AT_BASE 7
#endif
#ifndef AT_FLAGS
#define AT_FLAGS 8
#endif
#ifndef AT_ENTRY
#define AT_ENTRY 9
#endif
#ifndef AT_NOTELF
#define AT_NOTELF 10
#endif
#ifndef AT_UID
#define AT_UID 11
#endif
#ifndef AT_EUID
#define AT_EUID 12
#endif
#ifndef AT_GID
#define AT_GID 13
#endif
#ifndef AT_EGID
#define AT_EGID 14
#endif
#ifndef AT_PLATFORM
#define AT_PLATFORM 15
#endif
#ifndef AT_HWCAP
#define AT_HWCAP 16
#endif
#ifndef AT_CLKTCK
#define AT_CLKTCK 17
#endif
#ifndef AT_SECURE
#define AT_SECURE 23
#endif
#ifndef AT_RANDOM
#define AT_RANDOM 25
#endif
#ifndef AT_HWCAP2
#define AT_HWCAP2 26
#endif
#ifndef AT_EXECFN
#define AT_EXECFN 31
#endif

static _Thread_local int g_manual_last_error;

static int record_errno(int e) {
    g_manual_last_error = e;
    errno = e;
    return -1;
}

int arch_manual_last_error(void) {
    return g_manual_last_error;
}

/* ------------------------------------------------------------------ */
/* Small helpers                                                       */
/* ------------------------------------------------------------------ */

static size_t page_size(void) {
    long ps = sysconf(_SC_PAGESIZE);
    return (ps > 0) ? (size_t)ps : 4096u;
}

static uintptr_t align_down_u(uintptr_t v, size_t a) { /* a: power of two */
    return v & ~(uintptr_t)(a - 1);
}
static int align_up_u(uintptr_t v, size_t a, uintptr_t *out) {
    uintptr_t add = (uintptr_t)(a - 1);
    if (v > UINTPTR_MAX - add) {
        return -1;
    }
    *out = (v + add) & ~(uintptr_t)(a - 1);
    return 0;
}
static int is_pow2_u64(uint64_t v) { return v != 0 && (v & (v - 1)) == 0; }

/* "<root>/suffix"; root_norm has no trailing '/' (root "/" -> "" + suffix). */
static char *join_root(const char *root_norm, const char *suffix_abs) {
    size_t rl = strlen(root_norm);
    if (rl == 1 && root_norm[0] == '/') {
        rl = 0;
    }
    char *out = (char *)malloc(rl + strlen(suffix_abs) + 1);
    if (!out) {
        return NULL;
    }
    memcpy(out, root_norm, rl);
    strcpy(out + rl, suffix_abs);
    return out;
}

static char *dup_normalised_root(const char *path) {
    char *out = strdup(path);
    if (!out) {
        return NULL;
    }
    size_t n = strlen(out);
    while (n > 1 && out[n - 1] == '/') {
        out[--n] = '\0';
    }
    return out;
}

/* Full pread loop. Parent/normal context. */
static int pread_full(int fd, void *buf, size_t len, uint64_t off) {
    char *p = (char *)buf;
    size_t done = 0;
    while (done < len) {
        ssize_t r = pread(fd, p + done, len - done, (off_t)(off + done));
        if (r < 0) {
            if (errno == EINTR) {
                continue;
            }
            return -1;
        }
        if (r == 0) {
            errno = EIO;
            return -1;
        }
        done += (size_t)r;
    }
    return 0;
}

static int dup_at_least_3(int fd) {
    return fcntl(fd, F_DUPFD_CLOEXEC, 3);
}

/* ------------------------------------------------------------------ */
/* ELF parsing (parent context)                                       */
/* ------------------------------------------------------------------ */

struct arch_elf_parsed {
    Elf64_Ehdr ehdr;
    Elf64_Phdr *phdrs;      /* owned */
    size_t phnum;
    char *interp;           /* owned PT_INTERP guest string, or NULL */
    int has_phdr;           /* PT_PHDR present */
    Elf64_Addr phdr_vaddr;  /* PT_PHDR p_vaddr when has_phdr */
    uintptr_t page_min;     /* align_down(min PT_LOAD p_vaddr, pagesize) */
    uintptr_t span;         /* align_up(max PT_LOAD end) - page_min */
    uintptr_t max_align;    /* max PT_LOAD p_align (>= pagesize) */
};

static void free_parsed(struct arch_elf_parsed *pe) {
    if (!pe) {
        return;
    }
    free(pe->phdrs);
    free(pe->interp);
    memset(pe, 0, sizeof(*pe));
}

/* Validate one PT_LOAD against the definitions + file size. */
static int validate_load(const Elf64_Phdr *ph, uint64_t file_size,
                         int have_file_size) {
    if (ph->p_filesz > ph->p_memsz) {
        errno = EINVAL;
        return -1;
    }
    if (ph->p_align > 1 && !is_pow2_u64(ph->p_align)) {
        errno = EINVAL;
        return -1;
    }
    uint64_t end_off;
    if (__builtin_add_overflow(ph->p_offset, ph->p_filesz, &end_off) ||
        __builtin_add_overflow(ph->p_vaddr, ph->p_memsz, &end_off)) {
        errno = EINVAL;
        return -1;
    }
    if (have_file_size && ph->p_offset + ph->p_filesz > file_size) {
        errno = EINVAL;
        return -1;
    }
    /* The kernel requires page congruence between file offset and vaddr. */
    size_t ps = page_size();
    if (((ph->p_vaddr & (ps - 1)) != (ph->p_offset & (ps - 1)))) {
        errno = EINVAL;
        return -1;
    }
    return 0;
}

static int parse_elf_fd(int fd, struct arch_elf_parsed *out) {
    memset(out, 0, sizeof(*out));
    size_t ps = page_size();

    struct stat st;
    int have_size = (fstat(fd, &st) == 0 && st.st_size > 0);
    uint64_t file_size = have_size ? (uint64_t)st.st_size : 0;

    Elf64_Ehdr eh;
    if (pread_full(fd, &eh, sizeof(eh), 0) != 0) {
        return -1;
    }
    if (memcmp(eh.e_ident, ELFMAG, SELFMAG) != 0 ||
        eh.e_ident[EI_CLASS] != ELFCLASS64 ||
        eh.e_ident[EI_DATA] != ELFDATA2LSB ||
        eh.e_ident[EI_VERSION] != EV_CURRENT ||
        eh.e_version != EV_CURRENT || eh.e_ehsize < sizeof(Elf64_Ehdr) ||
        eh.e_machine != EM_AARCH64 ||
        (eh.e_type != ET_EXEC && eh.e_type != ET_DYN)) {
        errno = ENOEXEC; /* same answer execve gives for a wrong-arch ELF */
        return -1;
    }
    if (eh.e_phentsize != sizeof(Elf64_Phdr)) {
        errno = ENOEXEC;
        return -1;
    }

    /* Extended phnum (PN_XNUM): real count lives in section header 0. */
    size_t phnum = eh.e_phnum;
    if (phnum == PN_XNUM) {
        Elf64_Shdr sh0;
        if (eh.e_shoff == 0 || eh.e_shentsize != sizeof(Elf64_Shdr) ||
            pread_full(fd, &sh0, sizeof(sh0), eh.e_shoff) != 0) {
            errno = ENOEXEC;
            return -1;
        }
        phnum = sh0.sh_info;
    }
    if (phnum == 0 || phnum > 65536) {
        errno = ENOEXEC;
        return -1;
    }

    uint64_t ph_end;
    if (__builtin_mul_overflow((uint64_t)phnum,
                               (uint64_t)sizeof(Elf64_Phdr), &ph_end) ||
        __builtin_add_overflow((uint64_t)eh.e_phoff, ph_end, &ph_end)) {
        errno = ENOEXEC;
        return -1;
    }
    if (have_size && ph_end > file_size) {
        errno = ENOEXEC;
        return -1;
    }

    Elf64_Phdr *phdrs = (Elf64_Phdr *)malloc(phnum * sizeof(*phdrs));
    if (!phdrs) {
        return -1; /* ENOMEM from malloc */
    }
    if (pread_full(fd, phdrs, phnum * sizeof(*phdrs), eh.e_phoff) != 0) {
        int e = errno;
        free(phdrs);
        errno = e;
        return -1;
    }

    out->ehdr = eh;
    out->phdrs = phdrs;
    out->phnum = phnum;

    int have_load = 0;
    uintptr_t min_va = UINTPTR_MAX, max_end = 0;
    uint64_t max_align = ps;

    for (size_t i = 0; i < phnum; i++) {
        const Elf64_Phdr *ph = &phdrs[i];
        switch (ph->p_type) {
        case PT_LOAD: {
            if (validate_load(ph, file_size, have_size) != 0) {
                goto einval;
            }
            have_load = 1;
            uintptr_t lo = align_down_u((uintptr_t)ph->p_vaddr, ps);
            uintptr_t hi;
            if (align_up_u((uintptr_t)(ph->p_vaddr + ph->p_memsz), ps, &hi) != 0) {
                goto einval;
            }
            if (lo < min_va) min_va = lo;
            if (hi > max_end) max_end = hi;
            if (ph->p_align > max_align) max_align = ph->p_align;
            break;
        }
        case PT_PHDR:
            out->has_phdr = 1;
            out->phdr_vaddr = ph->p_vaddr;
            break;
        case PT_INTERP: {
            if (out->interp) { /* two interps: malformed */
                goto einval;
            }
            if (ph->p_offset > file_size && have_size) {
                goto einval;
            }
            char *s = (char *)malloc((size_t)ph->p_filesz + 1);
            if (!s) {
                goto fail;
            }
            if (pread_full(fd, s, (size_t)ph->p_filesz, ph->p_offset) != 0) {
                int e = errno;
                free(s);
                errno = e;
                goto fail;
            }
            s[ph->p_filesz] = '\0';
            if (ph->p_filesz == 0 || memchr(s, '\0', (size_t)ph->p_filesz) == NULL ||
                s[0] == '\0') {
                free(s);
                goto einval;
            }
            out->interp = s;
            break;
        }
        default:
            break; /* PT_GNU_STACK, PT_DYNAMIC, ... are the guest's business */
        }
    }
    if (!have_load || max_align > (1ULL << 31)) {
        goto einval;
    }
    out->page_min = min_va;
    out->span = max_end - min_va;
    out->max_align = (uintptr_t)max_align;
    return 0;

einval:
    errno = EINVAL;
fail: {
        int e = errno;
        free_parsed(out);
        errno = e;
        return -1;
    }
}

/* ------------------------------------------------------------------ */
/* Mapping                                                            */
/* ------------------------------------------------------------------ */

static int prot_from_phdr(uint32_t flags) {
    int prot = 0;
    if (flags & PF_R) prot |= PROT_READ;
    if (flags & PF_W) prot |= PROT_WRITE;
    if (flags & PF_X) prot |= PROT_EXEC;
    return prot;
}

/* Reserve [addr, addr+len) with MAP_FIXED_NOREPLACE (ET_EXEC). Never
 * clobbers an existing app mapping: EEXIST is a hard error here. */
static int reserve_at(uintptr_t addr, size_t len) {
    void *p = mmap((void *)addr, len, PROT_NONE,
                   MAP_PRIVATE | MAP_ANONYMOUS | MAP_NORESERVE |
                       MAP_FIXED_NOREPLACE,
                   -1, 0);
    if (p != MAP_FAILED) {
        return (p == (void *)addr) ? 0 : -1;
    }
    if (errno != EEXIST && errno != EINVAL) {
        return -1;
    }
    if (errno == EEXIST) {
        return -1; /* errno already EEXIST (= EADDRINUSE class) */
    }
    /* Ancient kernel without MAP_FIXED_NOREPLACE: plain hint, accept only
     * an exact match, otherwise unreserve and fail rather than clobber. */
    p = mmap((void *)addr, len, PROT_NONE,
             MAP_PRIVATE | MAP_ANONYMOUS | MAP_NORESERVE, -1, 0);
    if (p == MAP_FAILED) {
        return -1;
    }
    if (p != (void *)addr) {
        munmap(p, len);
        errno = EADDRINUSE;
        return -1;
    }
    return 0;
}

/* Zero the tail of the last file page of a segment (the bytes between
 * p_vaddr+p_filesz and the next page boundary must read as zero even
 * though the file page behind them may hold unrelated bytes). */
static int padzero_segment(uintptr_t bias, const Elf64_Phdr *ph, int prot) {
    size_t ps = page_size();
    uintptr_t seg_start = bias + ph->p_vaddr;
    uintptr_t file_end = seg_start + ph->p_filesz;
    uintptr_t page_end = align_down_u(file_end, ps) + ps;
    uintptr_t zero_to = seg_start + ph->p_memsz;
    if (zero_to > page_end) {
        zero_to = page_end;
    }
    if (file_end >= zero_to) {
        return 0;
    }
    int restore = 0;
    if (!(prot & PROT_WRITE)) {
        uintptr_t pg = align_down_u(file_end, ps);
        if (mprotect((void *)pg, ps, PROT_READ | PROT_WRITE) != 0) {
            return -1;
        }
        if (prot & PROT_EXEC) {
            /* W^X kernels may refuse RWX; RW without X is enough to zero. */
        }
        restore = 1;
    }
    memset((void *)file_end, 0, (size_t)(zero_to - file_end));
    if (restore) {
        uintptr_t pg = align_down_u(file_end, ps);
        (void)mprotect((void *)pg, ps, prot);
    }
    return 0;
}

/* Map one PT_LOAD at bias+p_vaddr (MAP_FIXED over the reservation). */
static int map_segment(int fd, uintptr_t bias, const Elf64_Phdr *ph) {
    size_t ps = page_size();
    int prot = prot_from_phdr(ph->p_flags);
    uintptr_t vaddr = bias + ph->p_vaddr;
    uintptr_t seg_page = align_down_u(vaddr, ps);
    uint64_t off_page = ph->p_offset & ~(uint64_t)(ps - 1);
    uintptr_t delta = vaddr - seg_page; /* == p_offset - off_page */

    if (ph->p_filesz > 0) {
        uintptr_t file_len;
        if (align_up_u(delta + (uintptr_t)ph->p_filesz, ps, &file_len) != 0) {
            errno = EINVAL;
            return -1;
        }
        void *p = mmap((void *)seg_page, (size_t)file_len, prot,
                       MAP_PRIVATE | MAP_FIXED, fd, (off_t)off_page);
        if (p == MAP_FAILED) {
            return -1;
        }
    }
    if (ph->p_memsz > ph->p_filesz) {
        uintptr_t anon_off, mem_len;
        if (align_up_u(delta + (uintptr_t)ph->p_filesz, ps, &anon_off) != 0 ||
            align_up_u(delta + (uintptr_t)ph->p_memsz, ps, &mem_len) != 0) {
            errno = EINVAL;
            return -1;
        }
        if (anon_off < mem_len) {
            void *p = mmap((void *)(seg_page + anon_off),
                           (size_t)(mem_len - anon_off), prot,
                           MAP_PRIVATE | MAP_ANONYMOUS | MAP_FIXED, -1, 0);
            if (p == MAP_FAILED) {
                return -1;
            }
        }
        if (ph->p_filesz > 0 &&
            padzero_segment(bias, ph, prot) != 0) {
            return -1;
        }
    }
    return 0;
}

/* Absolute AT_PHDR value for a parsed image at the given bias. */
static uintptr_t compute_phdr_addr(const struct arch_elf_parsed *pe,
                                   uintptr_t bias) {
    if (pe->has_phdr) {
        return bias + (uintptr_t)pe->phdr_vaddr;
    }
    /* No PT_PHDR: the headers live in the PT_LOAD that covers e_phoff
     * (normally the first segment, p_offset 0). Fall back to bias+e_phoff,
     * which is the same address when that segment starts at vaddr 0. */
    for (size_t i = 0; i < pe->phnum; i++) {
        const Elf64_Phdr *ph = &pe->phdrs[i];
        if (ph->p_type != PT_LOAD) {
            continue;
        }
        if (pe->ehdr.e_phoff >= ph->p_offset &&
            pe->ehdr.e_phoff < ph->p_offset + ph->p_filesz) {
            return bias + (uintptr_t)(ph->p_vaddr +
                                      (pe->ehdr.e_phoff - ph->p_offset));
        }
    }
    return bias + (uintptr_t)pe->ehdr.e_phoff;
}

/* Core: parsed ELF (from fd) -> mappings. Transfers pe->interp to out. */
static int map_from_parsed(int fd, struct arch_elf_parsed *pe,
                           uintptr_t dyn_hint, MappedImage *out) {
    size_t ps = page_size();
    memset(out, 0, sizeof(*out));

    uintptr_t bias = 0;
    uintptr_t map_lo = 0;
    size_t map_len = (size_t)pe->span;

    if (pe->ehdr.e_type == ET_EXEC) {
        /* Fixed absolute vaddrs. Reserve first with NOREPLACE so an
         * address clash with an app mapping fails cleanly in the parent
         * instead of clobbering host memory with MAP_FIXED. */
        map_lo = pe->page_min;
        if (reserve_at(map_lo, map_len) != 0) {
            return -1;
        }
        bias = 0;
    } else {
        /* ET_DYN: let the kernel choose a free reservation (this is the
         * "BASE hint search": a PROT_NONE reservation can only succeed
         * on free space, so it inherently avoids every app mapping).
         * Reserve span+max_align, then shift the base inside it so the
         * load bias stays a multiple of the largest PT_LOAD alignment
         * (2 MiB-segment guests keep their alignment), and release the
         * head/tail slack. The segments then MAP_FIXED over the middle. */
        size_t reserve_len;
        if (__builtin_add_overflow(pe->span, (size_t)pe->max_align,
                                   &reserve_len)) {
            errno = ENOMEM;
            return -1;
        }
        void *raw = MAP_FAILED;
        if (dyn_hint != 0) {
            raw = mmap((void *)dyn_hint, reserve_len, PROT_NONE,
                       MAP_PRIVATE | MAP_ANONYMOUS | MAP_NORESERVE |
                           MAP_FIXED_NOREPLACE,
                       -1, 0);
            if (raw == MAP_FAILED) {
                raw = MAP_FAILED; /* busy/invalid hint: fall back to auto */
            }
        }
        if (raw == MAP_FAILED) {
            errno = 0;
            raw = mmap(NULL, reserve_len, PROT_NONE,
                       MAP_PRIVATE | MAP_ANONYMOUS | MAP_NORESERVE, -1, 0);
            if (raw == MAP_FAILED) {
                return -1;
            }
        }
        uintptr_t raw_u = (uintptr_t)raw;
        uintptr_t align_mask = (uintptr_t)pe->max_align - 1;
        uintptr_t want = pe->page_min & align_mask;
        uintptr_t delta = (want - (raw_u & align_mask)) & align_mask;
        uintptr_t mapped_min = raw_u + delta;
        if (mapped_min < pe->page_min ||
            mapped_min > raw_u + reserve_len - pe->span) {
            munmap(raw, reserve_len);
            errno = EINVAL;
            return -1;
        }
        uintptr_t head = mapped_min - raw_u;
        if (head != 0) {
            munmap((void *)raw_u, (size_t)head);
        }
        uintptr_t tail_start = mapped_min + pe->span;
        uintptr_t reserve_end = raw_u + reserve_len;
        if (tail_start < reserve_end) {
            munmap((void *)tail_start, (size_t)(reserve_end - tail_start));
        }
        map_lo = mapped_min;
        bias = mapped_min - pe->page_min;
    }

    for (size_t i = 0; i < pe->phnum; i++) {
        const Elf64_Phdr *ph = &pe->phdrs[i];
        if (ph->p_type != PT_LOAD || ph->p_memsz == 0) {
            continue;
        }
        if (map_segment(fd, bias, ph) != 0) {
            int e = errno;
            munmap((void *)map_lo, map_len);
            errno = e;
            return -1;
        }
    }
    (void)ps;

    out->base = bias + pe->page_min;
    out->load_bias = bias;
    out->entry = (pe->ehdr.e_type == ET_DYN)
                     ? bias + (uintptr_t)pe->ehdr.e_entry
                     : (uintptr_t)pe->ehdr.e_entry;
    out->phdr = compute_phdr_addr(pe, bias);
    out->phnum = pe->phnum;
    out->map_lo = map_lo;
    out->map_len = map_len;
    out->e_type = pe->ehdr.e_type;
    out->interp_path = pe->interp; /* steal */
    pe->interp = NULL;
    return 0;
}

int arch_manual_map_fd(int fd, const char *host_path_desc, MappedImage *out) {
    (void)host_path_desc;
    if (fd < 0 || !out) {
        return record_errno(EINVAL);
    }
    struct arch_elf_parsed pe;
    if (parse_elf_fd(fd, &pe) != 0) {
        return record_errno(errno);
    }
    int rc = map_from_parsed(fd, &pe, 0, out);
    int e = errno;
    free_parsed(&pe);
    if (rc != 0) {
        return record_errno(e ? e : EIO);
    }
    return 0;
}

int arch_manual_map_host_path(const char *host_path, MappedImage *out) {
    if (!host_path || !*host_path || !out) {
        return record_errno(EINVAL);
    }
    int fd = open(host_path, O_RDONLY | O_CLOEXEC);
    if (fd < 0) {
        return record_errno(errno);
    }
    int rc = arch_manual_map_fd(fd, host_path, out);
    int e = errno;
    close(fd); /* file mappings keep the inode alive after close */
    if (rc != 0) {
        errno = e;
    }
    return rc;
}

int arch_manual_map_main(const char *host_path, MappedImage *out) {
    return arch_manual_map_host_path(host_path, out);
}

int arch_manual_map_interp(const char *host_path, MappedImage *out) {
    if (!out) {
        return record_errno(EINVAL);
    }
    memset(out, 0, sizeof(*out));
    if (!host_path || !*host_path) {
        return record_errno(EINVAL);
    }
    int fd = open(host_path, O_RDONLY | O_CLOEXEC);
    if (fd < 0) {
        return record_errno(errno);
    }
    struct arch_elf_parsed pe;
    int rc = parse_elf_fd(fd, &pe);
    int e = errno;
    if (rc == 0 && pe.interp != NULL) {
        free_parsed(&pe);
        close(fd);
        return record_errno(ENOTSUP); /* interpreter-of-interpreter: no */
    }
    if (rc == 0) {
        rc = map_from_parsed(fd, &pe, 0, out);
        e = errno;
    }
    free_parsed(&pe);
    close(fd);
    if (rc != 0) {
        return record_errno(e ? e : EIO);
    }
    return 0;
}

/* map_main with an ET_DYN reservation hint (0 = auto). Internal: the
 * public arch_manual_map_main() always hints 0 (kernel-chosen free
 * space); arch_manual_exec_mapped() forwards params->main_base_hint. */
static int mm_map_main_hint(const char *host_path, uintptr_t hint,
                            MappedImage *out) {
    if (!host_path || !*host_path || !out) {
        return record_errno(EINVAL);
    }
    int fd = open(host_path, O_RDONLY | O_CLOEXEC);
    if (fd < 0) {
        return record_errno(errno);
    }
    struct arch_elf_parsed pe;
    int rc = parse_elf_fd(fd, &pe);
    int e = errno;
    if (rc == 0) {
        rc = map_from_parsed(fd, &pe, hint, out);
        e = errno;
    }
    free_parsed(&pe);
    close(fd);
    if (rc != 0) {
        return record_errno(e ? e : EIO);
    }
    return 0;
}

void arch_manual_unmap_image(MappedImage *img) {
    if (!img) {
        return;
    }
    if (img->map_lo != 0 && img->map_len != 0) {
        munmap((void *)img->map_lo, img->map_len);
    }
    free(img->interp_path);
    memset(img, 0, sizeof(*img));
}

void arch_manual_capture_host_auxv(unsigned long *hwcap_out,
                                   unsigned long *hwcap2_out) {
    if (hwcap_out) {
        *hwcap_out = getauxval(AT_HWCAP);
    }
    if (hwcap2_out) {
        *hwcap2_out = getauxval(AT_HWCAP2);
    }
}

/* ------------------------------------------------------------------ */
/* Guest stack construction (parent context)                          */
/* ------------------------------------------------------------------ */

/* 16 random bytes for AT_RANDOM. getrandom() needs API 28+ on bionic
 * (guarded; declared by <sys/random.h> only with _GNU_SOURCE there, so
 * use the raw syscall number when available), then /dev/urandom, then a
 * documented weak mix (clock + pid + ASLR addresses). Parent only. */
static int fill_random16(unsigned char out[16]) {
#if defined(SYS_getrandom)
    size_t done = 0;
    while (done < 16) {
        ssize_t r = syscall(SYS_getrandom, out + done, 16 - done, 0u);
        if (r < 0) {
            if (errno == EINTR) {
                continue;
            }
            break;
        }
        done += (size_t)r;
    }
    if (done == 16) {
        return 0;
    }
#endif
    int fd = open("/dev/urandom", O_RDONLY | O_CLOEXEC);
    if (fd >= 0) {
        size_t done = 0;
        while (done < 16) {
            ssize_t r = read(fd, out + done, 16 - done);
            if (r < 0) {
                if (errno == EINTR) {
                    continue;
                }
                break;
            }
            if (r == 0) {
                break;
            }
            done += (size_t)r;
        }
        close(fd);
        if (done == 16) {
            return 0;
        }
    }
    /* Weak fallback (getrandom unavailable in this kernel/bionic pair):
     * still unique per launch on any ASLR kernel. */
    struct timespec ts;
    clock_gettime(CLOCK_MONOTONIC, &ts);
    uint64_t x = (uint64_t)ts.tv_sec * 1000000007ULL ^
                 (uint64_t)ts.tv_nsec ^
                 ((uint64_t)(uint32_t)getpid() << 32) ^
                 (uint64_t)(uintptr_t)&x;
    for (int i = 0; i < 16; i++) {
        x ^= x << 13;
        x ^= x >> 7;
        x ^= x << 17;
        out[i] = (unsigned char)(x & 0xffu);
    }
    return 0;
}

int arch_manual_build_stack(const ArchManualStackRequest *req,
                            ArchManualStack *out) {
    if (!req || !out || !req->main_img || req->argc == 0 || !req->argv) {
        return record_errno(EINVAL);
    }
    memset(out, 0, sizeof(*out));
    size_t ps = page_size();
    uintptr_t mask = (uintptr_t)(ps - 1);

    size_t usable = req->stack_size ? req->stack_size : (8u * 1024u * 1024u);
    usable = (usable + ps - 1) & ~(ps - 1);
    size_t total = usable + ps; /* + 1 guard page at the low end */

    /* Reserve PROT_NONE, then make everything above the guard page RW.
     * Stack growth into the guard page faults with SIGSEGV, like a real
     * stack overflow, instead of corrupting whatever sits below. */
    void *reserve = mmap(NULL, total, PROT_NONE,
                         MAP_PRIVATE | MAP_ANONYMOUS | MAP_NORESERVE, -1, 0);
    if (reserve == MAP_FAILED) {
        return record_errno(errno);
    }
    uintptr_t base = (uintptr_t)reserve;
    uintptr_t usable_base = base + ps;
    void *stk = mmap((void *)usable_base, usable, PROT_READ | PROT_WRITE,
                     MAP_PRIVATE | MAP_ANONYMOUS | MAP_FIXED, -1, 0);
    if (stk == MAP_FAILED) {
        int e = errno;
        munmap(reserve, total);
        return record_errno(e);
    }

    /* Pointer arrays (parent heap; the strings are copied into the stack). */
    const MappedImage *main_img = req->main_img;
    const MappedImage *interp_img = req->interp_img;
    const char *execfn = req->execfn ? req->execfn : req->argv[0];

    uintptr_t *argv_ptrs = (uintptr_t *)calloc(req->argc, sizeof(uintptr_t));
    uintptr_t *env_ptrs = req->envc
                              ? (uintptr_t *)calloc(req->envc, sizeof(uintptr_t))
                              : NULL;
    if (!argv_ptrs || (req->envc && !env_ptrs)) {
        int e = ENOMEM;
        free(argv_ptrs);
        free(env_ptrs);
        munmap(reserve, total);
        return record_errno(e);
    }

    uintptr_t cur = base + total; /* stack grows down from here */
    uintptr_t low_water = usable_base;

#define PUSH_STRING(dst_slot, s)                                            \
    do {                                                                    \
        const char *_s = (s);                                               \
        size_t _n = strlen(_s) + 1;                                         \
        if (_n > (size_t)(cur - low_water)) {                               \
            goto enospc;                                                    \
        }                                                                   \
        cur -= _n;                                                          \
        memcpy((void *)cur, _s, _n);                                        \
        *(dst_slot) = cur;                                                  \
    } while (0)

    unsigned char random16[16];
    fill_random16(random16);

    /* Strings first (from the top down): random, platform, execfn,
     * env strings, argv strings. Order is irrelevant to the ABI. */
    if (16 > (size_t)(cur - low_water)) {
        goto enospc;
    }
    cur -= 16;
    memcpy((void *)cur, random16, 16);
    uintptr_t random_ptr = cur;

    uintptr_t platform_ptr = 0;
    PUSH_STRING(&platform_ptr, "aarch64");

    uintptr_t execfn_ptr = 0;
    PUSH_STRING(&execfn_ptr, execfn);

    for (size_t i = req->envc; i-- > 0;) {
        const char *env_str = req->envp[i] ? req->envp[i] : "";
        PUSH_STRING(&env_ptrs[i], env_str);
    }
    for (size_t i = req->argc; i-- > 0;) {
        PUSH_STRING(&argv_ptrs[i], req->argv[i] ? req->argv[i] : "");
    }

    /* Auxv (kernel order, AT_NULL terminated). AT_PHDR/AT_PHNUM describe
     * the MAIN program; AT_ENTRY is the main entry; AT_BASE is the
     * interpreter's load base (present iff an interpreter was mapped) --
     * exactly what binfmt_elf hands a dynamic ld.so, and what its
     * _dl_start needs to locate the main program. AT_PHENT is the
     * system's phdr size. AT_NOTELF (10) is pushed with value 0 before
     * the AT_NULL terminator for loaders that key off its presence;
     * glibc/musl ignore unknown aux types. */
    struct aux_pair {
        unsigned long type;
        unsigned long val;
    } aux[24];
    size_t naux = 0;
#define AUX(t, v)                                                           \
    do {                                                                    \
        aux[naux].type = (unsigned long)(t);                                \
        aux[naux].val = (unsigned long)(uintptr_t)(v);                      \
        naux++;                                                             \
    } while (0)
    AUX(AT_PHDR, main_img->phdr);
    AUX(AT_PHENT, sizeof(Elf64_Phdr));
    AUX(AT_PHNUM, main_img->phnum);
    AUX(AT_PAGESZ, ps);
    AUX(AT_ENTRY, main_img->entry);
    AUX(AT_FLAGS, 0);
    /* AT_BASE: interp bias, or 0 when there is no interp (ld.so
     * invoked directly / static main). Matches the device-proven
     * SteamDroid glibc_launcher auxv recipe. */
    AUX(AT_BASE, interp_img ? interp_img->base : 0);
    AUX(AT_EXECFN, execfn_ptr);
    AUX(AT_PLATFORM, platform_ptr);
    AUX(AT_UID, req->uid);
    AUX(AT_EUID, req->euid);
    AUX(AT_GID, req->gid);
    AUX(AT_EGID, req->egid);
    AUX(AT_SECURE, 0);
    AUX(AT_HWCAP, req->hwcap);
    AUX(AT_HWCAP2, req->hwcap2);
    AUX(AT_CLKTCK, 100);
    AUX(AT_RANDOM, random_ptr);
    /* Forward the host vDSO (kernel stays mapped in-process); guest
     * glibc uses it for clock_gettime/getrandom fast paths. Same
     * choice as the parked SteamDroid glibc_launcher. */
    if (getauxval(AT_SYSINFO_EHDR) != 0) {
        AUX(AT_SYSINFO_EHDR, getauxval(AT_SYSINFO_EHDR));
    }
    AUX(AT_NOTELF, 0);
    AUX(AT_NULL, 0);
#undef AUX

    size_t nwords = 1 + (req->argc + 1) + (req->envc + 1) + 2 * naux;
    uintptr_t need = (uintptr_t)nwords * sizeof(uintptr_t);
    if (need > cur - low_water) {
        goto enospc;
    }
    uintptr_t sp = (cur - need) & ~(uintptr_t)0xf; /* 16-byte aligned */
    if (sp < low_water) {
        goto enospc;
    }

    uintptr_t *w = (uintptr_t *)sp;
    size_t k = 0;
    w[k++] = (uintptr_t)req->argc;
    for (size_t i = 0; i < req->argc; i++) {
        w[k++] = argv_ptrs[i];
    }
    w[k++] = 0;
    for (size_t i = 0; i < req->envc; i++) {
        w[k++] = env_ptrs[i];
    }
    w[k++] = 0;
    for (size_t i = 0; i < naux; i++) {
        w[k++] = (uintptr_t)aux[i].type;
        w[k++] = (uintptr_t)aux[i].val;
    }
    (void)mask;

    free(argv_ptrs);
    free(env_ptrs);

    out->map_base = base;
    out->map_len = total;
    out->usable_base = usable_base;
    out->stack_top = base + total;
    out->sp = sp;
    return 0;

enospc : {
        int e = ENOMEM;
        free(argv_ptrs);
        free(env_ptrs);
        munmap(reserve, total);
        return record_errno(e);
    }
#undef PUSH_STRING
}

void arch_manual_destroy_stack(ArchManualStack *st) {
    if (!st) {
        return;
    }
    if (st->map_base != 0 && st->map_len != 0) {
        munmap((void *)st->map_base, st->map_len);
    }
    memset(st, 0, sizeof(*st));
}

/* ------------------------------------------------------------------ */
/* Jump (child, last action)                                          */
/* ------------------------------------------------------------------ */

#if defined(__aarch64__) && defined(__linux__)
/* Naked trampoline: AAPCS args arrive in x0=sp, x1=entry. Park entry in
 * x16, set sp, zero every other general register, branch. (Listing all
 * registers as clobbers in a normal asm statement exceeds the allocator.) */
__attribute__((naked)) static void arch_manual_do_jump(uintptr_t sp,
                                                      uintptr_t entry) {
    asm volatile(
        "mov x16, x1\n\t"
        "mov sp, x0\n\t"
        "mov x30, xzr\n\t"
        "mov x0, xzr\n\t"
        "mov x1, xzr\n\t"
        "mov x2, xzr\n\t"
        "mov x3, xzr\n\t"
        "mov x4, xzr\n\t"
        "mov x5, xzr\n\t"
        "mov x6, xzr\n\t"
        "mov x7, xzr\n\t"
        "mov x8, xzr\n\t"
        "mov x9, xzr\n\t"
        "mov x10, xzr\n\t"
        "mov x11, xzr\n\t"
        "mov x12, xzr\n\t"
        "mov x13, xzr\n\t"
        "mov x14, xzr\n\t"
        "mov x15, xzr\n\t"
        "mov x17, xzr\n\t"
        "mov x18, xzr\n\t"
        "mov x19, xzr\n\t"
        "mov x20, xzr\n\t"
        "mov x21, xzr\n\t"
        "mov x22, xzr\n\t"
        "mov x23, xzr\n\t"
        "mov x24, xzr\n\t"
        "mov x25, xzr\n\t"
        "mov x26, xzr\n\t"
        "mov x27, xzr\n\t"
        "mov x28, xzr\n\t"
        "mov x29, xzr\n\t"
        "br x16\n\t");
}

__attribute__((noreturn)) void arch_manual_launch_mapped(uintptr_t sp,
                                                         uintptr_t entry) {
    arch_manual_do_jump(sp, entry);
    __builtin_unreachable();
}
#else
__attribute__((noreturn)) void arch_manual_launch_mapped(uintptr_t sp,
                                                         uintptr_t entry) {
    (void)sp;
    (void)entry;
    _exit(ENOSYS); /* host builds / non-aarch64: no guest entry exists */
}
#endif

/* ------------------------------------------------------------------ */
/* Env construction (parent side; mirrors loader.c build_env)         */
/* ------------------------------------------------------------------ */

typedef struct {
    char **items;
    size_t len;
    size_t cap;
} mm_strvec_t;

static void mm_strvec_free(mm_strvec_t *v) {
    for (size_t i = 0; i < v->len; i++) {
        free(v->items[i]);
    }
    free(v->items);
    memset(v, 0, sizeof(*v));
}

static int mm_strvec_push_owned(mm_strvec_t *v, char *s) {
    if (v->len + 1 >= v->cap) {
        size_t nc = v->cap ? v->cap * 2 : 16;
        char **p = (char **)realloc(v->items, nc * sizeof(*p));
        if (!p) {
            return -1;
        }
        v->items = p;
        v->cap = nc;
    }
    v->items[v->len++] = s;
    v->items[v->len] = NULL;
    return 0;
}

static int mm_env_index(const mm_strvec_t *v, const char *key, size_t klen) {
    for (size_t i = 0; i < v->len; i++) {
        if (strncmp(v->items[i], key, klen) == 0 && v->items[i][klen] == '=') {
            return (int)i;
        }
    }
    return -1;
}

static const char *mm_env_value(const mm_strvec_t *v, const char *key) {
    int i = mm_env_index(v, key, strlen(key));
    return i >= 0 ? v->items[i] + strlen(key) + 1 : NULL;
}

static int mm_env_set_n(mm_strvec_t *v, const char *key, size_t klen,
                        const char *val, size_t vlen) {
    char *s = (char *)malloc(klen + 1 + vlen + 1);
    if (!s) {
        return -1;
    }
    memcpy(s, key, klen);
    s[klen] = '=';
    memcpy(s + klen + 1, val, vlen);
    s[klen + 1 + vlen] = '\0';
    int at = mm_env_index(v, key, klen);
    if (at >= 0) {
        free(v->items[at]);
        v->items[at] = s;
        return 0;
    }
    if (mm_strvec_push_owned(v, s) != 0) {
        free(s);
        return -1;
    }
    return 0;
}

static int mm_env_set(mm_strvec_t *v, const char *key, const char *val) {
    return mm_env_set_n(v, key, strlen(key), val, strlen(val));
}

static int mm_env_set_pair(mm_strvec_t *v, const char *pair) {
    const char *eq = strchr(pair, '=');
    if (eq) {
        return mm_env_set_n(v, pair, (size_t)(eq - pair), eq + 1,
                            strlen(eq + 1));
    }
    return mm_env_set(v, pair, "");
}

static int mm_env_has(const mm_strvec_t *v, const char *key) {
    return mm_env_index(v, key, strlen(key)) >= 0;
}

/* Same policy as loader.c build_env(), plus ARCHBOX_IDS from the fake-id
 * params (authoritative, like ARCHBOX_ROOT). PATH/LD_LIBRARY_PATH/HOME
 * defaults stay host-prefixed on purpose: the guest ld.so opens
 * LD_LIBRARY_PATH entries with plain open() before any shim constructor
 * runs, so those must be real host paths; see README risks. */
static int mm_build_env(mm_strvec_t *out, const char *root_norm,
                        const char *const *pairs, size_t n_pairs,
                        const char *ids_value) {
    static const char *const inherit[] = {
        "LANG", "LC_ALL", "TZ", "TERM", "ARCHBOX_TRAP_LOG_FD", NULL,
    };
    for (size_t i = 0; inherit[i]; i++) {
        const char *val = getenv(inherit[i]);
        if (val && mm_env_set(out, inherit[i], val) != 0) {
            return -1;
        }
    }
    for (size_t i = 0; i < n_pairs; i++) {
        if (pairs[i] && mm_env_set_pair(out, pairs[i]) != 0) {
            return -1;
        }
    }
    if (mm_env_set(out, "ARCHBOX_ROOT", root_norm) != 0) {
        return -1;
    }
    if (mm_env_set(out, "ARCHBOX_IDS", ids_value) != 0) {
        return -1;
    }
    if (!mm_env_has(out, "PATH")) {
        size_t need = strlen(root_norm) * 2 + 32;
        char *def = (char *)malloc(need);
        if (!def) return -1;
        snprintf(def, need, "%s/usr/bin:%s/bin:/usr/bin:/bin",
                 root_norm, root_norm);
        int rc = mm_env_set(out, "PATH", def);
        free(def);
        if (rc != 0) return -1;
    }
    if (!mm_env_has(out, "LD_LIBRARY_PATH")) {
        size_t need = strlen(root_norm) * 2 + 24;
        char *def = (char *)malloc(need);
        if (!def) return -1;
        snprintf(def, need, "%s/usr/lib:%s/lib", root_norm, root_norm);
        int rc = mm_env_set(out, "LD_LIBRARY_PATH", def);
        free(def);
        if (rc != 0) return -1;
    }
    if (!mm_env_has(out, "HOME")) {
        char *def = join_root(root_norm, "/root");
        if (!def) return -1;
        int rc = mm_env_set(out, "HOME", def);
        free(def);
        if (rc != 0) return -1;
    }
    return 0;
}

static int mm_parse_trap_log_fd(const mm_strvec_t *env) {
    /* Default DISABLED (-1): trap logging must never default to the
     * guest's stderr (PTY terminal would be flooded). The debug probe
     * opts in explicitly via ARCHBOX_TRAP_LOG_FD=2. */
    const char *v = mm_env_value(env, "ARCHBOX_TRAP_LOG_FD");
    if (!v || !*v) {
        return -1;
    }
    char *end = NULL;
    long n = strtol(v, &end, 10);
    if (end == v || *end != '\0' || n < 0 || n > INT_MAX) {
        return -1;
    }
    return (int)n;
}

/* ------------------------------------------------------------------ */
/* Child-side helpers (post-fork: single-threaded, pre-jump only)     */
/* ------------------------------------------------------------------ */

/* Close every inherited fd >= 3 except keep_a/keep_b (the error pipe
 * write end and, when it is a real fd >= 3, the trap log fd). There is
 * no execve CLOEXEC sweep on this path, so without this the guest would
 * inherit the app's sockets/files. close_range (Linux 5.9+) is one
 * syscall per gap; the fallback loop caps the scan at 64k fds. */
static void child_close_inherited(int keep_a, int keep_b) {
    int keeps[2];
    size_t nk = 0;
    if (keep_a >= 3) keeps[nk++] = keep_a;
    if (keep_b >= 3 && keep_b != keep_a) keeps[nk++] = keep_b;
    if (nk == 2 && keeps[0] > keeps[1]) {
        int t = keeps[0];
        keeps[0] = keeps[1];
        keeps[1] = t;
    }
#if defined(__NR_close_range)
    unsigned int lo = 3;
    for (size_t i = 0; i < nk; i++) {
        unsigned int k = (unsigned int)keeps[i];
        if (k > lo) {
            (void)syscall(__NR_close_range, lo, k - 1, 0u);
        }
        lo = k + 1;
    }
    (void)syscall(__NR_close_range, lo, ~0u, 0u);
#else
    long maxfd = sysconf(_SC_OPEN_MAX);
    if (maxfd <= 3 || maxfd > 65536) {
        maxfd = 65536;
    }
    for (int fd = 3; fd < maxfd; fd++) {
        int is_keep = 0;
        for (size_t i = 0; i < nk; i++) {
            if (fd == keeps[i]) is_keep = 1;
        }
        if (!is_keep) {
            close(fd);
        }
    }
#endif
}

/* Approximate execve's caught-signal reset: every disposition except
 * SIGSYS (ours, from arch_trap_install) goes back to SIG_DFL, the mask
 * is emptied and any inherited alarm timer is cancelled. Runs in the
 * child after trap install, before the jump; sigaction in a
 * single-threaded post-fork child is the same risk class loader.c
 * already accepts for arch_trap_install(). */
static void child_reset_dispositions(void) {
    struct sigaction sa;
    memset(&sa, 0, sizeof(sa));
    sa.sa_handler = SIG_DFL;
    sigemptyset(&sa.sa_mask);
    for (int s = 1; s <= 64; s++) {
        /* Skip SIGSYS (ours) and the signals ART's libsigchain manages
         * (SIGILL/SIGTRAP/SIGABRT/SIGBUS/SIGFPE/SIGSEGV): on-device
         * 2026-12-30, sigaction(SIGSEGV, SIG_DFL) in the forked child
         * crashed inside libsigchain. The guest overwrites any handler
         * it cares about via its own rt_sigaction syscalls anyway. */
        if (s == SIGSYS || s == SIGKILL || s == SIGSTOP ||
            s == SIGILL || s == SIGTRAP || s == SIGABRT ||
            s == SIGBUS || s == SIGFPE || s == SIGSEGV) {
            continue;
        }
        (void)sigaction(s, &sa, NULL);
    }
    sigset_t set;
    sigemptyset(&set);
    (void)sigprocmask(SIG_SETMASK, &set, NULL);
    (void)alarm(0);
}

/* ------------------------------------------------------------------ */
/* DEBUG forensic crash handler (2026-12-30): the guest dies with      */
/* SIGSEGV silently (no tombstone reaches logcat for the forked       */
/* child), so install a minimal kernel-level handler pre-jump that    */
/* dumps pc/sp/lr/fault-addr/regs/tpidr to fd 2 via raw svc writes    */
/* and exits 141. Raw rt_sigaction bypasses libsigchain's sigaction   */
/* wrapper (which crashed in the child on 2026-12-30). The handler    */
/* must not call libc: after the jump x18 is zeroed and TPIDR_EL0 may */
/* be guest-owned, so bionic calls (SCS/stack-protector/errno TLS)     */
/* are unsafe. Volatile stores stop the compiler turning the byte     */
/* loops into memcpy calls. Remove once the guest starts.             */
/* ------------------------------------------------------------------ */
struct mm_kernel_sigaction {
    void *handler;
    unsigned long flags;
    void *restorer;
    unsigned long mask; /* kernel sigset_t for 64 signals: 8 bytes */
};

static long mm_raw_syscall3(long nr, long a0, long a1, long a2) {
    register long x8 asm("x8") = nr;
    register long x0 asm("x0") = a0;
    register long x1 asm("x1") = a1;
    register long x2 asm("x2") = a2;
    asm volatile("svc 0"
                 : "+r"(x0)
                 : "r"(x1), "r"(x2), "r"(x8)
                 : "memory", "cc");
    return x0;
}

static size_t mm_puts_raw(char *dst, const char *s) {
    size_t n = 0;
    volatile char *d = (volatile char *)dst;
    while (s[n] != '\0') {
        d[n] = s[n];
        n++;
    }
    return n;
}

static size_t mm_hex16_raw(char *dst, uintptr_t v) {
    static const char hexd[] = "0123456789abcdef";
    volatile char *d = (volatile char *)dst;
    for (int i = 0; i < 16; i++) {
        d[i] = hexd[(v >> (60 - 4 * i)) & 0xf];
    }
    return 16;
}

__attribute__((no_stack_protector))
static void mm_forensic_handler(int sig, siginfo_t *info, void *ctx) {
    char buf[1024];
    size_t n = 0;
    uintptr_t pc = 0, sp = 0, lr = 0, far = 0, tpidr = 0;
    uintptr_t regs[31];
    for (int i = 0; i < 31; i++) regs[i] = 0;
    if (ctx != NULL) {
        ucontext_t *uc = (ucontext_t *)ctx;
        pc = (uintptr_t)uc->uc_mcontext.pc;
        sp = (uintptr_t)uc->uc_mcontext.sp;
        for (int i = 0; i < 31; i++)
            regs[i] = (uintptr_t)uc->uc_mcontext.regs[i];
        lr = regs[30];
    }
    if (info != NULL) {
        far = (uintptr_t)info->si_addr;
    }
    asm volatile("mrs %0, tpidr_el0" : "=r"(tpidr));
    n += mm_puts_raw(buf + n, "FORENSIC sig=");
    n += mm_hex16_raw(buf + n, (uintptr_t)(unsigned int)sig);
    n += mm_puts_raw(buf + n, " pc=");
    n += mm_hex16_raw(buf + n, pc);
    n += mm_puts_raw(buf + n, " sp=");
    n += mm_hex16_raw(buf + n, sp);
    n += mm_puts_raw(buf + n, " lr=");
    n += mm_hex16_raw(buf + n, lr);
    n += mm_puts_raw(buf + n, " far=");
    n += mm_hex16_raw(buf + n, far);
    n += mm_puts_raw(buf + n, " x0=");
    n += mm_hex16_raw(buf + n, regs[0]);
    n += mm_puts_raw(buf + n, " x1=");
    n += mm_hex16_raw(buf + n, regs[1]);
    n += mm_puts_raw(buf + n, " x8=");
    n += mm_hex16_raw(buf + n, regs[8]);
    n += mm_puts_raw(buf + n, " x19=");
    n += mm_hex16_raw(buf + n, regs[19]);
    n += mm_puts_raw(buf + n, " x20=");
    n += mm_hex16_raw(buf + n, regs[20]);
    n += mm_puts_raw(buf + n, " x21=");
    n += mm_hex16_raw(buf + n, regs[21]);
    n += mm_puts_raw(buf + n, " x22=");
    n += mm_hex16_raw(buf + n, regs[22]);
    n += mm_puts_raw(buf + n, " x23=");
    n += mm_hex16_raw(buf + n, regs[23]);
    n += mm_puts_raw(buf + n, " x24=");
    n += mm_hex16_raw(buf + n, regs[24]);
    n += mm_puts_raw(buf + n, " x25=");
    n += mm_hex16_raw(buf + n, regs[25]);
    n += mm_puts_raw(buf + n, " x27=");
    n += mm_hex16_raw(buf + n, regs[27]);
    n += mm_puts_raw(buf + n, " x28=");
    n += mm_hex16_raw(buf + n, regs[28]);
    n += mm_puts_raw(buf + n, " x29=");
    n += mm_hex16_raw(buf + n, regs[29]);
    n += mm_puts_raw(buf + n, " tpidr=");
    n += mm_hex16_raw(buf + n, tpidr);
    n += mm_puts_raw(buf + n, "\nSTACK");
    if (sp != 0) {
        volatile uintptr_t *sw = (volatile uintptr_t *)sp;
        for (int i = 0; i < 12; i++) {
            n += mm_puts_raw(buf + n, " w=");
            n += mm_hex16_raw(buf + n, sw[i]);
        }
    }
    n += mm_puts_raw(buf + n, "\nMAPS_BEGIN\n");
    (void)mm_raw_syscall3(64 /* __NR_write */, 2, (long)(uintptr_t)buf,
                           (long)n);
    {
        char chunk[1024];
        long fd = mm_raw_syscall3(56 /* __NR_openat */, -100,
                                  (long)(uintptr_t)"/proc/self/maps", 0);
        if (fd >= 0) {
            for (;;) {
                long r = mm_raw_syscall3(63 /* __NR_read */, fd,
                                         (long)(uintptr_t)chunk,
                                         (long)sizeof(chunk));
                if (r <= 0) break;
                (void)mm_raw_syscall3(64, 2, (long)(uintptr_t)chunk, r);
            }
            (void)mm_raw_syscall3(57 /* __NR_close */, fd, 0, 0);
        }
    }
    {
        const char *tail = "MAPS_END\n";
        (void)mm_raw_syscall3(64, 2, (long)(uintptr_t)tail, 9);
    }
    (void)mm_raw_syscall3(94 /* __NR_exit_group */, 141, 0, 0);
    __builtin_unreachable();
}

static void mm_install_forensic(void) {
    static const int sigs[] = {SIGSEGV, SIGBUS, SIGILL, SIGABRT, SIGFPE};
    struct mm_kernel_sigaction act;
    memset(&act, 0, sizeof(act));
    act.handler = (void *)mm_forensic_handler;
    act.flags = 0x00000004UL; /* SA_SIGINFO */
    act.restorer = NULL;      /* handler never returns */
    act.mask = 0;
    for (size_t i = 0; i < sizeof(sigs) / sizeof(sigs[0]); i++) {
        /* aarch64 __NR_rt_sigaction = 134; sigsetsize = 8 bytes. */
        (void)syscall(134, sigs[i], &act, NULL, 8);
    }
}

static void child_report_and_exit(int errpipe_w, int e) {
    int v = e ? e : EIO;
    ssize_t w = write(errpipe_w, &v, sizeof(v));
    (void)w;
    _exit(127);
}

/* ------------------------------------------------------------------ */
/* execve re-entry: relaunch a guest target in this same process.     */
/* Called from the trap handler (SIGSYS context, wrapper-restored     */
/* bionic TLS, single-threaded fork child). Never returns on         */
/* success: maps fresh images (old image leaks, process is done with  */
/* it) and jumps to the guest ld.so entry in ld.so-direct mode        */
/* (SteamDroid glibc_launcher style: ld.so as main program, target    */
/* as its argument). A kernel execve cannot be used: it would reset   */
/* the SIGSYS handler and the new ld.so would die on syscall 99.      */
/* ------------------------------------------------------------------ */
int arch_manual_reexec_guest(const char *host_target,
                             char *const *guest_argv,
                             char *const *guest_envp, const char *rootfs,
                             int keep_fd, unsigned int fake_euid,
                             unsigned int fake_egid) {
    if (!host_target || !*host_target || !rootfs || !*rootfs) {
        return -EINVAL;
    }
    /* host_target usually aliases the trap handler's g_pt_scratch,
     * which our own trapped syscalls below (access/open during
     * mapping) would overwrite before the stack is built (2026-12-31:
     * argv[3] came out as the ld.so path -> "loader cannot load
     * itself"). Copy it aside first; handler is single-threaded. */
    {
        static char target_copy[1024];
        size_t tl = strlen(host_target);
        if (tl >= sizeof(target_copy)) return -ENAMETOOLONG;
        memcpy(target_copy, host_target, tl + 1);
        host_target = target_copy;
    }
    /* Shebang scripts: re-exec through the interpreter parsed from the
     * first line ("#!/bin/bash" or "#!/usr/bin/env bash"), kernel-style:
     * argv = [interp, (optional arg), script, original argv[1..]]. */
    static int shebang_depth;
    if (shebang_depth < 4) {
        int sfd = open(host_target, O_RDONLY | O_CLOEXEC);
        if (sfd >= 0) {
            char head[256];
            ssize_t hn = read(sfd, head, sizeof(head) - 1);
            close(sfd);
            if (hn >= 2 && head[0] == '#' && head[1] == '!') {
                size_t e = 2;
                while (e < (size_t)hn && head[e] != '\n' && head[e] != '\r') e++;
                head[e] = '\0';
                char *p = head + 2;
                while (*p == ' ' || *p == '\t') p++;
                char interp[200];
                size_t il = 0;
                while (*p && *p != ' ' && *p != '\t' && il + 1 < sizeof(interp)) interp[il++] = *p++;
                interp[il] = '\0';
                if (il > 0) {
                    char optarg[120];
                    while (*p == ' ' || *p == '\t') p++;
                    size_t ol = 0;
                    while (*p && *p != ' ' && *p != '\t' && ol + 1 < sizeof(optarg)) optarg[ol++] = *p++;
                    optarg[ol] = '\0';
                    /* Guest path of the script: argv[0] when absolute, else
                     * host path with the rootfs prefix stripped. */
                    char script_guest[1024];
                    if (guest_argv && guest_argv[0] && guest_argv[0][0] == '/') {
                        snprintf(script_guest, sizeof(script_guest), "%s", guest_argv[0]);
                    } else {
                        size_t rl = strlen(rootfs);
                        while (rl > 1 && rootfs[rl - 1] == '/') rl--;
                        if (strncmp(host_target, rootfs, rl) == 0 && host_target[rl] == '/') {
                            snprintf(script_guest, sizeof(script_guest), "%s", host_target + rl);
                        } else {
                            snprintf(script_guest, sizeof(script_guest), "%s", host_target);
                        }
                    }
                    size_t g_argc = 0;
                    if (guest_argv) while (g_argc < 256 && guest_argv[g_argc]) g_argc++;
                    char **nargv = (char **)malloc(sizeof(char *) * (g_argc + 4));
                    if (nargv) {
                        size_t k = 0;
                        nargv[k++] = interp;
                        if (ol > 0) nargv[k++] = optarg;
                        nargv[k++] = script_guest;
                        for (size_t i = 1; i < g_argc; i++) nargv[k++] = guest_argv[i];
                        nargv[k] = NULL;
                        char host_interp[1024];
                        snprintf(host_interp, sizeof(host_interp), "%s%s",
                                 rootfs, interp[0] == '/' ? interp : interp);
                        shebang_depth++;
                        int r = arch_manual_reexec_guest(host_interp, nargv, guest_envp,
                                                         rootfs, keep_fd, fake_euid, fake_egid);
                        shebang_depth--;
                        return r;
                    }
                }
            }
        }
    }
    size_t gargc = 0;
    if (guest_argv) {
        while (gargc < 256 && guest_argv[gargc]) gargc++;
        if (gargc == 256 && guest_argv[gargc]) return -E2BIG;
    }
    size_t genvc = 0;
    if (guest_envp) {
        while (genvc < 512 && guest_envp[genvc]) genvc++;
        if (genvc == 512 && guest_envp[genvc]) return -E2BIG;
    }
    for (size_t i = 0; i < gargc; i++) {
        if (strlen(guest_argv[i]) > 8192) return -E2BIG;
    }
    for (size_t i = 0; i < genvc; i++) {
        if (strlen(guest_envp[i]) > 8192) return -E2BIG;
    }

    if (keep_fd >= 0) {
        char msg[1200];
        int m = snprintf(msg, sizeof(msg),
                         "archbox-reexec target=%s argc=%zu envc=%zu\n",
                         host_target, gargc, genvc);
        if (m > 0) {
            ssize_t w = write(keep_fd, msg,
                              (size_t)m < sizeof(msg) ? (size_t)m
                                                     : sizeof(msg) - 1);
            (void)w;
        }
    }
    MappedImage target;
    memset(&target, 0, sizeof(target));
    if (arch_manual_map_main(host_target, &target) != 0) {
        int e = errno;
        return -(e ? e : EIO);
    }
    const int has_interp = target.interp_path != NULL;

    char hostlibs[1024];
    int hl = snprintf(hostlibs, sizeof(hostlibs), "%s/usr/lib:%s/lib",
                      rootfs, rootfs);
    if (hl < 0 || (size_t)hl >= sizeof(hostlibs)) return -ENAMETOOLONG;

    /* New envp: guest entries, LD_LIBRARY_PATH forced to host libs. */
    char **nenvp = (char **)malloc(sizeof(char *) * (genvc + 2));
    if (!nenvp) return -ENOMEM;
    size_t nenvc = 0;
    int ld_done = 0;
    for (size_t i = 0; i < genvc; i++) {
        const char *kv = guest_envp[i];
        if (strncmp(kv, "LD_LIBRARY_PATH=", 16) == 0 && !ld_done) {
            const char *orig = kv + 16;
            size_t need = strlen(hostlibs) + 1 + strlen(orig) + 17;
            char *nv = (char *)malloc(need);
            if (!nv) return -ENOMEM;
            snprintf(nv, need, "LD_LIBRARY_PATH=%s:%s", hostlibs, orig);
            nenvp[nenvc++] = nv;
            ld_done = 1;
        } else {
            nenvp[nenvc++] = (char *)kv;
        }
    }
    if (!ld_done) {
        size_t need = strlen(hostlibs) + 17;
        char *nv = (char *)malloc(need);
        if (!nv) return -ENOMEM;
        snprintf(nv, need, "LD_LIBRARY_PATH=%s", hostlibs);
        nenvp[nenvc++] = nv;
    }
    nenvp[nenvc] = NULL;

    char ldso_host[1024];
    char **nargv = NULL;
    size_t nargc = 0;
    MappedImage ldso;
    memset(&ldso, 0, sizeof(ldso));
    const MappedImage *main_img;
    uintptr_t entry;

    if (has_interp) {
        static const char *const kLdsoSuffixes[] = {
            "/lib/ld-linux-aarch64.so.1",
            "/usr/lib/ld-linux-aarch64.so.1",
            "/lib64/ld-linux-aarch64.so.1",
        };
        int found = 0;
        for (size_t i = 0; i < 3 && !found; i++) {
            int n = snprintf(ldso_host, sizeof(ldso_host), "%s%s", rootfs,
                             kLdsoSuffixes[i]);
            if (n < 0 || (size_t)n >= sizeof(ldso_host)) continue;
            if (access(ldso_host, R_OK) == 0) found = 1;
        }
        if (!found) return -ENOENT;
        if (arch_manual_map_interp(ldso_host, &ldso) != 0) {
            int e = errno;
            return -(e ? e : EIO);
        }
        nargc = 4 + (gargc > 1 ? gargc - 1 : 0);
        nargv = (char **)malloc(sizeof(char *) * (nargc + 1));
        if (!nargv) return -ENOMEM;
        nargv[0] = ldso_host;
        nargv[1] = (char *)"--library-path";
        nargv[2] = hostlibs;
        nargv[3] = (char *)host_target;
        for (size_t i = 1; i < gargc; i++) nargv[3 + i] = guest_argv[i];
        nargv[nargc] = NULL;
        main_img = &ldso;
        entry = ldso.entry;
    } else {
        /* Static target: jump to its own entry (binfmt-style). */
        if (!guest_argv || gargc == 0) {
            nargv = (char **)malloc(sizeof(char *) * 2);
            if (!nargv) return -ENOMEM;
            nargv[0] = (char *)host_target;
            nargv[1] = NULL;
            nargc = 1;
        } else {
            nargv = (char **)malloc(sizeof(char *) * (gargc + 1));
            if (!nargv) return -ENOMEM;
            for (size_t i = 0; i < gargc; i++) nargv[i] = guest_argv[i];
            nargv[gargc] = NULL;
            nargc = gargc;
        }
        main_img = &target;
        entry = target.entry;
    }

    unsigned long hwcap = 0, hwcap2 = 0;
    arch_manual_capture_host_auxv(&hwcap, &hwcap2);
    ArchManualStackRequest req;
    memset(&req, 0, sizeof(req));
    req.argv = nargv;
    req.argc = nargc;
    req.envp = nenvp;
    req.envc = nenvc;
    req.main_img = main_img;
    req.interp_img = NULL; /* ld.so-direct (or static): AT_BASE absent */
    req.uid = fake_euid;
    req.euid = fake_euid;
    req.gid = fake_egid;
    req.egid = fake_egid;
    req.hwcap = hwcap;
    req.hwcap2 = hwcap2;
    ArchManualStack stack;
    memset(&stack, 0, sizeof(stack));
    if (arch_manual_build_stack(&req, &stack) != 0) {
        int e = errno;
        return -(e ? e : EIO);
    }

    /* exec semantics: drop CLOEXEC fds (keep stdio + trap log). */
    for (int fd = 3; fd < 1024; fd++) {
        if (fd == keep_fd) continue;
        int fl = fcntl(fd, F_GETFD);
        if (fl >= 0 && (fl & FD_CLOEXEC)) close(fd);
    }

    /* SIGSYS unblock before the jump is done by the trap handler
     * (handle_execve, via the sigmask-scratch sentinel): a libc
     * syscall() here would trap back into handle_rt_sigprocmask,
     * which strips SIGSYS from the set -> no-op. */

    if (keep_fd >= 0) {
        char msg[200];
        int m = snprintf(msg, sizeof(msg),
                         "archbox-reexec jump entry=0x%" PRIxPTR
                         " sp=0x%" PRIxPTR " interp=%d\n",
                         entry, stack.sp, has_interp);
        {
            uintptr_t *w = (uintptr_t *)stack.sp;
            char dump[1600];
            int d = snprintf(dump, sizeof(dump), "archbox-reexec stack argc=%" PRIuPTR,
                             (uintptr_t)w[0]);
            size_t dn = d > 0 ? (size_t)d : 0;
            if (dn < sizeof(dump)) {
                size_t lim = w[0] < 6 ? (size_t)w[0] : 6;
                for (size_t i = 0; i < lim && dn < sizeof(dump) - 2; i++) {
                    const char *s = (const char *)w[1 + i];
                    int n2 = snprintf(dump + dn, sizeof(dump) - dn, " [%zu]=%s", i, s ? s : "(null)");
                    if (n2 > 0) dn += (size_t)n2 < sizeof(dump) - dn ? (size_t)n2 : sizeof(dump) - dn;
                }
                int n3 = snprintf(dump + dn, sizeof(dump) - dn, "\n");
                if (n3 > 0) dn += 1;
                ssize_t w2 = write(keep_fd, dump, dn);
                (void)w2;
            }
        }
        if (m > 0) {
            ssize_t w = write(keep_fd, msg,
                              (size_t)m < sizeof(msg) ? (size_t)m
                                                     : sizeof(msg) - 1);
            (void)w;
        }
    }
    arch_manual_launch_mapped(stack.sp, entry);
    return -ENOSYS; /* unreachable */
}

/* ------------------------------------------------------------------ */
/* Full launch                                                        */
/* ------------------------------------------------------------------ */

pid_t arch_manual_exec_mapped(const ArchManualParams *p) {
    g_manual_last_error = 0;
    if (!p || !p->rootfs_path || !*p->rootfs_path || !p->guest_program ||
        !*p->guest_program || (p->nargs > 0 && !p->args) ||
        (p->nenv > 0 && !p->env_pairs)) {
        return (pid_t)record_errno(EINVAL);
    }

    /* Fake ids: euid/egid default to uid/gid; negative uid/gid -> 0. */
    int32_t ruid = p->fake_uid < 0 ? 0 : p->fake_uid;
    int32_t euid = p->fake_euid < 0 ? ruid : p->fake_euid;
    int32_t rgid = p->fake_gid < 0 ? 0 : p->fake_gid;
    int32_t egid = p->fake_egid < 0 ? rgid : p->fake_egid;
    char ids_value[96];
    snprintf(ids_value, sizeof(ids_value), "%" PRId32 ",%" PRId32 ",%" PRId32
                                           ",%" PRId32 ",%" PRId32 ",%" PRId32,
             ruid, euid, ruid, rgid, egid, rgid);

    char *root_norm = NULL;
    char *prog_abs = NULL;
    char *prog_host = NULL;
    char *ids_dup = NULL;
    mm_strvec_t env = {0};
    char **guest_argv = NULL;
    MappedImage main_img;
    MappedImage interp_img;
    int have_main = 0, have_interp = 0;
    ArchManualStack stack;
    int in_dup = -1, out_dup = -1, err_dup = -1;
    int errpipe[2] = {-1, -1};
    int saved_errno = 0;
    memset(&main_img, 0, sizeof(main_img));
    memset(&interp_img, 0, sizeof(interp_img));
    memset(&stack, 0, sizeof(stack));

#define MM_FAIL(e)                                                          \
    do {                                                                    \
        saved_errno = (e);                                                  \
        goto fail;                                                          \
    } while (0)

    root_norm = dup_normalised_root(p->rootfs_path);
    if (!root_norm) MM_FAIL(ENOMEM);
    arch_trap_set_guest_rootfs(root_norm);

    if (p->guest_program[0] == '/') {
        prog_abs = strdup(p->guest_program);
    } else {
        size_t n = strlen(p->guest_program);
        prog_abs = (char *)malloc(n + 2);
        if (prog_abs) {
            prog_abs[0] = '/';
            memcpy(prog_abs + 1, p->guest_program, n + 1);
        }
    }
    if (!prog_abs) MM_FAIL(ENOMEM);

    prog_host = join_root(root_norm, prog_abs);
    if (!prog_host) MM_FAIL(ENOMEM);
    if (access(prog_host, X_OK) != 0) MM_FAIL(errno);

    ids_dup = strdup(ids_value);
    if (!ids_dup) MM_FAIL(ENOMEM);

    if (mm_build_env(&env, root_norm, p->env_pairs, p->nenv, ids_value) != 0) {
        MM_FAIL(ENOMEM);
    }
    int trap_log_fd = (p->trap_log_fd >= 0) ? p->trap_log_fd
                                            : mm_parse_trap_log_fd(&env);

    /* Guest argv: [guest_program, args...]. Unlike the execve path in
     * loader.c there is NO ld.so/--library-path prefix: we jump straight
     * to the interpreter entry, exactly like the kernel does, and ld.so
     * finds the main program via AT_PHDR/AT_ENTRY/AT_BASE. */
    guest_argv = (char **)calloc(p->nargs + 1, sizeof(*guest_argv));
    if (!guest_argv) MM_FAIL(ENOMEM);
    guest_argv[0] = prog_abs;
    for (size_t i = 0; i < p->nargs; i++) {
        guest_argv[1 + i] = (char *)p->args[i];
    }

    unsigned long hwcap = p->hwcap, hwcap2 = p->hwcap2;
    if (!p->use_supplied_hwcap) {
        arch_manual_capture_host_auxv(&hwcap, &hwcap2);
    }

    /* ---- Map in the PARENT (before fork) ---- */
    if (mm_map_main_hint(prog_host, p->main_base_hint, &main_img) != 0) {
        MM_FAIL(errno);
    }
    have_main = 1;

    if (main_img.interp_path) {
        char *interp_host = main_img.interp_path[0] == '/'
                                ? join_root(root_norm, main_img.interp_path)
                                : NULL;
        if (!interp_host && main_img.interp_path[0] != '/') {
            /* Relative PT_INTERP (unusual): resolve under the rootfs. */
            size_t need = strlen(root_norm) + 1 + strlen(main_img.interp_path) + 1;
            interp_host = (char *)malloc(need);
            if (interp_host) {
                snprintf(interp_host, need, "%s/%s", root_norm,
                         main_img.interp_path);
            }
        }
        if (!interp_host) MM_FAIL(ENOMEM);
        int rc = arch_manual_map_interp(interp_host, &interp_img);
        free(interp_host);
        if (rc != 0) MM_FAIL(errno);
        have_interp = 1;
    }

    {
        ArchManualStackRequest sreq;
        memset(&sreq, 0, sizeof(sreq));
        sreq.argv = guest_argv;
        sreq.argc = 1 + p->nargs;
        sreq.envp = env.items;
        sreq.envc = env.len;
        sreq.execfn = prog_abs;
        sreq.main_img = &main_img;
        sreq.interp_img = have_interp ? &interp_img : NULL;
        sreq.uid = (uint32_t)ruid;
        sreq.euid = (uint32_t)euid;
        sreq.gid = (uint32_t)rgid;
        sreq.egid = (uint32_t)egid;
        sreq.hwcap = hwcap;
        sreq.hwcap2 = hwcap2;
        sreq.stack_size = p->stack_size;
        if (arch_manual_build_stack(&sreq, &stack) != 0) {
            MM_FAIL(errno);
        }
    }

    const uintptr_t entry = have_interp ? interp_img.entry : main_img.entry;
    const uintptr_t init_sp = stack.sp;

    /* Private >=3 copies of requested stdio fds (parent, normal context). */
    if (p->stdin_fd >= 0) {
        in_dup = dup_at_least_3(p->stdin_fd);
        if (in_dup < 0) MM_FAIL(errno);
    }
    if (p->stdout_fd >= 0) {
        out_dup = dup_at_least_3(p->stdout_fd);
        if (out_dup < 0) MM_FAIL(errno);
    }
    if (p->stderr_fd >= 0) {
        err_dup = dup_at_least_3(p->stderr_fd);
        if (err_dup < 0) MM_FAIL(errno);
    }
    if (pipe2(errpipe, O_CLOEXEC) != 0) MM_FAIL(errno);

    /*
     * Everything above is built in the parent. After fork() in this
     * multithreaded app process the child must only: dup2/close,
     * setenv() the prebuilt ARCHBOX_IDS (the one documented exception --
     * arch_trap_install() itself getenv/setenv()s), install the trap,
     * reset dispositions, close the error pipe and jump. No malloc, no
     * locks, no stdio. The mapped images and stack survive fork COW.
     */
    pid_t pid = fork();
    if (pid < 0) MM_FAIL(errno);

    if (pid == 0) {
        /* ---- child ---- */
        close(errpipe[0]);

        if (in_dup >= 0) {
            if (dup2(in_dup, STDIN_FILENO) < 0) {
                child_report_and_exit(errpipe[1], errno);
            }
        }
        if (out_dup >= 0) {
            if (dup2(out_dup, STDOUT_FILENO) < 0) {
                child_report_and_exit(errpipe[1], errno);
            }
        }
        if (err_dup >= 0) {
            if (dup2(err_dup, STDERR_FILENO) < 0) {
                child_report_and_exit(errpipe[1], errno);
            }
        }
        if (in_dup > 2) close(in_dup);
        if (out_dup > 2) close(out_dup);
        if (err_dup > 2) close(err_dup);

        /* No execve sweep exists on this path: drop every other
         * inherited fd so the guest starts with a clean table (stdio
         * plus the trap log fd and the error pipe, closed below). */
        child_close_inherited(errpipe[1], trap_log_fd);

        /* Session setup (PTY terminal): cwd + new session/controlling
         * tty on fd 0, mirroring pty_guest.c's child. Failures are
         * reported synchronously through the error pipe. */
        if (p->cwd_path && *p->cwd_path) {
            if (chdir(p->cwd_path) < 0) {
                child_report_and_exit(errpipe[1], errno);
            }
        }
        if (p->new_session) {
            if (setsid() < 0) {
                child_report_and_exit(errpipe[1], errno);
            }
            (void)ioctl(STDIN_FILENO, TIOCSCTTY, 0);
        }

        /* Fake identity for the trap handler, whose install re-reads
         * ARCHBOX_IDS from the environment. Prebuilt in the parent;
         * setenv() may malloc -- same accepted risk as trap.c's own
         * arch_trap_publish_ids_to_env() on this exact child path. */
        (void)setenv("ARCHBOX_IDS", ids_dup, 1);

        /* FIRST in the child, before any guest code can trap: handler
         * + filter. Unlike the execve path the handler SURVIVES into
         * the guest because nothing execs. Result intentionally
         * ignored (loader.c does the same): even without a filter the
         * guest must start; the current filter answers the skeleton
         * set with ERRNOs and needs no handler at all. */
        arch_trap_set_manual_mode(1);
        (void)arch_trap_install(trap_log_fd);

        child_reset_dispositions();

        /* DEBUG forensic handler for the silent guest SIGSEGV. */
        mm_install_forensic();

        /* Success signal: there is no execve to close the CLOEXEC
         * write end for us, so close it now, pre-jump. EOF on the
         * parent's read means "about to run guest code". */
        close(errpipe[1]);

        /* DEBUG (2026-12-30): pre-jump marker — only when trap logging
         * is enabled (probe); never pollute a real PTY terminal. */
        if (trap_log_fd >= 0) {
            char dbg[320];
            size_t n = 0;
            uintptr_t tpidr = 0;
            asm volatile("mrs %0, tpidr_el0" : "=r"(tpidr));
            n += mm_puts_raw(dbg + n, "PREJUMP sp=");
            n += mm_hex16_raw(dbg + n, init_sp);
            n += mm_puts_raw(dbg + n, " entry=");
            n += mm_hex16_raw(dbg + n, entry);
            n += mm_puts_raw(dbg + n, " mainbias=");
            n += mm_hex16_raw(dbg + n, main_img.load_bias);
            n += mm_puts_raw(dbg + n, " interpbias=");
            n += mm_hex16_raw(dbg + n,
                              have_interp ? interp_img.load_bias : 0);
            n += mm_puts_raw(dbg + n, " tpidr=");
            n += mm_hex16_raw(dbg + n, tpidr);
            n += mm_puts_raw(dbg + n, "\n");
            (void)mm_raw_syscall3(64 /* __NR_write */, (long)trap_log_fd,
                                  (long)(uintptr_t)dbg, (long)n);
        }

        arch_manual_launch_mapped(init_sp, entry);
        _exit(127); /* unreachable */
    }

    /* ---- parent ---- */
    close(errpipe[1]);
    errpipe[1] = -1;
    if (in_dup >= 0) close(in_dup);
    if (out_dup >= 0) close(out_dup);
    if (err_dup >= 0) close(err_dup);

    /* Read the error pipe: EOF (0 bytes) means the child closed the
     * write end pre-jump (success); sizeof(int) means the child is
     * reporting a pre-jump errno and has exited. */
    int child_err = 0;
    size_t got = 0;
    int read_err = 0;
    while (got < sizeof(child_err)) {
        ssize_t r = read(errpipe[0], (char *)&child_err + got,
                         sizeof(child_err) - got);
        if (r == 0) {
            break;
        }
        if (r < 0) {
            if (errno == EINTR) continue;
            read_err = errno;
            break;
        }
        got += (size_t)r;
    }
    close(errpipe[0]);
    errpipe[0] = -1;

    /* The child holds its own fork snapshot of every mapping; release
     * the parent's copies now that the handoff is done. */
    if (have_main) arch_manual_unmap_image(&main_img);
    if (have_interp) arch_manual_unmap_image(&interp_img);
    arch_manual_destroy_stack(&stack);
    free(root_norm);
    free(prog_abs);
    free(prog_host);
    free(ids_dup);
    free(guest_argv);
    mm_strvec_free(&env);

    if (got == sizeof(child_err)) {
        int st;
        while (waitpid(pid, &st, 0) < 0 && errno == EINTR) {
            /* retry */
        }
        if (child_err == 0) child_err = EIO;
        return (pid_t)record_errno(child_err);
    }
    if (read_err != 0) {
        g_manual_last_error = read_err; /* launch state unknown; return pid */
    }
    return pid;

fail : {
        int e = saved_errno;
        if (errpipe[0] >= 0) close(errpipe[0]);
        if (errpipe[1] >= 0) close(errpipe[1]);
        if (in_dup >= 0) close(in_dup);
        if (out_dup >= 0) close(out_dup);
        if (err_dup >= 0) close(err_dup);
        if (have_main) arch_manual_unmap_image(&main_img);
        if (have_interp) arch_manual_unmap_image(&interp_img);
        arch_manual_destroy_stack(&stack);
        free(root_norm);
        free(prog_abs);
        free(prog_host);
        free(ids_dup);
        free(guest_argv);
        mm_strvec_free(&env);
        return (pid_t)record_errno(e);
    }

#undef MM_FAIL
}

/* ------------------------------------------------------------------ */
/* JNI: com.archbox.ManualLoader (see README-INTEGRATION.md)          */
/* ------------------------------------------------------------------ */

static char *mm_jstring_dup(JNIEnv *env, jstring s) {
    if (!s) {
        return NULL;
    }
    const char *u = (*env)->GetStringUTFChars(env, s, NULL);
    if (!u) {
        return NULL;
    }
    char *out = strdup(u);
    int oom = (out == NULL);
    (*env)->ReleaseStringUTFChars(env, s, u);
    if (oom) {
        record_errno(ENOMEM);
    }
    return out;
}

static void mm_free_string_array(char **v, size_t n) {
    if (!v) {
        return;
    }
    for (size_t i = 0; i < n; i++) {
        free(v[i]);
    }
    free(v);
}

/* String[] -> owned char** (null elements skipped).
 * On error returns NULL and sets *out_n to (size_t)-1. */
static char **mm_jstring_array_dup(JNIEnv *env, jobjectArray arr,
                                   size_t *out_n) {
    *out_n = 0;
    if (!arr) {
        return NULL;
    }
    jsize len = (*env)->GetArrayLength(env, arr);
    if (len < 0) {
        *out_n = (size_t)-1;
        return NULL;
    }
    char **v = (char **)calloc((size_t)len + 1, sizeof(*v));
    if (!v) {
        *out_n = (size_t)-1;
        return NULL;
    }
    size_t n = 0;
    for (jsize i = 0; i < len; i++) {
        jstring s = (jstring)(*env)->GetObjectArrayElement(env, arr, i);
        if ((*env)->ExceptionCheck(env)) {
            mm_free_string_array(v, n);
            *out_n = (size_t)-1;
            return NULL;
        }
        if (!s) {
            continue;
        }
        char *copy = mm_jstring_dup(env, s);
        (*env)->DeleteLocalRef(env, s);
        if (!copy) {
            mm_free_string_array(v, n);
            *out_n = (size_t)-1;
            return NULL;
        }
        v[n++] = copy;
    }
    *out_n = n;
    return v;
}

static jlong mm_exec_mapped_impl(JNIEnv *env, jstring rootfs_path,
                                 jstring guest_program, jobjectArray args,
                                 jobjectArray env_pairs, jint fake_uid,
                                 jint fake_gid, jint stdin_fd,
                                 jint stdout_fd, jint stderr_fd,
                                 const char *cwd_path, int new_session) {
    char *root = mm_jstring_dup(env, rootfs_path);
    char *prog = mm_jstring_dup(env, guest_program);
    size_t nargs = 0, nenv = 0;
    char **c_args = mm_jstring_array_dup(env, args, &nargs);
    char **c_env = mm_jstring_array_dup(env, env_pairs, &nenv);

    pid_t pid = -1;
    if (nargs != (size_t)-1 && nenv != (size_t)-1) {
        ArchManualParams p;
        memset(&p, 0, sizeof(p));
        p.rootfs_path = root;
        p.guest_program = prog;
        p.args = (const char *const *)c_args;
        p.nargs = nargs;
        p.env_pairs = (const char *const *)c_env;
        p.nenv = nenv;
        p.stdin_fd = (int)stdin_fd;
        p.stdout_fd = (int)stdout_fd;
        p.stderr_fd = (int)stderr_fd;
        p.fake_uid = (int32_t)fake_uid;
        p.fake_euid = -1;
        p.fake_gid = (int32_t)fake_gid;
        p.fake_egid = -1;
        p.trap_log_fd = -1;
        p.cwd_path = cwd_path;
        p.new_session = new_session;
        pid = arch_manual_exec_mapped(&p);
    } else if (!(*env)->ExceptionCheck(env)) {
        record_errno(ENOMEM);
    }

    free(root);
    free(prog);
    mm_free_string_array(c_args, nargs == (size_t)-1 ? 0 : nargs);
    mm_free_string_array(c_env, nenv == (size_t)-1 ? 0 : nenv);
    return (jlong)pid;
}

/* Spec signature: stdio inherited unchanged (fds -1). This named symbol
 * binds by name for @JvmStatic external fun on the ManualLoader object. */
JNIEXPORT jlong JNICALL
Java_com_archbox_ManualLoader_execMapped(JNIEnv *env, jclass clazz,
                                         jstring rootfs_path,
                                         jstring guest_program,
                                         jobjectArray args,
                                         jobjectArray env_pairs,
                                         jint fake_uid, jint fake_gid) {
    (void)clazz;
    return mm_exec_mapped_impl(env, rootfs_path, guest_program, args,
                               env_pairs, fake_uid, fake_gid, -1, -1, -1,
                               NULL, 0);
}

/* Extended fd variant (overload): same name, fds appended. Reached via
 * RegisterNatives (overloads cannot bind by short JNI name alone). */
static jlong JNICALL mm_exec_mapped_fds(JNIEnv *env, jclass clazz,
                                        jstring rootfs_path,
                                        jstring guest_program,
                                        jobjectArray args,
                                        jobjectArray env_pairs,
                                        jint fake_uid, jint fake_gid,
                                        jint stdin_fd, jint stdout_fd,
                                        jint stderr_fd) {
    (void)clazz;
    return mm_exec_mapped_impl(env, rootfs_path, guest_program, args,
                               env_pairs, fake_uid, fake_gid, stdin_fd,
                               stdout_fd, stderr_fd, NULL, 0);
}

/* Session variant: fd overload + cwd + setsid/ctty (PTY terminal). */
static jlong JNICALL mm_exec_mapped_session(JNIEnv *env, jclass clazz,
                                            jstring rootfs_path,
                                            jstring guest_program,
                                            jobjectArray args,
                                            jobjectArray env_pairs,
                                            jint fake_uid, jint fake_gid,
                                            jint stdin_fd, jint stdout_fd,
                                            jint stderr_fd, jstring cwd,
                                            jboolean new_session) {
    (void)clazz;
    char *cwd_dup = cwd ? mm_jstring_dup(env, cwd) : NULL;
    jlong r = mm_exec_mapped_impl(env, rootfs_path, guest_program, args,
                                  env_pairs, fake_uid, fake_gid, stdin_fd,
                                  stdout_fd, stderr_fd, cwd_dup,
                                  new_session ? 1 : 0);
    free(cwd_dup);
    return r;
}

/* kill/wait/lastError ARE registered here (ManualLoader contract used by
 * LoaderProbeManualActivity): thin waitpid/kill wrappers decoding status
 * as exit code or 128+signal, same convention as NativeLoader.waitGuest.
 * (Added 2026-12-30 after the probe hit UnsatisfiedLinkError for these.) */
static jint JNICALL mm_wait_guest(JNIEnv *env, jclass clazz, jlong pid) {
    (void)env; (void)clazz;
    int status = 0;
    pid_t r;
    do {
        r = waitpid((pid_t)pid, &status, 0);
    } while (r < 0 && errno == EINTR);
    if (r < 0) { record_errno(errno); return -1; }
    if (WIFEXITED(status)) return (jint)WEXITSTATUS(status);
    if (WIFSIGNALED(status)) return (jint)(128 + WTERMSIG(status));
    return (jint)status;
}

static jint JNICALL mm_kill_guest(JNIEnv *env, jclass clazz, jlong pid, jint sig) {
    (void)env; (void)clazz;
    int rc = kill((pid_t)pid, (int)sig);
    if (rc != 0) record_errno(errno);
    return (jint)rc;
}

static jint JNICALL mm_last_error(JNIEnv *env, jclass clazz) {
    (void)env; (void)clazz;
    return (jint)arch_manual_last_error();
}

/* Plain open/close helpers (parent context): Kotlin needs a raw slave
 * fd for execMappedSession; Os.open returns a FileDescriptor whose
 * int fd is not accessible. Flags are passed through (O_RDWR=2). */
static jint JNICALL mm_open_path(JNIEnv *env, jclass clazz, jstring path,
                                 jint flags) {
    (void)clazz;
    char *p = mm_jstring_dup(env, path);
    if (!p) return -1;
    int fd = openat(AT_FDCWD, p, (int)flags, 0666);
    int e = errno;
    free(p);
    if (fd < 0) record_errno(e);
    return (jint)fd;
}

static jint JNICALL mm_close_path(JNIEnv *env, jclass clazz, jint fd) {
    (void)env; (void)clazz;
    int rc = close((int)fd);
    if (rc != 0) record_errno(errno);
    return (jint)rc;
}

static const JNINativeMethod kManualMethods[] = {
    /* Only the fd overload is registered: RegisterNatives fails the whole
     * registration if any listed signature has no matching Kotlin method
     * (on-device 2026-12-30: NoSuchMethodError for the II overload aborted
     * the process at library load). The no-fd JNI entry point above stays
     * exported but unregistered until a matching Kotlin overload exists. */
    {"execMapped",
     "(Ljava/lang/String;Ljava/lang/String;[Ljava/lang/String;"
     "[Ljava/lang/String;IIIII)J",
     (void *)mm_exec_mapped_fds},
    {"execMappedSession",
     "(Ljava/lang/String;Ljava/lang/String;[Ljava/lang/String;"
     "[Ljava/lang/String;IIIIILjava/lang/String;Z)J",
     (void *)mm_exec_mapped_session},
    {"openPath", "(Ljava/lang/String;I)I", (void *)mm_open_path},
    {"closePath", "(I)I", (void *)mm_close_path},
    {"waitGuest", "(J)I", (void *)mm_wait_guest},
    {"killGuest", "(JI)I", (void *)mm_kill_guest},
    {"lastError", "()I", (void *)mm_last_error},
};

int arch_manual_register_natives(void *vm_) {
    JavaVM *vm = (JavaVM *)vm_;
    if (!vm) {
        return JNI_ERR;
    }
    JNIEnv *env = NULL;
    if ((*vm)->GetEnv(vm, (void **)&env, JNI_VERSION_1_6) != JNI_OK || !env) {
        return JNI_ERR;
    }
    jclass cls = (*env)->FindClass(env, "com/archbox/ManualLoader");
    if (!cls) {
        if ((*env)->ExceptionCheck(env)) {
            (*env)->ExceptionClear(env);
        }
        return JNI_ERR;
    }
    jint rc = (*env)->RegisterNatives(
        env, cls, kManualMethods,
        (jint)(sizeof(kManualMethods) / sizeof(kManualMethods[0])));
    (*env)->DeleteLocalRef(env, cls);
    return (int)rc;
}

/* Weak: if loader.c's strong JNI_OnLoad is linked into the same .so it
 * wins, and integration calls arch_manual_register_natives() from there
 * (README snippet). If map_load.c is the only loader TU, this registers
 * ManualLoader by itself. */
__attribute__((weak)) JNIEXPORT jint JNICALL JNI_OnLoad(JavaVM *vm,
                                                        void *reserved) {
    (void)reserved;
    (void)arch_manual_register_natives(vm);
    return JNI_VERSION_1_6;
}
