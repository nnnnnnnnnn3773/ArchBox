# M1-TODO — оставшиеся работы, по порядку зависимостей

Обновлено 2026-12-30 (staging-копия в `modules/m3-docs/`). Факты —
из интегрированного дерева `E:\linux arm\app\src\main\` и устройства,
как прочитано 2026-12-30. Пункты идут сверху вниз: следующий не
начинать, пока предыдущий не зелёный. Команды приёмки — с каждым
пунктом; на устройстве — скрипты `modules/tests/on-device/`.
Блокер запуска гостя и его замена — [manual-map-design.md](manual-map-design.md).

## Сводка статусов

| # | Пункт | Состояние |
| --- | --- | --- |
| 1 | Pin rootfs SHA/size/URL | ✅ done (код + живая сверка) |
| 1b | Strip-1 тарбола | ✅ done (код) |
| 1c | hwdb-маска + sandbox-ключи pacman | ✅ done (код; приёмка на устройстве — в #7) |
| 2 | Подключение installer в хосте | ✅ done |
| 2b | RU (локализация + выбор языка) | ✅ done (код; хардкод-строки Compose — остаток, см. ниже) |
| 3 | Исполнение гостевых provision-команд в потоке | ⬜ осталось: hook-код готов, фабрика хоста его не ставит |
| 4 | PTY bash + слот терминала | ✅ слот подключён; ⬜ гостевой запуск ждёт manual-map (M3b) |
| 5 | Trap Tier0-ответы | ✅ код; ⬜ device-smoke перенесён на manual-map путь |
| 6 | Desktop labwc первый кадр + слот | ✅ слот подключён; ⬜ первый кадр ждёт гостевого запуска (M3d) |
| 6b | Настоящий blur в Glass | ⬜ отложен до m1-glass fix |
| 7 | Device e2e install | ✅ install с запинного proot-distro на устройстве; ⬜ e2e install из **своего** образа + гостевой прогон целиком |
| 8 | Manual-map загрузчик | ⬜ в работе: M3a true / M3b bash / M3c pacman / M3d labwc — [manual-map-design.md](manual-map-design.md) §5 |

## 1. Pin rootfs — ✅ DONE — владелец: `installer`

- [x] Запинено в `app/.../installer/RootfsInstaller.kt:30-38`:
  `DEFAULT_ROOTFS_URL` = версионный ассет proot-distro v4.34.2
  `archlinux-aarch64-pd-v4.34.2.tar.xz` (никогда не `latest`),
  `PINNED_ROOTFS_SHA256_HEX` =
  `dabc2382ddcb725969cf7b9e2f3b102ec862ea6e0294198a30c71e9a4b837f81`,
  `PINNED_ROOTFS_SIZE_BYTES` = `163_892_644`. Источник —
  `docs/pinned-rootfs.md`; живая ре-верификация 2026-12-30 пройдена.
- [x] Unpinned-конфиг фейлится closed по дизайну
  (`RootfsInstaller.kt:105-114`); дефолты проходят pin сам.

### 1b. Strip-1 — ✅ DONE (код)

- [x] `InstallerConfig.stripFirstComponent = true`
  (`RootfsInstaller.kt:100`), применяется при распаковке
  (`stripFirstComponentIfNeeded` `:910-911`, сама функция `:1253-1254`).
  Устаревший no-strip текст в `docs/m1-research-report.md` §2.4
  перекрыт этим.

### 1c. hwdb + sandbox — ✅ DONE (код; доказательство на устройстве — в #7)

- [x] Sandbox: `pacmanOptions = DisableSandboxFilesystem,
  DisableSandboxSyscalls` (`installer/Provisioner.kt:37`). Голые ключи
  без `= yes` — приемлемость ещё доказывается `pacman -Syu` на
  устройстве (#7/M3c), как и прежде.
- [x] hwdb-маска по настоящему пути
  `usr/share/libalpm/hooks/25-systemd-hwdb.hook` (`Provisioner.kt:40`;
  неверные пути из research §1.5 перекрыты).
- [x] Файловые шаги внутри install: `provisioner.apply` под
  `config.runProvisioning` (`RootfsInstaller.kt:385-389`).

## 2. Подключение installer в хосте — ✅ DONE — владелец: `shell` (host) + `installer`

- [x] Живой хост в точке входа: `MainActivity` создаёт
  `createArchBoxHost(applicationContext)` (`app/MainActivity.kt:63`).
- [x] Фабрика инсталлятора с `stateListener → host.onEngineInstallerState`
  (`host/MainActivityHost.kt:198-204`).
- [x] Маппинг `InstallerState → InstallerUiState` с шагом
  «Provision rootfs» (`host/ArchBoxHost.kt:389`, `InstallerUiStateMapper`),
  detect/install/retry/cancel подключены.

### 2b. RU — ✅ DONE (код)

- [x] Ресурсы: `app/src/main/res/values-ru/strings.xml` есть; выбор
  языка RU/EN/System — `locale/AppLocale.kt:16-17,60`, применяется в
  `attachBaseContext` (`app/MainActivity.kt:79-81`).
- [ ] Остаток (не блокер): хардкод-строки Compose не затронуты
  `AppLocale` (прямо сказано в `AppLocale.kt:47-49`) — перевод
  выносится в `strings.xml` постепенно; в UI-документации не
  утверждать, что весь шелл уже локализован.

## 3. Гостевые provision-команды в потоке — ⬜ ОСТАЛОСЬ — владелец: `session` (+ `native-loader`, `host`)

- [x] Hook-код готов: `InstallerConfig.guestProvisioningHook`
  (`RootfsInstaller.kt:87-94`, `null` = старое поведение) вызывается
  после файловых шагов и **до** флипа маркера `current` (`:393-405`,
  флип `:408-422`); `false`/throw отбрасывает новое поколение.
  Тест есть: `RootfsInstallerGuestHookTest` (`app/src/test/.../tests/`).
- [ ] **Hook не ставится фабрикой хоста:** `createArchBoxHost`
  (`host/MainActivityHost.kt:185-204`) строит `InstallerConfig()`
  по умолчанию, где hook — `null` (`RootfsInstaller.kt:94`), и
  прокидывает его в `RootfsInstaller(filesDir, config, stateListener)`
  (`MainActivityHost.kt:199-203`). Работа: в фабрике передать config
  с hook'ом, который в госте исполняет порядок из
  `Provisioner.guestCommands()` (`Provisioner.kt:190-214`:
  `pacman-key --init` → `pacman-key --populate <keyring>` → `useradd`
  → `usermod --lock`) через runner
  (`provision/ProvisionExecutor.kt`, `GuestSessionManager`).
- [ ] Зависимость: hook исполняется в госте, а гостевой запуск сейчас
  блокирует SIGSYS на `execve(ld-linux)` — функционально пункт
  закрывается только после manual-map M3a/M3b
  ([manual-map-design.md](manual-map-design.md) §1, §5).
  Записывать установку hook'а раньше — можно, зелёной приёмки без
  M3 не будет.
- Приёмка (в госте, после M3):
  ```bash
  pacman-key --list-keys   # виден ключ archlinuxarm
  id archbox               # группа wheel, домашний каталог /home/archbox
  sudo -n true             # беспарольный sudo из sudoers.d/archbox
  ```
  На хосте: каждый exit-код 0 по порядку; ненулевой останавливает
  поток и диагностируется через `NativeLoader.lastError()`.

## 4. PTY bash + слот терминала — ✅ слот / ⬜ запуск — владелец: `terminal` (+ `native-loader`, M3)

- [x] **Слот подключён:** `MainActivity` передаёт `terminalContent`
  (`app/MainActivity.kt:118-129` → `TerminalHost`), сессия стартует
  сама после детекта rootfs (`:97-113`), строится в
  `startGuestShell` (`:279-305`) из `GuestEnv` (`:290-293`).
  Пока сессия `null`, UI честно показывает плейсхолдер (`:126-128`).
- [ ] Гостевой путь PTY должен идти через manual-map загрузчик
  (M3b), а не через `execve(ld-linux)`: текущий нативный путь —
  `cpp/loader/loader.c:360-363`, он блокируется SIGSYS (§1
  manual-map-design). Владельческий пункт M3b, не отдельная работа.
- [ ] Shim-доставка под manual-map: `shimPath` в `GuestEnv`
  (`session/GuestEnv.kt:31,55`) при старте шелла не выставляется
  (`MainActivity.kt:290-293` — без `LD_PRELOAD`); решить путь
  `libarchshim.so` (CMake `cpp/CMakeLists.txt:38`, библиотека,
  не исполняемый файл) и `ARCHBOX_EXEMPT_PREFIX=<filesDir>/.wayland-rt`.
- Приёмка: команды manual-map M3b (`echo hello; id; /usr/bin/id`,
  `check-bash.sh → RESULT: PASS`) + регрессия юнитов:
  ```powershell
  .\gradlew.bat :app:testDebugUnitTest
  ```

## 5. Trap Tier0 — ✅ КОД / ⬜ НЕ ПРОТЕСТИРОВАН НА УСТРОЙСТВЕ — владелец: `native-loader`

- [x] Tier0 в дереве: `cpp/loader/trap.c`, `arch_trap_install` (`:1495`),
  таблица ответов и дизайн — `docs/m1-trap.md:16-41`.
- [x] Осознанное отступление от исходного Tier0-плана: identity-
  семейство **убрано из фильтра** — на устройстве trapping getuid
  убивал `/bin/true` SIGSYS (159) из-за сброса обработчика на execve
  (`trap.c:186-192`). Остались filter-only ERRNO-ответы
  (`trap.c:1433-1448`); handler-ответы identity остаются в коде для
  shim/manual-map пути.
- [ ] Device-smoke перенесён на manual-map: после M3a прогнать гостевые
  `id`, `uname -a`, `capsh --print`, setuid-дропы, старт `pacman -Syu`;
  следить за строками `archbox-trap nr=` — тихий no-op при недоступном
  seccomp (`trap.c:1555-1564`) это дефект окружения, не успех.
  Трап-установка до `execve` и конструктором shim описана в
  `docs/m1-trap.md:169-173`.
- Оставшиеся TODO из `docs/m1-trap.md:39-41` (не блокеры Tier0):
  `mknod/mknodat` по-прежнему `-ENOSYS`; fake-success `mount` для
  guest-local tmpfs; эмуляция `clone3`.

## 6. Desktop labwc + слот — ✅ слот / ⬜ первый кадр — владелец: `wayland` (+ manual-map, M3d)

- [x] **Слот подключён:** `desktopSurfaceContent → DesktopHost`
  (`app/MainActivity.kt:130-137`), тулбар — клавиатура/буфер/
  фулскрин/kill (`:138-141`, тела `:222-271`), гостевой старт —
  `startGuestDesktop` (`:166-220`, env через `GuestEnv.build()`
  `:197-201` с `waylandRuntimeDir` из `GuestDesktopStarter`).
- [ ] Первый кадр — после manual-map (M3d). Замечание к текущему
  стартеру: он запускает `dbus-launch --exit-with-session labwc`
  (`MainActivity.kt:203-207`), а research фиксирует прямой exec
  `/usr/bin/labwc` без `labwc.service`
  (`docs/m1-research-report.md` §1.6) — при приёмке M3d решить,
  нужен ли dbus-launch-обёртка конкретике wlroots, задокументировать.
- Приёмка — manual-map M3d: лог `session started|first frame`,
  `weston-info` по сокету, ручная проверка окна/touch/клавиатуры,
  `check-wayland.sh → RESULT: PASS`.

### 6b. Glass настоящий блюр — ⬜ ОТЛОЖЕН до m1-glass fix

- [ ] Интегрированный glass (`shell/theme/Glass.kt:83-121`,
  `liquidGlass`) — только полупрозрачная заливка + бордер + блик,
  `RenderEffect`-блюра в теме нет. Настоящий блюр — только в staging
  `modules/m1-glass-upgrade/`, не интегрирован; не утверждать блюр в
  UI-доках до его приземления и проверки на устройстве.

## 7. Device e2e install — ✅ запинный образ / ⬜ свой образ + гостевой прогон

- [x] Install на устройстве с запинного proot-distro тарбола доходит
  до `Ready` (pin/strip/файловый provisioning — §1, §1b, §1c).
- [ ] **E2E install из собственного образа** (ArchBox-rootfs, см.
  README «Два репозитория»): чистый инсталл → provision-хук (#3) →
  PTY bash (M3b) → `pacman` → labwc первый кадр (M3d) → буфер обмена.
  Гостевой прогон целиком на устройстве ещё не случался — блокируется
  manual-map (#8).
- [ ] Каждая находка (trap-лог, exit-коды, `NativeLoader.lastError()`)
  записывается в sign-off; ломающие syscall/пути уходят в следующую
  итерацию #5, а не молча опускаются. Скрипты:
  `modules/tests/on-device/check-bash.sh`, `check-pacman.sh`,
  `check-wayland.sh`, `check-net.sh`.
- Приёмка:
  ```bash
  adb logcat -c
  adb shell am start -n com.archbox.app/.app.MainActivity
  sh check-bash.sh; sh check-pacman.sh; sh check-wayland.sh; sh check-net.sh
  ```
  M1 закрывается, когда все четыре напечатают `RESULT: PASS`,
  `pacman -Syu` идёт нативно и юниты остаются зелёными.

## 8. Manual-map загрузчик — ⬜ В РАБОТЕ (M3) — владелец: `native-loader`

Полный дизайн, риски и fallback proot — 
[manual-map-design.md](manual-map-design.md). Кратко:

- [ ] M3a: `/usr/bin/true` через manual-map, `status=0` в
  `LoaderProbeManual` (§5 дизайна).
- [ ] M3b: bash в PTY + внешний `/usr/bin/id` (re-entry при гостевом
  `execve`, §2 дизайна).
- [ ] M3c: `pacman -Q`/`pacman -Sy` старт транзакции.
- [ ] M3d: labwc первый кадр.
- [ ] Точка решения по proot-fallback — после M3a (дизайн §6).
