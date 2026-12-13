---
name: verify-starflow
description: "Drive and verify the StarFlow Android app from a user's perspective — launch isolated runs, inspect UI hierarchies, exercise core navigation/translation/reader/settings journeys, verify Room/SharedPreferences/file persistence, and capture proof artifacts. Reach for this skill whenever proving StarFlow UI or user-journey behavior."
---

# Verify StarFlow

StarFlow (`com.moe.starflow`) is an Android 10+ (`minSdk 29`, `targetSdk 35`, `arm64-v8a`) translation app built with Android Views, ViewBinding, Navigation Component, Room, SharedPreferences, and app-private book storage.

This skill drives StarFlow's real Activities, Fragments, Views, databases, preferences, and local HTTP boundaries through a single scripted CLI helper (`control_starflow.py`) and records auditable proof artifacts.

- **Primary surface:** Android UI (`LaunchActivity`, `FirstLaunchPage`, `MainActivity` 5-tab bottom navigation, `SettingPageActivity`, `MangaReaderActivity`, `NovelReaderActivity`, `BookDataActivity`) backed by Room (`TranslationHistoryDatabase`), `CustomPreference`, `ImportedMangaStore`, and `NovelStore`.
- **Default local target (`robo`):** Isolated Robolectric SDK 34 stand-in running real `StarFlowApplication`, real Activities/Fragments/Views, real SQLite/Room, real `SharedPreferences`, real ZIP/TXT importers, and loopback HTTP servers (`127.0.0.1:0`) — safe on hosts without an Android emulator and guaranteed never to touch the user's personal phone.
- **Secondary target (`adb`, opt-in only):** Guarded read-only inspection on an explicitly authorized test device or disposable emulator via `--target adb --serial <id>`. Never auto-drive, launch, click, screenshot, uninstall, or clear data on a user's personal phone (see `AGENTS.md` and `guard/README.md`).
- **Isolation:** Every run gets its own `run-id` under `out/verify-starflow/runs/<run-id>/` (scratch fixtures + session metadata) and `out/verify-starflow/evidence/<run-id>/` (persistent proof artifacts). Multiple concurrent runs are isolated by `--run-id`; driving without `--run-id` fails closed if more than one run is active.
- **Feature map:** Read [`features/README.md`](./features/README.md) before driving. Each mapped feature has its own recipe with real View IDs, entry points, assertions, and gotchas.

## Launch

Prepare an isolated verification run from a clean scratch directory and compile only the verification driver (`:app:compileVerifyStarFlow`, without compiling the unrelated unit test suite):

```powershell
python .agents/skills/verify-starflow/scripts/control_starflow.py launch --run-id verify-01
```

Ready signal: stdout prints JSON with `"status": "ready"`, `"compiled": true`, the active `git_head`, and the absolute paths for `scratch_dir` and `evidence_dir`.

Each `drive` invocation starts from a fresh Robolectric application context (empty Room DB, empty `SharedPreferences`, empty app-private external files dir) and seeds only the feature's required fixtures inside `scratch_dir`.

Teardown is performed via `cleanup` (see [Cleanup](#cleanup)). Always run `cleanup` even after a failed iteration so scratch runs do not accumulate.

## Doctor

Run one read-only health check before driving or whenever anything looks off:

```powershell
python .agents/skills/verify-starflow/scripts/control_starflow.py doctor --run-id verify-01
```

Doctor checks:
1. Repository root (`app/build.gradle`) and current `git HEAD`.
2. `local.properties` points to an existing Android SDK directory.
3. `StarFlowJourneyDriverTest.kt` exists and its compiled `.class` is present under `app/build/tmp/kotlin-classes/debugUnitTest/`.
4. Active run `session.json` exists, matches the current `git HEAD`, and both isolated `scratch_dir` and `evidence_dir` exist.

Healthy signal: exit code `0` and `"status": "healthy"`. If `"build_revision_match"` is `false`, clean up the stale run and call `launch` again.

For an explicitly authorized test device or disposable emulator, run read-only ADB diagnostics (requires `--serial`):

```powershell
python .agents/skills/verify-starflow/scripts/control_starflow.py doctor --target adb --serial <device-serial>
```

## Drive

Drive one mapped user journey (or `all`) against the launched run:

```powershell
python .agents/skills/verify-starflow/scripts/control_starflow.py drive navigation-shell --run-id verify-01
```

Supported journey IDs (each maps 1:1 to [`features/`](./features/README.md)):
- `navigation-shell` — `LaunchActivity` first-run & returning routing + all 5 `MainActivity` bottom-nav tabs.
- `text-translate-history` — `TextTranslateFragment` language swap, real loopback OpenAI HTTP translation, Room `text_translate_record` persistence, tab reload, and `HistoryFragment` list rendering.
- `manga-import-reader` — Multi-chapter ZIP import via `MangaImporter`, `ImportMangaFragment` shelf card click, `MangaReaderActivity` chapter switching (`@id/btn_next`), `ImportedMangaStore` persistence, and reopen restoration.
- `novel-import-reader` — Multi-chapter UTF-8 TXT import via `NovelImporter`, `ImportMangaFragment` novel tab switch (`@id/import_tab_novel`), shelf card click, `NovelReaderActivity` chapter switching (`@id/btn_next`), and `NovelStore` persistence.
- `settings-personalization` — `AboutMe` -> `SettingPageActivity` entries, `TranslationMode` execution mode & screenshot method changes, persistence across Activity recreation, and mounting `PersonalizationConfig` / `ModelManagementFragment`.
- `all` — Executes all five mapped journeys in sequence inside the same run.

Handles are always real Android resource IDs (`@id/bottomNavigation`, `@id/translateButton`, `@id/fab_import`, `@id/btn_next`, `@id/ocrOnlyModeLayout`, etc.) and production Intent extras — never raw pixel coordinates or internal test-only setters.

## Evidence

Every `drive` call writes auditable proof artifacts to:

```text
out/verify-starflow/evidence/<run-id>/<feature-id>/
  summary.json            # Verdict, feature_id, entry_point, run_id, target, step_count, artifact list
  timeline.md             # Human-readable step table (action, handle, observed result, PASS/FAIL)
  timeline.json           # Machine-readable step log with timestamps
  view-tree-<step>.txt    # Real Android View hierarchy dump (class, @id, visibility, checked/selected, text, item counts)
  state-<step>.json       # Independent read-only check of Room DB rows, SharedPreferences, and disk files
```

Inspect captured evidence at any time:

```powershell
python .agents/skills/verify-starflow/scripts/control_starflow.py evidence --run-id verify-01
```

### Proof standards

- Drive the real user path (Activity -> Fragment -> real View clicks/inputs -> real Room/SharedPreferences/importers/HTTP client), never internal setters or test-only endpoints.
- Capture both the action and the resulting state (`timeline.md` + `view-tree-*.txt`), not just a boolean pass.
- Verify persisted side effects independently (`state-*.json` reads Room DB / `SharedPreferences` / disk files directly and reopens the screen to prove round-trip persistence).
- Mock only at production external boundaries (e.g., loopback `127.0.0.1` HTTP server for OpenAI-compatible API calls).

### Stand-in vs real device boundaries

The default `robo` target is a Robolectric SDK 34 JVM stand-in. It genuinely exercises StarFlow's Kotlin/Java UI lifecycle, ViewBinding, Navigation Component, Room migrations/queries, `SharedPreferences`, ZIP/TXT importers, and OkHttp JSON calls, **but does NOT verify**:
1. `arm64-v8a` native JNI/Vulkan/ONNX/llama.cpp inference (`libllamacpp.so`, `libsr.so`, PP-OCR ONNX, libarchive RAR/7z).
2. Real Android OS `MediaProjection`, `AccessibilityService` live screen capture, and `SYSTEM_ALERT_WINDOW` floating overlay z-order (`FloatingBallService`, `MangaFloatingService`).
3. Real GPU rasterization, hardware fonts, and vendor ROM (MIUI/HarmonyOS) system bars or notification channels.

Report these boundaries explicitly whenever delivering proof from the `robo` target. When real hardware verification is required and authorized by the user, build and safely install via `python guard/install_safe.py app/build/outputs/apk/debug/app-debug.apk --confirm` (see `guard/README.md`).

## Cleanup

Remove the run's scratch fixtures and session state while keeping all captured proof artifacts intact:

```powershell
python .agents/skills/verify-starflow/scripts/control_starflow.py cleanup --run-id verify-01
```

Cleanup deletes only `out/verify-starflow/runs/<run-id>/`. It never touches `out/verify-starflow/evidence/<run-id>/` and prints `preserved_evidence_file_counts` to confirm proof files survived teardown. Never kill host processes by name; Gradle daemon reuse is intentional.

## Helpers

| Helper | Invocation | Purpose |
|---|---|---|
| `scripts/control_starflow.py` | `python .agents/skills/verify-starflow/scripts/control_starflow.py <launch\|doctor\|drive\|evidence\|cleanup> ...` | Single CLI entry point orchestrating isolated runs, health checks, journey execution, evidence validation, and cleanup. |
| `:app:compileVerifyStarFlow` | `.\gradlew.bat :app:compileVerifyStarFlow` | Compiles only `com.moe.starflow.verify.*` and shared fixtures (used internally by `launch`). |
| `:app:verifyStarFlow` | `.\gradlew.bat :app:verifyStarFlow -PverifyJourney=<id> -PverifyRunId=<id> -PverifyScratchDir=<dir> -PverifyEvidenceDir=<dir>` | Runs the Android UI journey driver (`StarFlowJourneyDriverTest`) with fresh execution (used internally by `drive`). |
| `guard/install_safe.py` | `python guard/install_safe.py app/build/outputs/apk/debug/app-debug.apk --confirm` | Safe, no-uninstall APK installation for explicitly authorized real-device checks. |
