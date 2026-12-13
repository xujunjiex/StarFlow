# Navigation shell

Navigation shell routes a cold launcher start to onboarding on first run or directly to the main five-tab workspace on returning runs, and lets users switch cleanly across all five primary tabs without losing checked-state synchronization.

## Sub-features

- `nav-first-launch` routes a fresh install (`Is_First_Run=true`) from `LaunchActivity` to `FirstLaunchPage` and marks first run completed.
- `nav-returning-launch` routes subsequent launches (`Is_First_Run=false`) from `LaunchActivity` directly to `MainActivity`.
- `nav-default-tab` opens `MainActivity` on the Translate tab (`@id/translate_fragment`) with its bottom-navigation item checked.
- `nav-switch-all-tabs` navigates through Text Translate, Shelf/Import, History, Me, and back to Translate, mounting each real screen cleanly.

## How to get to it (user POV)

- Open StarFlow from the Android launcher (`LaunchActivity`).
- Tap each of the five bottom-navigation tabs in `MainActivity` (`@id/text_translate_fragment`, `@id/import_manga_fragment`, `@id/translate_fragment`, `@id/history_fragment`, `@id/me_fragment`).

## Driving it with control_starflow

Preconditions:

- An isolated run is launched and healthy: `python .agents/skills/verify-starflow/scripts/control_starflow.py doctor --run-id <run-id>` exits `0`.
- Starting preferences are clean (fresh Robolectric application context per `drive`).

- **Drive full navigation journey.** Run `python .agents/skills/verify-starflow/scripts/control_starflow.py drive navigation-shell --run-id <run-id>`. Command exits `0` and stdout JSON reports `"status": "passed"`.
- **Verify cold vs returning routing.** Inspect `out/verify-starflow/evidence/<run-id>/navigation-shell/timeline.md`. Steps `first-launch-route` and `returning-launch-route` confirm `LaunchActivity` starts `FirstLaunchPage` first (persisting `Is_First_Run=false`) and `MainActivity` on the next launch.
- **Verify default and switched tabs.** Inspect `out/verify-starflow/evidence/<run-id>/navigation-shell/view-tree-default-tab.txt`, `view-tree-after-all-tabs.txt`, and `state-navigation-shell.json`. All five destinations mount their matching Fragment with checked navigation state and visible anchor controls (`@id/translateButton`, `@id/fab_import`, `@id/history_tab_layout`, `@id/translate_mode_btn`).
- **Verify evidence summary.** Run `python .agents/skills/verify-starflow/scripts/control_starflow.py evidence --run-id <run-id>`. `navigation-shell` shows `"passed": true` with both view-tree snapshots and persisted state JSON.

## Gotchas

- `LaunchActivity` waits 1,500 ms before routing; checking the next Activity before the delay elapses produces a false failure.
- `@id/bottomNavigation` orders `@id/text_translate_fragment` first (`orderInCategory="1"`), while the start destination is `@id/translate_fragment` (`orderInCategory="3"`). Checking both active Fragment and `menu.findItem(...).isChecked` catches tab highlight desync.
- Leaving `@id/text_translate_fragment` while an active translation is running triggers a leave-confirmation dialog instead of immediate tab navigation.
