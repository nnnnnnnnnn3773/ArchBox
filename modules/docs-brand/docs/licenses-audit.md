# ArchBox — аудит сторонних лицензий

> **Gate: публичный релиз запрещён, пока этот аудит не завершён** —
> все строки закрыты (значение в «Статус» снято) или явно приняты
> владельцем записью в этой таблице. Лицензия собственного кода
> приложения пока TBD владельцем (см. корневой `README.md`).

Режимы использования: `copy` — код копируется в репозиторий;
`binary` — готовый бинарь в дистрибутиве; `dependency` — библиотека
через пакетный менеджер; `study` — только изучение, код не копируется.
URL «уточнить» не выдумываем — их обязан подтвердить владелец (именно
эти строки блокируют гейт).

| Компонент | Лицензия | Источник | Режим | Действие нужно | Статус |
| --- | --- | --- | --- | --- | --- |
| CronyX `waylandcomp` | Собственный код владельца; нужна атрибуция (CREDITS) | Локальная копия владельца. В проверенной копии `LICENSE`/`CREDITS` на верхнем уровне не найдены | copy (vendored, read-only) | Зафиксировать источник/версию копии; добавить CREDITS/атрибуцию в репо; подтвердить права и текст атрибуции | TODO |
| `libwayland-server` (prebuilt) | MIT | https://gitlab.freedesktop.org/wayland/wayland | binary (`.so`) | Положить MIT-notice в дистрибутив (third-party notices); зафиксировать версию и происхождение prebuild | TODO |
| `libffi` | MIT | https://sourceware.org/libffi/ | binary / dependency | Приложить notice, зафиксировать версию | TODO |
| AdrenoTools (из CronyX `cpp`) | Upstream BSD-2-Clause (bylaws/libadrenotools) | Наша копия идёт через CronyX; upstream: https://github.com/bylaws/libadrenotools | copy | Сверить копию CronyX с upstream; приложить BSD-2 notice (Billy Laws); зафиксировать версию/коммит копии | TODO |
| NixBox | **Не найдена** | URL уточнить (локально, из исследования) | **clean-room only** | **DO NOT copy code.** Только идеи/поведение своими словами; любой код из NixBox в репо не попадает | Запрет copy |
| ThothTerm (Android) | Apache-2.0 (форк `AndroidThothTerm`; у desktop-репозитория лицензия другая) | https://github.com/Lord1Egypt/AndroidThothTerm | copy (планируется, терминал) | Брать только Android Apache-2.0 ветку; перепроверить `LICENSE` в выбранной ветке перед копией; сохранить NOTICE | TODO |
| proot-distro rootfs tarballs | Пакеты Arch — каждая своя (GPL и др. микс); лицензии лежат внутри rootfs | https://github.com/termux/proot-distro ; https://archlinuxarm.org/ | binary (tarball) / study скриптов сборки | Проверить лицензию distro-build скриптов **до** копирования любого скрипта; в notices дать ссылку на лицензии Arch-пакетов; права на пакеты себе не заявлять | TODO |
| Termux terminal emulator (lineage) | Apache-2.0 (AOSP lineage) | https://github.com/termux/termux-app (`terminal-emulator`, `terminal-view`) | copy (адаптация) | Сохранить Apache NOTICE и AOSP-атрибуцию; отметить свои изменения | TODO |
| commons-compress | Apache-2.0 | https://commons.apache.org/proper/commons-compress/ | dependency (Gradle 1.21, уже в `libs.versions.toml`) | Оставить NOTICE при релизе | TODO ship notices |
| xz (`org.tukaani:xz`) | Уточнить по артефакту (исторически public domain) | уже в `libs.versions.toml` (1.7) | dependency | Проверить фактическую лицензию в артефакте 1.7, внести сюда | TODO |
| Compose / AndroidX | Apache-2.0 | https://developer.android.com/jetpack/androidx | dependency (Compose BOM 2025.02.00 и др.) | Оставить notices при релизе | TODO ship notices |
| Mesa / guest-пакеты | Mesa — MIT-семейство; guest-пакеты — микс MIT/GPL по пакетам Arch | https://www.mesa3d.org/ ; пакеты в rootfs | binary (внутри rootfs) | Не смешивать с хостовым кодом; лицензии пакетов остаются в rootfs (`/usr/share/licenses`); перед релизом сделать inventory rootfs и оценить source-обязательства по GPL-пакетам | TODO |
| LocalDesktop | GPL-3.0 (study-only) | URL уточнить | study | **DO NOT COPY** без GPL-compliance решения владельца | Запрет copy |
| IntelNode | GPL-3.0 (study-only) | URL уточнить | study | **DO NOT COPY** без GPL-compliance решения владельца | Запрет copy |
| Trierarch | GPL-3.0 (study-only) | URL уточнить | study | **DO NOT COPY** без GPL-compliance решения владельца | Запрет copy |
| Termux:X11 | GPL-3.0 (study-only) | https://github.com/termux/termux-x11 (проверить) | study | **DO NOT COPY** без GPL-compliance решения владельца (GPL потянет source disclosure всего work'а) | Запрет copy |

Заметки:

- Тулчейн сборки (JDK17/SDK/NDK на этом ПК) в дистрибутив не входит —
  notices по нему не нужны; пинятся только версии в build scripts.
- GPLv3 study-only: изучение поведения допустимо, перенос кода/фрагментов
  запрещён, пока владелец письменно не примет GPL-условия для всего
  распространяемого продукта.
- При закрытии строки: проставить версию/коммит источника и дату проверки
  прямо в этой таблице; «TODO» без действия не оставлять на релизе.
