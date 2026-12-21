# Wolin OS `hq`-Based Web Browser (`app_web`) Design Spec

**Status:** approved 2026-12-21.
**Predecessor:** Initial streaming `html_strip.kt` browser (`3854e1f`, `94f19f5`).
**Goal:** Upgrade Wolin GUI OS's web browser (`examples/gui_os/app_web.kt`) to offload HTML5 parsing and CSS querying to Meatloaf's `hq` command (Gumbo + `gumbo-query` on ESP32), removing `html_strip.kt` from `app_web`, eliminating all PETSCII conversions (UTF-8 end-to-end via `UTF8:1`), and adding clickable/keyboard-navigable links, relative URL resolution, Back history, Reader/Full/Links views, and GET search form support — all comfortably within the 24 KiB `$6000–$BFFF` `.wproc` window.

---

## 1. Locked Design Decisions

1. **UTF-8 Everywhere (Zero PETSCII Conversion):**
   - Wolin OS operates strictly in UTF-8 end-to-end (`WFN1` system font + Meatloaf `UTF8:1` mode enabled by `boot.kt` and ensured once by `app_web`).
   - Outgoing SA 2 commands (`m get`, `h ...`, `s`, `status`, `r-h`, `r-b`, `hq ...`) and `OPEN` URLs are sent as raw UTF-8/ASCII bytes without `asciiToPetscii`.
   - Incoming `hq`, `status`, `r-h`, and `r-b` responses are consumed verbatim as UTF-8/ASCII without `petsciiToAscii`.

2. **`hq` Always Assumed Available:**
   - Remove `html_strip.kt` from `app_web.prg`'s build (~3,218 B `.text`+`.rodata` reclaimed immediately, increasing RAM headroom from 301 B to ~3.5 KiB before adding new features).
   - Keep `stdlib/wolin/gui/client/html_strip.kt` and `HtmlStripRunTest.kt` untouched in the repository so existing stdlib tests remain green.
   - `text/plain` (and non-HTML) responses detected via `r-h` continue to stream raw UTF-8 bytes via `r-b`.

3. **Persistent Channel 2 + Lazy `href` Lookup (Zero URL-Table Bloat):**
   - After `s` + `status == 200`, channel 2 remains open while viewing an HTML page so Meatloaf keeps the parsed Gumbo DOM (up to 512 KB in ESP32 PSRAM) and last CSS selector match list alive.
   - The C64 never stores all link URLs in RAM. Instead, each clickable link stores only `(startOff: uword, endOff: uword, domIdx: uword)` (6 bytes/link; 96 links = 576 B `.bss`).
   - When the user clicks a link (or presses `Return` on a focused link, or focuses via `Tab` to preview), `app_web` issues a single query:
     ```text
     hq[<domIdx>]@href <activeLinkSelector>
     ```
     resolves it against `urlBuf`, pushes `urlBuf` onto the Back history stack, closes channel 2, and opens the new URL.
   - Channel 2 is always closed cleanly before opening a new URL, on HTTP errors, and on `win.close()`.

4. **Bulk `hq[*]` Extraction & View Modes:**
   - **Page title:** `hq title` (1 query).
   - **View Modes (`View` menu):**
     - **Reader (default):** Probes `hq? article`, then `hq? main` (fallback `body`) to skip `<nav>`/`<header>`/`<footer>` chrome automatically.
     - **Full Page:** Scopes to `body`.
     - **Links Only (`F2`):** Streams `hq[*] a[href]` directly into a bulleted clickable link list (reaches every link on the page, including navigation menus and div-soup layouts).
   - **Structured Content Extraction (Reader / Full Page):**
     - Pass 1: `hq[*]:tag <scope> h1, h2, h3, h4, p, li, pre, hr` → fills `webBlockTags[0..N-1]` (`BLK_H1`, `BLK_H2`, `BLK_P`, `BLK_LI`, `BLK_PRE`, `BLK_HR`, `MAX_BLOCKS = 160`).
     - Pass 2: `hq[*] <scope> h1, h2, h3, h4, p, li, pre, hr` → streams `CR`-delimited normalized UTF-8 text into `webDocBuf` (5,120 B `.bss`), prepending formatting tokens (`WEB_TOK_H1`, `WEB_TOK_H2`, `• `, `WEB_TOK_HR`, `WEB_TOK_MONO_ON/OFF`) and suppressing immediate duplicate blocks (e.g. `<li><p>...</p></li>`).
     - Automatic fallback for table/link-heavy pages (e.g. DuckDuckGo Lite, FrogFind): if Pass 2 produces `< 64` bytes of content, automatically fall back to `hq[*] a[href]` (Links mode) or `td` blocks so no page appears blank.
     - Pass 3: `hq[*] <linkSel>` (where `<linkSel>` is `<scope> a[href]`, or `a[href]` in Full/Links mode) → matches each non-empty link label monotonically forward in `webDocBuf` (requiring word boundaries for labels ≤ 3 bytes to prevent false matches inside words) and records `(start, end, domIdx)` in `webLinkSpans`.

5. **Clickable Links, Keyboard Navigation, History & GET Search Forms:**
   - **Rendering links:** Underlined with a 1px horizontal line at `ry + 7`. The keyboard-focused link (when `focusedLink != 0xFF`) is drawn inverted inside a crisp solid highlight box.
   - **Mouse click:** Clicking on a rendered document line hit-tests exact character `x` offsets against `webLinkSpans`; clicking any link immediately fetches its `href` via `hq[domIdx]@href` and navigates.
   - **Keyboard link navigation:** `N` / `P` (or `F3` next link) cycles `focusedLink` (auto-scrolling to keep it visible and previewing the target URL in the status bar via lazy `hq[domIdx]@href` or label); `Return` follows the focused link.
   - **Back history:** 8-slot URL history ring/stack (`8 × 128 B = 1,024 B` `.bss`). `<` Back button at the left of the URL bar + `Backspace` key + `File -> Back`.
   - **GET Search Form support (`File -> Search` / `F2` when form detected, or `Search` menu item):**
     - Probes `hq@action form` and `hq@name form input[type=text], form input[type=search], form input[name=q]` (compact 2-query check).
     - When a form exists (e.g., `frogfind.com`, `lite.duckduckgo.com/lite/`), entering a query in the top bar URL-encodes it and navigates to `<resolvedAction>?<inputName>=<encodedQuery>`.

---

## 2. Modular Seams & Testability (6502 VICE Integration Tests)

Two standalone, zero-IEC stdlib client modules hold all non-trivial logic so they can be verified thoroughly on the real 6502 CPU via `ViceRunner`:

| Module | File | Public Seam | Test Coverage |
|---|---|---|---|
| **URL engine** | `stdlib/wolin/gui/client/web_url.kt` | `webNormalizeUrl`, `webResolveUrl`, `webUrlEncode` | `WebUrlRunTest.kt`: absolute `http://`/`https://`, protocol-relative `//`, root-relative `/`, directory-relative `page.html`, `./` & `../` collapsing, `?query`, `#fragment` stripping / `#only` rejection, `%XX` + `+` query encoding. |
| **Document & link builder** | `stdlib/wolin/gui/client/web_doc.kt` | `webDocReset`, `webDocFeedTagsChunk`, `webDocBeginBlocks`, `webDocFeedBlocksChunk`, `webDocBeginLinks`, `webDocFeedLinksChunk`, `webDocFeedLinksOnlyChunk`, `webDocFeedPlainChunk`, `webDocFinish`, `webLinkAtOffset` | `WebDocRunTest.kt`: chunk-split `hq[*]:tag` + `hq[*]` + `hq[*] a[href]` streams across arbitrary chunk boundaries, `h1`/`h2`/`p`/`li`/`pre`/`hr` tokens, `<li><p>` adjacent deduplication, inline & block link span matching with short-label word-boundary protection, `domIdx` preservation across skipped empty links, Links-Only mode, and Plain-Text mode. |

---

## 3. Memory Budget (`$6000–$BFFF`, 24,576 B)

| Region | Estimated Size | Notes |
|---|---|---|
| `.wproc_header` | 16 B | `$6000–$600F` |
| `.text` + `.rodata` | ~15.5 KiB | Down from 18.7 KiB after removing `html_strip.kt` (`-3.2 KiB`), adding `web_url.kt` (~1.2 KiB), `web_doc.kt` (~2.0 KiB), and link/history UI (~1.0 KiB) → net ~18.5 KiB max |
| `webDocBuf` (`.bss`) | 4,096 B | Keeps total `.bss` lean while leaving ~1–2 KiB headroom below `$C000` |
| `webBlockTags` (`.bss`) | 160 B | 1 B per block |
| `webLinkStart/End/DomIdx` (`.bss`) | 576 B | 96 links × 6 B |
| History stack (`8 × 128 B`, `.bss`) | 1,024 B | 8-entry Back history |
| Layout lines (`180 × 4 B`, `.bss`) | 720 B | `lineStart[180]`, `lineLen[180]`, `lineFlags[180]` |
| Scratch / URL / UI state (`.bss`) | ~600 B | `urlBuf`, `editBuf`, `redirBuf`, `chunkBuf`, `runBuf`, `statusBuf` |
| **Total estimate** | **~22–23 KiB** | Safely `< $C000` (`24,576 B`); if needed, `webDocBuf` or history depth can be tuned cleanly via constants. |
