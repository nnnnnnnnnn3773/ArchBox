# ArchBox

Arch Linux ARM (`aarch64`) внутри обычного Android-приложения — без
root, без VM, без эмуляции CPU. Гостевые программы — нативные
`arm64-v8a` процессы того же приложения; графика — вендоренный host
Wayland compositor `wnwayland` (копия из CronyX, оригинал не правится).

> Staging-копия от 2026-12-30 в `modules/m3-docs/`; после ревью
> становится корневыми `README.md` и `docs/`. Документы — на русском.

**Запиненный rootfs:** proot-distro `archlinux-aarch64-pd-v4.34.2.tar.xz`,
163 892 644 байт, SHA-256
`dabc2382ddcb725969cf7b9e2f3b102ec862ea6e0294198a30c71e9a4b837f81`
(`app/src/main/java/com/archbox/installer/RootfsInstaller.kt:30-38`;
процедура пина — [docs/pinned-rootfs.md](docs/pinned-rootfs.md)).

## Статус (2026-12-30)

**Rootfs ставится на устройство из запинного proot-distro; запуск
гостя через `execve(ld-linux)` блокирует SIGSYS; замена — manual-map
загрузчик, в работе M3.**

- Корень блокера доказан на устройстве (vivo V2352A): гость умирает
  `status=159`, даже когда собственный seccomp-фильтр отключён.
  Причины: сброс SIGSYS-обработчика на `execve` при переживающем
  фильтр (`app/src/main/cpp/loader/trap.c:186-192`) и платформенный
  seccomp Android под границей execve. Решение и milestones M3a–M3d —
  [docs/manual-map-design.md](docs/manual-map-design.md).
- Вехи M1 по коду закрыты: pin (`RootfsInstaller.kt:30-38`), strip-1
  (`RootfsInstaller.kt:100,910-911`), sandbox-ключи и hwdb-маска
  (`installer/Provisioner.kt:37,40`), RU (`res/values-ru/strings.xml`,
  `locale/AppLocale.kt`), слоты терминала и desktop подключены
  (`app/MainActivity.kt:118-142`), hook гостевого provisioning в
  инсталляторе есть (`RootfsInstaller.kt:87-94,393-405`).
  Детали и остатки — [docs/M1-TODO.md](docs/M1-TODO.md).

## Два репозитория

```
ArchBox (этот репозиторий, Android-приложение)
 ├─ app/: установщик качает запинный rootfs-тарбол, лоадер/trap/shim,
 │        PTY-терминал, Wayland-хост, UI
 └─ зависимость только на опубликованный ассет (URL+SHA запинены в коде)

ArchBox-rootfs (отдельный репозиторий; в этом дереве его нет)
 ├─ сборка собственного Linux-образа, который заменит внешний тарбол
 └─ GitHub Actions: arm64-раннер собирает образ нативно под aarch64,
    x86-раннер — кросс-сборка/верификация образа
```

Локальная папка `rootfs-scripts/` намеренно не коммитится в ArchBox —
она остаётся только для разработки, сборка живёт в ArchBox-rootfs
(`.gitignore:17-19`). До готовности собственного образа приложение
ставит запинный proot-distro тарбол выше; смена источника — только
перепиновкой URL+SHA+size в одном месте, тестами пина
(`InstallerPinTest`) и полным e2e (§«Не сделано»).

## Что подключено, что нет (честный список)

Подключено в точке входа `MainActivity` (`:63`, слоты `:118-142`):

- [x] Host ↔ installer: детект rootfs, install/retry/cancel, маппинг
  состояний с шагом Provisioning (`host/MainActivityHost.kt:198-204`,
  `host/ArchBoxHost.kt:389`).
- [x] Installer: resume-качка, SHA-256/size-гейт по пину, strip-1
  распаковка, поколения `gen-N` + атомарный `current`;
  файловый provisioning внутри install (`RootfsInstaller.kt:385-389`).
- [x] Слоты терминала и desktop вместо плейсхолдеров: PTY-сессия
  стартует после детекта (`MainActivity.kt:97-113,279-305`),
  desktop-стартер гостя — там же (`:166-220`).
- [x] RU: ресурсы `values-ru` + выбор языка (`locale/AppLocale.kt`,
  применение в `MainActivity.kt:79-81`).

**Не сделано / заблокировано** (полный чеклист — [docs/M1-TODO.md](docs/M1-TODO.md)):

- [ ] Гостевой запуск: `execve(ld-linux)` умирает SIGSYS даже без
  нашего фильтра; manual-map загрузчик в работе
  ([docs/manual-map-design.md](docs/manual-map-design.md): M3a `true` →
  M3b bash → M3c pacman → M3d labwc первый кадр). Пока сессия не
  поднялась, слот терминала показывает плейсхолдер
  (`MainActivity.kt:126-128`) — это честно, а не «почти работает».
- [ ] Гостевые provision-команды не исполняются в потоке: hook в
  инсталляторе готов (`RootfsInstaller.kt:87-94,393-405`), но фабрика
  хоста его не ставит — `createArchBoxHost` передаёт дефолтный
  `InstallerConfig()` с `null`-hook'ом
  (`host/MainActivityHost.kt:185-204`). Плюс пункт зависит от M3.
- [ ] Device e2e install из **собственного** obrazu (ArchBox-rootfs)
  ещё не было; гостевой прогон целиком (provision → bash → pacman →
  labwc → буфер) не случался.
- [ ] Glass UI — только полупрозрачная заливка
  (`shell/theme/Glass.kt:83-121`); настоящий `RenderEffect`-блюр
  отложен до m1-glass fix.
- [ ] Trap Tier0 на устройстве не протестирован; его device-smoke
  перенесён на manual-map путь (M1-TODO п. 5).

## Что это / чем не является

- **Это:** Arch ARM rootfs в `files/archroot/gen-N`, гость под uid
  приложения собственным лоадером с seccomp-trap, Wayland-хост на
  Android `Surface`, PTY-терминал.
- **Не это:** эмулятор или VM; не PRoot (свой лоадер + trap; proot —
  только временный fallback по точке решения M3a,
  [manual-map-design.md](docs/manual-map-design.md) §6); не песочница
  (см. Security в [docs/architecture.md](docs/architecture.md)).

## Сборка (этот ПК)

```powershell
# 1) Проверка тулинга (read-only)
powershell -ExecutionPolicy Bypass -File .\doctor.ps1
# 2) Debug-сборка -> app\build\outputs\apk\debug\app-debug.apk
.\assembleDebug.bat
# Юнит-тесты (JVM, без устройства)
.\gradlew.bat :app:testDebugUnitTest
```

| Компонент | Значение |
| --- | --- |
| JDK / Android SDK / NDK | локальный SDK пиннится в `app/build.gradle.kts` (NDK `27.0.12077973`, compileSdk 34) |
| Gradle / AGP / Kotlin | 8.10.2 / по wrapper в `gradle/libs.versions.toml` |

## Документация

- [docs/architecture.md](docs/architecture.md) — архитектура, env/сокеты/хранилище.
- [docs/M1-TODO.md](docs/M1-TODO.md) — чеклист остатков по зависимостям.
- [docs/manual-map-design.md](docs/manual-map-design.md) — SIGSYS-блокер и manual-map (M3).
- [docs/m1-trap.md](docs/m1-trap.md) — Tier0-ответы trap-codes.
- [docs/pinned-rootfs.md](docs/pinned-rootfs.md) — запинный rootfs и процедура обновления пина.
- [docs/licenses-audit.md](docs/licenses-audit.md) — аудит лицензий.
  **Публичный релиз запрещён, пока аудит не закрыт.**
- Лицензия приложения: **TBD by owner** (`LICENSE` пока нет).

ArchBox не аффилирован с Arch Linux и Arch Linux ARM.
