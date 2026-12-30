# m2-scripts-ru — Russian-localized rootfs scripts (STAGING)

Russian versions of the three integrated rootfs scripts, staged here for the
main session to swap in. **Nothing outside this directory was modified**
(no `app/`, no integrated `rootfs-scripts/`, no gradle).

## Contents

| File | Source (integrated) | SHA-256 of source | SHA-256 of RU copy |
|---|---|---|---|
| `provision.ru.sh` | `E:\linux arm\rootfs-scripts\provision.sh` | `9c3a85de…abddbe` | `cc4e0cf4…b7bba7e32cb849806aca51f56` (full: see below) |
| `build-rootfs.ru.sh` | `E:\linux arm\rootfs-scripts\build-rootfs.sh` | `8a2052d9…385da39` | `42e1a52b…965` |
| `packages.ru.txt` | `E:\linux arm\rootfs-scripts\packages.txt` | `ffc76fa8…a7adaf` | `e1f07ab1…a6a` |

Full SHA-256:

```
9c3a85dede7f2981dd24222feb504a90812c33e06f27e864508c359b4fabddbe  rootfs-scripts/provision.sh (integrated)
8a2052d9165df91898b43e9ddd38b6387d1d585005b6302dc27090091f85da39  rootfs-scripts/build-rootfs.sh (integrated)
ffc76fa81b82c80b9434b646733fea7a583220043feaa953eb303810c8a7adaf  rootfs-scripts/packages.txt (integrated)
cc4e0cf485c317c3e604251173d41e5e6cda09ab7bba7e32cb849806aca51f56  provision.ru.sh
42e1a52b0ef4baa1396ab3d2588a189e33a37261dc49c635024146ca1f7ac965  build-rootfs.ru.sh
e1f07ab1a61523560a8dffbee4b05a4a91a890b68ff52daf72491ff4f4929a6a  packages.ru.txt
```

## Source-of-truth warning (checked 2026-12-30)

The RU copies are based on the **integrated** `rootfs-scripts\*`, which had
**no Cyrillic yet** (0 Cyrillic chars in all three files).
`modules\rootfs-scripts\build-rootfs.sh` / `packages.txt` are byte-identical
to the integrated ones, but `modules\rootfs-scripts\provision.sh` is **stale**:
it lacks two integrated changes — `PACMAN_HOOK=/usr/share/libalpm/hooks/25-systemd-hwdb.hook`
(old copy: `/etc/pacman.d/hooks/...`) and the `DisableSandboxSyscalls = yes`
drop-in key + pacman.conf edit. Do not re-derive the RU file from the modules
copy or those fixes regress. If the main session also mirrors scripts into
`modules\rootfs-scripts\`, note that swapping the RU provision there would
also upgrade that stale copy to integrated+RU.

## Behavior-equivalence (diff summary)

Verified with `git diff --no-index` (integrated vs staging) plus an automated
line classifier. **Every changed line is message-only**:

- `provision.ru.sh`: 102 insertions / 100 deletions (343 vs 341 lines).
  Changed lines are only `#` comments or `log`/`warn`/`die` string arguments
  (plus one printed default word, see below).
- `build-rootfs.ru.sh`: 107 insertions / 104 deletions (437 vs 434 lines).
  Changed lines are only comments, `log`/`warn`/`die` arguments, and the
  `usage()` help heredoc (printed to stdout, never written to a file).
- `packages.ru.txt`: 60 insertions / 59 deletions (75 vs 74 lines). Only
  comments changed; the token-prefix of every package line (`name` + padding
  up to `#`) is byte-identical, section headers unchanged. Replicating
  `build-rootfs.sh`'s awk parse: **lite = 25 packages, full = 40 packages,
  ordered de-duplicated lists identical** to the original, required packages
  present in both editions.
- Extra lines vs originals are one explanatory header line per file
  ("installed under the canonical name …; see README.md") plus different
  Russian comment/usage wrapping. No logic lines added anywhere.

Deliberately **not** translated (byte-identical, machine-checked):

- All 5 quoted-heredoc bodies in `provision.sh` that are written **into guest
  files**: fallback mirrorlist, `pacman.conf.d/99-archbox-no-sandbox.conf`
  drop-in (incl. its English comment), `/etc/locale.conf` (`LANG=C.UTF-8`),
  `/etc/resolv.conf` placeholder, `/etc/profile.d/10-archbox-xdg.sh` snippet.
- `build-rootfs.sh`'s `/etc/resolv.conf` heredoc, both
  `Server = %s/$arch/$repo` mirrorlist `printf`s, the sudoers
  `printf '%s ALL=(ALL) NOPASSWD: ALL\n'`, and the `sed` insertions into
  `pacman.conf` (`Include = …`, `DisableSandboxFilesystem/Syscalls = yes`).
- Log prefixes `[provision]` / `[build]` and level tokens `WARN:` / `ERROR:`
  (kept ASCII so log parsers/tests matching them keep working).
- Technical identifiers and key=value log keys (`Server`, `Include`,
  `DisableSandboxFilesystem = yes`, `edition=`, `rootfs=`, uid numbers,
  paths, the copy-pasteable `docker run … tonistiigi/binfmt …` example —
  only its `например:` prefix is Russian).
- Canonical filenames inside messages/comments (`provision.sh`,
  `build-rootfs.sh`, `packages.txt`) — correct after the swap described below.
- The only code-adjacent changes are two defaults printed by `die`/`log`:
  `${cur_shell:-unknown}` → `${cur_shell:-неизвестна}` and
  `${p:-<empty>}` → `${p:-<пусто>}`. Message-only; `bash -n` passes.

Remaining non-Cyrillic comment lines in the RU files are exactly the
guest-file heredoc comments above, the shebangs, and the two edition
formula lines in `packages.ru.txt` — i.e. nothing user-facing was missed.

## How the main session swaps these in (keep originals as fallback)

Swap the **content** onto the canonical filenames — do not leave the scripts
living under `.ru` names in the integrated directory. Reason: `build-rootfs.sh`
defaults `PACKAGES_FILE=$SCRIPT_DIR/packages.txt` and
`PROVISION_FILE=$SCRIPT_DIR/provision.sh`, Docker re-invokes
`/work/build-rootfs.sh`, and the guest install target is
`/usr/local/share/archbox/provision.sh`. Installing the RU content *as* those
names preserves every path and behavior; keeping `.ru` names live would
silently fall back to the English files (and Docker would re-enter the
English `build-rootfs.sh`). Any subset (scripts only, packages only) also
works — the three files are independently compatible.

On Windows (this workspace), from `E:\linux arm\rootfs-scripts\`:

```powershell
Copy-Item provision.sh     provision.sh.en.bak
Copy-Item build-rootfs.sh  build-rootfs.sh.en.bak
Copy-Item packages.txt     packages.txt.en.bak
Copy-Item ..\modules\m2-scripts-ru\provision.ru.sh    provision.sh
Copy-Item ..\modules\m2-scripts-ru\build-rootfs.ru.sh build-rootfs.sh
Copy-Item ..\modules\m2-scripts-ru\packages.ru.txt    packages.txt
```

On a Linux host the equivalent is `cp`/`install`; keep the `+x` bit on the
`.sh` files when copying on Linux. Rollback = copy the `*.en.bak` files back
(or re-copy from `modules\rootfs-scripts\`, except for the stale
`provision.sh` noted above). Verify before/after with:

```powershell
git -c core.autocrlf=false diff --no-index E:\linux arm\rootfs-scripts\provision.sh E:\linux arm\modules\m2-scripts-ru\provision.ru.sh
# (repeat for build-rootfs.sh / packages.txt)
```

No changes are needed in `app/`: the in-guest path
`/usr/local/share/archbox/provision.sh` and the `[provision]` log prefix are
unchanged.

## Testing performed here

Git Bash was **not on PATH** but exists at `E:\Git\bin\bash.exe` (beside the
`git` on PATH) — used via that full path in this directory.

- `bash -n ./provision.ru.sh` → exit 0; `bash -n ./build-rootfs.ru.sh` → exit 0
  (integrated originals also exit 0 as control).
- `./provision.ru.sh` as non-root (Git Bash uid 197610) →
  `[provision] ERROR: требуется запуск от root внутри гостевой системы (получен uid 197610)`,
  exit 1, before any file writes.
- `ARCHBOX_USER='Bad Name' ./provision.ru.sh` →
  `[provision] ERROR: небезопасное значение ARCHBOX_USER='Bad Name' (используйте строчные буквы, цифры, '-' и '_')`, exit 1.
- `./build-rootfs.ru.sh --help` → Russian usage text, exit 0.
  `./build-rootfs.ru.sh --nope` → `[build] ERROR: неизвестный аргумент: --nope (см. --help)`, exit 1.
- Byte checks (scripted): all guest-file heredoc bodies identical to the
  originals; packages parse identical for lite/full; LF-only, no BOM,
  trailing newline matches the originals; every changed line classified as
  comment / log-warn-die / usage / printed-default only.
- **Not tested here:** a real pacstrap/proot guest run (needs a Linux root
  host). The idempotence expectations below are by code inspection — the
  logic is unchanged, only message strings differ.

## Idempotence: what a second run should do (unchanged logic)

`provision.sh` is designed to be re-run (install + after upgrades). On the
second run the **created file set and contents are the same** as after the
first; only the log wording is Russian. Expect, in order:

- Keyring re-initialised/populated (`pacman-key` itself is log-silent here).
- `mirrorlist`: `.bak` backup is created **once only** (first run, existing
  mirrorlist branch) and never overwritten; second run logs
  `без изменений: … (geo- и страновые зеркала уже включены)` or, if no
  `Server` line is enabled, the Russian `warn`.
- `pacman.conf.d/99-archbox-no-sandbox.conf` and `/etc/locale.conf`,
  `/etc/profile.d/10-archbox-xdg.sh`: `без изменений: …` via
  `write_file_if_changed` (content compared with `cmp`).
- `pacman.conf`: the `Include` and both `DisableSandbox*` insertions are
  grep-guarded, so no duplicates on re-run (and no log lines for them).
- hwdb hook: if present and already masked → `без изменений: … уже замаскирован -> /dev/null`;
  if a systemd upgrade restored it, it is re-masked (`замаскирован: …`);
  if absent, the `хука hwdb пока нет; …` log line.
- User: `пользователь archbox уже существует`; shell fixed only if wrong;
  sudoers file re-installed with mode 0440 (same content).
- Locale: `/etc/locale.gen` `C.UTF-8` line re-enabled by `sed` each run
  (logs `locale.gen: включена локаль C.UTF-8`); `locale-gen` re-run is
  non-fatal (Russian warn only on failure).
- Network files: hostname rewritten only if changed; `/etc/hosts` gains no
  duplicate entries (`без изменений: в /etc/hosts уже есть сопоставление…`);
  existing non-empty `/etc/resolv.conf` is kept (`сохранён существующий …`).
- Dirs: `/tmp` 1777 re-applied (`проверен /tmp (режим 1777)`), XDG home dirs
  and `/run/user/<uid>` (0700) re-ensured; final `готово. … pacman -Syu` +
  re-run-after-systemd-upgrade reminder.

`build-rootfs.sh` guards are likewise unchanged: a second run without
`--force` refuses with the Russian `отказ: непустой rootfs не будет перезаписан: …`
(and refuses unsafe `--out` paths before touching anything).
