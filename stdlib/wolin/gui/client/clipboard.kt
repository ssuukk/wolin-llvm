package wolin.gui

// Shared OS-wide plain UTF-8 clipboard backed by REU Bank 0 ($A000-$B00F).
//
// Bank 0 layout (4,112 bytes total, 0 bytes of resident kernel RAM):
//   $A000-$A00F  16-byte header:
//                  [0..1] 'W','C' magic (0x57, 0x43)
//                  [2]    version (1)
//                  [3]    flags (0 = plain UTF-8)
//                  [4..5] len: uword LE (0..4096)
//                  [6..7] seq: uword LE (monotonic write counter)
//                  [8..15] reserved (0)
//   $A010-$B00F  UTF-8 byte payload (up to 4,096 bytes)
//
// Uses `sysGuiBatchLock`/`Unlock` + the shared `$0300` staging buffer when
// running under the Wolin GUI microkernel, and degrades cleanly to IRQ-masked
// direct REU DMA when compiled into standalone non-OS VICE unit tests.

private const val CLIP_MAGIC_0: ubyte = 0x57 // 'W'
private const val CLIP_MAGIC_1: ubyte = 0x43 // 'C'
private const val CLIP_VERSION: ubyte = 1
private const val CLIP_CHUNK_BYTES: uword = 512

// Direct REU hardware registers ($DF01-$DF0A) so clipboard.kt has zero
// dependency on `c64/reu.kt` or `wolin/os/syscalls.kt`.
private volatile var clipReuCmd: ubyte^0xdf01
private volatile var clipReuC64: uword^0xdf02
private volatile var clipReuOffLo: ubyte^0xdf04
private volatile var clipReuOffHi: ubyte^0xdf05
private volatile var clipReuBank: ubyte^0xdf06
private volatile var clipReuLen: uword^0xdf07
private volatile var clipReuCtrl: ubyte^0xdf0a

private const val CLIP_REU_STASH: ubyte = 0x90
private const val CLIP_REU_FETCH: ubyte = 0x91

private var clipSysVecBatchLock: ubyte^0x095a
private var clipIrqMask: bool^CPU.I

private inline fun clipAcquireLock(): bool {
    if (clipSysVecBatchLock == 0x4c) {
        sysGuiBatchLock()
        return true
    }
    return false
}

private inline fun clipReleaseLock(locked: bool) {
    if (locked) {
        sysGuiBatchUnlock()
    }
}

private noinline fun clipReuDma(c64Addr: uword, bank: ubyte, off: uword, len: uword, cmd: ubyte) {
    if (len == 0) return
    val savedI: bool = clipIrqMask
    clipIrqMask = true
    defer { clipIrqMask = savedI }
    asm("")
    clipReuCtrl = 0
    clipReuC64 = c64Addr
    clipReuOffLo = off.lo
    clipReuOffHi = off.hi
    clipReuBank = bank
    clipReuLen = len
    clipReuCmd = cmd
    asm("")
}

private noinline fun clipReadHdrLocked(): bool {
    clipReuDma(0x0300, GUI_CLIP_REU_BANK, GUI_CLIP_HDR_REU_OFF, GUI_CLIP_HDR_SIZE, CLIP_REU_FETCH)
    if (guiSysBatchBuf[0] != CLIP_MAGIC_0 ||
        guiSysBatchBuf[1] != CLIP_MAGIC_1 ||
        guiSysBatchBuf[2] != CLIP_VERSION
    ) {
        return false
    }
    return uword(guiSysBatchBuf[5], guiSysBatchBuf[4]) <= GUI_CLIP_MAX_LEN
}

private noinline fun clipCommitLocked(len: uword) {
    var seq: uword = 0
    if (clipReadHdrLocked()) {
        seq = uword(guiSysBatchBuf[7], guiSysBatchBuf[6])
    }
    seq++
    var i: ubyte = 0
    while (i < 16) {
        guiSysBatchBuf[i.toUword()] = 0
        i++
    }
    guiSysBatchBuf[0] = CLIP_MAGIC_0
    guiSysBatchBuf[1] = CLIP_MAGIC_1
    guiSysBatchBuf[2] = CLIP_VERSION
    guiSysBatchBuf[4] = len.lo
    guiSysBatchBuf[5] = len.hi
    guiSysBatchBuf[6] = seq.lo
    guiSysBatchBuf[7] = seq.hi
    clipReuDma(0x0300, GUI_CLIP_REU_BANK, GUI_CLIP_HDR_REU_OFF, GUI_CLIP_HDR_SIZE, CLIP_REU_STASH)
}

noinline fun guiClipClear() {
    val locked: bool = clipAcquireLock()
    defer { clipReleaseLock(locked) }
    clipCommitLocked(0)
}

noinline fun guiClipLen(): uword {
    val locked: bool = clipAcquireLock()
    defer { clipReleaseLock(locked) }
    if (!clipReadHdrLocked()) return 0
    return uword(guiSysBatchBuf[5], guiSysBatchBuf[4])
}

noinline fun guiClipSeq(): uword {
    val locked: bool = clipAcquireLock()
    defer { clipReleaseLock(locked) }
    if (!clipReadHdrLocked()) return 0
    return uword(guiSysBatchBuf[7], guiSysBatchBuf[6])
}

// Trim [n] bytes in [buf] so we never leave a truncated multi-byte UTF-8
// sequence at the end of a bounded copy.
noinline fun guiUtf8TrimEnd(buf: ubyte[], n: ubyte): ubyte {
    if (n == 0) return 0
    var i: ubyte = n - 1
    var cont: ubyte = 0
    while (i > 0 && (buf[i] & 0xc0) == 0x80) {
        cont++
        i--
    }
    val lead: ubyte = buf[i]
    if ((lead & 0x80) == 0) return n
    if ((lead & 0xe0) == 0xc0) return if (cont >= 1) n else i
    if ((lead & 0xf0) == 0xe0) return if (cont >= 2) n else i
    if ((lead & 0xf8) == 0xf0) return if (cont >= 3) n else i
    return i
}

// Write [len] UTF-8 bytes from C64 RAM `src[srcOff..srcOff+len-1]` into the OS clipboard.
noinline fun guiClipWriteRange(src: ubyte[], srcOff: ubyte, len: ubyte): ubyte {
    val locked: bool = clipAcquireLock()
    defer { clipReleaseLock(locked) }
    var i: ubyte = 0
    while (i < len) {
        guiSysBatchBuf[i.toUword()] = src[srcOff + i]
        i++
    }
    if (len > 0) {
        clipReuDma(0x0300, GUI_CLIP_REU_BANK, GUI_CLIP_DATA_REU_OFF, len.toUword(), CLIP_REU_STASH)
    }
    clipCommitLocked(len.toUword())
    return len
}

inline fun guiClipWriteBytes(src: ubyte[], len: uword): uword {
    return guiClipWriteRange(src, 0, len.lo).toUword()
}

inline fun guiClipWriteSlice(src: ubyte[], srcOff: ubyte, len: ubyte): ubyte {
    return guiClipWriteRange(src, srcOff, len)
}

// Write a streaming chunk of [len] bytes at payload offset [off] (caller finishes
// with `guiClipCommit(totalLen)`). Useful for filtered copies like Web's Copy Page.
noinline fun guiClipWriteChunk(off: uword, src: ubyte[], len: ubyte): ubyte {
    if (len == 0 || off >= GUI_CLIP_MAX_LEN) return 0
    val rem: uword = GUI_CLIP_MAX_LEN - off
    val n: ubyte = if (len.toUword() < rem) len else rem.lo
    val locked: bool = clipAcquireLock()
    defer { clipReleaseLock(locked) }
    var i: ubyte = 0
    while (i < n) {
        guiSysBatchBuf[i.toUword()] = src[i]
        i++
    }
    clipReuDma(0x0300, GUI_CLIP_REU_BANK, GUI_CLIP_DATA_REU_OFF + off, n.toUword(), CLIP_REU_STASH)
    return n
}

noinline fun guiClipCommit(totalLen: uword) {
    val locked: bool = clipAcquireLock()
    defer { clipReleaseLock(locked) }
    var n: uword = totalLen
    if (n > GUI_CLIP_MAX_LEN) n = GUI_CLIP_MAX_LEN
    clipCommitLocked(n)
}

// Read up to [maxLen] UTF-8 bytes from the OS clipboard into C64 RAM [dst].
// Always trims cleanly on a UTF-8 codepoint boundary. When [singleLine] is
// true, stops at the first CR/LF and converts TAB to space.
noinline fun guiClipReadBytes(var dst: ubyte[], maxLen: ubyte, singleLine: bool = false): ubyte {
    if (maxLen == 0) return 0
    val locked: bool = clipAcquireLock()
    defer { clipReleaseLock(locked) }
    if (!clipReadHdrLocked()) return 0
    val clipLen: uword = uword(guiSysBatchBuf[5], guiSysBatchBuf[4])
    if (clipLen == 0) return 0
    val n: ubyte = if (clipLen < maxLen.toUword()) clipLen.lo else maxLen
    clipReuDma(0x0300, GUI_CLIP_REU_BANK, GUI_CLIP_DATA_REU_OFF, n.toUword(), CLIP_REU_FETCH)
    var out: ubyte = 0
    var i: ubyte = 0
    while (i < n) {
        var b: ubyte = guiSysBatchBuf[i.toUword()]
        if (singleLine) {
            if (b == 0x0a || b == 0x0d) break
            if (b == 0x09) b = 0x20
            if (b < 0x20) {
                i++
                continue
            }
        }
        dst[out] = b
        out++
        i++
    }
    return guiUtf8TrimEnd(dst, out)
}

// Stream [len] UTF-8 bytes directly from [srcBank]:[srcOff] into the OS
// clipboard using `$0300` as the bounce buffer (zero extra C64 RAM).
noinline fun guiClipWriteReu(srcBank: ubyte, srcOff: uword, len: uword): uword {
    val locked: bool = clipAcquireLock()
    defer { clipReleaseLock(locked) }
    var n: uword = len
    if (n > GUI_CLIP_MAX_LEN) n = GUI_CLIP_MAX_LEN
    var done: uword = 0
    while (done < n) {
        val rem: uword = n - done
        val chunk: uword = if (rem > CLIP_CHUNK_BYTES) CLIP_CHUNK_BYTES else rem
        clipReuDma(0x0300, srcBank, srcOff + done, chunk, CLIP_REU_FETCH)
        clipReuDma(0x0300, GUI_CLIP_REU_BANK, GUI_CLIP_DATA_REU_OFF + done, chunk, CLIP_REU_STASH)
        done = done + chunk
    }
    clipCommitLocked(n)
    return n
}

// Stream up to [maxLen] UTF-8 bytes from the OS clipboard directly into
// [dstBank]:[dstOff], trimming cleanly on a UTF-8 boundary if truncated.
noinline fun guiClipReadReu(dstBank: ubyte, dstOff: uword, maxLen: uword): uword {
    if (maxLen == 0) return 0
    val locked: bool = clipAcquireLock()
    defer { clipReleaseLock(locked) }
    if (!clipReadHdrLocked()) return 0
    val clipLen: uword = uword(guiSysBatchBuf[5], guiSysBatchBuf[4])
    if (clipLen == 0) return 0
    var n: uword = if (clipLen < maxLen) clipLen else maxLen
    if (n < clipLen && n > 0) {
        val tailLen: ubyte = if (n < 4) n.lo else 4
        val tailOff: uword = n - tailLen.toUword()
        clipReuDma(0x0300, GUI_CLIP_REU_BANK, GUI_CLIP_DATA_REU_OFF + tailOff, tailLen.toUword(), CLIP_REU_FETCH)
        var tail: ubyte[4]
        var k: ubyte = 0
        while (k < tailLen) {
            tail[k] = guiSysBatchBuf[k.toUword()]
            k++
        }
        n = tailOff + guiUtf8TrimEnd(tail, tailLen).toUword()
    }
    var done: uword = 0
    while (done < n) {
        val rem: uword = n - done
        val chunk: uword = if (rem > CLIP_CHUNK_BYTES) CLIP_CHUNK_BYTES else rem
        clipReuDma(0x0300, GUI_CLIP_REU_BANK, GUI_CLIP_DATA_REU_OFF + done, chunk, CLIP_REU_FETCH)
        clipReuDma(0x0300, dstBank, dstOff + done, chunk, CLIP_REU_STASH)
        done = done + chunk
    }
    return n
}

// --- Shared UTF-8 & proportional font metrics (matching tools/gen_sysfont.py) ---

const val GUI_FONT_WIDTHS: ubyte[96] = [
    4, 2, 4, 6, 6, 6, 6, 2, 3, 3, 6, 6, 3, 5, 2, 5,
    6, 4, 6, 6, 6, 6, 6, 6, 6, 6, 2, 3, 5, 5, 5, 6,
    7, 6, 6, 6, 6, 5, 5, 6, 6, 4, 5, 6, 5, 6, 6, 6,
    6, 6, 6, 6, 6, 6, 6, 8, 6, 6, 6, 3, 5, 3, 6, 6,
    3, 6, 6, 5, 6, 6, 4, 6, 6, 2, 3, 5, 2, 6, 6, 6,
    6, 6, 5, 5, 4, 6, 6, 6, 5, 6, 5, 4, 2, 4, 6, 6
]

fun guiUtf8CharStep(b0: ubyte): ubyte {
    if ((b0 & 0x80) == 0) return 1
    if ((b0 & 0xe0) == 0xc0) return 2
    if ((b0 & 0xf0) == 0xe0) return 3
    return 1
}

fun guiUtf8CharAdvance(b0: ubyte): ubyte {
    if ((b0 & 0xc0) == 0x80) return 0
    if (b0 >= 0x20 && b0 <= 0x7f) return GUI_FONT_WIDTHS[b0 - 0x20]
    return 6
}

// Measure proportional pixel width of [buf][start..end-1] (NORMAL style).
noinline fun guiTextRangePx(buf: ubyte[], start: ubyte, end: ubyte): uword {
    var x: uword = 0
    var i: ubyte = start
    while (i < end) {
        val b: ubyte = buf[i]
        val step: ubyte = guiUtf8CharStep(b)
        x = x + guiUtf8CharAdvance(b).toUword()
        i = if (i + step <= end) i + step else end
    }
    return x
}

// Hit-test a local pixel offset [localPx] against [buf][start..end-1], returning
// the nearest UTF-8 character boundary index in [start..end].
noinline fun guiTextHitTestSlice(buf: ubyte[], start: ubyte, end: ubyte, localPx: uword): ubyte {
    var x: uword = 0
    var i: ubyte = start
    while (i < end) {
        val b: ubyte = buf[i]
        val step: ubyte = guiUtf8CharStep(b)
        val cw: uword = guiUtf8CharAdvance(b).toUword()
        if (localPx < x + (cw ushr 1)) return i
        x = x + cw
        i = if (i + step <= end) i + step else end
    }
    return end
}

// Return the lowercase ASCII letter for a Ctrl+letter shortcut, or 0 if not Ctrl.
inline fun guiCtrlKeyLower(ev: GuiEvent^): ubyte {
    if ((ev.mods & GuiMod.CTRL) == 0) return 0
    val ch: ubyte = guiEventKeyCode(ev)
    if (ch >= a'A' && ch <= a'Z') return ch + 32
    return ch
}

// --- Shared single-line UTF-8 selection, mouse-drag & clipboard helpers ---

const val GUI_NO_MARK: ubyte = 0xff

struct GuiLineState {
    var len: ubyte = 0
    var pos: ubyte = 0
    var mark: ubyte = GUI_NO_MARK
    var dragging: bool = false
    var maxLen: ubyte = 63
}

inline fun guiLineHasSel(s: GuiLineState^): bool {
    return s.mark != GUI_NO_MARK && s.mark != s.pos
}

fun guiLineSelectAll(var s: GuiLineState^): bool {
    val l: ubyte = s.len
    if (l == 0) return false
    val changed: bool = s.mark != 0 || s.pos != l
    s.mark = 0
    s.pos = l
    return changed
}

private noinline fun lineRange(s: GuiLineState^): uword {
    val m: ubyte = s.mark
    val p: ubyte = s.pos
    if (m == GUI_NO_MARK || m == p) return uword(p, p)
    return if (m < p) uword(p, m) else uword(m, p) // lo = start, hi = end
}

noinline fun guiLineDeleteSel(var s: GuiLineState^, var buf: ubyte[]): bool {
    val r: uword = lineRange(s)
    val a: ubyte = r.lo
    val b: ubyte = r.hi
    if (a == b) return false
    val del: ubyte = b - a
    val newLen: ubyte = s.len - del
    var i: ubyte = a
    while (i < newLen) {
        buf[i] = buf[i + del]
        i++
    }
    buf[newLen] = 0
    s.len = newLen
    s.pos = a
    s.mark = GUI_NO_MARK
    return true
}

// Insert [n] bytes from [src][0..n-1] at `s.pos` (caller guarantees space).
private noinline fun lineInsertBytes(var s: GuiLineState^, var buf: ubyte[], src: ubyte[], n: ubyte) {
    val p: ubyte = s.pos
    val l: ubyte = s.len
    var i: ubyte = l
    while (i > p) {
        i--
        buf[i + n] = buf[i]
    }
    var k: ubyte = 0
    while (k < n) {
        buf[p + k] = src[k]
        k++
    }
    s.len = l + n
    s.pos = p + n
    buf[s.len] = 0
    s.mark = GUI_NO_MARK
}

// Option A: Copy does nothing unless a range is actively selected.
noinline fun guiLineCopy(s: GuiLineState^, buf: ubyte[]): bool {
    val r: uword = lineRange(s)
    if (r.lo == r.hi) return false
    guiClipWriteRange(buf, r.lo, r.hi - r.lo)
    return true
}

// Option A: Cut does nothing unless a range is actively selected.
noinline fun guiLineCut(var s: GuiLineState^, var buf: ubyte[]): bool {
    if (!guiLineCopy(s, buf)) return false
    return guiLineDeleteSel(s, buf)
}

// Paste single-line UTF-8 from the OS clipboard at `s.pos` (replacing any active
// selection first). Never truncates mid-UTF-8 codepoint.
noinline fun guiLinePaste(var s: GuiLineState^, var buf: ubyte[]): bool {
    val changed: bool = guiLineDeleteSel(s, buf)
    if (s.len >= s.maxLen) return changed
    val avail: ubyte = s.maxLen - s.len
    var tmp: ubyte[128]
    val cap: ubyte = if (avail > 127) 127 else avail
    val got: ubyte = guiClipReadBytes(tmp, cap, true)
    if (got == 0) return changed
    lineInsertBytes(s, buf, tmp, got)
    return true
}

// Handle editing, cursor movement, and Ctrl+A/X/C/V shortcuts for a single-line
// UTF-8 buffer. Does NOT consume RETURN; only consumes ESC when clearing an
// active selection so callers can cancel inline prompts when nothing is selected.
noinline fun guiLineHandleKey(var s: GuiLineState^, var buf: ubyte[], ev: GuiEvent^): bool {
    if (ev.type != GuiEventType.KEY_DOWN) return false
    val ctrl: ubyte = guiCtrlKeyLower(ev)
    if (ctrl != 0) {
        if (ctrl == a'a') return guiLineSelectAll(s)
        if (ctrl == a'c') { guiLineCopy(s, buf); return false }
        if (ctrl == a'x') return guiLineCut(s, buf)
        if (ctrl == a'v') return guiLinePaste(s, buf)
        return false
    }
    val ch: ubyte = guiEventKeyCode(ev)
    val r: uword = lineRange(s)
    val hasSel: bool = r.lo != r.hi
    if (ch == GuiKey.ESC) {
        if (!hasSel) return false
        s.mark = GUI_NO_MARK
        return true
    }
    if (ch == GuiKey.LEFT) {
        if (hasSel) { s.pos = r.lo; s.mark = GUI_NO_MARK; return true }
        var p: ubyte = s.pos
        if (p == 0) return false
        p--
        while (p > 0 && (buf[p] & 0xc0) == 0x80) p--
        s.pos = p
        return true
    }
    if (ch == GuiKey.RIGHT) {
        if (hasSel) { s.pos = r.hi; s.mark = GUI_NO_MARK; return true }
        var p: ubyte = s.pos
        val l: ubyte = s.len
        if (p >= l) return false
        p++
        while (p < l && (buf[p] & 0xc0) == 0x80) p++
        s.pos = p
        return true
    }
    if (ch == GuiKey.HOME) {
        s.mark = GUI_NO_MARK
        if (s.pos == 0 && !hasSel) return false
        s.pos = 0
        return true
    }
    if (ch == GuiKey.BACKSPACE) {
        if (hasSel) return guiLineDeleteSel(s, buf)
        var p: ubyte = s.pos
        if (p == 0) return false
        val origP: ubyte = p
        p--
        while (p > 0 && (buf[p] & 0xc0) == 0x80) p--
        s.mark = p
        s.pos = origP
        return guiLineDeleteSel(s, buf)
    }
    val cp: uword = guiEventKeyChar(ev)
    if (cp != 0) {
        var enc: ubyte[3]
        val n: ubyte = guiUtf8Encode(cp, enc)
        val selLen: ubyte = r.hi - r.lo
        if (s.len - selLen + n <= s.maxLen) {
            if (hasSel) guiLineDeleteSel(s, buf)
            lineInsertBytes(s, buf, enc, n)
            return true
        }
    }
    return false
}

// Compact mouse click/drag selection helpers (avoids 10-arg stack spills on 6502).
noinline fun guiLineMouseDrag(
    var s: GuiLineState^,
    buf: ubyte[],
    ev: GuiEvent^,
    textX: uword,
    viewStart: ubyte,
    viewEnd: ubyte
): bool {
    val t: ubyte = ev.type
    if (t == GuiEventType.MOUSE_UP) {
        if (!s.dragging) return false
        s.dragging = false
        if (s.mark == s.pos) s.mark = GUI_NO_MARK
        return false
    }
    if (t == GuiEventType.MOUSE_MOVE && !s.dragging) return false
    val localPx: uword = if (ev.x > textX) ev.x - textX else 0
    val hit: ubyte = guiTextHitTestSlice(buf, viewStart, viewEnd, localPx)
    if (t == GuiEventType.MOUSE_DOWN) {
        if ((ev.mods & GuiMod.SHIFT) != 0) {
            if (s.mark == GUI_NO_MARK) s.mark = s.pos
        } else {
            s.mark = hit
        }
        s.pos = hit
        s.dragging = true
        return true
    }
    if (hit == s.pos) return false
    s.pos = hit
    return true
}

inline fun guiLineHandleMouse(
    var s: GuiLineState^,
    buf: ubyte[],
    ev: GuiEvent^,
    textX: uword,
    boxX: uword,
    boxY: ubyte,
    boxW: uword,
    boxH: ubyte,
    viewStart: ubyte,
    viewEnd: ubyte
): bool {
    if (ev.type == GuiEventType.MOUSE_DOWN) {
        if (ev.x < boxX || ev.x >= boxX + boxW || ev.y < boxY || ev.y >= boxY + boxH) {
            s.dragging = false
            return false
        }
    }
    return guiLineMouseDrag(s, buf, ev, textX, viewStart, viewEnd)
}
