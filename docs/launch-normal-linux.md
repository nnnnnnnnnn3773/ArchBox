# Запуск нормального десктопа (KDE Plasma, Wayland) — чеклист первых проб

Статус на момент написания: телефон отключён от adb, документ — план первой
сессии после подключения. Каждое утверждение опирается на прочитанные файлы
(ссылки с номерами строк); неопределённое помечено **«проверить»**.
Телефон сейчас: пин в приложении — kde-релиз (см. §2.1).

Срочно важные расхождения с ранее озвученными планами (найдены чтением кода,
подробности в §3):

1. `arch_guest_untranslate_path` реализован в `manualmap/pathtrap.c:583`, но
   **нигде не вызывается** — поиск по `app/src/main/cpp` даёт только
   определение и декларацию в `pathtrap.h:155`. Отдельного trap-обработчика
   `getcwd` в `loader/trap.c` нет (grep по `getcwd` — 0 совпадений).
2. `g_pt_cfg.host_exe = NULL` жёстко зашит в `loader/trap.c:2537` —
   `/proc/self/exe` отдаёт хостовый лоадер, как и было известно.
3. В `MainActivity.startGuestDesktop` уже есть **живая проводка**
   `DesktopHost.sessionStarter → dbus-launch labwc` (не только дескриптор),
   но нет ни weston-fallback, ни `WLR_BACKENDS`/`WLR_RENDERER`/
   `LIBGL_ALWAYS_SOFTWARE` в env.
4. SysV-shim из SteamDroid-порта фактически **есть в дереве**
   (`cpp/sysv/sysv_shim.c`, собирается как `archsysvshim`,
   `cpp/CMakeLists.txt:59-65`), но не деплоится в гостя: комментарий там же —
   «guest deployment needs a glibc-linked build», а `GuestEnv.shimPath`
   (`session/GuestEnv.kt:31,55`) нигде в приложении не выставляется.
5. `docs/pinned-rootfs.md` устарел и противоречит дереву: он описывает
   proot-distro пин «staging only, not wired in», тогда как актуальный пин —
   в `installer/RootfsInstaller.kt:33-41` (kde-релиз ArchBox-rootfs).
   Доверять `.kt`, не `.md`.
6. `patches/INDEX.md` в репозитории сборки образа тоже частично устарел:
   он утверждает «current build-rootfs.sh has no such flag» про
   `--with-kgal-mesa` (`patches/INDEX.md:111-112`), но флаг в
   `build-rootfs.sh` уже есть (`build-rootfs.sh:17,38,416-484`).

---

## 1. Уже работает на устройстве

Доказано на устройстве ранее (факты из постановки задачи; ниже — где это
подтверждается кодом):

- Manual-map загрузчик запускает гостевых bash/coreutils без `execve`
  гостевого ld.so. Причина, по которой без manual-map нельзя, —
  `docs/manual-map-design.md:9-43` и `docs/ldso-startup-traps.md:108-134`
  (гибнет `set_robust_list` nr 99 из `__tls_init_tp`, до конструкторов
  LD_PRELOAD). Реализация: `cpp/CMakeLists.txt:53` (`archmanual` =
  `manualmap/map_load.c` + `manualmap/pathtrap.c` + `loader/trap.c`);
  Kotlin-контракт — `ManualLoader.kt:61-92`.
- Терминал приложения (`terminal/TermSession.kt`) даёт живой промпт: PTY +
  ручной запуск в ребёнке через `ManualLoader.execMappedSession` с
  `setsid`/`TIOCSCTTY`/`chdir(cwd)` (`TermSession.kt:190-254`,
  `ManualLoader.kt:73-92`). Условие ветки manual-map там жёсткое: argv вида
  `<rootfs>/lib/ld-linux-aarch64.so.1 --library-path … <rootfs><prog> …`
  (`TermSession.kt:207-222`); всё остальное уходит в хостовый
  `forkExecOnPty`.
- Guest `execve` детей работает (перезапуск ld.so-direct в том же процессе):
  перехват в `trap.c` (`handle_execve`, `trap.c:1500-1508` и далее);
  weak-link `arch_manual_reexec_guest` объявлен в `trap.c:384-388`.
- Pathtrap переводит пути: `ls /`, `/etc/os-release`, `test -e` работают.
  Реализация перевода — `manualmap/pathtrap.c` +
  `loader/trap.c:1325-1498` (`handle_path_single/double`, `handle_symlinkat`).
  Pathtrap linked **только** в manual-map сборку; в `archloader`/`archshim`
  weak-символы NULL ⇒ passthrough (`trap.c:379-395`, `CMakeLists.txt:32-42,53`).
- Identity uid=0/uname фейкаются через trap (Tier-0 таблица —
  `docs/m1-trap.md`, см. `manual-map-design.md:127-133`).
- Пайповый (не-PTy) путь запуска программ есть: `NativeGuestLauncher`
  (`session/adapter/NativeGuestLauncher.kt:146-260`) зовёт
  `ManualLoader.execMapped` (`:181-191`), при этом `isatty()=false`,
  job control нет (`:32-36`), `cwd` игнорируется с логом (`:60-65,160-165`),
  shebang-скрипты умирают на ld.so с 127 (`:64-65`) — это важно для §2.4.

Чего на устройстве **никогда не запускалось** (постановка задачи +
подтверждено отсутствием такого wiring в коде): гостевой Wayland-клиент
end-to-end, KWin nested без logind/seat, порталы/polkit.

---

## 2. Цепочка запуска десктопа по шагам

### 2.1. Установка kde-rootfs через инсталлятор приложения

Актуальный пин (верх `installer/RootfsInstaller.kt`):

- URL: `…/ArchBox-rootfs/releases/download/rootfs-202612310759-kde-arm24/rootfs-kde.tar.xz` (`RootfsInstaller.kt:33-34`)
- SHA-256: `89b19322…cfbbe` (`:37-38`), размер ровно `686_014_428` байт (`:41`)
  (686 MB по постановке; 585 пакетов).
- Минимум свободного места до старта: `MIN_FREE_SPACE_BYTES = 6_442_450_944`
  (~6 GiB) (`:52`) — покрывает архив + распакованное + временное поколение;
  старое поколение при этом ещё живо (см. ниже про пик использования).
- `stripFirstComponent = true` по умолчанию (`:105,915-916,1259-1262`):
  архив обязан быть обёрнут в один верхний каталог (`rootfs-kde/…`),
  что соответствует `build_archive` в `build-rootfs.sh:541-551`
  (`tar -C <parent> … <basename>`). Flat-архив без обёртки разрежется
  неправильно — **проверить** при смене пина.
- Раскладка: `<filesDir>/archroot/{current, gen-N/, gen-N.meta, downloads/rootfs.tar.xz[.part]}`
  (`RootfsInstaller.kt:243-272,1235-1247`). `current` переписывается атомарно
  **только после** download+verify+extract+provision (`:413-427`);
  предыдущее поколение остаётся fallback'ом, чистка — явная
  `pruneOldGenerations` (`:487-501`).

Downloads-кэш и смена пина lite→kde (уже актуально):

- При повторном install кэш `downloads/rootfs.tar.xz` перехешируется против
  **нового** пина; mismatch по размеру или SHA-256 ⇒ файл удаляется и
  качается заново (`RootfsInstaller.kt:337-351`).
- `.part` переживает отмену и докачивается Range-запросом (`:657-804`);
  если сервер отвечает не с тем Range или 416 при неполном файле —
  рестарт с нуля (`:697-776`). Итог: смена редакции = полная докачка 686 MB,
  resume возможен только внутри одной редакции.
- `checkFreeSpace` падает до сети при < ~6 GiB (`:518-525,331`) — на телефоне
  с забитой памятью это первая возможная стена; помнить про **пик**:
  архив + новое поколение + старое поколение одновременно.

Состав kde-редакции (репозиторий сборки, не приложение):
`--kde` = `[base] + [wayland-desktop] + [kde]`
(`build-rootfs.sh:63-66,216-231`; секции в `packages.txt:38-84`).
В `[kde]` уже лежат: `kwin`, `plasma-workspace`, `plasma-desktop`, `breeze`,
`konsole`, `dolphin`, `kscreen`, `polkit-kde-agent`,
`xdg-desktop-portal-kde`, `powerdevil`, `plasma-pa`, `noto-fonts`
(`packages.txt:72-84`); в `[wayland-desktop]` — `mesa` (26.3.3 по постановке),
`weston`, `labwc`, `foot`, `dbus`, `xorg-xwayland`, pipewire-стек
(`packages.txt:49-65`). Display-manager (sddm) сознательно не ставится
(`packages.txt:67-71`). Python в kde-редакцию **не входит** (он в `[full]`,
`packages.txt:96-107`, а `--kde` секцию `[full]` не тянет) — диагностику в
госте планировать на bash/coreutils.

Что provision уже настроил гостю (`provision.sh`, идемпотентно):
пользователь `archbox` + sudo NOPASSWD (`:189-226`), `C.UTF-8`
(`:228-248`), hostname/hosts/resolv-заглушка (`:250-287`), `/tmp 1777`,
XDG-каталоги дома, гостевой fallback `/run/user/<uid>` 0700 +
`/etc/profile.d/10-archbox-xdg.sh` только для login-оболочек
(`:289-333`), каркас stand-in `/usr/lib/archbox-standin/{proc,sys}` и
`/android/storage -> /storage/emulated/0`, `/run/archbox/cgroup`,
`/usr/local/lib` (`:335-425`). Важно: provision **НЕ** создаёт
`/etc/machine-id` и **НЕ** настраивает KDE rc — см. §3.7 и §6.

### 2.2. Проверка в терминале приложения

Открыть терминал (известный живой `[root@archbox ~]#`), выполнить:

```bash
pacman -Q kwin plasma-workspace plasma-desktop mesa labwc weston foot dbus xorg-xwayland
which kwin_wayland kwin plasmashell startplasma-wayland startkde labwc weston foot konsole dolphin dbus-launch
pacman -Q mesa; ls -l /usr/lib/libEGL.so* 2>&1 | head   # стоковый mesa из pacstrap
```

Критерий: версии kwin/plasma видны (постановка: 6.8.4), все четыре бинаря
`kwin_wayland labwc weston foot` находятся через PATH. Если `pacman -Q`
ругается на базу — сначала `pacman -Sy` отдельно (сеть из гостя — отдельный
известный риск, в этой сессии не трогаем).

### 2.3. Проба labwc nested (первый гостевой композитор)

Точный контракт env уже зашит в коде, расхождений с ним быть не должно:

- Дескриптор: `desktop/GuestDesktopStarter.kt` —
  `WAYLAND_DISPLAY_NAME = "wayland-0"` (`:25`),
  `RUNTIME_DIR_NAME = ".wayland-rt"` (`:32`),
  `env()` ставит `WAYLAND_DISPLAY=wayland-0` и
  `XDG_RUNTIME_DIR=<filesDir>/.wayland-rt` **absolute host path verbatim,
  без pathtrap-префикса** (`:81-88`, обоснование `:63-80`).
- Хост-сторона: `DesktopHost` создаёт `WaylandSession`, attach на первом
  layout с реальным размером, и `sessionStarter` вызывается **после**
  attach, только для свежей сессии (не для reattach) —
  `desktop/DesktopHost.kt:163-184`.
- Живая проводка UI: `app/MainActivity.kt:131-133,166-220` —
  `startGuestDesktop` мержит
  `GuestEnv(display=null).build() + envFromDesktopHost + GuestDesktopStarter.env(filesDir)`
  (`:197-201`) и запускает **`/usr/bin/dbus-launch --exit-with-session labwc`**
  через `NativeGuestLauncher.exec` в pipes-режиме с `closeStdinOnExec=true`
  (`:185-209`); stdout/stderr гостя печатаются в logcat с префиксом
  `guest[<pid>] stdout/stderr` (`:187-194`).
- Взвод полного KDoc на случай неверного бэкенда wlroots: опциональный
  `WLR_BACKENDS=wayland` через `extra` (`GuestDesktopStarter.kt:98-103`).

**Проба A — через UI (как есть сейчас):** открыть вкладку Desktop.
Ожидаемое поведение по коду: attach хост-композитора → starter →
`dbus-launch labwc` как гостевой Wayland-клиент хоста. Смотреть logcat:
`guest desktop started pid=…` (`MainActivity.kt:209`) или
`guest desktop exec failed` / строки `guest[<pid>] stderr: …` (`:190-215`).
Если labwc умрёт молча на выборе бэкенда (DRM/seat он не найдёт) — это
ожидаемый исход **без** `WLR_BACKENDS=wayland`, и он не диагностирует
сокет/env. Поэтому:

**Проба B — вручную из терминала (главная диагностическая проба):**
сокет хост-композитора жив, пока открыта вкладка Desktop (сессия
переживает detach; reattach гостя не перезапускает —
`DesktopHost.kt:166-183`). Не закрывая её, уйти в терминал и выполнить
(реальный путь filesDir узнать на телефоне: `adb shell run-as <pkg> ls files/.wayland-rt`,
`<pkg>` — **проверить** по `pm list packages`):

```bash
export XDG_RUNTIME_DIR=/data/data/<pkg>/files/.wayland-rt
export WAYLAND_DISPLAY=wayland-0
ls -ld "$XDG_RUNTIME_DIR"; ls -l "$XDG_RUNTIME_DIR"     # сокет wayland-0 виден? права?
which wayland-info weston-info; wayland-info 2>&1 | head -30   # или weston-info — какой есть, ПРОВЕРИТЬ which
WLR_BACKENDS=wayland WLR_RENDERER=pixman LIBGL_ALWAYS_SOFTWARE=1 \
  dbus-launch --exit-with-session labwc 2>/tmp/labwc.log &
sleep 2; cat /tmp/labwc.log; jobs
foot &                # первый клиент внутри labwc
```

Примечания по пробам:

- `WLR_RENDERER=pixman` — заранее выбранный программный путь wlroots
  (без GPU/dmabuf); `LIBGL_ALWAYS_SOFTWARE=1` страхует Mesa-клиентов.
  Это именно фолбэки первой сессии, а не часть текущего кода приложения.
- Запуск из терминала идёт в PTY/manual-пути, а UI-путь — в pipes;
  поведение может отличаться (isatty, сигналы). Для диагностики брать
  терминальный вариант, для UI-пробы — отдельно см. §5.
- В терминале `<pkg>`-путь `XDG_RUNTIME_DIR` проходит pathtrap по
  правилу 8 «всё остальное — passthrough» (`pathtrap.h:126-127`:
  первый сегмент `data` не в rootfs-множестве) — это тот же exempt-механизм,
  что описан в `GuestEnv.kt:13-22`.

### 2.4. Проба KWin nested (без logind/seat — честно: не доказано)

Пакеты стоят (`packages.txt:73`), но nested-режим KWin в такой среде
никем на устройстве не проверялся. Точные env/флаги **не выдумываю**:
сначала инспекция на месте, потом minimальный запуск.

```bash
kwin_wayland --help 2>&1 | head -60          # какие опции nested/wayland на месте
head -1 "$(which startplasma-wayland)" 2>/dev/null   # shebang? скрипт — тогда путь только через sh
grep -n kwin "$(which startplasma-wayland)" 2>/dev/null | head  # как startplasma зовёт kwin_wayland - ПРОВЕРИТЬ
export XDG_RUNTIME_DIR=/data/data/<pkg>/files/.wayland-rt WAYLAND_DISPLAY=wayland-0
LIBGL_ALWAYS_SOFTWARE=1 dbus-launch --exit-with-session kwin_wayland 2>/tmp/kwin.log &
sleep 3; cat /tmp/kwin.log
```

- Если `startplasma-wayland` — shell-скрипт, через пайповый
  `NativeGuestLauncher` он умрёт (`NativeGuestLauncher.kt:64-65`); в
  терминале его надо запускать как `/bin/sh /usr/bin/startplasma-wayland …`
  или не трогать до отдельного фикса shebang-пути в re-exec.
- Если KWin упадёт с жалобой на seat/logind/DRM — **зафиксировать точный
  текст** из `/tmp/kwin.log`; это и есть результат пробы №1. Каноничный
  nested-путь KWin (без `--drm`/`--tty`) по смыслу — Wayland-бэкенд против
  родителя-`.wayland-rt`, но какие именно env-переменные он при этом
  требует (рендер-нода, scale) — **проверить** по `--help` и логу на месте.
  Единственная зацепка в изученных материалах: патчи DroidDeck
  `patches/kwin/0001,0002` гейтятся env `DROIDDECK_NESTED_SCALE` и читают
  единственную `KWIN_RENDER_NODES` (`patches/INDEX.md:65-76`) — но это про
  *патченный* KWin DroidDeck, не про стоковый Arch 6.8.4; для llvmpipe-пробы
  рендер-нода скорее всего не нужна, **проверить** логом.
- Отдельную ветку «сразу Plasma поверх» не делать, пока не оживёт голый
  `kwin_wayland` nested: `startplasma-wayland` сам поднимает kwin внутри
  себя (подтвердить grep'ом выше), двойной запуск даст кашу в логах.

Порталы/polkit: `polkit-kde-agent` и `xdg-desktop-portal-kde` пакеты есть,
но системной шины и polkitd в госте под нет-logind средой нет
(`provision.sh:332` прямо говорит: «без systemd-logind/seatd композитар
работает вложенно… эта проводка относится к этапу лаунчера»). Открытый
вопрос, не блокер пробы §2.4; DroidDeck-паттерн для него — §6.

### 2.5. Weston fallback

Дескриптор есть: `weston --backend=wayland`, опционально
`--width=… --height=…` под размер хост-выхода (`GuestDesktopStarter.kt:114-130`,
`commands():133` — первичный labwc, тот же список — fallback weston).
В живой проводке `MainActivity` fallback **не подключён** (grep по файлу:
только labwc argv на `:204`). Ручная проба из терминала — та же env,
команда `weston --backend=wayland --width=1920 --height=1080 2>/tmp/weston.log &`
(размер брать из настроек DesktopHost — **проверить** фактический
output size, `DesktopHost.kt:21` дефолт 1920x1080).

---

## 3. Блокеры и фиксы (pathtrap-хвост и др.)

По каждому: симптом → где в коде → минимальный фикс → проверка на устройстве.
Общая рамка: pathtrap — чистые строки без аллокаций, вызывается из SIGSYS-
обработчика (`pathtrap.h:18-22`); любые фиксы ниже обязаны остаться в этом
контракте (scratch-буферы `g_pt_scratch*` в `trap.c:360-362`, raw svc).

### 3.1. `/proc/self/exe` отдаёт хост-лоадер (cfg NULL)

- Симптом: гость читает собственный бинарь хоста; ломает всё, что резолвит
  ресурсы относительно `argv[0]`/exe (Qt-плагины KDE частично, самоссылки).
- Где: контракт готов — `pathtrap.h:74-80,116-118` (правило 3:
  `/proc/self/exe|/proc/thread-self/exe|/proc/<own_pid>/exe → host_exe`),
  обратная сторона — `arch_guest_untranslate_path` (`pathtrap.c:604-611`).
  Но установка: `g_pt_cfg.host_exe = NULL; /* v1: … passes through */`
  (`trap.c:2537`), заполнение конфига там же (`:2519-2539`).
- Минимальный фикс: по образцу уже существующего сеттера
  `arch_trap_set_guest_rootfs` (`trap.c:399-407`) добавить
  `arch_trap_set_guest_exe(host_path)` со статическим буфером;
  вызывающий — manual-map ребёнок до install, с host-путём
  `<rootfs><guest_program>`. В install заменить NULL на буфер.
  Нюанс: `own_pid` кэшируется в install (`trap.c:2538`); после re-exec
  pid тот же процесс — **проверить**, что pid не меняется (fork+`_exit`
  родителя в дизайне, `manual-map-design.md:99-123`).
- Проверка: в терминале `readlink /proc/self/exe; ls -l /proc/self/exe`
  до/после = `<rootfs>/usr/bin/bash` (host form), не путь лоадера.

### 3.2. `getcwd` возвращает host-путь; `readlink`-результат не untranslate'ится

- Симптом: `pwd` в госте печатает `/data/data/…/files/archroot/gen-N/…`;
  KDE/Qt пишут этот host-путь в конфиги/recent-files. Известный хвост
  «getcwd возвращает host-путь» из постановки.
- Где: функции перевода host→guest существуют и покрыты тестами —
  `arch_guest_untranslate_path` (`pathtrap.c:583-639`, правило host_exe в
  `:604-611`, strip rootfs-префикса в `:612-621`). Но: (a) обработчика
  `__NR_getcwd` в `trap.c` нет вообще; (b) `readlinkat` идёт через
  `handle_path_single` (`trap.c:1719-1722`), которая транслирует **входной**
  путь и возвращает сырой результат ядра (`trap.c:1426-1430`) —
  выходной host-путь никем не untranslate'ится. Grep подтверждает: вызовов
  `arch_guest_untranslate_path` в `trap.c` — ноль.
- Минимальный фикс:
  1. Затрапить `getcwd` (nr 79): raw svc в scratch, затем
     `arch_guest_untranslate_path` в буфер гостя с семантикой `ERANGE`
     при обрезке (проверить размерный аргумент a2).
  2. В `handle_path_single` для `readlinkat`: после raw — untranslate
     буфера результата; особый случай `/proc/self/cwd` и `/proc/self/fd/N`
     (их же использует сам резолвер `pathtrap.c:753-794` — не сломать
     внутренний вызов `pt_readlink_cb`, `trap.c:1332-1343`).
- Проверка: `cd /etc && pwd` → `/etc`; `readlink /proc/self/cwd` →
  guest-путь; `cd ~/.. && pwd` не показывает host-префикс.

### 3.3. Симлинк-компоненты не резолвятся; абсолютные симлинки выходят за префикс

- Симптом: `/etc/localtime`, merged-usr ссылки (`/bin -> usr/bin` и т.п.) и
  любой абсолютный симлинк внутри rootfs на хосте указывают **наружу**
  (в реальный Android `/usr`, которого нет) ⇒ ENOENT там, где гость должен
  найти файл; плюс `..` за симлинком ≠ семантике ядра.
- Где: прямо задокументировано — «Symlink components are NOT resolved»,
  нормализация лексическая (`pathtrap.h:102-107`); `symlinkat` транслирует
  только linkpath, target хранится verbatim (`trap.c:1470-1498`, как и
  задумано для создания ссылок). Инсталлятор симлинки хостом не резолвит и
  хранит verbatim (`RootfsInstaller.kt:965-981,977-979`) — то есть битые на
  хосте абсолютные ссылки ложатся в образ как есть и оживляются только
  гостевым резолвом.
- Минимальный фикс (не делать вслепую до пробы): сначала матрица
  `ls -l /bin /lib /etc/localtime; readlink /etc/localtime; ls /opt 2>&1`
  в терминале. Если ломается именно абсолютный резолв — компонентный
  lstat/readlink-цикл в обработчике по уже существующим scratch (лимит 40
  переходов как MAXSYMLINKS; абсолютный target заново через
  `arch_guest_translate_path`, относительный — через join с
  confinement-boundary `pathtrap.c:842-859`). Это заметный кусок handler-
  кода; дешёвая альтернатива «только известные merged-usr префиксы
  переписывать» — костыль, помечаю как **проверить необходимость**.
- Проверка: `ls -lL /bin/sh; test -e /etc/localtime && echo ok`,
  плюс повтор п. 3.2.

### 3.4. Bash glob `/*` не раскрывается

- Симптом дан постановкой; механизм чтением кода **не подтверждён**.
  Кандидаты: (i) §3.2 — bash стартует с host-cwd, `PWD`-логика/относительные
  резолвы (`arch_path_openat_resolve` через `/proc/self/cwd`,
  `pathtrap.c:761-767`) уезжают в host-пространство; (ii) `opendir("/")` —
  правило «`/` itself → `<rootfs>`» есть (`pathtrap.h:124-125`), значит
  ломаться должна не сама трансляция, а входной путь/контекст.
- Диагностика первой сессии (различить гипотезы, ничего не чинить до неё):

  ```bash
  pwd; ls -d /; ls / | head -20; echo /*; echo /et*; ls /*/ 2>&1 | head
  test -e / && echo slash-ok; ls -la . | head
  ```

  Если `ls /` работает, а `echo /*` — нет, это bash-уровень (cwd/PWD),
  фикс §3.2. Если не работает и `ls /` — трансляция `GETDENTS`-пути/дирфда:
  смотреть `archbox-path …` лог (`trap.c:1407-1419`, нужен
  `ARCHBOX_TRAP_LOG_FD` — выставляется ли в текущем лаунчере **проверить**).
- Проверка фикса: `echo /*` печатает список корня гостя.

### 3.5. `DISPLAY=:0` по умолчанию против пустого DISPLAY у десктопа

- Где: `GuestEnv.DEFAULT_DISPLAY = ":0"` и простановка при непустом
  `display` (`GuestEnv.kt:32,57,68`); десктопная проводка специально
  передаёт `display = null` (`MainActivity.kt:197-201`).
  `GuestDesktopStarter` DISPLAY сознательно **не ставит** — Xwayland через
  `xwayland-satellite` внутри labwc-сессии, TODO в KDoc
  (`GuestDesktopStarter.kt:40-50`).
- Симптом/риск: любой путь, где GuestEnv соберётся с дефолтом, экспортирует
  гостю `:0`, за которым ничего не слушает; X-клиенты падают молча.
  Проба §2.4/§2.5 от этого не зависит (Wayland-клиенты), X11 — позже
  сателлитом.
- Проверка: `echo $DISPLAY` в терминале десктопной сессии — пусто.

### 3.6. `XDG_RUNTIME_DIR`: права/владение сокетного каталога

- Где: хост создаёт `<filesDir>/.wayland-rt` в `WaylandSession.attach`
  (`DesktopHost.kt:175`, контракт — `GuestDesktopStarter.kt:14-21`).
  libwayland требует 0700 и владельца = uid процесса; provision-овский
  гостевой fallback `/run/user/<uid>` — отдельный каталог внутри образа,
  живёт только в login-оболочках (`provision.sh:303-332`), к хост-сокету
  отношения не имеет.
- Проверка первой сессии: `ls -ld $XDG_RUNTIME_DIR` из пробы §2.3 —
  режим и владелец видны; расхождение = первый же кандидат на
  `failed to connect to wayland server`.

### 3.7. Две мелочи, которые KDE заметит сразу

- `/etc/machine-id` в образе **удалён** при сборке (`build-rootfs.sh:510-517`),
  provision его не создаёт. D-Bus/KWallet могут ругаться или генерить свой;
  **проверить** `cat /etc/machine-id` и работает ли `dbus-launch` без него
  (проба §2.3 это покажет попутно).
- `HOME` гостя — **host-путь** `<rootfs>/home/archbox` (`GuestEnv.kt:41-49`),
  pathtrap пропускает его как already-under-root (правило 0,
  `pathtrap.h:110-111`). Работает, но абсолютные пути дома протекут в
  KDE-конфиги рядом с §3.2 — при отладке «почему конфиг указывает в
  /data/…» начинать здесь.

### 3.8. Потоки: ENOSYS-ответы trap'а могут не долетать до свежих тредов

- Источник: `docs/ldso-startup-traps.md:229-235` — на момент `pthread_create`
  сигналы у новорождённого треда заблокированы, in-process SIGSYS-handler
  может не сработать для `set_robust_list`/`rseq` первого треда;
  у DroidDeck и fexdroid glibc на этом умирала. План Б оттуда же — патч
  svc-сайтов в гостевом libc/ld-linux при установке.
- Почему важно именно для KDE: Plasma многопоточна как ничто; labwc/foot
  могут завестись, а `kwin_wayland`/`plasmashell` — лечь на первом же
  `pthread_create` с тем же SIGSYS 31, но уже **внутри** работающего
  процесса. Это гипотеза №1 при падении §2.4 — **проверить** по логам
  (`status=159`-стиль из `manual-map-design.md:30-37` / trap-лог nr).
- Отдельно: платформенная политика vivo может отличаться от AOSP-тега
  (`ldso-startup-traps.md:99-107,254-258`) — там же дан дешёвый nr-probe
  (`:239-249`), не делать до первого симптома.

### 3.9. SysV-preload: код есть, деплоя нет

Уточнение постановки по дереву: shim реален
(`cpp/sysv/sysv_shim.c:12-26` — LD_PRELOAD-обёртки, есть и trap-сторона в
`sysvshm.h:22`), собирается `archsysvshim` (`CMakeLists.txt:59-65`), но
комментарий там же: «guest deployment needs a glibc-linked build».
Хостовая (bionic) `.so` в glibc-гостя не встанет; `GuestEnv.shimPath`
никто не выставляет (grep по `app/src/main`). Скелет места под гостевые
shim-либы уже есть — provision создаёт `/usr/local/lib`
(`provision.sh:418-424`). KDE-стек без SysV может жить долго (SysV нужен
отдельным старым приложениям/играм), но `ipcs`-зависимые бинари упадут с
ENOSYS/EINVAL от платформы (`ldso-startup-traps.md:216` — маршрутизация в
shim vs честный ENOSYS). Статус: **не блокер десктопа**, блокер отдельных
гостевых программ; порт из SteamDroid (`linuxfs_preload`, путь дан в
постановке) — отдельной задачей поверх существующего `sysv/`.

### 3.10. KWin/Plasma без logind/seat и device-нод

- В образе device-ноды при распаковке превращаются в пустые файлы
  (`RootfsInstaller.kt:985-999`: «placeholder only… session layer
  bind-mounts the real /dev») — под manual-map биндмаунтов нет, работает
  pathtrap-allowlist (`/dev/kgsl-3d0`, `dma_heap/`, … — `pathtrap.h:112-114`).
  Для nested Wayland это нормально (нет DRM-пути), для «настоящего»
  KWin с seat — нет.
- `[kde]` тянет `powerdevil`, `polkit-kde-agent`, портал
  (`packages.txt:80-82`), но все они в норме говорят с logind/polkitd по
  системной шине, которой в госте нет. До §2.4 это не блокер; после —
  смотреть по логу, какие именно вызовы падают.

---

## 4. Критерии успеха каждой пробы

| Проба | Пройдена, если… | Не пройдена / куда смотреть |
|---|---|---|
| Установка kde (§2.1) | `current` указывает на новое поколение; в терминале `pacman -Q kwin` = 6.8.4 | `InsufficientSpaceException` (<6 GiB), checksum/size mismatch в кэш-логе, битый верхний компонент tar |
| Терминал sanity (§2.2) | `which kwin_wayland labwc weston foot` все разрешились; `pacman -Q mesa` печатает версию | пустой `which` ⇒ редакция собрана не та / strip съел уровень |
| Сокет хоста (§2.3) | `ls $XDG_RUNTIME_DIR` видит `wayland-0`; `wayland-info`/`weston-info` печатают registry | каталога нет ⇒ вкладка Desktop ещё не attach'нулась (`DesktopHost.kt:164-175`); права не 0700 ⇒ §3.6 |
| labwc UI-проба (§2.3A) | в logcat `guest desktop started pid=`; на вкладке Desktop первый кадр и мышь/touch двигают окно | `guest desktop exec failed` с errno (arg в `GuestExecException`, `NativeGuestLauncher.kt:196-202`) или пустой экран при живом pid ⇒ бэкенд wlroots, проба B |
| labwc ручная (§2.3B) | `/tmp/labwc.log` без фатала; `foot` открывает окно; `jobs` показывает живой `dbus-launch/labwc` | фатал про backend ⇒ пробовать без `WLR_BACKENDS` (автовыбор), затем с `WLR_RENDERER=egl` |
| Weston (§2.5) | десктоп weston'а виден, курсор двигается | `unknown backend`/`failed to create wayland backend` в `/tmp/weston.log` |
| KWin nested (§2.4) | `/tmp/kwin.log` без seat/logind-фатала; виден хоть один surface/окно | текст ошибки = результат; SIGSYS 31 на тредах ⇒ §3.8 |
| Plasma поверх KWin | после живого KWin — панель/виджеты, запускалка (`plasmashell`) в процессах | если KWin жив, а Plasma нет ⇒ смотреть лог именно `startplasma*`, не kwin |
| Pathtrap-хвост (§3.1–3.4) | `readlink /proc/self/exe` = guest binary; `pwd` после `cd /etc` = `/etc`; `echo /*` раскрывается | каждый пункт — отдельный фикс из §3, не чинить «всё сразу» |

Первый кадр хост-композитора: коллбэк `onFirstFrame` в `DesktopHost` есть,
но `MainActivity` его не передаёт (только дефолт `{}` —
`desktop/DesktopHost.kt:94`, вызов в `app/MainActivity.kt:131-136`) —
критерий «первый кадр» на этой сессии только визуальный.

---

## 5. Чеклист первой сессии на телефоне (по порядку)

1. Подключить adb, установить актуальный APK, проверить пин UI/настроек —
   должен быть kde (`rootfs-202612310759-kde-arm24`); освободить ≥6 GiB
   (лучше с запасом: пик = архив+два поколения, §2.1).
2. Установить rootfs через инсталлятор приложения; дождаться `Ready`
   (download 686 MB → verify → extract → provision — прогресс в UI);
   при смене пина кэш сам сбросится (`RootfsInstaller.kt:346-350`).
3. Терминал: §2.2 целиком (`pacman -Q …`, `which …`). Плюс сразу хвост:
   `readlink /proc/self/exe; cd /etc; pwd; echo /*; ls -l /etc/localtime`
   — зафиксировать симптомы §3.1–3.4 до любых фиксов.
4. Открыть вкладку Desktop один раз (attach хост-композитора и автостарту
   labwc через UI произойдёт сам — `MainActivity.kt:203-209`); записать
   logcat tag приложения: `guest desktop started pid=` или `exec failed`;
   **не убивать сессию**, сокет нужен шагу 5.
5. Не покидая сессию (хост-композитор жив), в терминале: §2.3B —
   env `XDG_RUNTIME_DIR=<filesDir>/.wayland-rt`, `WAYLAND_DISPLAY=wayland-0`,
   `ls -ld`, client-info, затем
   `WLR_BACKENDS=wayland WLR_RENDERER=pixman LIBGL_ALWAYS_SOFTWARE=1 dbus-launch --exit-with-session labwc 2>/tmp/labwc.log &`;
   `foot` внутри. Это главная проба: если тут работает, а UI-путь нет —
   разница только в env/PTY (§2.3 примечания).
6. Если labwc мёртв: тот же env, `weston --backend=wayland --width=1920 --height=1080`
   (`GuestDesktopStarter.fallbackCommand`, §2.5). Если и weston мёртв —
   стоп, чинить сокет/env (§3.6), не композиторы.
7. Убрать labwc/weston (`kill %1` / Ctrl-C по fg), KWin: §2.4 —
   сначала `--help` и инспекция `startplasma-wayland`, затем один запуск
   `kwin_wayland` с `LIBGL_ALWAYS_SOFTWARE=1`, лог в `/tmp/kwin.log`,
   прочитать целиком. SIGSYS на тредах ⇒ §3.8, не долбить флагами.
8. Только при живом KWin — Plasma одной пробой (скрипт через `sh`, если
   shebang): критерий §4, панель/запускалка.
9. Фолбэки рендера, по одному изменению за раз: `LIBGL_ALWAYS_SOFTWARE=1`
   (уже в шагах 5–7) → wlroots `WLR_RENDERER=pixman` (шаг 5) →
   `WLR_BACKENDS=wayland` (шаг 5) → убрать `LIBGL_ALWAYS_SOFTWARE`
   последней пробой (проверить, вдруг стоковый mesa сам подхватит
   llvmpipe без env). KGSL/Turnip в этой сессии **не трогать**.
10. Зафиксировать для отчёта: версии пакетов, тексты ошибок дословно,
    `ls -ld $XDG_RUNTIME_DIR`, результаты шага 3. Всё остальное
    (порталы, polkit, X11 через satellite, SysV) — не в эту сессию.

Kill-путь UI уже есть (`onDesktopKillClick` → `killGuestDesktop`,
`MainActivity.kt:141`); ручной kill в терминале — `kill %1`/`pkill`.
Сессия гостя переживает detach вкладки (`DesktopHost.kt:141-146,166-183`) —
повторное открытие Desktop гостя не перезапустит.

---

## 6. Что брать у DroidDeck следующим

Кратко, без проектирования лишнего. Источники: `C:\Temp\opencode\DroidDeck\tools\ubuntu\`
и уже staged'нутые патчи в `archbox-rootfs/patches/INDEX.md`.

1. **Патченные mesa/kwin отдельным job'ом + локальный репозиторий.**
   Паттерн DroidDeck: `build-debs.sh:14-29` — `apt-get source mesa|kwin`,
   патчи glob-order'ом, mesa дополнительно `-Dfreedreno-kmds=msm,kgsl`
   (`build-debs.sh:16`); готовые `.deb` кладутся в локальный репозиторий
   `/var/lib/droiddeck/apt` с `Pin-Priority: 1001` и `apt-mark hold`
   (`setup.sh:11-21,134-141`) — то есть патч-версии не затираются апдейтом.
   У ArchBox mesa-сторона уже имеет заготовку: флаг `--with-kgal-mesa`
   в `build-rootfs.sh:416-484` (пересборка той же версии из upstream-
   тарбола, патчи из `patches/mesa-kgsl/*.patch`, по умолчанию пусто) —
   но `patches/INDEX.md:111-115` об этом устаревшем месте врёт, верить
   скрипту. KWin-патчи DroidDeck (`patches/kwin/0001-0004`,
   `patches/INDEX.md:71-82`: nested scale, render node, scroll source,
   dmabuf tranches; два гейтятся `DROIDDECK_NESTED_SCALE`) — пока
   reference-only в ArchBox и применяются только после §2.4.
   Arch-аналог hold'а — локальный pacman-repo + `IgnorePkg` для
   `mesa`/`kwin` (предложение, в коде этого нет — **проверить** при
   внедрении). Лицензия всего этого — GPL-3.0, атрибуцию сохранять
   (`patches/INDEX.md:23-27`).
2. **Delta desktop pack вместо монолитного kde-архива.**
   Стадийность DroidDeck: `build.sh:50-80` — сначала `stage runtime`,
   tar + манифест (`desktop-pack.py manifest`), затем `stage desktop`
   и `pack` считает дельту против runtime-манифеста; runtime-тарбол
   дополнительно получает `desktop-pack.json` append'ом (`build.sh:74-78`).
   У ArchBox сейчас редакции — три отдельных pacstrap-архива
   (`build-rootfs.sh:216-231`), kde = lite + 12 пакетов одним куском на
   686 MB. Дельта-пак для Arch имело бы смысл только когда kde-образ
   перестанет влезать в апдейт-цикл; до тех пор — не делать.
3. **KDE rc-оверлеи из `overlay-desktop/etc/xdg/`** — самое дешёвое и
   сразу применимое. Что там лежит (фактически прочитано):
   - `startkderc: systemdBoot=false` — ключевой для среды без logind.
   - `ksmserverrc: loginMode=emptySession`;
     `ksplashrc: Engine=none/Theme=None` (без splash на слабом железе).
   - `kwinrc`: breeze-декорация, `blurEnabled=false, contrastEnabled=false`
     — прямо релевантно llvmpipe-пробам §2.
   - `kdeglobals`: ограничения `switch_user/start_new_session/lock_screen`
     = false, запрет kcm_sddm/kcm_plymouth; тема Vapor + шрифты Noto Sans.
   - `powerdevilrc`: во всех профилях `DimDisplayWhenIdle/TurnOffDisplayWhenIdle=false`,
     `AutoSuspendAction=0`.
   - `kscreenlockerrc: Autolock=false, LockOnResume=false`;
     `baloofilerc: Indexing-Enabled=false` (Baloo долбит диск/индексы);
     `kwalletrc Enabled=false`; `kded6rc` autoload=false для bluedevil/bolt/smart.
   - `kcminputrc`: `breeze_cursors`, libinput defaults.
   Адаптация обязательна: `plasmarc Theme=Vapor`, `kdeglobals`
   LookAndFeel `com.valve.vapor.desktop`, `konsolerc DefaultProfile=Vapor`
   привязаны к Vapor-теме, которой в ArchBox-образе **нет** (в `[kde]`
   только breeze-стек, `packages.txt:76`) — брать структуру файлов,
   тему заменять на Breeze, либо не тащить Vapor вообще.
   `kwinrulesrc` (правила под Steam Keyboard) и
   `autostart/droiddeck-apt-restore.desktop` — DroidDeck-специфика, не брать.
   Из того же оверлея потом пригодятся: диверт `pkexec → stub` и
   `droiddeck-polkitd`/`org.freedesktop.PolicyKit1.service`
   (`overlay-desktop/usr/share/droiddeck/system-services/`,
   `usr/local/bin/droiddeck-polkitd`) — паттерн решения проблемы §3.10
   для отдельной задачи порталов/polkit.
4. **Turnip/KGSL** (`setup.sh:69-85` — `install_turnip` с дивертом
   `libvulkan_freedreno.so`) — только после того, как llvmpipe-пробы §5
   покажут живой десктоп. До этого не трогать (`patches/INDEX.md:54-55`:
   KGSL-патчи mesa без `-Dfreedreno-kmds=msm,kgsl` — мёртвый код).

---

## Приложение: карта файлов для этой сессии

| Что | Где |
|---|---|
| Дескриптор nesting (env, labwc/weston) | `app/src/main/java/com/archbox/desktop/GuestDesktopStarter.kt` |
| Живая проводка Desktop→labwc | `app/.../app/MainActivity.kt:131-220`, хост — `desktop/DesktopHost.kt:82-190` |
| Базовая env гостя (HOME host-path, DISPLAY дефолт) | `session/GuestEnv.kt:46-69` |
| Pipes-лаунчер (нет cwd, нет shebang) | `session/adapter/NativeGuestLauncher.kt:60-65,146-191` |
| PTY-терминал (manual-путь, cwd) | `terminal/TermSession.kt:190-254` |
| Manual-map контракт | `ManualLoader.kt:58-116` |
| Пин kde + downloads-кэш + strip | `installer/RootfsInstaller.kt:33-52,105,337-351,915-916,1235-1247` |
| Pathtrap контракт/правила | `cpp/manualmap/pathtrap.h:89-157` |
| Pathtrap реализация | `cpp/manualmap/pathtrap.c:583-639` (untranslate — без вызовов) |
| Trap: path-хендлеры, host_exe=NULL | `cpp/loader/trap.c:1325-1498,1719-1742,2537` |
| Почему умирает execve-путь / треды | `docs/manual-map-design.md:9-43`, `docs/ldso-startup-traps.md:108-134,229-235` |
| Пакеты редакций | `archbox-rootfs/packages.txt:49-84`, `build-rootfs.sh:216-231` |
| Provision гостя | `archbox-rootfs/provision.sh:189-425` |
| Патчи DroidDeck (mesa/kwin) | `archbox-rootfs/patches/INDEX.md` (осторожно: §6.1) |
| DroidDeck оверлеи/стадии | `DroidDeck/tools/ubuntu/overlay-desktop/etc/xdg/*`, `build.sh:50-80`, `build-debs.sh:14-29`, `setup.sh:11-21,69-85,134-141` |
