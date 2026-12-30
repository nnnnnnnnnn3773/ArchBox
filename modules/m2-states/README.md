# m2-states — shell state UX (staging)

Patched **staging copies** of the four integrated shell screens with proper
presentation states. Logic is unchanged: no engine/host calls were added,
removed, or reordered — only new visual states, new defaulted parameters,
and RU-ready `stringResource` texts.

| Staging file (this module) | Merge target |
|---|---|
| `java/com/archbox/shell/InstallerScreen.kt` | `app/src/main/java/com/archbox/shell/InstallerScreen.kt` |
| `java/com/archbox/shell/DesktopScreen.kt` | `app/src/main/java/com/archbox/shell/DesktopScreen.kt` |
| `java/com/archbox/shell/TerminalScreen.kt` | `app/src/main/java/com/archbox/shell/TerminalScreen.kt` |
| `java/com/archbox/shell/StartScreen.kt` | `app/src/main/java/com/archbox/shell/StartScreen.kt` |

`app/` was not touched. Per-file parameter diffs and the `ArchBoxApp.kt`
wiring needed to actually feed the new states are listed in `MANIFEST.md`.

## What each screen now shows

- **InstallerScreen** — Idle (`state == null` or `InstallerPhase.Idle`):
  "Ready to install" headline + big in-screen Install button. Downloading:
  big `%`, determinate bar, downloaded/total + speed rows (already existed,
  unchanged). Verifying/Extracting: distinct headline/subtitle, progress
  bar, step list (unchanged). Error: error card with prominent full-width
  Retry (existing card, button text now a string resource). Done: large
  check icon + "Open Linux" button via new `onOpenLinuxClick`.
- **DesktopScreen** — `surfaceReady = false`: spinner overlay
  ("Запуск рабочего стола…") over the still-composed surface, toolbar
  disabled. `desktopErrorMessage != null`: error icon/title/message +
  Retry button (`onDesktopRetryClick`), toolbar disabled. Default
  (`surfaceReady = true`, no error) is exactly the old behaviour.
- **TerminalScreen** — non-null `terminalExitCode`: banner above the
  terminal with "Сессия завершена (код N)" + Restart button
  (`onTerminalRestartClick`); terminal content stays composed/visible.
- **StartScreen** — no signature change. When `rootfsInstalled = false`,
  one extra storage-explainer line under the existing supporting text.
  The installed variant's button (`state.primaryActionLabel`, Open) already
  existed and is untouched.

## String keys needed from m2-ru-shell (`shell_state_*`)

This module creates **no resources**. The staging code references
`com.archbox.app.R.string.shell_state_*` (app namespace verified in
`app/build.gradle.kts`); those files will not compile until m2-ru-shell
adds the keys below to `values/strings.xml` (EN) and `values-<ru>/strings.xml`
(RU). Suggested values:

| Key | EN (`values`) | RU (`values-ru`) |
|---|---|---|
| `shell_state_installer_ready_title` | Ready to install | Готово к установке |
| `shell_state_installer_ready_subtitle` | Linux will be downloaded and unpacked on this device. This only happens once. | Linux будет загружен и распакован на этом устройстве. Это происходит только один раз. |
| `shell_state_installer_install_button` | Install Linux | Установить Linux |
| `shell_state_installer_open_linux_button` | Open Linux | Открыть Linux |
| `shell_state_installer_retry_button` | Retry install | Повторить установку |
| `shell_state_installer_cancel_button` | Cancel install | Отменить установку |
| `shell_state_desktop_starting` | Starting desktop… | Запуск рабочего стола… |
| `shell_state_desktop_failed_title` | Desktop failed to start | Не удалось запустить рабочий стол |
| `shell_state_desktop_retry_button` | Retry | Повторить |
| `shell_state_terminal_exited` | Session ended (code %1$d) | Сессия завершена (код %1$d) |
| `shell_state_terminal_restart_button` | Restart session | Перезапустить сессию |
| `shell_state_start_storage_explainer` | Needs free space on this device for the Linux rootfs. After the first download it stays on this device — no connection is needed to run it. | Нужно свободное место на устройстве для rootfs Linux. После первой загрузки он остаётся на этом устройстве — для работы подключение не требуется. |

Notes for m2-ru-shell:

- `shell_state_terminal_exited` is a **formatted** string: it takes one
  `Int` format arg (`%1$d`) — keep the placeholder in both locales.
- Pre-existing hard-coded English strings elsewhere in these screens
  (other headlines/subtitles, card labels, toolbar labels,
  `StartUiState.primaryActionLabel` in `ShellUiState.kt`) were deliberately
  left untouched to keep this diff minimal. Localizing those is a separate
  pass; only the texts listed above are referenced by this staging copy.
- `desktopErrorMessage` / installer `errorMessage` remain host-supplied
  strings shown verbatim; m2-ru-shell does not need keys for them.

## Verification

Diffed staging copies against the integrated originals (`git diff
--no-index`): InstallerScreen +101, DesktopScreen +130, TerminalScreen +66,
StartScreen +10 changed lines — all in the four files above. Not built
with Gradle (out of scope for this staging task; also blocked until the
`shell_state_*` resources land).
