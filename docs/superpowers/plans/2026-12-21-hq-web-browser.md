# Wolin OS `hq`-Based Web Browser Implementation Plan

> **For agentic workers:** Implement task-by-task following strict TDD (red → green on 6502 VICE). Keep `app_web.prg` (`__proc_mem_end`) strictly `< $C000`, zero PETSCII conversions (UTF-8 end-to-end), and `./gradlew test` passing.

**Goal:** Refactor Wolin OS's web browser (`examples/gui_os/app_web.kt`) to use Meatloaf's `hq` HTML5 CSS-selector engine in native UTF-8 mode (`UTF8:1`), removing `html_strip.kt` from `app_web` and adding clickable/keyboard-navigable links with lazy `hq[i]@href` lookup, relative URL resolution, Back history, Reader/Full/Links views, and GET search forms.

**Spec:** `docs/superpowers/specs/2026-12-21-hq-web-browser-design.md`

---

## Task 1: URL Normalization, Relative Resolution & Query Encoding (`web_url.kt`)
**Files:**
- Create: `stdlib/wolin/gui/client/web_url.kt`
- Create: `src/test/kotlin/pl/qus/wolin/it/WebUrlRunTest.kt`

**Public Seam:**
- `webNormalizeUrl(var buf: ubyte[], len: ubyte, maxLen: ubyte): ubyte`
- `webResolveUrl(base: ubyte[], baseLen: ubyte, href: ubyte[], hrefLen: ubyte, var out: ubyte[], maxLen: ubyte): ubyte` (returns `0` for `#fragment`-only, `javascript:`, `mailto:`, or empty hrefs)
- `webBuildSearchUrl(action: ubyte[], actionLen: ubyte, paramName: ubyte[], paramLen: ubyte, query: ubyte[], queryLen: ubyte, var out: ubyte[], maxLen: ubyte): ubyte`

- [x] **Step 1 (Red):** Create `WebUrlRunTest.kt` testing absolute URLs, `//` protocol-relative, `/` root-relative, directory-relative `page.html`, `./` and `../` parent collapse, `?query`, `#fragment` stripping / `#only` ignore, `javascript:` ignore, and `webBuildSearchUrl` query encoding (`space -> +`, special chars -> `%HH`). Verify test fails before implementation.
- [x] **Step 2 (Green):** Implement `stdlib/wolin/gui/client/web_url.kt` and run `./gradlew test --tests "pl.qus.wolin.it.WebUrlRunTest"`.

---

## Task 2: Streaming `hq` Document & Link-Span Builder (`web_doc.kt`)
**Files:**
- Create: `stdlib/wolin/gui/client/web_doc.kt`
- Create: `src/test/kotlin/pl/qus/wolin/it/WebDocRunTest.kt`

**Public Seam:**
- Storage: `webDocBuf`, `webDocLen`, `webDocTruncated`, `webTitleBuf`, `webTitleLen`, `webLinkStart/End/DomIdx`, `webLinkCount`
- Tokens: `WEB_TOK_H1`, `WEB_TOK_H2`, `WEB_TOK_HR`, `WEB_TOK_MONO_ON`, `WEB_TOK_MONO_OFF`, `WEB_TOK_NL`
- Streaming API:
  - `webDocReset()`
  - `webDocSetTitleChunk(buf, len)` / `webDocFinishTitle()`
  - `webDocBeginTags()` / `webDocFeedTagsChunk(buf, len)` / `webDocFinishTags()`
  - `webDocBeginBlocks()` / `webDocFeedBlocksChunk(buf, len)` / `webDocFinishBlocks()`
  - `webDocBeginLinks()` / `webDocFeedLinksChunk(buf, len)` / `webDocFinishLinks()`
  - `webDocBeginLinksOnly()` / `webDocFeedLinksOnlyChunk(buf, len)` / `webDocFinishLinksOnly()`
  - `webDocFeedPlainChunk(buf, len)` / `webDocFinishPlain()`
  - `webLinkAtOffset(pos: uword): ubyte` (`0xFF` if none)

- [x] **Step 1 (Red):** Create `WebDocRunTest.kt` feeding chunk-split `hq[*]:tag`, `hq[*]`, and `hq[*] a[href]` streams (in 5-byte chunks!), verifying formatting tokens, `<li><p>` adjacent deduplication, UTF-8 preservation, monotonic link matching with short-label word-boundary safety, preserved `domIdx` when empty links are skipped, Links-Only mode, Plain-Text mode, and `webLinkAtOffset`. Verify test fails before implementation.
- [x] **Step 2 (Green):** Implement `stdlib/wolin/gui/client/web_doc.kt` and run `./gradlew test --tests "pl.qus.wolin.it.WebDocRunTest"`.

---

## Task 3: Refactor `app_web.kt` Around `hq`, Links, History, View Modes & Search
**Files:**
- Modify: `examples/gui_os/app_web.kt`
- Modify: `examples/gui_os/build.sh` (link `web_url.kt` + `web_doc.kt` instead of `html_strip.kt`)
- Modify: `examples/gui_os/README.md` (update `app_web` description)

**Capabilities:**
- Zero PETSCII conversion (`UTF8:1` end-to-end; `mlWriteCmd` and `mlOpenUrl` both send raw UTF-8/ASCII verbatim).
- Persistent channel 2 (`chan2Open` state) while viewing HTML pages; closed cleanly on navigate, error, or window close.
- `hq` fetch pipeline: `hq title`, scope selection (Reader `article`/`main` vs Full `body` vs Links Only `a[href]`), `hq[*]:tag`, `hq[*]`, `hq[*] <linkSel>`, plus fallback to Links Only if block text is tiny, and `r-b` passthrough for `text/plain`.
- Lazy link resolution on click or `Return` (`hq[<domIdx>]@href <linkSel>`), resolved with `webResolveUrl`, pushing current URL to 8-entry Back history stack.
- Inline 1px underlined links + inverted focus highlight (`N`/`P` or `F3` to cycle links with status-bar preview, `Return` to follow, direct mouse click hit-testing).
- Back button (`<`) next to URL bar + `Backspace` + `File -> Back`.
- GET search form detection (`hq@action form` + input `name`) with `File -> Search (F2)` prompt.
- Clean offline `about:wolin` welcome page built through `web_doc` (with clickable preset links!).

- [x] **Step 1:** Update `examples/gui_os/app_web.kt` and `examples/gui_os/build.sh`.
- [x] **Step 2:** Run `sh examples/gui_os/build.sh` and inspect `examples/gui_os/app_web.prg.map` to verify `__proc_mem_end < $C000`.
- [x] **Step 3:** Update `examples/gui_os/README.md`.

---

## Task 4: Full Verification
- [x] **Step 1:** Run `./gradlew test --tests "pl.qus.wolin.it.Web*" --tests "pl.qus.wolin.it.HtmlStripRunTest" --tests "pl.qus.wolin.it.GuiPhase*"`.
- [x] **Step 2:** Verify `git diff --stat` and memory map headroom.
