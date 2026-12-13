# Settings and personalization

Settings and personalization lets a user open StarFlow's configuration pages from the Me tab, change the global translation execution mode and screenshot capture method, and retain those selections across Activity recreation.

## Sub-features

- `settings-me-entries` launches `SettingPageActivity` with the right `fragment_type` from `@id/translate_mode_btn`, `@id/api_config_btn`, `@id/personalization_btn`, and `@id/model_management_btn`.
- `settings-execution-mode` switches global execution mode via `@id/ocrOnlyModeLayout` and screenshot method via `@id/accessibilityLayout`, persisting both in `CustomPreference`.
- `settings-recreate-persist` destroys and recreates `SettingPageActivity` and verifies the updated execution mode and screenshot preference remain intact.
- `settings-subpages-mount` mounts `PersonalizationConfig` and `ModelManagementFragment` inside `@id/fragmentContainerView` without inflation or lifecycle crashes.

## How to get to it (user POV)

- Open `MainActivity` and tap the Me tab (`@id/me_fragment`).
- Tap Translation Mode (`@id/translate_mode_btn`), API Configuration (`@id/api_config_btn`), Personalization (`@id/personalization_btn`), or Model Management (`@id/model_management_btn`).
- Inside Translation Mode, tap an execution-mode card (`@id/translateModeLayout`, `@id/ocrOnlyModeLayout`, `@id/picModeLayout`) or screenshot method card (`@id/mediaprojectionLayout`, `@id/accessibilityLayout`).

## Driving it with control_starflow

Preconditions:

- An isolated run is launched and healthy: `python .agents/skills/verify-starflow/scripts/control_starflow.py doctor --run-id <run-id>` exits `0`.
- No floating overlay service (`FloatingBallService`, `MangaFloatingService`) or active translation job is running (running services intentionally block opening settings rows with a toast).

- **Drive settings and personalization journey.** Run `python .agents/skills/verify-starflow/scripts/control_starflow.py drive settings-personalization --run-id <run-id>`. Command exits `0` and stdout JSON reports `"status": "passed"`.
- **Confirm Me tab routing.** Inspect `out/verify-starflow/evidence/<run-id>/settings-personalization/timeline.md` and `view-tree-me-tab.txt`. All four setting rows start `SettingPageActivity` with their expected `EXTRA_FRAGMENT_TYPE` values (`1`, `2`, `3`, `8`).
- **Confirm preference mutation and persistence across recreation.** Inspect `view-tree-translation-mode-updated.txt` and `state-settings-personalization.json`. `execution_mode` equals `1` (`TranslationExecutionMode.OCR_ONLY`) and `screenshot_method` equals `"1"` (Accessibility) both immediately after clicks and after destroying and recreating `SettingPageActivity`.
- **Confirm subpage mounting.** Inspect `view-tree-personalization.txt` and `timeline.md` steps `mount-personalization` and `mount-model-management`.

## Gotchas

- Layout IDs inside `fragment_translation_mode.xml` use camelCase (`@id/ocrOnlyModeLayout`, `@id/accessibilityLayout`), whereas `fragment_about_me.xml` uses snake_case (`@id/translate_mode_btn`). Use the exact IDs from the layout.
- If `OcrLock.isRunning`, `TranslationJobRegistry.hasActiveJobs`, or `TranslationBusyRegistry.isBusy` is true, clicking execution-mode cards refuses the change and shows a busy toast instead of persisting.
- Clicking `@id/picModeLayout` when no image-translation API is configured displays a confirmation dialog prompting to open API Configuration.
