# ArchBox — adaptive icon (res/)

Содержимое — заготовка для `app/src/main/res/` будущего репозитория:

| Файл | Назначение |
| --- | --- |
| `drawable/ic_launcher_foreground.xml` | Vector: layered glass arch + „A“ + tray (Arch blue `#1793D1`) |
| `values/ic_launcher_background.xml` | Фон `@color/ic_launcher_background` = `#0B2239` |
| `mipmap-anydpi-v26/ic_launcher.xml` | Adaptive icon (square) |
| `mipmap-anydpi-v26/ic_launcher_round.xml` | Adaptive icon (round) |

Установка: скопировать эти каталоги в `app/src/main/res/` и в манифесте:

```xml
android:icon="@mipmap/ic_launcher"
android:roundIcon="@mipmap/ic_launcher_round"
```

`minSdk` приложения = 26, поэтому legacy PNG для `<26` не нужны —
`mipmap-anydpi-v26` достаточно. Градиентный фон при желании делается
позже одним drawable вместо `@color` (см. комментарий в values-файле).
Форма простых фигур (safe zone в foreground уже соблюдена) — не усложнять.
