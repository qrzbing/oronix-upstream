<!-- owns: app/java/today/honkai/oronix/ui/, app/java/today/honkai/oronix/widget/, app/i18n/ -->
<!-- tests: make i18n && make test-java -->

# UI, Settings Information Architecture & i18n

## Settings ownership

`app/java/today/honkai/oronix/MainActivity.java` owns navigation and search routing. `app/java/today/honkai/oronix/ui/` owns screen composition. Trace a setting from its row through persisted scope to the live consumer, including service restart and instance overrides.

| Scope | Placement |
| --- | --- |
| Global | Appearance, Window & Display, Input & Keyboard, Components/Drivers/Extensions, Network/Mirrors/Sources, Instance Defaults & Data, Service/Permissions/About. |
| `SECTION_PERMISSIONS` | All Files Access, notifications, battery optimization, shortcut permissions and phantom process limit belong only here. |
| `SECTION_KEYBINDINGS` | Physical keyboard mode, shortcuts, remapping and KeyBridge. Keep the cursor pan toggle inline in Input & Keyboard and its search result. |
| `SECTION_COMPAT` and `SECTION_ABOUT` | Put rendering, sandbox and clipboard toggles in compatibility. Put host, kernel and PID diagnostics in About. |
| Instance | Tools, environment, graphics/display/compatibility overrides, managed base and default config updates, backup and destructive actions. Offer `${XDG_CONFIG_HOME:-$HOME/.config}/oronix/profile.sh` first for shell customization without a rebuild. |

## Interaction and Android constraints

- Keep `MainActivity` in the root package. Build screens with the `widget/` toolkit (`UiKit`, `FormBuilder`, `SelectionDialog`, `SecureWindows`), which depends only on `core/`, `I18n`, `R` and `S` and compiles before the screens. No AndroidX, `AlertDialog` or `Spinner`. Compile with `--release 11 -Xlint:deprecation`.
- More than five actions need a full `OronixActivity` with categorized instant-save cards and preserved scroll. Group 2–6 related rows, omit decorative leading icons and avoid duplicate actions. Keep subtitles absent or one line when a right-hand value explains the row. Put warnings and technical detail on the subpage.
- Wrap chip rows with `UiKit.flowRow()` and `ChipLinearLayout`. Keep watermarks subtle (alpha 0.16). Route actionable GPU badges to the appropriate fix or management screen via pure policy.
- At 840 dp switch to a left rail with centered content. Allow wide catalog and detail views. Register `OnBackInvokedCallback` only on Settings. Back clears search, returns Home and then yields to native predictive back.
- `OronixActivity` keeps one `FormBuilder` per page. `onRenderPage()` describes the whole page and `RetainedChildren` reuses rows by kind and title, so call `renderPage()` or `scheduleRenderPage()` directly from switch handlers. An inline form's `value()` must be the draft that `onDraftChanged()` updates.
- Preserve focus, scroll and switch animation on updates. Coalesce redraws per frame without replacing active Settings search. Instance app search debounces typing (100 ms) and clears immediately. Respect `ValueAnimator.areAnimatorsEnabled()`.
- Run file, network, Nix, logcat, `/proc`, `ApplicationExitInfo` and GPU work off-thread. Post results to a live UI owner.

## Search and localization

1. For every added, moved, renamed or removed setting, update `SettingsSearchLogic` and its test, bilingual titles and old/new aliases, deep targets, and `MainActivity.openSettingsSearchTarget()`. Check where each result lands.
2. Edit domain JSON under `app/i18n/en/` and `app/i18n/zh-CN/`. Keep `_meta.json`, key sets and `printf` specifiers aligned with canonical English. Remove unused keys symmetrically. `tools/I18nCompiler.java` rejects monolithic `<lang>.json`.
3. `make i18n` generates integer IDs and `i18n/index.tsv` plus per-tag text assets. Keep `S.*` compile-time constants because the build strips `S.class` before R8/D8. Android loads assets into pure-JVM `I18n`. Keep search logic Android-free too and register new pure production classes in `tools/pure-jvm-classes.txt`.
4. Check stale names in `AGENTS.md`, `README.md`, `README_zh.md` and paired `docs/` and `docs/zh-CN/` pages. Sync relevant getting-started, architecture/build, keyboard/IME, casting, GPU and security guidance. Preserve historical releases and `docs/comparisons/`.

## Known Debt (Do Not Imitate)

Segmented controls and views the caller builds (`custom()`, `surfaceCard()`, `addView()` and trailing views) are still replaced on every render, and `MainActivity` and several dialogs still redraw with `removeAllViews()`. `AutoTransition` tracks view identity or ID, so applying it to replaced views flashes the page. Use it for persistent visibility changes.

## Verification

```bash
# Validate EN/zh-CN key & printf parity and regenerate S.java + i18n assets
make i18n

# Static architecture checks (incl. zero AndroidX/AlertDialog/Spinner) + all pure-JVM Java tests
make test-java

# Focused i18n & settings search tests
java -cp build/test-classes today.honkai.oronix.I18nTest
java -cp build/test-classes today.honkai.oronix.ui.SettingsSearchLogicTest
```
