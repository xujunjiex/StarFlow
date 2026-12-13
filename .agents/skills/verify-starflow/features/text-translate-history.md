# Text translate and history

Text translate and history lets a user swap source and target languages, translate entered text through a configured HTTP provider, persist the recent translation record in Room, reload it on returning to the tab, and view persisted translation history in the History tab.

## Sub-features

- `text-swap-lang` swaps source and target language button labels and restores them on a second click.
- `text-translate-http` sends user input over StarFlow's real OpenAI-compatible HTTP client and renders the translated text in `@id/outputText`.
- `text-recent-persist` writes a `text_translate_record` row to `TranslationHistoryDatabase` and renders it in `@id/recentContainer` after leaving and reopening the tab.
- `history-game-list` displays persisted game translation entries in `@id/rv_game_history` on the History tab.

## How to get to it (user POV)

- Open `MainActivity` and tap the Text Translate tab (`@id/text_translate_fragment`).
- Enter text in `@id/inputEdit`, optionally click `@id/swapButton` or language selectors (`@id/srcLangButton`, `@id/tgtLangButton`), and click `@id/translateButton`.
- Tap the History tab (`@id/history_fragment`) to browse saved game and manga translation history.

## Driving it with control_starflow

Preconditions:

- An isolated run is launched and healthy: `python .agents/skills/verify-starflow/scripts/control_starflow.py doctor --run-id <run-id>` exits `0`.
- Host loopback (`127.0.0.1` ephemeral port) is available for the production HTTP boundary stub.

- **Drive text translation and history journey.** Run `python .agents/skills/verify-starflow/scripts/control_starflow.py drive text-translate-history --run-id <run-id>`. Command exits `0` and stdout JSON reports `"status": "passed"`.
- **Confirm language swap and live HTTP translation.** Inspect `out/verify-starflow/evidence/<run-id>/text-translate-history/timeline.md` and `view-tree-after-translate.txt`. `@id/outputText` displays the translated text returned by the loopback endpoint and `loopback_requests` is `1`.
- **Confirm Room persistence and second-view reload.** Inspect `out/verify-starflow/evidence/<run-id>/text-translate-history/state-text-translate-history.json`. `text_translate_records` is `1`, matching both original and translated strings, and `recent_container_children` is `>= 1` after switching away and back to `@id/text_translate_fragment`.
- **Confirm History tab rendering.** Inspect `out/verify-starflow/evidence/<run-id>/text-translate-history/view-tree-history-tab.txt`. `@id/rv_game_history` renders the persisted game history group (`history_game_groups >= 1`).

## Gotchas

- Local GGUF (`LlamaCpp`) and NLLB engines require `arm64-v8a` native libraries and downloaded weights, which are unavailable in the JVM `robo` stand-in; this journey exercises the real OpenAI-compatible HTTP client against a local loopback server instead.
- `TextTranslateFragment` stores recent records in `text_translate_record`, whereas `HistoryFragment` reads `translation_history`; both tables must be checked independently rather than assuming they share a single DAO.
- `TextTranslateFragment` persists its own source/target language keys (`text_source_lang`, `text_target_lang`) independently of global preferences once changed.
