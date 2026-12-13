# Manga import and reader

Manga import and reader lets a user import a multi-chapter comic archive into app-private storage, see it on the manga bookshelf, tap the card to open `MangaReaderActivity`, switch chapters with the reader controls, and resume at the saved chapter/page when reopening the comic.

## Sub-features

- `manga-import-zip` copies and indexes a 2-chapter (3-page) ZIP comic into app-private storage and persists metadata in `ImportedMangaStore`.
- `manga-shelf-display` lists the imported comic in `@id/recyclerView` on the Shelf/Import tab (`@id/import_manga_fragment`).
- `manga-reader-switch-chapter` taps the shelf card to open `MangaReaderActivity`, renders the chapter/page indicator (`@id/tv_page_indicator`), and advances to Chapter 2 via `@id/btn_next`.
- `manga-reader-resume` persists `lastReadPage` on close and restores Chapter 2 when `MangaReaderActivity` is reopened.

## How to get to it (user POV)

- Tap the Import/Shelf tab (`@id/import_manga_fragment`) in `MainActivity`.
- Tap the import FAB (`@id/fab_import`) to choose a comic archive or folder, then tap the comic card in `@id/recyclerView` to launch `MangaReaderActivity`.
- Inside `MangaReaderActivity`, swipe or tap screen edges to turn pages, use `@id/btn_next` / `@id/btn_prev` to switch chapters, and use `@id/btn_menu` / `@id/btn_back` for reader options and exit.

## Driving it with control_starflow

Preconditions:

- An isolated run is launched and healthy: `python .agents/skills/verify-starflow/scripts/control_starflow.py doctor --run-id <run-id>` exits `0`.
- Scratch directory `out/verify-starflow/runs/<run-id>/scratch/` is writable for generating the temporary 2-chapter (3-page) sample PNG ZIP fixture.

- **Drive manga import and reader journey.** Run `python .agents/skills/verify-starflow/scripts/control_starflow.py drive manga-import-reader --run-id <run-id>`. Command exits `0` and stdout JSON reports `"status": "passed"`.
- **Confirm archive import and shelf click.** Inspect `out/verify-starflow/evidence/<run-id>/manga-import-reader/view-tree-manga-shelf.txt` and `timeline.md`. The 2-chapter ZIP is copied to `localRoot`, persisted in `ImportedMangaStore`, `@id/recyclerView` reports `items>=1`, and clicking the first shelf card launches `MangaReaderActivity` with `library_location` and `library_book_uuid`.
- **Confirm chapter switch and progress persistence.** Inspect `view-tree-manga-reader-ch1.txt`, `view-tree-manga-reader-reopened.txt`, and `state-manga-import-reader.json`. `@id/tv_page_indicator` advances from Chapter 1 (`1/2`) to Chapter 2 (`1/1`) after clicking `@id/btn_next`, `persisted_last_read_page` equals `2`, and reopening `MangaReaderActivity` restores the exact Chapter 2 indicator.

## Gotchas

- `@id/btn_prev` and `@id/btn_next` inside `MangaReaderActivity` switch chapters (`switchChapter(-1/+1)`), not single pages; a single-chapter archive will report "already at first/last chapter".
- `MangaReaderActivity` validates `library_location` and `library_book_uuid` via `LibrarySessions.checkReaderIntent`; hand-crafting an Intent with only `EXTRA_MANGA_ID` causes the activity to finish immediately. Always launch via the real shelf card click.
- RAR/CBR and 7z archive extraction uses `libarchive` JNI (`arm64-v8a`), which cannot execute on the JVM `robo` stand-in; ZIP/CBZ archives use pure Java `ZipFile` and are verified end-to-end here.
- Super-resolution (`:sr` ncnn/Vulkan) and on-page OCR/inpainting require native libraries and real hardware; those controls remain unverified under `robo`.
