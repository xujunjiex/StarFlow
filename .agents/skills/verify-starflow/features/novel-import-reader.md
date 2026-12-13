# Novel import and reader

Novel import and reader lets a user import a multi-chapter UTF-8 text novel into app-private storage, switch the shelf to the Novel tab, tap the card to open `NovelReaderActivity`, switch chapters with `@id/btn_next`, and persist reading chapter progress.

## Sub-features

- `novel-import-txt` detects format, splits chapters, copies a UTF-8 TXT file into app-private storage, and persists metadata in `NovelStore`.
- `novel-shelf-tab` switches `ImportMangaFragment` from Manga to Novel via `@id/import_tab_novel` and reveals `@id/novel_shelf_list`.
- `novel-reader-open` taps the novel shelf card to launch `NovelReaderActivity` and renders the Chapter 1 title (`@id/tv_page_indicator`) and page counter (`@id/tv_page_counter`) inside `@id/top_pill`.
- `novel-reader-switch-chapter` clicks `@id/btn_next` to switch to Chapter 2 and persists `lastReadChapter=1` in `NovelStore`.

## How to get to it (user POV)

- Open `MainActivity`, tap the Import/Shelf tab (`@id/import_manga_fragment`), and tap the Novel segment (`@id/import_tab_novel`).
- Tap the import FAB (`@id/fab_import`) to import a TXT/EPUB/HTML novel, then tap the novel card in `@id/novel_shelf_list` to open `NovelReaderActivity`.
- Inside `NovelReaderActivity`, view `@id/top_pill` (chapter title + page counter), tap `@id/btn_next` / `@id/btn_prev` to switch chapters, or use `@id/btn_menu` and `@id/btn_back`.

## Driving it with control_starflow

Preconditions:

- An isolated run is launched and healthy: `python .agents/skills/verify-starflow/scripts/control_starflow.py doctor --run-id <run-id>` exits `0`.
- Scratch directory `out/verify-starflow/runs/<run-id>/scratch/` is writable for generating the temporary 2-chapter UTF-8 TXT fixture.

- **Drive novel import and reader journey.** Run `python .agents/skills/verify-starflow/scripts/control_starflow.py drive novel-import-reader --run-id <run-id>`. Command exits `0` and stdout JSON reports `"status": "passed"`.
- **Confirm TXT import and novel shelf click.** Inspect `out/verify-starflow/evidence/<run-id>/novel-import-reader/view-tree-novel-shelf.txt` and `timeline.md`. Clicking `@id/import_tab_novel` makes `@id/novel_shelf_container` `VISIBLE` and clicking the first item in `@id/novel_shelf_list` launches `NovelReaderActivity`.
- **Confirm chapter switching and persistence.** Inspect `view-tree-novel-reader-ch1.txt`, `view-tree-novel-reader-ch2.txt`, and `state-novel-import-reader.json`. Chapter 1 renders with a non-zero page count, clicking `@id/btn_next` transitions to Chapter 2, and `persisted_last_read_chapter` equals `1` after closing the reader.

## Gotchas

- `NovelReaderActivity` validates `library_location` and `library_book_uuid` via `LibrarySessions.checkReaderIntent`; always launch from the real shelf card click rather than a bare `EXTRA_NOVEL_ID` Intent.
- Novel pagination computes layout asynchronously; `@id/tv_page_counter` briefly displays `· 0/0` before pagination finishes, so wait until the counter leaves `0/0`.
- `NovelReaderActivity` splits `@id/top_pill` into two `TextView`s (`@id/tv_page_indicator` for chapter name and `@id/tv_page_counter` for page ratio) so long chapter names ellipsize without hiding the page number.
- Illustrated novel OCR/image translation and local GGUF chapter translation require native `arm64-v8a` libraries and are not covered by the `robo` stand-in.
