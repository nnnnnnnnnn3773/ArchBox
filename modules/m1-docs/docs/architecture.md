# ArchBox — архитектура (M1, интегрированное дерево)

Источник правды — интегрированное дерево `E:\linux arm\app\src\main\`
(пакеты `host`-оболочки в `shell/app`, движки в `installer/session/terminal/
wayland/audio`, native в `app/src/main/cpp/{loader,waylandcomp,audio}` +
`pty.c`). Значения env/сокетов сверены grep'ом с `GuestEnv.kt`,
`WaylandSession.java`, `compositor.c`, `RootfsInstaller.kt`, `AudioBridge.kt`.
Статус механики схемы: сплошная стрелка = код есть в дереве; пунктир =
стык ещё не подключён в `MainActivity` (см. [M1-TODO.md](M1-TODO.md)).

## Схема проводки

```
                        Android app (uid приложения, без root)
+------------------------------------------------------------------------+
| host: MainActivity -> ArchBoxApp (shell/app)                           |
|   Start | Linux(Installer|Terminal slot) | Desktop slot | Settings     |
+----+----------------+-------------------+----------------+-------------+
     |                |                   |                |
     | (TODO M1-2)    | (TODO M1-2/4)     | (TODO M1-6)    |
     v                v                   v                |
+----------+  +------------------+  +------------------+  |
|installer |  | session          |  | wayland host     |  |
|Rootfs-   |  | GuestEnv.build() |  | WaylandSession:  |  |
|Installer |  | GuestSessionMgr  |  | SurfaceView +    |  |
|Provisioner| | GuestLauncher*   |  | nativeStartWith- |  |
+----+-----+  +--------+---------+  | Surface(rtDir)   |  |
     |                 |            +--------+---------+  |
     | gen-N/           | exec/wait/kill     |            |
     | current          v                    v            |
     |        +------------------+  +------------------+  |
     +------->| archloader/arch- |  | libwnwayland     |  |
              | pty (pty.c)      |  | compositor.c     |  |
              +--------+---------+  +--------+---------+  |
                       |                     ^            |
                       v                     | wayland-0  |
              +------------------+        socket (unix)   |
              | guest: ld-linux  |--- guest client -------+  (arrow: client->socket)
              | bash / labwc /   |   WAYLAND_DISPLAY=wayland-0
              | pacman ...       |
              +------------------+
     *интерфейс есть, реализации в дереве нет (M1-4)
     audio seam (не подключён): AudioBridge -> libarchaudio AAudio sink;
     гость видит только PULSE_SERVER=unix:<...>/pulse/native (M7)
```

## Wayland host flow

1. `WaylandSession.attach()` создаёт runtime-каталог
   `new File(activity.getFilesDir(), ".wayland-rt")` и в `surfaceCreated`
   вызывает `WaylandCompositor.nativeStartWithSurface(surface, runtimeDir,
   driverPath, libraryName, nativeLibDir)` (`app/.../wayland/WaylandSession.java`,
   строки 180, 195–196).
2. Native `wnwayland` (`waylandcomp/src/compositor.c`, строки 3373–3390)
   unlink'ает stale `wayland-0{,.lock}` и фиксированно слушает
   `wl_display_add_socket(display, "wayland-0")` в переданном runtime-каталоге.
3. Гостевой клиент с `WAYLAND_DISPLAY=wayland-0` и
   `XDG_RUNTIME_DIR=<filesDir>/.wayland-rt` коннектится к
   `<filesDir>/.wayland-rt/wayland-0`; композитор презентует поверхность на
   хостовую `Surface` (input: touch/key/pointer обратно через JNI-обёртки
   `WaylandSession.sendTouch/sendKey/sendPointer*`).
4. **Контракт стыка:** вызывающий код обязан передать в `GuestEnv` именно
   `File(filesDir, ".wayland-rt")` как `waylandRuntimeDir` — иначе env и
   слушающий композитор разойдутся. Сейчас `GuestEnv` никто не конструирует
   (M1-2/M1-6).

## Компоненты

| Компонент | Что делает | Где живёт (интегрировано) |
| --- | --- | --- |
| Installer | Download (resume/Range), SHA-256+size гейт, tar-slip-safe extract `tar.xz` (commons-compress+xz), поколения, atomic `current`. Без пина SHA install отказывает до сети | `app/.../installer/RootfsInstaller.kt` |
| Provisioner | Файловые шаги на хосте (pacman.conf `DisableSandboxFilesystem`, mirrorlist, mask hwdb-hook → `/dev/null`, sudoers 0440) + *дескрипторы* гостевых команд (`pacman-key --init/--populate archlinuxarm`, `useradd archbox`, `usermod --lock`) — сам гостя не исполняет | `app/.../installer/Provisioner.kt` |
| Guest session | `GuestEnv.build()`; `GuestSessionManager` (один интерактивный pid, SIGTERM→SIGKILL, `runProvisioningCommands`) через инжектированный `GuestLauncher`. Реализации `GuestLauncher` в дереве нет | `app/.../session/GuestSessionManager.kt`, `GuestEnv.kt` |
| Native loader | `arch_exec_guest`: `<root>/lib/ld-linux-aarch64.so.1 --library-path <root>/usr/lib:<root>/lib <root><program> args...`, белые списки env, trap до exec. JNI `NativeLoader.execGuest/killGuest/waitGuest/lastError` | `app/src/main/cpp/loader/loader.c`, `app/.../NativeLoader.kt` |
| PTY | `forkExecOnPty`: setsid+TIOCSCTTY+dup2 slave, затем хостовый `execvp(argv[0])` — **мимо ld-linux loader**. `TermSession` — reader/waiter потоки, UTF-8, cap транскрипта 262144 | `app/src/main/cpp/pty.c`, `app/.../terminal/{NativePty,TermSession}.kt` |
| Path shim | `libarchshim` (LD_PRELOAD): rewrite `/etc,/usr,/var,/home,/tmp` → `$ARCHBOX_ROOT/...` в `open/openat/stat/access`; exemptions: сам root + префиксы `ARCHBOX_EXEMPT_PREFIX`. Пропуски: `statx/fstatat/openat2/execve/dlopen` | `app/src/main/cpp/loader/pathshim.c` |
| seccomp trap | Фильтр `SECCOMP_RET_TRAP` + SIGSYS handler; ставится loader'ом до exec и конструктором shim после exec (только если задан `ARCHBOX_ROOT`). Фильтр переживает exec, handler — нет | `app/src/main/cpp/loader/trap.{c,h}` |
| Wayland host | Vendored `wnwayland` (read-only копия CronyX): протоколы xdg-shell, linux-dmabuf-v1, viewporter, presentation-time, pointer-constraints, relative-pointer, wlr-data-control, text-input-v3, color-management, desktop-v1, ahb-v1 | `app/src/main/cpp/waylandcomp/` |
| Audio bridge | `libarchaudio` AAudio sink (48 kHz stereo s16le) + FIFO-seam; демон `pulseaudio` — TODO(M7-3), `start()` возвращает `pulseDaemonStarted=false` | `app/.../audio/AudioBridge.kt`, `app/src/main/cpp/audio/` |
| UI shell | Compose-навигация; слоты terminal/desktop по умолчанию — плейсхолдеры. `InstallerScreen` чисто презентационная (хост мапит engine-state сам) | `app/.../shell/*`, `app/.../app/MainActivity.kt` |

## Environment variables (гостю) — сверено с GuestEnv.build()

Источник: `app/.../session/GuestEnv.kt` (`build()`, companion-константы).

| Переменная | Значение | Примечание |
| --- | --- | --- |
| `PATH` | `/usr/local/bin:/usr/bin:/bin` (`DEFAULT_PATH`) | guest-absolute, без хостового префикса |
| `HOME` | `<rootfs>/home/archbox` = `homeOnHost()` от `DEFAULT_HOME_INSIDE_GUEST=/home/archbox` | хостовый абсолютный путь |
| `TMPDIR` | `<rootfs>/tmp` | |
| `LANG` | `C.UTF-8` (`DEFAULT_LANG`) | |
| `WAYLAND_DISPLAY` | `wayland-0` (`DEFAULT_WAYLAND_DISPLAY`) | имя сокета, **не путь** |
| `XDG_RUNTIME_DIR` | `waylandRuntimeDir.absolutePath` (передаёт вызывающий) | **verbatim-исключение без rootfs-префикса**; должен быть `<filesDir>/.wayland-rt` под `WaylandSession` |
| `LD_PRELOAD` | `shimPath`, если непустой | вызывающий обязан дать путь к `libarchshim.so`; сейчас не задаётся |
| `ARCHBOX_ROOT` | `rootfs.absolutePath` | loader при этом **перезаписывает** своим `root_norm` (authoritative) |
| `DISPLAY` | `:0` (`DEFAULT_DISPLAY`, nullable) | X11-клиенты позже |
| `PULSE_SERVER` | параметр `pulseServer`, или `AudioBridge.guestEnv()` → `unix:<guestSocketPath>` | без аудио не задаётся |
| `extra` | caller-map | применяется последним, перебивает встроенное |

Loader-сторона (`loader.c build_env`): наследуется только whitelist
`LANG, LC_ALL, TZ, TERM, ARCHBOX_TRAP_LOG_FD`, затем caller-pairs; дефолты
`PATH=<root>/usr/bin:<root>/bin:/usr/bin:/bin`, `LD_LIBRARY_PATH`,
`HOME=<root>/root` применяются лишь если caller их не задал (через `GuestEnv`
задаются все, кроме, при null, `LD_PRELOAD`/`PULSE_SERVER`).

Известное расхождение shim vs тестовой эталонной семантики
(`app/src/test/.../ReferencePathRewrite.kt`): эталон освобождает любой путь
с сегментом `.wayland-rt` и явные `/dev/null|zero|urandom`; native shim
освобождает только `ARCHBOX_EXEMPT_PREFIX` + root (у `/dev/*` эффекта нет —
префикс не в rewrite-листе). Следствие для проводки: гостю нужно выставить
`ARCHBOX_EXEMPT_PREFIX=<filesDir>/.wayland-rt`, иначе
`$XDG_RUNTIME_DIR/wayland-0` под rewrite-лист не попадает (лежит вне
`/etc|usr|var|home|tmp`) — но любой будущий путь вида `/tmp/...wayland-rt`
будет переписан. Также имя shim в тестах — `.../rootfs/usr/local/lib/libarchbox-shim.so`,
а CMake собирает `libarchshim.so` в `nativeLibraryDir` — способ доставки
решить в M1-4.

## Сокеты

| Сокет | Путь | Владелец / источник |
| --- | --- | --- |
| Wayland | `<filesDir>/.wayland-rt/wayland-0` = `$XDG_RUNTIME_DIR/$WAYLAND_DISPLAY` | `wnwayland` (fixed name, unlink stale); каталог создаёт `WaylandSession` |
| PulseAudio | хост `<filesDir>/pulse/native`; гостю `unix:<guestRuntimeDir>/pulse/native` или хостовый абсолютный путь | `AudioBridge.socketPath`, демон — TODO(M7-3) |
| Pulse FIFO/log | `<filesDir>/pulse-out.fifo`, `<filesDir>/pulse.log` | `AudioBridge.fifoPath/pulseLogPath` |
| D-Bus | `$XDG_RUNTIME_DIR/bus` | не поднимается (M6) |

Все сокеты — только app-private. Shim сокетные пути не переписывает
(префикс `.wayland-rt` вне rewrite-листа; см. оговорку выше).

## Storage layout — сверено с RootfsInstaller

```
<filesDir>/
  archroot/                      ROOTFS_DIR_NAME="archroot"
    current                      CURRENT_MARKER_NAME: номер поколения, atomic rename
    gen-N/                       rootfs поколения N (usr/, etc/, tmp/, home/archbox/)
    gen-N.meta                   generation/sha256/url/completedAtEpochMs
    downloads/rootfs.tar.xz      проверенный архив (reuse при reinstall)
    downloads/rootfs.tar.xz.part докачка (Range resume)  PART_SUFFIX=".part"
  .wayland-rt/wayland-0          Wayland socket (WaylandSession)
  pulse/native, pulse-out.fifo, pulse.log, pulseaudio (TODO M7-3)
```

Правила (RootfsInstaller): `current` переключается только после
download→verify→extract→validate (`etc`, `usr/bin`, `etc/pacman.conf`)→
provision(file steps); fail удаляет новое поколение, предыдущее не тронуто;
`pruneOldGenerations(keepNewest=1)` — явная чистка после валидации
сессией. Временного `gen-N.tmp-*` в интегрированной реализации нет —
поколение строится сразу в `gen-N`. `~/Android` → `/storage/emulated/0`:
`AndroidStorageLinks.prepareAndroidLink` (`app/.../session/AndroidStorageLinks.kt`).

## Trap: текущий статус (Tier0)

- Tier0 = скелет в `app/src/main/cpp/loader/trap.c`: starter-набор
  `mount, umount2, unshare, pivot_root, delete_module, init_module,
  finit_module, kexec_load, kexec_file_load, clone3, mknod, mknodat`;
  `arch_trap_default_answer()` отвечает **-ENOSYS на всё**; handler пишет
  `nr+args+ret` в log_fd, кладёт ответ в x0, `pc+=4`.
  Для `clone3` это финально-корректный ответ (glibc/musl откатываются на
  `clone()`); для остальных intended-ответы лежат TODO-комментариями прямо
  в switch (`mount`: fake-0 под `$ARCHBOX_ROOT` / -EPERM наружу;
  `umount2`: 0 если faked; `unshare`: fake-0 для probe-флагов; модули/kexec/mknod: -EPERM).
- Если seccomp недоступен, `arch_trap_install` возвращает 1 и гость
  продолжается без фильтра (graceful no-op) — это надо видеть в логах, а не
  считать trap установленным.
- Детализация Tier0-ответов вынесена в отдельный модуль **m1-trap**
  (staging `modules/m1-trap/`); интегрированная копия trap живёт в
  `app/src/main/cpp/loader/trap.{c,h}` + `pathshim.c`, расхождение
  устраняется только через m1-trap → re-integration.

## Security notes

- **Guest == app uid.** Вредоносный пакет в rootfs ≡ вредоносное приложение.
- Trap — механизм совместимости, не песочница: нет namespace-изоляции
  пользователя, fake-успех `mount/unshare` (когда появится) изоляцию не создаёт.
- Chromium/Chrome/Electron в госте: ожидается `--no-sandbox`, конфликты с
  нашим trap возможны; по умолчанию не поддерживается.
- Сокеты в app-private каталогах под тем же uid: дотянулся до сокета —
  равен приложению по правам; `auth-anonymous` у Pulse допустим только
  из-за того же uid.
- Installer: только SHA-пиннутый tarball, fail-closed при пустом пине
  (`UnpinnedChecksumException`, `allowUnpinnedSha256` — dev-only escape hatch);
  tar-slip/symlink-escape отклоняются экстрактором, guest-symlinks на хосте
  не резолвятся.
