# M1-TODO — остаток интеграции по порядку зависимостей

Каждый пункт: владелец (модуль), что сделать (факты — по интегрированному
дереву `E:\linux arm\app\src\main\`), acceptance-команда. Пункты идти
строго сверху вниз: следующий не стартует, пока предыдущий не зелёный.

## 1. Pin rootfs SHA — владелец: `installer`

- [ ] Выбрать неизменяемый release-asset Arch Linux ARM aarch64
  (proot-distro bootstrap `tar.xz`), проставить в
  `app/.../installer/RootfsInstaller.kt` строки 32–39:
  `DEFAULT_ROOTFS_URL` (версиированный URL, не `latest`-redirect),
  `PINNED_ROOTFS_SHA256_HEX` (64 hex, lowercase),
  `PINNED_ROOTFS_SIZE_BYTES` (точный размер; `-1` недопустим для пина).
  Сейчас: `.invalid`-placeholder, `""`, `-1` — installer fail-closed.
- Acceptance:
  ```powershell
  # SHA скачанного ассета == запиненному (хеш локального файла после скачивания)
  Get-FileHash .\rootfs.tar.xz -Algorithm SHA256
  Select-String -Path .\app\src\main\java\com\archbox\installer\RootfsInstaller.kt -Pattern 'PINNED_ROOTFS_SHA256_HEX|PINNED_ROOTFS_SIZE_BYTES|DEFAULT_ROOTFS_URL'
  ```
  Плюс ручная проверка: `InstallerConfig()` с дефолтами больше не бросает
  `UnpinnedChecksumException` при старте install (dev-loop без сети —
  юнит-фейк `HttpConnectionFactory`, как в существующих тестах installer).

## 2. Wire installer completion — владелец: `shell` (host) + `installer`

- [ ] В `MainActivity` живой хост: создать `RootfsInstaller(filesDir)`
  с `stateListener`, мапить `InstallerState` (`Idle/Downloading/Verifying/
  Extracting/Provisioning/Ready/Failed` в `InstallerState.kt`) →
  `InstallerUiState` shell (`InstallerPhase` + шаги Download/Verify/Extract
  дополнить Provisioning-шагом — сейчас shell-шаги только 3,
  `defaultInstallerStepsFor` в `shell/ShellUiState.kt`).
- [ ] Пробросить `startState.rootfsInstalled` из
  `installer.currentRootfsDir() != null` (сейчас дефолт `false` всегда →
  Linux-таб вечно показывает installer, `ArchBoxApp.kt` Auto-роутинг);
  `onInstallOrOpenClick` запускает install на IO-диспетчере (installer
  блокирующий, `SimpleCancellationToken` от Cancel-кнопки),
  `onRetryInstall` — повтор.
- [ ] По `Ready(result)`: зафиксировать `result.rootfsDir` как активное
  поколение для session (п.3), обновить Start-экран.
- Acceptance:
  ```powershell
  .\gradlew.bat :app:testDebugUnitTest
  adb install -r .\app\build\outputs\apk\debug\app-debug.apk
  adb shell am start -n com.archbox.app/.app.MainActivity
  ```
  Ручная проверка на устройстве: Install с пином из п.1 доходит до
  `Ready` (прогресс download/verify/extract виден), перезапуск приложения
  показывает rootfsInstalled=true без сети. Лог: ошибок `UnpinnedChecksum`
  нет (`adb logcat -d | Select-String ARCHBOX`).

## 3. Provision run — владелец: `session` (+ `native-loader`)

- [ ] Выполнить дескрипторы `Provisioner.guestCommands()` через
  `GuestSessionManager.runProvisioningCommands(..., stopOnFailure=true)` —
  для этого нужен первый рабочий `GuestLauncher` поверх
  `NativeLoader.execGuest(rootfs, program, args, envPairs, fds...)`
  (интерфейс в `session/GuestSessionManager.kt`, реализации нет).
  Порядок из `Provisioner.kt`: `pacman-key --init` →
  `pacman-key --populate archlinuxarm` → `useradd --create-home --shell
  /bin/bash --groups wheel archbox` → `usermod --lock archbox`.
  Файловые шаги (`pacman.conf`, mirrorlist, hwdb-mask, sudoers) уже
  делает `Provisioner.apply` внутри install.
- [ ] `GuestEnv` собирать из `Ready.rootfsDir` + `waylandRuntimeDir=
  File(filesDir, ".wayland-rt")` (контракт с `WaylandSession`, см.
  architecture.md); `shimPath` решить здесь же (см. п.4), `extra` —
  при необходимости `ARCHBOX_EXEMPT_PREFIX=<filesDir>/.wayland-rt`.
- Acceptance (в госте, через launcher/PTY сессии п.4 или runProvisioning):
  ```bash
  pacman-key --list-keys   # пакеты archlinuxarm keyring видны
  id archbox               # uid/gid, группы wheel, home /home/archbox
  sudo -n true             # passwordless sudo из sudoers.d/archbox
  ```
  Хост: все `ProvisioningResult.exitCode == 0` в порядке; при ненуле —
  стоп и разбор по `NativeLoader.lastError()`.

## 4. PTY bash — владелец: `terminal` (+ `native-loader`, `session`)

- [ ] Сшить PTY с guest-loader: сейчас `pty.c forkExecOnPty` делает
  хостовый `execvp(argv[0])` мимо ld-linux. Нужен PTY-attach в loader-пути
  (ребёнок: setsid+TIOCSCTTY+dup2 slave → `execve(ld-linux ...)`), либо
  вариант `TermSession`, принимающий готовый guest-pid/fd от
  `NativeLoader`. `loader.c` сегодня setsid/TIOCSCTTY не делает.
- [ ] Запустить `/bin/bash -l -i` (или `-l`) через
  `GuestSessionManager.startShell()` эквивалент: env=`GuestEnv.build()`,
  cwd=`HOME` гостя, stdio = PTY slave; вывод — в слот терминала shell
  (`terminalContent` в `ArchBoxApp`), сессия живёт вне composable
  (переживает смену табов, `TerminalScreen.kt` KDoc).
- [ ] Shim-доставка: решить путь `LD_PRELOAD` — CMake-собранный
  `libarchshim.so` из `nativeLibraryDir` (абсолютный хостовый путь) vs
  копирование в `<rootfs>/usr/local/lib/libarchbox-shim.so` (имя из
  тестов `ReferencePathRewrite.kt`); выставить `ARCHBOX_EXEMPT_PREFIX`.
- Acceptance:
  ```powershell
  .\gradlew.bat :app:testDebugUnitTest   # 76 выполнений зелёные, регресс нет
  ```
  ```bash
  # внутри гостевого терминала:
  echo hello; uname -a; id; bash --version | head -1
  # канонично: modules/tests/on-device/check-bash.sh -> последняя строка
  #   RESULT: PASS (check-bash)
  ```
  Критерий приёмки — `RESULT: PASS (check-bash)` из
  `modules/tests/on-device/check-bash.sh`.

## 5. Trap Tier0 ответы — владелец: `m1-trap` (native-loader)

- [ ] Реализовать intended-ответы из TODO-комментариев switch в trap.c:
  `mount` fake-0 для guest-local под `$ARCHBOX_ROOT`/-EPERM наружу,
  `umount2` 0 для faked/-EINVAL, `unshare` fake-0 для probe-подмножества
  флагов/-EINVAL, `pivot_root` -EINVAL/-EPERM, `delete/init/finit_module`,
  `kexec*`, `mknod/mknodat` -EPERM (+placeholder для FIFO под tmp);
  `clone3` оставить -ENOSYS (fallback на `clone()` — корректно).
  Детали и тесты — модуль `m1-trap`; интегрированная копия —
  `app/src/main/cpp/loader/trap.c`, backport после приёмки.
- [ ] Не забыть: trap ставится до exec (loader) и переставится shim'ом
  после exec; проверить `arch_trap_is_installed()`/лог `archbox-trap nr=`
  (тихий no-op при недоступном seccomp — это дефект окружения, не успех).
- Acceptance:
  ```bash
  # в госте: операции, дёргающие trap-набор, не роняют процесс с SIGSYS,
  # а получают заявленные errno:
  mount -t tmpfs none /tmp/x 2>&1   # ожидаемо: успех (fake) либо EPERM наружу
  unshare --user --map-root-user true 2>&1 || true
  cd /tmp && mkfifo f1 && ls -l f1   # FIFO-placeholder, не device node
  ```
  + лог содержит строки `archbox-trap nr=40|... ret=...` с ожидаемыми ret;
  регресс п.4 (`check-bash.sh`) по-прежнему PASS.

## 6. Desktop labwc первый кадр — владелец: `wayland` (+ `shell`)

- [ ] Подключить `WaylandSession` в `desktopSurfaceContent` слот:
  `attach(root, index, cfg)` на `SurfaceView`-хосте; `cfg.logDir` задать.
  Запустить гостевого nested-compositor `labwc` (или weston) как
  Wayland-клиента: env с `WAYLAND_DISPLAY=wayland-0`,
  `XDG_RUNTIME_DIR=<filesDir>/.wayland-rt` (ровно тот каталог, что
  слушает `wnwayland`, fixed socket `wayland-0` в `compositor.c`).
- [ ] Тулбар Desktop (`DesktopScreen` колбэки keyboard/clipboard/
  fullscreen/kill) связать с `WaylandSession.sendKey`, clipboard-sync и
  `GuestSessionManager.stop()` соответственно; `onFirstFrame` — сигнал
  готовности (таймаут фикса — `FIRST_FRAME_TIMEOUT_MS=60_000`).
- Acceptance:
  ```bash
  # в госте labwc стартует без "failed to connect ... wayland-0":
  WAYLAND_DISPLAY=wayland-0 weston-info 2>&1 | head -20   # или wl-info
  ```
  ```powershell
  adb logcat -s WaylandSession:V | Select-String 'session started|first frame'
  ```
  Ручная проверка: поле `Desktop` показывает первый кадр labwc
  (панель/окно), окно двигается, тач/клавиатура доходят. Скрипт:
  `modules/tests/on-device/check-wayland.sh` → `RESULT: PASS`.

## 7. Device test — владелец: `tests` (+ все выше)

- [ ] Прогон `modules/tests/CHECKLIST.md` сверху вниз на чистом rootfs
  (п.1–6) на минимум одном целевом устройстве (Android 13+; отдельно —
  проверка exec/mmap из filesDir и seccomp-политики вендора):
  `adb install -r`, install → provision → PTY bash → pacman-Q →
  `check-pacman.sh` (транзакция `pacman -Sy`/`-Q` в госте) → labwc →
  clipboard round-trip.
- [ ] Фиксировать каждую находку (лог `archbox-trap`, exit-коды,
  `NativeLoader.lastError`) в чеклист sign-off; найденные ломающиеся
  syscalls/пути — входом следующего витка п.5, а не молча в omit.
- Acceptance:
  ```bash
  adb logcat -c
  adb shell am start -n com.archbox.app/.app.MainActivity
  # все on-device скрипты зелёные в госте:
  sh check-bash.sh; sh check-pacman.sh; sh check-wayland.sh; sh check-net.sh
  ```
  Критерий закрытия M1: четыре `RESULT: PASS`, `pacman -Syu` в госте
  нативно (без proot) проходит, регресс unit-тестов 76/76.
