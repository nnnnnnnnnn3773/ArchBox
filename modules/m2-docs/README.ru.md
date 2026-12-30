# ArchBox

Arch Linux ARM (`aarch64`) внутри обычного Android-приложения — без root,
без VM и без эмуляции CPU. Гостевые программы — нативные `arm64-v8a`
процессы того же приложения под собственным loader'ом с seccomp-ловушкой
(path translation в rootfs view). Графика — вендоренный host Wayland
compositor `wnwayland` (копия из CronyX, оригинал не правится).

> Staging-копия от 2026-12-30 в `modules/m2-docs/`; после ревью становится
> корневым `README.md`. Полная (английская) версия: [README.md](README.md).

**Запиненный rootfs:** proot-distro `archlinux-aarch64-pd-v4.34.2.tar.xz`,
163 892 644 байт, SHA-256
`dabc2382ddcb725969cf7b9e2f3b102ec862ea6e0294198a30c71e9a4b837f81`
(`docs/pinned-rootfs.md`; `RootfsInstaller.kt:30-38`).

## Суть

- Rootfs живёт в `files/archroot/gen-N`, гость исполняется под uid приложения.
- Installer: скачивание с resume, SHA-гейт по пину выше, strip-1 распаковка
  `tar.xz`, поколения `gen-N` + атомарный `current`.
- Provisioning: файловые шаги (pacman.conf sandbox-ключи, mirrorlist,
  маска hwdb-хука, sudoers) уже выполняются внутри install.
- Движки PTY (`TermSession`), Wayland (`WaylandSession`), сессии гостя
  (`GuestSessionManager` + `NativeGuestLauncher`) и seccomp-trap Tier0 —
  код в дереве есть (см. «Статус»).

## Статус (2026-12-30)

**M0 готов, M1 integrated builds.** `versionName` ещё `0.1.0-m0`
(`app/build.gradle.kts:16`), `minSdk 26`, `target/compileSdk 34`,
только `arm64-v8a`, NDK `27.0.12077973`. Не релиз.

- [x] APK собирается: `app/build/outputs/apk/debug/app-debug.apk` —
  17 024 364 байт ≈ **16,2 MiB**.
- [x] Unit-тесты: **76/76** (`GuestEnvTest` 11 + `PathRewriteTest` 65;
  `app/build/test-results/testDebugUnitTest/TEST-*.xml`).
- [x] **Запуск проверен на устройстве:** V2352A, Android 16; скриншоты —
  `screenshots/archbox-start.png`, `screenshots/archbox-home.png`.
  Это проверка запуска/UI, а не гостевого e2e.
- [x] Подключено в `MainActivity`: host → installer (детект rootfs,
  install/retry/cancel, маппинг состояний с шагом Provisioning) —
  `app/.../app/MainActivity.kt`, `host/MainActivityHost.kt`,
  `host/ArchBoxHost.kt`.

Честно не подключено (остаток M1, [docs/M1-TODO.md](docs/M1-TODO.md)):

- [ ] Слоты терминала и desktop в `MainActivity` — плейсхолдеры:
  `TerminalPlaceholderContent` / `DesktopPlaceholderContent`
  (`host/MainActivityHost.kt:85-86`); модули терминала/desktop есть, но
  из UI недостижимы.
- [ ] Гостевые provision-команды (`pacman-key`, `useradd`, …) не
  исполняются в потоке: есть план и runner (`provision/`), нет вызова
  после `Ready`.
- [ ] Glass: только полупрозрачная заливка (`shell/theme/Glass.kt`),
  настоящий blur отложен до m1-glass fix (`modules/m1-glass-upgrade/`).
- [ ] Trap Tier0: код готов (`cpp/loader/trap.c`), на устройстве не тестирован.
- [ ] Device e2e install run не было: чистый install → provision →
  PTY bash → pacman → первый кадр labwc ещё предстоит.

## Сборка (этот ПК)

```powershell
# 1) Проверка тулчейна (read-only)
powershell -ExecutionPolicy Bypass -File .\doctor.ps1
# 2) Debug-сборка
.\assembleDebug.bat
# Результат: app\build\outputs\apk\debug\app-debug.apk
```

Unit-тесты без устройства: `.\gradlew.bat :app:testDebugUnitTest`.
Release: `.\assembleRelease.bat` (без подписи — unsigned).

## Документация

- [docs/architecture.md](docs/architecture.md) — архитектура, env/сокеты/storage, таблица «подключено / плейсхолдер».
- [docs/M1-TODO.md](docs/M1-TODO.md) — остаток M1 по порядку зависимостей.
- [docs/pinned-rootfs.md](docs/pinned-rootfs.md) — пин rootfs и процедура обновления.
- [docs/m1-trap.md](docs/m1-trap.md) — Tier0 trap: что реализовано, риски.
- [docs/licenses-audit.md](docs/licenses-audit.md) — аудит лицензий.
  **Публичный релиз запрещён до закрытия аудита.**
- Лицензия собственного кода приложения: **TBD владельцем** (файла `LICENSE` пока нет).

ArchBox не аффилирован с Arch Linux и Arch Linux ARM.
