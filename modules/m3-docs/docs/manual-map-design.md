# Manual-map загрузчик гостя (M3) — дизайн

Статус: дизайн, 2026-12-30, staging в `modules/m3-docs/`. Заменяет путь
`execve(ld-linux)` в `app/src/main/cpp/loader/loader.c` (не трогать до
приёмки M3a). Связанные документы: [M1-TODO.md](M1-TODO.md) п. 8 (тот же
чеклист), [m1-trap.md](m1-trap.md) (Tier0-ответы), `docs/architecture.md`
(общая схема).

## 1. Почему `execve(ld-linux)` умирает с SIGSYS на Android

Текущий путь: ребёнок после `fork()` ставит trap и делает
`execve(ld_path, argv, env)` (`cpp/loader/loader.c:360-363`; argv —
`ld.so --library-path ... <rootfs><program> ...`, `:295-305`, путь
интерпретатора `:278`). Два независимых механизма убивают этот путь:

1. **Сброс обработчика на `execve`, фильтр переживает.** Ядро при `execve`
   сбрасывает пойманные dispositions в `SIG_DFL`, а seccomp-фильтр
   наследуется. Поэтому любой `SECCOMP_RET_TRAP` нашего фильтра в раннем
   старте `ld.so` (до конструктора shim) — смерть от дефолтного SIGSYS.
   Это уже произошло на устройстве: trapping getuid-семейства убивал
   `/bin/true` с SIGSYS (159), и семейство сознательно убрано из фильтра
   (`cpp/loader/trap.c:186-192`); комментарий там же прямо называет
   proper fix — manual ELF map без потери обработчика на execve.
   Остаток фильтра — только filter-only ERRNO-ответы, не требующие
   обработчика: `clone3→ENOSYS`, `seccomp→EINVAL`, прочее→`EPERM`
   (`trap.c:1433-1448`).
2. **Платформенный seccomp Android.** Фильтры компонуются по
   ограничительности: syscall, который платформенная политика убивает
   или ловит не в наш обработчик, нашим `TRAP`/`ALLOW` снизу не спасти
   (`docs/m1-trap.md:132-138`). Проверка на устройстве (vivo V2352A):
   `status=159` воспроизводится **даже при отключённом нашем фильтре**
   — то есть причина не (только) наш фильтр, а платформенная политика
   процесса приложения на границе `execve` гостевого `ld-linux`.
   Точный nr, который пла́тит платформенный фильтр, на устройстве не
   залогирован — это первый диагностический вопрос пробы M3a (§5), не
   предпосылка дизайна: manual-map убирает границу `execve` целиком,
   поэтому ответ на него не блокирует M3.

Вывод: чинить execve-путь перестановкой install'ов нельзя — окно между
смертью обработчика и конструктором shim неустранимо в принципе, а
платформенный фильтр от наших действий под `execve` не зависит.
Manual-map не делает `execve` гостя вообще: гость продолжает жить в
образе, где обработчик уже стоит и никогда не сбрасывается.

## 2. Последовательность manual-map

```
родитель (до fork): прочитать ELF гостя и интерпретатора из rootfs,
  разобрать PT_LOAD/PT_INTERP — вся malloc-работа здесь
    │  (ребёнок после fork: только async-signal-safe, loader.c:327-331)
ребёнок: dup2 stdio (паттерн loader.c:339-358)
  1. установить SIGSYS-обработчик + seccomp-фильтр (arch_trap_install,
     trap.c:1495; обработчик раньше фильтра, trap.c:1521-1530)
  2. смапить сегменты гостя и интерпретатора
  3. собрать стек и auxv руками
  4. прыгнуть в точку входа интерпретатора (он сам себя релоцирует
     и передаёт управление гостю); возврата нет
родитель: waitGuest как сейчас (проба: LoaderProbeActivity.kt:161-190)
```

Детали шагов:

- **Шаг 1 — handler+filter первыми.** `arch_trap_install(trap_log_fd)`
  публикует `ARCHBOX_IDS` в environ до фильтра (`trap.c:1516-1519`).
  Так как `execve` дальше нет, обработчик живёт весь гость, и обратно в
  фильтр можно вернуть getuid-семейство, убранное из-за окна execve
  (`trap.c:186-192`) — с приёмкой M3a. Платформенный фильтр снизу
  остаётся: syscall, который он сам убивает, мы не перехватим (§4, риск
  платформенных nr).
- **Шаг 2 — map guest+interp.** Для каждого образа: зарезервировать
  span `PT_LOAD` одним `mmap(PROT_NONE)`, сегменты положить
  `MAP_FIXED|MAP_PRIVATE` с правами по `PF_R/W/X`, остаток `p_memsz`
  занулить (bss). Интерпретатор — из `PT_INTERP` гостя, host-путь
  `<rootfs>` + гостевой путь (у Arch ARM это
  `/lib/ld-linux-aarch64.so.1` → `/usr/lib/...`, см.
  `docs/m1-research-report.md` §1.1, §4). База загрузки (load bias)
  каждого образа запоминается для auxv. Открытый вопрос пробы M3a:
  разрешит ли ядро `PROT_EXEC`-mmap файла из `filesDir` (W^X/SELinux);
  fallback — сегменты через `memfd_create` + copy. Это проверяется до
  остального кода, errno пишется в probe-result.
- **Шаг 3 — стек/auxv.** Стек в ABI точки входа aarch64: `sp` выровнен
  16, внизу `argc`, массив `argv[]` с NULL, `envp[]` с NULL, пары auxv с
  `AT_NULL`; строки argv/envp и платформ-область (`AT_RANDOM`, 16 байт)
  ниже указателей. Env строится из `GuestEnv.build()`
  (`session/GuestEnv.kt:46-61`) плюс `LD_LIBRARY_PATH=<root>/usr/lib:<root>/lib`
  — вместо флага `--library-path`, который при прыжке в entry передать
  некуда (ср. `loader.c:281-285,298-301`). Обязательные auxv:
  `AT_PHDR`/`AT_PHENT`/`AT_PHNUM` (гость), `AT_PAGESZ`, `AT_ENTRY`
  (гость с bias), `AT_BASE` (bias интерпретатора), `AT_EXECFN`,
  `AT_FLAGS=0`, `AT_SECURE=0`. `AT_HWCAP` и `AT_UID/EUID/GID/EGID` на
  первой итерации — хостовые настоящие (иначе ld.so уходит в
  secure-exec ветки); фейковые id остаются работой trap/shim, а не auxv.
- **Шаг 4 — jump.** `br` на `e_entry` интерпретатора с подготовленным
  `sp`; интерпретатор релоцирует себя и гостевые библиотеки сам (его
  static-PIE entry это умеет) и прыгает в гостевой entry. Свой
  релокатор/линкер не пишем. Возврата из гостя нет: выход — только
  syscall `_exit` гостя, родитель ждёт как сейчас.

### Re-entry при гостевом `execve`

Гостевой `execve` сегодня — дыра: shim его не перехватывает, вложенный
exec идёт по host-`PT_INTERP` (`cpp/loader/pathshim.c:59-62`). Схема M3:

1. Shim перехватывает `execve`/`execveat` и **перед** настоящим вызовом
   публикует актуальные id: `arch_trap_publish_ids_to_env()` (этот хук
   уже запланирован как фикс дыры с `unsetenv("ARCHBOX_IDS")`,
   `docs/m1-trap.md:102-107`).
2. Состояние собирается в env-блок: новый гостевой путь (host-форма,
   `<rootfs>`+программа по тем же rewrite-правилам, `pathshim.c:161-178`),
   argv, envp вызывающего, `cwd` (`getcwd()`), плюс маркер
   `ARCHBOX_MANUAL_STATE=1`. Всё это — вход для повторного manual-map
   того же загрузчика.
3. Re-exec **хост-образа загрузчика** (не гостевого ld-linux) с этим
   state env: entry читает маркер, заново проходит шаги 1–4 для новой
   пары guest+interp. Открытый вопрос: standalone-исполняемого лоадера
   в дереве нет, все цели — `SHARED` (`cpp/CMakeLists.txt:25,32,38`), а
   re-exec JNI-библиотеки как файла не существует. Кандидаты: (a)
   маленький native executable entry рядом в app-private (тот же
   SELinux-вопрос, что у шага 2), (b) `fork` + manual-map в ребёнке +
   `_exit` родителя (pid меняется — документированное отступление от
   семантики execve). Выбор — по результату пробы M3b; до выбора
   fallback при провале re-exec — `_exit(127)` из shim, не живой
   host-exec.

## 3. Что переиспользуется как есть

| Блок | Где | Что даёт manual-map'у |
| --- | --- | --- |
| Trap-ответы Tier0: identity, caps, `uname`, `prctl`, sequester SIGSYS, `-EPERM`-семейство | `cpp/loader/trap.c`, таблица в `docs/m1-trap.md:16-41`; установка `trap.c:1495` | Обработчик не теряется → полное TRAP-множество включая identity восстанавливается после M3a; filter-only ERRNO (`trap.c:1433-1448`) остаются как есть |
| Path-правила shim (`/etc,/usr,/var,/home,/tmp`, exempt-префиксы) | `cpp/loader/pathshim.c:34-44,161-178`; тесты `PathRewriteTest`/`ReferencePathRewrite.kt` в `app/src/test/java/com/archbox/tests/` | Резолв guest-пути при re-exec и маппинге interp теми же правилами; тесты не переписываем |
| `GuestEnv.build()` | `session/GuestEnv.kt:46-61`, exempt-исключение `XDG_RUNTIME_DIR` `:13-22,53-54` | Env для степа 3 без нового конструктора |
| Fork/dup2/env-конструкция ребёнка | `cpp/loader/loader.c:281-305,339-368` | Шапка ребёнка до прыжка — тот же код минус строка `execve` |
| Probe-шаблон | `app/src/debug/java/com/archbox/debugprobe/LoaderProbeActivity.kt:58,231-241` (тег `ARCHBOX_PROBE`, файл `files/debugprobe/probe-result.txt`) | `LoaderProbeManual` копирует форму, меняет только способ запуска |

## 4. Риски

| Риск | Механизм | Митигация / критерий |
| --- | --- | --- |
| TLS | Интерпретатор в этой ветке запуска ожидает валидный `TPIDR_EL0` либо ставит его сам в `_dl_sysdep_start`; ошибка = crash до первого гостевого кода | M3a: `true` — минимальный repro; не чинить «вообще», только по факту из probe |
| Auxv-баги | Неверные `AT_PHDR`/`AT_BASE`/`AT_ENTRY` — ld.so релоцирует не то и не туда | Значения из bias/PHDR, посчитанных при маппинге (§2 шаг 3); `AT_SECURE=0`, host `AT_HWCAP` |
| `PROT_EXEC` mmap из `filesDir` | W^X/SELinux может отклонить mmap сегментов из app-private файла | Probe M3a пишет errno; fallback `memfd_create` |
| Платформенный фильтр снизу | nr, убиваемый платформой, не перехватывается нашим TRAP (стек фильтров, `docs/m1-trap.md:132-138`) | Ловить по факту на M3b/M3c (какой nr); ERRNO-ответ возможен только для nr, доходящих до нашего фильтра |
| `vfork`+`execve` | Bash и glibc `system()` используют `vfork`: ребёнок делит память с гостем, shim-обёртка execve с malloc/state может повредить родителя | M3b-приёмка включает внешнюю команду из bash; обёртка execve проектировать без аллокаций до `fork` в ней; риск до конца не снимается без отдельного probe |
| Статические бинари | Нет `PT_INTERP`: прыгать не в интерпретатор, а в гостевой `e_entry`; TLS/libc-инит статика делает сама, shim/LD_PRELOAD не применимы | Вне критериев M3a–M3d; отдельная ветка no-interp (`AT_BASE=0`) и свой probe позже |
| Потоки | Fake-id в trap — per-process, ядро — per-thread (`trap.c:205-207`); потоки гостя создаёт уже ld.so/pthread через `clone` | Принять Tier0-ограничение; `fork` из многопоточного гостя — ребёнок только с вызвавшим потоком, состояние маппера не должно держать lock'ов |
| Отладка падений до jump'а | Crash в шагах 2–3 выглядит как SIGSEGV ребёнка без текста | Probe пишет этапы в `probe-result.txt` до прыжка (формат §5) |

## 5. Вехи и команды приёмки

Общее для всех проб: debug-активити `LoaderProbeManualActivity` —
новый файл по образцу `LoaderProbeActivity.kt:47-48` (существующая
проба запускает `/bin/true` через `NativeLoader.execGuest`,
`:139-148`). Формат результата пробы не изобретаем: строки
`ARCHBOX_PROBE RESULT ...` и файл `files/debugprobe/probe-result.txt`
(`LoaderProbeActivity.kt:231-241,244`; OEM-буферы logcat могут терять
строки — файл надёжнее, `:232-234`).

```powershell
adb install -r app\build\outputs\apk\debug\app-debug.apk
adb shell am start -n com.archbox.app/com.archbox.debugprobe.LoaderProbeManualActivity
adb shell run-as com.archbox.app cat files/debugprobe/probe-result.txt
```

- [ ] **M3a — `true`.** Manual-map `/usr/bin/true` (пустой выход,
  только `argv`), без единого guest-`execve`.
  Приёмка: в probe-result `RESULT loader_true_manual ... status=0
  lastError=0` и `OVERALL PASS` (формат сверяется с
  `LoaderProbeActivity.kt:185-190`). Любой иной статус с этапом
  последней пройденной стадии (§4) — это и есть ответ про TLS/auxv/EACCES.
- [ ] **M3b — bash.** PTY-сессия через manual-map, затем внешняя
  команда (первое упражнение re-entry из §2 и `vfork`-риска):
  ```bash
  # в гостевом терминале:
  echo hello; id; /usr/bin/id; bash --version | head -1
  ```
  Приёмка: все четыре команды отвечают, `/usr/bin/id` — отдельный
  гость после re-exec; канонично — `RESULT: PASS` у
  `check-bash.sh` (список скриптов — `docs/M1-TODO.md`, п. 7).
- [ ] **M3c — pacman.** Транзакция стартует и доходит до сети/репозитория:
  ```bash
  pacman -Q bash
  pacman -Sy
  ```
  Плюс ключ/пользователь из provisioning-шага M1-TODO п. 3
  (`pacman-key --list-keys`, `id archbox`). Приёмка: `pacman -Sy`
  без SIGSYS/смертей на sandbox-ключах (ключи уже ставит
  `Provisioner.kt:37`), скрипт `check-pacman.sh` — `RESULT: PASS`.
- [ ] **M3d — labwc, первый кадр.** Гостевой композитор как Wayland-
  клиент хоста (`WAYLAND_DISPLAY=wayland-0`,
  `XDG_RUNTIME_DIR=<filesDir>/.wayland-rt`):
  ```powershell
  adb logcat -s WaylandSession:V | Select-String 'session started|first frame'
  ```
  ```bash
  WAYLAND_DISPLAY=wayland-0 weston-info 2>&1 | head -20   # или wl-info
  ```
  Приёмка по устройству: первый кадр labwc на вкладке Desktop, окно
  двигается, touch/клавиатура доходят; `check-wayland.sh` — `RESULT: PASS`.

## 6. Fallback: proot как временная мера (точка решения)

Точка решения — **после M3a**: если `LoaderProbeManual` на `/bin/true`
не зелёный (два целевых устройства/OEM или один, но с воспроизводимым
`status=159`/падением на шаге 2–3, не поддающимся auxv/TLS-правкам),
manual-map не бросаем, а снимаем блокер с остальных милestones
временным путём:

- бандлим готовый `proot` в APK и запускаем гостя через него за тем же
  интерфейсом `GuestLauncher`/`NativeGuestLauncher` — слоты и
  provisioning при этом заработают без manual-map (запинный
  proot-distro тарбол для proot и так родной, `RootfsInstaller.kt:30-31`);
- цена решения честно: ptrace-оверход, fake-id из trap не применяются
  (proot живёт своим миром), а `SIGSYS`-политика платформы к ptrace
  может оказаться отдельной проблемой — это проверяется отдельным
  probe, а не предполагается успешным;
- возврат к manual-map — как только M3a зелёный: proot остаётся
  только interim-лайером за интерфейсом, не вторым путём навсегда.

Если M3a зелёный — этот раздел не активируется.
