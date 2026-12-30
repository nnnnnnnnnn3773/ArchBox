# ArchBox — архитектура

Контракты и схемы будущего репозитория ArchBox (статус: M0 in progress).
Значения env/сокетов ниже сверены с модулями `guest-session`
(`GuestEnv.kt`) и `audio-bridge` (`AudioBridge.kt`) в рабочем дереве.

## Компоненты

| Компонент | Что делает | Где живёт |
| --- | --- | --- |
| Installer | Скачивает/проверяет (checksum) `tar.xz` rootfs, распаковывает (`commons-compress` + `xz`) во временный каталог, atomically переименовывает в `archroot/gen-N`, переключает активное поколение | Kotlin, модуль M2 |
| Guest session | Собирает env (`GuestEnv.build()`), выбирает активное поколение rootfs, запускает guest-процесс через native loader, следит за завершением | Kotlin (`com.archbox.session`) |
| Native loader / trap | Свой loader + `seccomp`-ловушка: открывает ELF из rootfs, даёт процессу guest view путей (rootfs-трансляция), эмулирует/пропускает нужные syscalls без privileged-операций. Это **compatмеханизм, не песочница** | Native (`.so` приложения) |
| Wayland host (`waylandcomp`) | Host compositor: принимает Wayland-клиентов гостя, рендерит поверхности в Android `Surface`, пробрасывает input | Vendored **read-only** копия из CronyX — в ArchBox её не правим; правки только в CronyX/upstream, потом re-vendor |
| Audio bridge | Host-терминатор PulseAudio-протокола: настоящий `pulseaudio` (Android-сборка, демон приложения) отдаёт звук в FIFO -> AAudio sink (`s16le`, 48 kHz, stereo). Гостю виден только `PULSE_SERVER` | Kotlin + native sink (M7) |
| UI / терминал | Compose-лаунчер, PTY-терминал (M3), окна Wayland-хоста | Kotlin/Compose |

## Data flow: запуск guest-программы

1. Пользователь выбирает программу в UI (или терминал даёт команду).
2. Guest session берёт **активное** поколение: `archroot/gen-N` (см. ниже),
   строит env через `GuestEnv.build()` (таблица ниже).
3. (Опционально, M7) Audio bridge стартует AAudio sink и добавляет
   `PULSE_SERVER=unix:<guestSocketPath>` в `extra` env.
4. Native loader открывает ELF гостя **из rootfs**, ставит ловушку и
   запускает процесс с собранным env. Пути гостя (`/usr/bin`, `/home/...`)
   транслируются в view поверх `gen-N`; `XDG_RUNTIME_DIR` — исключение,
   передаётся verbatim (см. таблицу).
5. Guest-процесс работает под **uid приложения**, без root и без VM.
6. Wayland-клиент гостя коннектится к `$XDG_RUNTIME_DIR/wayland-0`;
   host compositor показывает его поверхность на Android `Surface`,
   события ввода идут обратным путём (touch/key/mouse -> compositor -> клиент).
7. По завершении guest session фиксирует exit code/лог; при сбое запуска
   активное поколение не трогаем (откат — предыдущий `gen-N`).

## Environment variables (гостю)

| Переменная | Значение | Примечание |
| --- | --- | --- |
| `PATH` | `/usr/local/bin:/usr/bin:/bin` | Guest-absolute; транслирует native loader |
| `HOME` | `<rootfs>/home/archbox` (хостовый абсолютный путь) | `GuestEnv.homeOnHost()` от `homeInsideGuest=/home/archbox` |
| `TMPDIR` | `<rootfs>/tmp` | |
| `LANG` | `C.UTF-8` | |
| `WAYLAND_DISPLAY` | `wayland-0` | Имя сокета, **не путь** |
| `XDG_RUNTIME_DIR` | `<waylandRuntimeDir>` — абсолютный Android-путь | **Исключение: verbatim, без rootfs-префикса**, иначе сокета нет |
| `LD_PRELOAD` | shim path, если задан | Опционально |
| `ARCHBOX_ROOT` | `<rootfs>` (абсолютный) | Указатель на активное поколение |
| `DISPLAY` | `:0` | Опционально (X11-клиенты, M6) |
| `PULSE_SERVER` | `unix:<guestSocketPath>` | Опционально, из audio bridge (M7); без аудио не задаётся |
| `extra` (caller) | — применяется последним | Перебивает любые встроенные ключи |

Контракт для native loader: env применяется **verbatim**, включая
`XDG_RUNTIME_DIR`-исключение; `extra` имеет приоритет.

## Сокеты

| Сокет | Путь | Владелец |
| --- | --- | --- |
| Wayland | `$XDG_RUNTIME_DIR/wayland-0` (каталог передаёт app-shell в `GuestEnv.waylandRuntimeDir`) | `waylandcomp` (хост) |
| PulseAudio | хост: `<filesDir>/pulse/native`; гостю: `unix:<guestRuntimeDir>/pulse/native` | демон `pulseaudio` приложения (M7) |
| Pulse FIFO/log | `<filesDir>/pulse-out.fifo`, `<filesDir>/pulse.log` | audio bridge (хост) |
| D-Bus | `$XDG_RUNTIME_DIR/bus` | Только если поднимается guest session bus (не обязателен на M0–M3) |

Все сокеты — только в **app-private** каталогах. В shared storage — нельзя.

## Storage layout

```
<app filesDir>/
  archroot/
    gen-N/                 # rootfs целиком (usr/, etc/, tmp/, home/archbox/)
    gen-N.tmp-*/           # распаковка в процессе; в gen-N — только после checksum
    current                # указатель на активное поколение (installer, M2)
  pulse/native             # PulseAudio unix socket (хост)
  pulse-out.fifo, pulse.log
  pulseaudio               # Android-бинарь демона (M7-3, пока TODO)
  ... wayland runtime dir (waylandRuntimeDir): wayland-0 socket
```

Правила:

- Активное поколение никогда не перезаписывается на месте: новая версия
  rootfs — новый `gen-N`, затем переключение `current`; откат = вернуть
  предыдущий `gen-N`.
- Целевая схема: `home` переживает смену поколений — при обновлении
  `gen-N` домашний каталог переносится/линкуется как `/home/archbox`,
  чтобы апдейт rootfs не сносил конфиги пользователя. (Текущий дефолт
  `GuestEnv` — `HOME=<rootfs>/home/archbox` внутри поколения.)
- Распаковка `tar.xz`: отклонять абсолютные пути, `..` и symlink-escape
  (path traversal) — `commons-compress` сам от этого полностью не защищает.

## Security notes

- **Guest == app uid.** Никакого отдельного пользователя/смены uid внутри:
  guest-процесс может всё, что может само приложение (его `filesDir`,
  сеть по permission `INTERNET`, сокеты compositor/audio). Вредоносный
  пакет в rootfs ≡ вредоносное приложение.
- **Внутри гостя песочницы нет:** нет namespace-изоляции пользователя;
  seccomp trap — про совместимость, а не про защиту от гостя. Ставить в
  rootfs только доверенный софт; rootfs приравнен к коду приложения.
- **Chromium warning:** Chromium/Chrome/Electron ожидают свой sandbox
  (namespaces, отдельный uid, zygote). У нас uid гостя равен uid
  приложения, namespace-изоляции нет — такой Chromium нужно запускать с
  `--no-sandbox`, а это отключает его встроенную защиту. Не открывать
  недоверенные страницы/контент через guest-Chromium; его
  seccomp/zygote может также конфликтовать с нашим trap — тестировать
  отдельно, по умолчанию не считать поддерживаемым.
- Сокеты (`wayland-0`, `pulse/native`): любой, кто дотянулся до сокета,
  уже равен приложению по правам; `auth-anonymous` у Pulse допустим
  только потому, что сокет в app-private каталоге под тем же uid.
- Installer (M2): только checksum-проверенный tarball, без записи поверх
  активного поколения (см. выше); скачанное не исполнять до проверки.
