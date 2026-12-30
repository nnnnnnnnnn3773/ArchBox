# TRANSLATION-NOTES — shell RU localization (m2-ru-shell)

Scope: every user-visible string of the shell screens (`ArchBoxApp` tabs,
`StartScreen`, `InstallerScreen`, `TerminalScreen` chrome, `DesktopScreen`
+ toolbar, `SettingsScreen`) in `res/values/strings.xml` (EN canonical) and
`res/values-ru/strings.xml` (complete RU). 94 `shell_*` keys in both files.

## Terminology decisions (glossary)

| EN term | RU used | Notes |
|---|---|---|
| Linux system | **Linux-система** | Default UI wording for the installed system (Start card title/status, installer “ready” headline, no-system note). Gender agreement follows «система»: «Установлена», «Linux-система готова» |
| rootfs | **rootfs** (kept) in technical details; **Linux-система** in general UI copy | Kept verbatim where the text describes the actual download/unpack mechanics: installer steps («Скачать rootfs», «Распаковать rootfs»), downloading subtitle («пока скачивается rootfs»), Start note under the button («Один раз скачивает rootfs Arch Linux…»), terminal subtitle («Arch Linux · rootfs»), extracting subtitle («Распаковка rootfs (корневой файловой системы)…»). General/status copy uses «Linux-система» |
| root filesystem | корневая файловая система | Only in the extracting subtitle, paired with `(rootfs)` |
| Desktop (tab/title) | **Рабочий стол** | Standard RU term for an OS desktop; used consistently (tab, screen title, tagline, settings descriptions, placeholders). Longest bottom-nav label — see “Layout risks” |
| Start (tab/screen) | **Главная** | The tab has a Home icon and is the landing screen; RU Android convention for the home tab is «Главная». The installer's “start screen” reference is likewise «главный экран», keeping the cross-reference consistent. Literal «Старт» was rejected as less natural here |
| Settings | Настройки | Identical for tab and screen title (separate keys anyway) |
| Linux (tab) | Linux | Proper noun, unchanged |
| terminal | терминал | «Терминал Linux», «Очистить терминал» (content description) |
| session (graphical Linux session) | сеанс | «Графический сеанс Linux» (not «сессия») |
| download / downloading | скачивание / скачать | One concept everywhere («Скачивание», «Скачано», «Проверка скачивания»); «загрузка» rejected as ambiguous (also = loading) |
| checksum | контрольная сумма | «Проверить контрольную сумму», «Сверяем скачанное с контрольной суммой» |
| install / Install Linux | установка / Установить Linux | Infinitive for buttons/headlines («Установить Linux», «Отменить установку», «Повторить установку», «Ошибка установки» / headline «Не удалось установить») |
| Edition (app edition) | Редакция | Full → «Полная», Lite → «Облегчённая» (feminine agreement with «редакция») |
| GPU driver | Драйвер GPU | «GPU»/abbreviation kept in Latin, as usual in RU tech UI |
| Auto (driver) | Авто | Short segment label; «Автоматически» would overflow the 3-way segmented control |
| Software (driver/renderer) | Программный; desc. «Программный рендерер» | «рендерер» is the established RU graphics loanword for *renderer* |
| Turnip | Turnip | Proper noun (driver name), untranslated |
| screen scale | масштаб экрана | Note rendered as natural RU fragments («При меньших значениях больше места, при больших — крупнее текст…») |
| Keys / Paste / Full / Kill (desktop toolbar) | Клавиши / Вставить / Полный экран / Завершить | «Full» is expanded from the EN truncation to the standard RU fullscreen phrase (layout risk below). «Kill» → «Завершить» (terminate the session); slang «Убить» rejected for UI |
| surface (placeholder texts) | область / экран рабочего стола | «Здесь появится экран рабочего стола», «…заполняет эту область через специальный слот» |
| slot | слот | Placeholder texts are developer-facing; «слот» kept as the tech term |
| Phase / Steps | Этап / Этапы | Same root word for both installer concepts |
| Progress (card title) | Ход установки | More specific/natural than calque «Прогресс» |
| Ready / Done (phases) | Готово к установке / Готово | Kept distinct in RU (Idle vs completed) despite both being “ready/done”-like in EN |
| Open-source licenses | Лицензии открытого ПО | Established RU Android wording |
| Third-party notices | Уведомления третьих лиц | Subtitle: «Уведомления о библиотеках, входящих в состав приложения» |
| Language / system default | Язык / «Русский (по умолчанию)» | The RU value is used when the EN default constant from `SettingsUiState` is displayed under a RU locale (see mapping pattern below) |
| Unknown / Unknown device | Неизвестно / Неизвестное устройство | Fallbacks for missing Build/size/version data |
| Installed / Not installed | Установлена / Не установлена | Feminine agreement with «Linux-система» |
| Architecture / Size on disk / Version / Status / Model | Архитектура / Размер на диске / Версия / Статус / Модель | Standard field labels; «Android» and the `(API n)` format are unchanged |

Style conventions: formal-neutral «вы» forms («Нажмите», «Откройте»,
«Не закрывайте», «вашем телефоне») throughout; «ё» written consistently
(«ещё», «Облегчённая»); tab/button names referenced inside sentences use
Russian quotes, e.g. «на вкладке «Linux»» and «Нажмите «Установить Linux»»;
em dash «—» in RU notes. EN values are byte-identical
to the original hardcoded strings (including punctuation and the «·» in
«Arch Linux · rootfs»).

## Untranslated / identical in RU (proper nouns & symbols)

- Proper nouns: **ArchBox**, **Linux**, **Arch Linux**, **Android**,
  **API**, **GPU**, **Vulkan**, **Adreno**, **Turnip**.
- «ANDROID LINUX» eyebrow → «LINUX НА ANDROID» (only word order localized;
  both words are product/platform names).
- Byte-size units in `formatBytes` (`B`, `KB`, `MB`, `GB`, `TB`) and the
  `/s` suffix in `formatBytesPerSecond` are kept as Latin SI-style symbols
  (also «—» for unknown speed, `%`, digits). RU typography would prefer
  «КБ/МБ/ГБ/с», but these come from the non-Composable `ShellUiState`
  formatter shared with the host; Latin units are the common convention in
  RU tech UIs. Recorded as a known limitation, not silently “fixed”.
- `rootfs` retained in the technical-detail strings listed in the glossary.

## Strings intentionally left in code (not user-visible in the shipped app)

- `@Preview(name = …)` values and preview fixture data (e.g. “Pixel 8”,
  preview error message “Checksum mismatch…”) — developer-only, and preview
  names must be compile-time constants so they cannot be resources anyway.
- Internal Compose animation labels: `"Shell destination"` (ArchBoxApp),
  `"segmentFill"` (theme/Glass.kt), `"navIndicator"` (theme/GlassNavBar.kt).
- `formatScale`'s `"%d%%"` pattern (digits + % only, locale-neutral).
- KDoc/comments in `ShellUiState.kt`.
- Theme files (`theme/ArchBoxTheme.kt`, `Glass.kt`, `GlassNavBar.kt`) were
  **not staged** — they contain no user-visible strings (all labels are
  parameters supplied by the now-localized callers). See `MANIFEST.md`.

## Display-site mapping pattern (state layer has no Compose scope)

`ShellUiState.kt`, and the `String` default parameters of `DesktopScreen` /
`TerminalScreen`, are non-Composable public API also used by the host app.
Changing them to resource IDs/Context would break the host contract, so the
patched screens localize the **known EN defaults at display time** and pass
host-supplied custom values through unchanged:

- Start primary button: branched on `rootfsInstalled`
  (`shell_start_primary_open` / `shell_start_primary_install`);
  `StartUiState.primaryActionLabel` itself is retained unchanged.
- Device fallbacks: exact `"Unknown device"` / `"Unknown"` defaults →
  `shell_unknown_device` / `shell_unknown`.
- Installer steps: labels matching the three EN defaults from
  `defaultInstallerStepsFor` → `shell_installer_step_download/verify/extract`
  by index; custom step labels are shown verbatim.
- Settings language: label equal to `"English (system default)"` →
  `shell_settings_language_system_default`.
- Desktop/Terminal default titles/subtitles: equal-to-default →
  `shell_desktop_*` / `shell_terminal_*`; custom titles pass through.

Maintenance warning: if any of those EN defaults changes in `ShellUiState.kt`,
`DesktopScreen.kt` or `TerminalScreen.kt`, update the matching literals in the
staging screens (each site has a short comment pointing here).

## Out of shell scope / host responsibilities

- Host/engine-supplied texts displayed verbatim by the shell: installer
  `errorMessage`, custom `InstallerStep.label`s, custom screen titles,
  `deviceModel`/`androidVersion`/`abi`/`rootfsVersion` values, and a
  host-computed `languageLabel` (e.g. a `Locale` display name — the host
  should supply it already localized; the shell only maps its own EN default).
- Terminal/desktop module slot contents (real terminal view, VNC/Wayland
  surface) belong to those modules; only the shell chrome/placeholders here
  were localized.
- Host code (`ArchBoxHost`, `MainActivity`, …) was not touched (staging only).

## Layout risks to visually check after integration (RU strings are longer)

- Bottom nav: «Рабочий стол» and «Настройки» vs EN “Desktop”/“Settings” at
  11sp in a 4-tab bar.
- Desktop floating toolbar: «Полный экран» (expanded from EN “Full”) plus
  «Клавиши»/«Вставить»/«Завершить» — check total width on narrow phones.
- Settings segmented controls: «Облегчённая» (Edition) and the three GPU
  labels («Авто» / «Turnip» / «Программный»).
- Installer step «Проверить контрольную сумму» wraps like the EN “Verify
  checksum” row; no action expected, just eyeball it.

## Assumptions

- App namespace is `com.archbox.app`, hence `import com.archbox.app.R`
  (verified in `app/build.gradle.kts`); string resources are merged into the
  app module's `res/` (see `MANIFEST.md`).
- RU locale is selected by Android's standard `values-ru` mechanism; there is
  still no in-app language switch (per the Settings note), so
  `shell_settings_language_system_default` = «Русский (по умолчанию)» is
  correct whenever the RU resources are active.
