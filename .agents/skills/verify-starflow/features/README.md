# StarFlow verification map

This directory is the maintained source for verifying the user-facing behavior of StarFlow. Read this index before driving the app, then use the matching feature file as the recipe.

## Baseline preconditions

- Launch an isolated verification run with `python .agents/skills/verify-starflow/scripts/control_starflow.py launch --run-id <run-id>`.
- Keep transient scratch state under `out/verify-starflow/runs/<run-id>/scratch/` so concurrent runs do not share fixtures or session files.
- Run `python .agents/skills/verify-starflow/scripts/control_starflow.py doctor --run-id <run-id>` and require `"status": "healthy"`, `"build_revision_match": true`, and `"driver_compiled": true`.
- Never drive an unauthorized personal Android device; default verification runs against the isolated `robo` (Robolectric SDK 34) target.
- When real device or native verification is needed, verify only on an explicitly authorized test device or disposable emulator and install via `guard/install_safe.py`.

## Driving conventions

- Start every recipe from the baseline launched run unless its preconditions say otherwise.
- Prefer Android resource IDs (`@id/...`), content descriptions, and production Intent extras over pixel coordinates or view index order.
- Treat every CLI command as literal. Keep quoted arguments, journey IDs, and flags unchanged.
- Run all verification journeys through `python .agents/skills/verify-starflow/scripts/control_starflow.py drive <journey> --run-id <run-id>`.
- Always run `python .agents/skills/verify-starflow/scripts/control_starflow.py cleanup --run-id <run-id>` after the run (including failed runs); cleanup deletes scratch state and preserves proof artifacts.

## Proof and skip reporting

- Capture both the user action and the resulting state (`timeline.md`, `timeline.json`, and `view-tree-*.txt`), not only a pass/fail exit code.
- Mutation proof requires an independent read-only verification of persisted state (`state-*.json`) plus reopening the screen to confirm the saved state reloads.
- Record the `feature_id`, `entry_point`, and `run_id` in `summary.json`.
- Report any unreachable path (such as native `arm64-v8a` inference, live `MediaProjection`, or `SYSTEM_ALERT_WINDOW` overlays under `robo`) explicitly with the unmet precondition.
- Never report a skipped or stand-in-only entry point as verified on real hardware.

## Feature entry contract

Each feature file starts with an H1 title and one paragraph describing the user-visible behavior. It then uses exactly four H2 sections in this order.

1. `Sub-features` lists short IDs with one line for each behavior.
2. `How to get to it (user POV)` lists every user entry point.
3. `Driving it with control_starflow` starts with `Preconditions:` and uses labeled bullets that pair each user action with an exact command and observable result.
4. `Gotchas` lists traps that can waste or invalidate a verification run.

Keep internal implementation details out of the map. Name only user paths, stable handles, required state, commands, and observable proof.

## Features

- [Navigation shell](./navigation-shell.md) covers cold first-run onboarding routing, returning launch routing, and switching all five bottom-navigation tabs in `MainActivity`.
- [Text translate and history](./text-translate-history.md) covers source/target language swap, live HTTP text translation, recent-record persistence, and viewing saved records in the History tab.
- [Manga import and reader](./manga-import-reader.md) covers importing a multi-page ZIP comic, viewing it on the manga shelf, opening the reader, turning pages, and restoring reading progress on reopen.
- [Novel import and reader](./novel-import-reader.md) covers importing a multi-chapter UTF-8 TXT novel, switching to the novel shelf tab, and opening the novel reader with chapter/page indicators.
- [Settings and personalization](./settings-personalization.md) covers opening settings sections from the Me tab, changing execution mode and screenshot capture preference, and surviving Activity recreation.
