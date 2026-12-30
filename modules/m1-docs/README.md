# ArchBox

Arch Linux ARM (`aarch64`) внутри обычного Android-приложения — без root,
без виртуальной машины и без эмуляции CPU. Гостевые программы — нативные
`arm64-v8a` процессы того же приложения, запускаемые собственным loader'ом
с `seccomp`-ловушкой (path translation в rootfs view). Графика — вендоренный
host Wayland compositor `wnwayland` (копия из CronyX, оригинал не правится).

Статус (`app/build.gradle.kts`, строки 7–21, 69–70): **M0 done, M1 in
progress**, `versionName 0.1.0-m0` (подъём версии ещё не сделан),
`minSdk 26`, `targetSdk/compileSdk 34`, только `arm64-v8a`,
NDK запинен `27.0.12077973`. Не релиз.

> Этот файл — staging-копия в `modules/m1-docs/`; после ревью становится
> корневым `README.md`.

## Статус по этапам

M0 (каркас) — готово, проверяемо артефактами текущего дерева:

- [x] Сборка `assembleDebug` проходит; `app/build/outputs/apk/debug/app-debug.apk`
  существует (16 745 813 байт, 2026-12-30) и содержит
  `lib/arm64-v8a/libarchbox.so`, `libarchpty.so`, `libarchloader.so`,
  `libarchshim.so`, `libarchaudio.so`, `libwnwayland.so`,
  `libwayland-server.so`, `libffi.so` (листинг APK; `app/src/main/cpp/CMakeLists.txt`).
- [x] Unit-тесты: **76 выполнений, 0 failures** — `GuestEnvTest` 11 +
  `PathRewriteTest` 65 (62 параметризованных кейса + 3), см.
  `app/build/test-results/testDebugUnitTest/TEST-*.xml` (`tests="11"/"65"`).
  Оговорка: тесты пинят *семантику* через референсные зеркала в тестовом
  source set (`app/src/test/.../GuestEnvTest.kt` KDoc, `ReferencePathRewrite.kt`),
  а не продакшн-классы напрямую.
- [x] Shell/Compose-каркас навигируем (Start/Linux/Desktop/Settings),
  `MainActivity` показывает `ArchBoxApp()` (`app/.../app/MainActivity.kt`).

M1 (интеграция движков в приложение) — в работе, по модулям в дереве есть:

- [x] Installer-движок: скачивание с resume, SHA-256/size-гейт, tar-slip-safe
  распаковка `tar.xz`, поколения `gen-N`, `current`-маркер
  (`app/.../installer/RootfsInstaller.kt`).
- [x] Provisioner (файловые шаги + дескрипторы гостевых команд)
  (`app/.../installer/Provisioner.kt`).
- [x] `GuestEnv` — чистый билдер env гостя с XDG_RUNTIME_DIR-исключением
  (`app/.../session/GuestEnv.kt`).
- [x] `GuestSessionManager` + интерфейс `GuestLauncher`
  (`app/.../session/GuestSessionManager.kt`).
- [x] Native loader/trap/shim: `libarchloader` (fork+exec ld-linux),
  `libarchshim` (path rewrite), seccomp-скелет (`app/src/main/cpp/loader/`).
- [x] PTY: `libarchpty` + `TermSession` (`app/src/main/cpp/pty.c`,
  `app/.../terminal/`).
- [x] Wayland host: `wnwayland` + `WaylandSession` с `SurfaceView`
  (`app/src/main/cpp/waylandcomp/`, `app/.../wayland/WaylandSession.java`).
- [x] Audio seam: `AudioBridge` + `libarchaudio` sink
  (`app/.../audio/AudioBridge.kt`, `app/src/main/cpp/audio/`).
- [ ] **Сквозная проводка в `MainActivity` отсутствует** (см. ниже).
- [ ] Rootfs SHA/URL не запинены: `DEFAULT_ROOTFS_URL` — `.invalid`-placeholder,
  `PINNED_ROOTFS_SHA256_HEX=""`, `PINNED_ROOTFS_SIZE_BYTES=-1`
  (`RootfsInstaller.kt`, строки 32–39).
- [ ] Trap Tier0: все ответы скелетные `-ENOSYS` (`loader/trap.c`).
- [ ] На устройстве не тестировалось (см. «Честно» ниже).

Остаток интеграции по порядку зависимостей — [docs/M1-TODO.md](docs/M1-TODO.md).

## Честно: что НЕ связано end-to-end и НЕ тестировано на устройстве

- `MainActivity` вызывает только `ArchBoxApp()` с дефолтами; комментарий в
  файле прямо говорит, что движки «wired during M1-M4 integration»
  (`app/.../app/MainActivity.kt`, строки 10–12). Слоты терминала и desktop —
  плейсхолдеры (`TerminalPlaceholderContent`, `DesktopPlaceholderContent` в
  `app/.../shell/TerminalScreen.kt` / `DesktopScreen.kt`).
- Никто не инстанцирует `RootfsInstaller`, `GuestEnv`, `TermSession`,
  `WaylandSession`, `AudioBridge` и не реализует `GuestLauncher` (grep по
  `app/src/main/java/com/archbox`: только определения классов/интерфейса).
  `NativeLoader.execGuest` никем не вызывается из Kotlin.
- PTY сейчас исполняет argv хостовым `execvp`, минуя guest-loader
  (`app/src/main/cpp/pty.c`, `forkExecOnPty`); PTY-bash через ld-linux —
  отдельная задача M1-TODO №4.
- Provisioning: `Provisioner` только *готовит* дескрипторы команд
  (`pacman-key --init/--populate`, `useradd`, `usermod --lock`); исполняет их
  будущий `GuestSessionManager.runProvisioningCommands` через ещё не
  реализованный `GuestLauncher` (`Provisioner.kt`, KDoc `guestCommands()`).
- Аудио: демон `pulseaudio` не запускается — `AudioBridge.start` честно
  возвращает `pulseDaemonStarted=false` до TODO(M7-3) (`AudioBridge.kt`).
- **На реальном устройстве не проверялось ничего**: ни exec из filesDir,
  ни seccomp-политика, ни первый кадр Wayland. On-device чеклисты лежат в
  `modules/tests/on-device/` (`check-bash.sh`, `check-pacman.sh`,
  `check-wayland.sh`) и не прогонялись.

## Что это / что это не это

- **Это:** Arch ARM rootfs в `files/archroot/gen-N`, native guest-процессы
  под uid приложения, Wayland-хост на Android `Surface`, PTY-терминал.
- **Не это:** не эмулятор и не VM, не PRoot (свой loader + seccomp trap),
  не песочница (см. Security в [docs/architecture.md](docs/architecture.md)).

## Быстрая сборка (этот ПК)

Скрипты лежат в корне проекта и в `modules/build-scripts/` (сами находят
корень). Тулчейн запинен на `D:\procect vscode\sdkkkk` (паттерн CronyX,
оригинал не трогается).

```powershell
# 1) Проверка тулчейна (read-only)
powershell -ExecutionPolicy Bypass -File .\doctor.ps1
# 2) Debug-сборка
.\assembleDebug.bat
# Результат: app\build\outputs\apk\debug\app-debug.apk
```

Release: `.\assembleRelease.bat` (подпись не заведена — собирается unsigned).

Unit-тесты (JVM, без устройства):

```powershell
.\gradlew.bat :app:testDebugUnitTest
```

| Компонент | Значение / путь |
| --- | --- |
| JDK 17 (Temurin 17.0.2) | `D:\procect vscode\sdkkkk\jdk-17.0.2` |
| Android SDK | `D:\procect vscode\sdkkkk\android-sdk` (`compileSdk 34`) |
| NDK | `27.0.12077973` (запинен в `app/build.gradle.kts`) |
| CMake | `<sdk>\cmake\3.22.1` |
| Gradle / AGP / Kotlin | 8.10.2 / 8.1.1 / 2.2.21 (wrapper + `gradle/libs.versions.toml`) |

## Архитектура (кратко)

```
host (MainActivity/ArchBoxApp) --[не подключено, M1]-->
  installer -> session(GuestEnv+GuestLauncher) -> loader/pty -> guest bash/labwc
guest Wayland client -> $XDG_RUNTIME_DIR/wayland-0 -> wnwayland -> SurfaceView
```

Детали и таблицы env/сокетов/storage, сверенные с интегрированным деревом:
[docs/architecture.md](docs/architecture.md).

## Roadmap (summary, план `C:\Users\User\.opencode\plan\arch-linux-android-final-plan.md`)

| Этап | Содержание | Статус |
| --- | --- | --- |
| M0 | Каркас Gradle/Compose, APK arm64, build scripts | **done** (76 unit-тестов, APK собирается) |
| M1 | Сквозная интеграция: installer→provision→PTY bash→trap Tier0→labwc | **in progress** ([docs/M1-TODO.md](docs/M1-TODO.md)) |
| M2 | Installer/жизненный цикл rootfs как продукт | движок есть, не подключён |
| M3 | Терминальный продукт | PTY есть, не подключён |
| M4 | Wayland desktop MVP (labwc первый кадр) | host есть, не подключён |
| M5 | GPU Turnip/dmabuf | не начато |
| M6 | systemd в госте | не начато |
| M7 | Аудио PulseAudio→AAudio | sink-seam есть, демон TODO |

## Документация и лицензии

- [docs/architecture.md](docs/architecture.md) — архитектура и контракты.
- [docs/M1-TODO.md](docs/M1-TODO.md) — чеклист остатка M1 по зависимостям.
- [docs/licenses-audit.md](docs/licenses-audit.md) — аудит сторонних
  компонентов. **Публичный релиз запрещён до завершения аудита.**
- Код приложения: лицензия **TBD владельцем** (файла `LICENSE` пока нет).

ArchBox не аффилирован с Arch Linux и Arch Linux ARM.
