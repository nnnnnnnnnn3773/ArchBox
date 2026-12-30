# ArchBox

Arch Linux ARM (`aarch64`) внутри обычного Android-приложения — в стиле
PocketNT: без root, без виртуальной машины и без эмуляции CPU.
Гостевые программы — нативные `arm64-v8a` процессы того же приложения,
запускаемые собственным loader'ом с `seccomp`-ловушкой (path translation
в rootfs view + совместимость syscalls). Графика — собственный host —
Wayland compositor (vendored `waylandcomp`).

Статус: **M0 in progress** (`versionName 0.1.0-m0`, `minSdk 26`,
`targetSdk/compileSdk 34`, только `arm64-v8a`). Не релиз.

> Этот файл лежит в `modules/docs-brand/` и рассчитан стать корневым
> `README.md` будущего отдельного репозитория ArchBox.

## Что это / что это не это

- **Это:** Arch ARM rootfs в `files/archroot/gen-N`, native guest-процессы
  под uid приложения, Wayland-хост на Android `Surface`, терминал и
  (позже) аудио-мост через AAudio.
- **Не это:** не эмулятор и не VM (CPU не эмулируется — ABI совпадает),
  не PRoot (свой loader + seccomp trap, не ptrace), не контейнер с
  изоляцией (см. Security в [docs/architecture.md](docs/architecture.md)).

## Быстрая сборка (этот ПК)

Скрипты лежат в `modules/build-scripts/` (в будущем репо — в корне,
путь к корню проекта они определяют сами).

```powershell
# 1) Проверка тулчейна (ничего не пишет)
powershell -ExecutionPolicy Bypass -File .\modules\build-scripts\doctor.ps1
# 2) Debug-сборка
.\modules\build-scripts\assembleDebug.bat
# Результат: app\build\outputs\apk\debug\app-debug.apk
```

Release: `modules\build-scripts\assembleRelease.bat`
(подпись пока не заведена — собирается unsigned, см. build-scripts README).

Закреплённый тулчейн на этой машине (пинятся версии, не «latest»):

| Компонент | Значение / путь |
| --- | --- |
| JDK 17 (Temurin 17.0.2) | `D:\procect vscode\sdkkkk\jdk-17.0.2` |
| Android SDK | `D:\procect vscode\sdkkkk\android-sdk` (`platforms\android-34` есть, `compileSdk 34`) |
| NDK | `27.0.12077973` в `<sdk>\ndk\27.0.12077973` (запинен в `app\build.gradle.kts`; рядом лежит 27.2 — не пинить) |
| CMake | `<sdk>\cmake\3.22.1` |
| Gradle / AGP / Kotlin | 8.10.2 / 8.1.1 / 2.2.21 (wrapper + `gradle\libs.versions.toml`) |

Запасное зеркало (не запинено, без правки `build.gradle` не использовать):
`C:\Users\User\mr-toolchain\` (`jdk17`, `android-sdk`, `ndk-root` r30).
Дефолтный `%LOCALAPPDATA%\Android\Sdk` на этой машине неполный
(только `platform-tools`) — не использовать.

## Архитектура (кратко)

```
Android app (uid приложения, без root)
+--------------------------------------------------------------+
| UI (Compose)            |  Installer      |  Guest session   |
|  лаунчер, терминал      |  tar.xz ->       |  GuestEnv: env,  |
|                         |  archroot/gen-N  |  HOME/TMPDIR...  |
+-------------------------+------------------+------------------+
| Native loader + seccomp trap: ELF из rootfs, guest path view |
| Wayland host (waylandcomp, vendored)  <->  Android Surface   |
| Audio bridge: PulseAudio (host) -> AAudio sink               |
+--------------------------------------------------------------+
| Guest: Arch ARM aarch64 процессы (тот же uid, что у приложения)|
+--------------------------------------------------------------+
```

Детали: [docs/architecture.md](docs/architecture.md) — компоненты,
data flow запуска, env vars, сокеты, storage layout, security notes.

## Roadmap (summary)

| Этап | Содержание |
| --- | --- |
| M0 | Каркас: Gradle/Compose, APK `arm64`, иконка, build scripts (**in progress**) |
| M1 | Native loader + seccomp trap: первый guest-бинарь из rootfs |
| M2 | Installer: rootfs `tar.xz` -> `archroot/gen-N`, checksum, откат поколений |
| M3 | Guest session + терминал (PTY): shell в rootfs |
| M4 | Wayland host (`waylandcomp` vendored): первое guest-окно на Surface |
| M5 | GPU: Mesa/Turnip + AdrenoTools, рендер guest-клиентов |
| M6 | Desktop/input: клавиатура/мышь/touch, clipboard, X11-клиенты |
| M7 | Audio bridge: host PulseAudio + AAudio sink (`PULSE_SERVER`) |

## Документация и лицензии

- [docs/architecture.md](docs/architecture.md) — архитектура и контракты.
- [docs/licenses-audit.md](docs/licenses-audit.md) — аудит сторонних
  компонентов. **Публичный релиз запрещён до завершения аудита.**
- Код приложения: лицензия **TBD владельцем** (файла `LICENSE` пока нет);
  до выбора лицензии репозиторий не публиковать как open source.

ArchBox не аффилирован с Arch Linux и Arch Linux ARM.
