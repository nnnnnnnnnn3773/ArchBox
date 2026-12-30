# Wayland compositor — attribution

`libwnwayland.so` (`app/src/main/cpp/waylandcomp/`) — вендоренная копия из
проекта **CronyX** (`winlator-ref4ik--bionic-ref4ik`), где композит пришёл из
проекта **Bannerlator** (автор — **The412Banner**), форка Winlator.

## Лицензии компонентов

- **Bannerlator целиком — GNU GPL-3.0** (полный текст:
  `docs/licenses/GPL-3.0.txt`, оригинал —
  `Bannerlator-feat-steam-native/LICENSE` в дереве CronyX, см. также
  `THIRD-PARTY-LICENSES.md` там же: «Bannerlator is a derivative work
  distributed as a whole under the GNU General Public License, version 3»).
  Код композита (`src/`, `generated/`, `shaders/`) — собственная разработка
  линии Bannerlator.
- **Протоколы `banner_ahb_v1` и `banner_desktop_v1`** (`protocols/*.xml`) —
  **MIT, Copyright 2026 The412Banner** (текст в заголовках самих XML).
- **Winlator upstream — MIT, Copyright (c) 2023 BrunoSX**
  (`docs/licenses/WINLATOR-MIT.txt`, оригинал — корневой `LICENSE` CronyX).
- **libwayland-server 1.26** (`prebuilt/`) — MIT (проект Wayland).
- **libffi** (`prebuilt/lib/libffi.so`, arm64-сборка из Bannerlator) — MIT.
- **adrenotools + linkernsbypass** (`cpp/adrenotools/`) — BSD-2-Clause,
  Copyright (c) Billy Laws (см. `cpp/adrenotools/LICENSE`).

## Следствие для ArchBox

Распространение ArchBox с этим композитом должно соблюдать условия GPL-3.0
в части кода Bannerlator (предоставление исходников соответствующего кода
получателям). Полный аудит — `docs/licenses-audit.md`. До публичного релиза
решение о лицензировании всего приложения должен принять владелец.
