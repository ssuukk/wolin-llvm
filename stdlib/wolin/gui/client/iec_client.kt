package wolin.gui

// Shared IEC/Meatloaf client helpers for GUI apps.
//
// All channel-15 and channel-2 staging copies live here. Callers that need
// several protocol steps (send + read) build on these functions instead of
// touching guiSysBatchBuf, sysGuiBatchLock, and guiIecOp* directly.

const val IEC_CLIENT_CMD_CHANNEL: ubyte = 15
const val IEC_STATUS_OK: ubyte = 0
const val IEC_STATUS_NOT_PRESENT: ubyte = 1
const val IEC_STATUS_TIMEOUT: ubyte = 2

// --- Staging primitives ---

// Write bytes and append a CR ($0D) terminator before the write syscall.
noinline fun iecStageWriteCr(device: ubyte, channel: ubyte, src: ubyte[], srcLen: ubyte): ubyte {
    var err: ubyte = IEC_STATUS_NOT_PRESENT
    withBatch {
        var i: ubyte = 0
        while (i < srcLen && i < 240) {
            guiSysBatchBuf[i.toUword()] = src[i]
            i++
        }
        guiSysBatchBuf[i.toUword()] = 0x0d
        err = guiIecOpWrite(device, channel, i + 1)
    }
    return err
}

noinline fun iecStageWrite(device: ubyte, channel: ubyte, src: ubyte[], srcLen: ubyte): ubyte {
    var err: ubyte = IEC_STATUS_NOT_PRESENT
    withBatch {
        var i: ubyte = 0
        while (i < srcLen && i < 250) {
            guiSysBatchBuf[i.toUword()] = src[i]
            i++
        }
        err = guiIecOpWrite(device, channel, i)
    }
    return err
}

noinline fun iecStageOpen(device: ubyte, channel: ubyte, src: ubyte[], srcLen: ubyte): ubyte {
    var err: ubyte = IEC_STATUS_NOT_PRESENT
    withBatch {
        var i: ubyte = 0
        while (i < srcLen && i < 250) {
            guiSysBatchBuf[i.toUword()] = src[i]
            i++
        }
        err = guiIecOpOpen(device, channel, i)
    }
    return err
}

noinline fun iecStageExec(device: ubyte, prio: ubyte, src: ubyte[], srcLen: ubyte): uword {
    var res: uword = uword(0x10, 0xff)
    withBatch {
        var i: ubyte = 0
        while (i < srcLen && i < 127) {
            guiSysBatchBuf[i.toUword()] = src[i]
            i++
        }
        res = guiIecOpExec(device, prio, i)
    }
    return res
}

// Read up to maxLen bytes into guiSysBatchBuf, copy the first dstCap bytes to
// dst, and return the packed guiIecOpRead result: lo=bytesRead, hi=(err<<4)|eof.
noinline fun iecReadChunk(
    device: ubyte,
    channel: ubyte,
    maxLen: ubyte,
    var dst: ubyte[],
    dstCap: ubyte
): uword {
    return iecReadChunkInto(device, channel, maxLen, dst, 0, dstCap.toUword())
}

noinline fun iecReadChunkInto(
    device: ubyte,
    channel: ubyte,
    maxLen: ubyte,
    var dst: ubyte[],
    dstOffset: uword,
    dstCap: uword
): uword {
    var res: uword = 0
    withBatch {
        res = guiIecOpRead(device, channel, maxLen)
        val got: ubyte = res.lo
        var i: ubyte = 0
        while (i < got && dstOffset + i.toUword() < dstCap) {
            dst[dstOffset + i.toUword()] = guiSysBatchBuf[i.toUword()]
            i++
        }
    }
    return res
}

// Read the boot path from REU Bank 0 into dst (bounded); returns length.
noinline fun iecReadBootPath(var dst: ubyte[], maxLen: ubyte): ubyte {
    var len: ubyte = 0
    withBatch {
        val n: ubyte = guiIecOpBootPath(0)
        while (len < n && len < maxLen) {
            dst[len] = guiSysBatchBuf[len.toUword()]
            len++
        }
    }
    dst[len] = 0
    return len
}

noinline fun iecWriteCh15Bytes(device: ubyte, src: ubyte[], srcLen: ubyte): ubyte {
    return iecStageWrite(device, IEC_CLIENT_CMD_CHANNEL, src, srcLen)
}

noinline fun iecAsciiToPetscii(c: ubyte): ubyte {
    if (c >= 0x61 && c <= 0x7a) return c - 0x20
    if (c >= 0x41 && c <= 0x5a) return c + 0x80
    return c
}

// Stage prefix (string, already PETSCII/ASCII bytes) followed by src bytes.
// With convertAscii, src is ASCII and is converted to PETSCII unless utf8Mode.
noinline fun iecWriteCh15Prefixed(
    device: ubyte,
    prefix: string,
    src: ubyte[],
    srcLen: ubyte,
    convertAscii: bool,
    utf8Mode: bool
): ubyte {
    var err: ubyte = IEC_STATUS_NOT_PRESENT
    withBatch {
        var p: ubyte = 0
        while (p < 250 && prefix[p] != 0) {
            guiSysBatchBuf[p.toUword()] = prefix[p]
            p++
        }
        var i: ubyte = 0
        while (i < srcLen && p < 250) {
            val c: ubyte = src[i]
            guiSysBatchBuf[p.toUword()] = if (convertAscii && !utf8Mode) iecAsciiToPetscii(c) else c
            p++
            i++
        }
        err = guiIecOpWrite(device, IEC_CLIENT_CMD_CHANNEL, p)
    }
    return err
}

noinline fun iecWriteCh15(device: ubyte, s: string): ubyte {
    var err: ubyte = IEC_STATUS_NOT_PRESENT
    withBatch {
        var i: ubyte = 0
        while (i < 250 && s[i] != 0) {
            guiSysBatchBuf[i.toUword()] = s[i]
            i++
        }
        err = guiIecOpWrite(device, IEC_CLIENT_CMD_CHANNEL, i)
    }
    return err
}

// Read and decode channel-15 status into dst; returns (err, length).
// Status bytes are normalized to ASCII (' '..'~'), NUL-terminated.
noinline fun iecReadCh15Status(
    device: ubyte,
    var dst: ubyte[],
    maxLen: ubyte
): (ubyte, ubyte) {
    var err: ubyte = IEC_STATUS_NOT_PRESENT
    var outLen: ubyte = 0
    withBatch {
        val r: uword = guiIecOpRead(device, IEC_CLIENT_CMD_CHANNEL, 63)
        val n: ubyte = r.lo
        err = r.hi ushr 4
        var i: ubyte = 0
        while (i < n && i < maxLen) {
            val b: ubyte = guiSysBatchBuf[i.toUword()]
            if (b == 0x0d || b == 0x0a) break
            var ch: ubyte = a' '
            if (b >= 0xc1 && b <= 0xda) ch = b - 0x80
            else if (b >= 0x20 && b <= 0x7e) ch = b
            dst[i] = ch
            i++
        }
        dst[i] = 0
        outLen = i
    }
    return (err, outLen)
}

// Read raw bytes from channel 15 (no ASCII normalization), for protocol replies.
noinline fun iecReadCh15Raw(device: ubyte, var dst: ubyte[], maxLen: ubyte): uword {
    var res: uword = 0
    withBatch {
        res = guiIecOpRead(device, IEC_CLIENT_CMD_CHANNEL, maxLen)
        val got: ubyte = res.lo
        var i: ubyte = 0
        while (i < got && i < maxLen) {
            dst[i] = guiSysBatchBuf[i.toUword()]
            i++
        }
    }
    return res
}

// --- Meatloaf / SD2IEC probes ---

// 1541-safe probe: only a drive answering "09" to "X?" supports UTF8:1.
noinline fun iecProbeMeatloaf(device: ubyte): bool {
    if (iecWriteCh15(device, a"X?") != 0) return false
    var st: ubyte[8]
    val r: uword = iecReadCh15Raw(device, st, 8)
    return (r.hi ushr 4) == 0 && r.lo >= 2 && st[0] == a'0' && st[1] == a'9'
}

// Probe and enable native UTF-8 passthrough. Returns true only when the drive
// answers 09 to X? and acknowledges UTF8:1 with a 00 status containing UTF8.
noinline fun iecEnableUtf8(device: ubyte): bool {
    if (!iecProbeMeatloaf(device)) return false
    if (iecWriteCh15(device, a"UTF8:1") != 0) return false
    var st: ubyte[32]
    val (err, n) = iecReadCh15Status(device, st, 31)
    if (err != 0 || n < 7) return false
    if (st[0] != a'0' || st[1] != a'0') return false
    var i: ubyte = 2
    while (i + 3 < n) {
        val c0: ubyte = st[i]
        val c1: ubyte = st[i + 1]
        val c2: ubyte = st[i + 2]
        val c3: ubyte = st[i + 3]
        if ((c0 == a'U' || c0 == a'u') &&
            (c1 == a'T' || c1 == a't') &&
            (c2 == a'F' || c2 == a'f') &&
            c3 == a'8'
        ) return true
        i++
    }
    return false
}

// --- Bounded path helpers ---

// Append src slice to dst with no slash insertion; returns new length.
noinline fun iecPathAppendSlice(
    var dst: ubyte[],
    start: ubyte,
    src: ubyte[],
    srcStart: uword,
    count: uword,
    maxLen: ubyte
): ubyte {
    return iecPathCopySlice(dst, start, src, srcStart, count, maxLen)
}

noinline fun iecPathCopy(
    var dst: ubyte[],
    maxLen: ubyte,
    dir: ubyte[],
    dirLen: ubyte,
    name: ubyte[],
    nameLen: ubyte
): ubyte {
    var p: ubyte = 0
    var i: ubyte = 0
    while (i < dirLen && p < maxLen) {
        dst[p] = dir[i]
        p++
        i++
    }
    i = 0
    while (i < nameLen && p < maxLen) {
        dst[p] = name[i]
        p++
        i++
    }
    dst[p] = 0
    return p
}

noinline fun iecPathJoin(
    var dst: ubyte[],
    maxLen: ubyte,
    dir: ubyte[],
    dirLen: ubyte,
    name: ubyte[],
    nameLen: ubyte
): ubyte {
    var p: ubyte = 0
    var i: ubyte = 0
    while (i < dirLen && p < maxLen) {
        dst[p] = dir[i]
        p++
        i++
    }
    if (p > 0 && dst[p - 1] != a'/' && p < maxLen) {
        dst[p] = a'/'
        p++
    }
    i = 0
    while (i < nameLen && p < maxLen) {
        dst[p] = name[i]
        p++
        i++
    }
    dst[p] = 0
    return p
}

noinline fun iecPathCopySlice(
    var dst: ubyte[],
    start: ubyte,
    src: ubyte[],
    srcStart: uword,
    count: uword,
    maxLen: ubyte
): ubyte {
    var p: ubyte = start
    if (p > maxLen) p = maxLen
    var idx: uword = srcStart
    var n: uword = 0
    while (n < count && p < maxLen) {
        dst[p] = src[idx]
        p++
        idx++
        n++
    }
    dst[p] = 0
    return p
}

noinline fun iecPathAppendBytes(
    var dst: ubyte[],
    start: ubyte,
    src: ubyte[],
    srcLen: ubyte,
    maxLen: ubyte
): ubyte {
    return guiBufAppendBytes(dst, start, src, srcLen, maxLen)
}

noinline fun iecPathAppendStr(
    var dst: ubyte[],
    start: ubyte,
    s: string,
    maxLen: ubyte
): ubyte {
    return guiBufAppendStr(dst, start, s, maxLen)
}

// --- Consistent user-facing status messages ---

noinline fun iecStatusText(status: ubyte): string {
    if (status == IEC_STATUS_NOT_PRESENT) return a"not present"
    if (status == IEC_STATUS_TIMEOUT) return a"timeout"
    if (status == 3) return a"interrupted"
    return a"error"
}

noinline fun iecFormatStatusMessage(
    var dst: ubyte[],
    maxLen: ubyte,
    device: ubyte,
    status: ubyte
): ubyte {
    var p: ubyte = guiBufSetStr(dst, a"IEC ", maxLen)
    p = guiBufAppendDec(dst, p, device.toUword(), maxLen)
    p = guiBufAppendStr(dst, p, a": ", maxLen)
    if (status == IEC_STATUS_NOT_PRESENT) {
        return guiBufAppendStr(dst, p, a"not present", maxLen)
    }
    if (status == IEC_STATUS_TIMEOUT) {
        return guiBufAppendStr(dst, p, a"timeout", maxLen)
    }
    if (status == 3) {
        return guiBufAppendStr(dst, p, a"interrupted", maxLen)
    }
    p = guiBufAppendStr(dst, p, a"error ", maxLen)
    return guiBufAppendDec(dst, p, status.toUword(), maxLen)
}

noinline fun iecLoadErrorText(loadErr: ubyte): string {
    if (loadErr == 4) return a"Not a Wolin .wproc app"
    if (loadErr == 1 || loadErr == 6) return a"No free REU bank/task"
    return a"Load failed"
}

noinline fun iecOperationErrorText(status: ubyte): string {
    if (status == IEC_STATUS_NOT_PRESENT) return a"Device not present"
    if (status == IEC_STATUS_TIMEOUT) return a"IEC timeout"
    if (status == 3) return a"IEC interrupted"
    return a"IEC error"
}

// --- IEC bus device probing & cached presence bitmask ($02ED-$02F1) ---

private noinline fun iecDevBit(device: ubyte): ubyte {
    var b: ubyte = 1
    var n: ubyte = device & 7
    while (n > 0) {
        b = b shl 1
        n--
    }
    return b
}

// Probe a single IEC device number (8..30) using TALK + SECOND $6F turnaround
// (channel-15 status read + UNTALK). After ATN is released, only the addressed
// device pulls CLK low within 5 ms; absent devices fail with NOT_PRESENT
// immediately, while present devices drain their status line cleanly to EOI.
noinline fun iecProbeDevice(device: ubyte): bool {
    if (device < GUI_IEC_DEV_MIN || device > GUI_IEC_DEV_MAX) return false
    var ok: bool = false
    withBatch {
        val r: uword = guiIecOpRead(device, IEC_CLIENT_CMD_CHANNEL, 64)
        val err: ubyte = r.hi ushr 4
        ok = (err == IEC_STATUS_OK && r.lo > 0)
    }
    return ok
}

// Return true iff [device] (8..30) is marked present in the resident scan mask.
noinline fun iecDevicePresent(device: ubyte): bool {
    if (device < GUI_IEC_DEV_MIN || device > GUI_IEC_DEV_MAX) return false
    return (guiIecDevMask[device ushr 3] & iecDevBit(device)) != 0
}

// Count present devices in the resident scan mask (8..30).
noinline fun iecDeviceCount(): ubyte {
    var count: ubyte = 0
    var d: ubyte = GUI_IEC_DEV_MIN
    while (d <= GUI_IEC_DEV_MAX) {
        if (iecDevicePresent(d)) count++
        d++
    }
    return count
}

// Return the [index]-th present device number in 8..30, or 0 if out of range.
noinline fun iecDeviceAt(index: ubyte): ubyte {
    var seen: ubyte = 0
    var d: ubyte = GUI_IEC_DEV_MIN
    while (d <= GUI_IEC_DEV_MAX) {
        if (iecDevicePresent(d)) {
            if (seen == index) return d
            seen++
        }
        d++
    }
    return 0
}

// Step from [cur] to the next (up=true) or previous (up=false) present device
// in 8..30 (wrapping around). Returns [cur] if no devices are marked present.
noinline fun iecStepDevice(cur: ubyte, up: bool): ubyte {
    var d: ubyte = if (cur < GUI_IEC_DEV_MIN || cur > GUI_IEC_DEV_MAX) GUI_IEC_DEV_MIN else cur
    var steps: ubyte = 0
    while (steps < 23) {
        if (up) {
            d = if (d >= GUI_IEC_DEV_MAX) GUI_IEC_DEV_MIN else d + 1
        } else {
            d = if (d <= GUI_IEC_DEV_MIN) GUI_IEC_DEV_MAX else d - 1
        }
        if (iecDevicePresent(d)) return d
        steps++
    }
    return cur
}

// Scan IEC devices 8..30 and populate resident `guiIecDevMask` ($02ED-$02F0)
// and `guiIecDevValid` ($02F1). Fast-exits in ~3 ms if no device pulls DATA on ATN.
noinline fun iecScanDevices(): ubyte {
    guiIecDevValid = 0
    guiIecDevMask[0] = 0
    guiIecDevMask[1] = 0
    guiIecDevMask[2] = 0
    guiIecDevMask[3] = 0
    if (!guiIecOpProbe()) {
        guiIecDevValid = 1
        return 0
    }
    var count: ubyte = 0
    var d: ubyte = GUI_IEC_DEV_MIN
    while (d <= GUI_IEC_DEV_MAX) {
        if (iecProbeDevice(d)) {
            val byteIdx: ubyte = d ushr 3
            guiIecDevMask[byteIdx] = guiIecDevMask[byteIdx] | iecDevBit(d)
            count++
        }
        d++
    }
    guiIecDevValid = 1
    return count
}
