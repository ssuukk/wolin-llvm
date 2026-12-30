// examples/gui_os/boot.kt - BASIC V2 / KERNAL LOAD bootstrap for Wolin GUI OS
//
// Loaded from BASIC with `LOAD"BOOT",8` + `RUN` (or from any drive 8..30 / URL).
// Loads only the Core OS binaries from the boot device:
//   - SYSFONT    -> REU Bank 0:$8000 (WFN1 UTF-8 system font + desktop icons)
//   - GUIKIT     -> REU Bank 6:$0000 (Slot 0 shared DrawBatch/fmt .wlib)
//   - IECLIB     -> REU Bank 6:$2000 (Slot 1 shared IEC/URL .wlib)
//   - CLIPLIB    -> REU Bank 6:$4000 (Slot 2 shared clipboard/line-edit .wlib)
//   - DECLIB     -> REU Bank 6:$6000 (Slot 3 shared fixed-point decimal .wlib)
//   - GUI_SERVER -> REU Bank 5:$6000 (display server & window manager)
//   - KERNEL     -> $6000, copied down to $0801 and entered at $0980
//
// All user apps (FILES, TASKS, HELLO, CLOCK, NOTES, CALC, etc.) are loaded on
// demand from the filesystem once the microkernel is running.
//
// All boot I/O goes through KERNAL LOAD ($FFD5), so standard IEC, 1541, and
// JiffyDOS/Meatloaf all work seamlessly. On Meatloaf/SD2IEC (detected safely
// via `X?`), `UTF8:1` is enabled so uppercase/UTF-8 names pass verbatim.

package demo.gui_os_boot

import c64.reu.*

private const val LOAD_BASE: uword = 0x6000
private const val KERNEL_COPY_BYTES: uword = 0x5800
private const val BOOT_PATH_REU_OFF: uword = 0x7F80

private var fnFont: ubyte[8] = a"SYSFONT"
private var fnKeymap: ubyte[10] = a"KEYMAP_US"
private var fnMouseDrv: ubyte[6] = a"M1351"
private var fnGuiKit: ubyte[7] = a"GUIKIT"
private var fnIecLib: ubyte[7] = a"IECLIB"
private var fnClipLib: ubyte[8] = a"CLIPLIB"
private var fnDecLib: ubyte[7] = a"DECLIB"
private var fnServer: ubyte[11] = a"GUI_SERVER"
private var fnKernel: ubyte[7] = a"KERNEL"
private var cmdProbeX: ubyte[3] = a"X?"
private var cmdUtf8On: ubyte[7] = a"UTF8:1"
private var cmdPwd: ubyte[4] = a"PWD"
private var bootPathBuf: ubyte[96]
private var errMsg: ubyte[16] = a"LOAD ERROR! ST "
private var msgDrive: ubyte[8] = a"DRIVE: "
private var msgNoDrive: ubyte[14] = a"NO RESPONSE"
private var msgUpdate: ubyte[37] = a"YOU NEED TO UPDATE MEATLOAF FIRMWARE"
private var msgTitle: ubyte[13] = a"WOLIN GUI OS"
private var msgLoading: ubyte[9] = a"LOADING "
private var msgDots: ubyte[5] = a"... "
private var msgServer: ubyte[11] = a"GUI SERVER"
private var msgOk: ubyte[3] = a"OK"
private var msgStart: ubyte[16] = a"STARTING KERNEL"
private var msgCheck: ubyte[17] = a"CHECKING REU... "
private var msgNoReu: ubyte[24] = a"ERROR: REU NOT DETECTED"
private var msgNeed1Mb: ubyte[21] = a"ERROR: REU NEEDS 1MB"
private var msgDev: ubyte[10] = a"BOOT DEV "

private var kernalLastDev: ubyte^0x00ba
private var guiBootDevOut: ubyte^0x02d8
private var vicBorderColor: ubyte^0xd020
private var vicBackgroundColor: ubyte^0xd021
private const val COLOR_LIGHT_BLUE: ubyte = 0x0e
private var bootDev: ubyte = 8
private var bootStep: ubyte = 0
private const val LOAD_STEPS: ubyte = 9

private fun kSetlfs^0xffba(lfn: ubyte^CPU.A, dev: ubyte^CPU.X, sa: ubyte^CPU.Y)
private fun kSetnam^0xffbd(len: ubyte^CPU.A, name: uword^CPU.XY)
private fun kOpen^0xffc0(): bool
private fun kClose^0xffc3(lfn: ubyte^CPU.A): bool
private fun kChkin^0xffc6(lfn: ubyte^CPU.X): ubyte^CPU.A
private fun kClrchn^0xffcc()
private fun kChrin^0xffcf(): ubyte^CPU.A
private fun kReadst^0xffb7(): ubyte^CPU.A
private fun kLoad^0xffd5(
    loadFlag: ubyte^CPU.A,
    loadAddr: uword^CPU.XY,
    out endAddr: uword^CPU.XY
): bool
private fun chrout^0xffd2(c: ubyte^CPU.A)

private fun printz(s: ubyte[]) {
    var i: ubyte = 0
    while (s[i] != 0) {
        chrout(s[i])
        i++
    }
}

private fun printDec(v: ubyte) {
    if (v >= 10) {
        chrout(0x30 + (v / 10))
    }
    chrout(0x30 + (v % 10))
}

private fun printDriveStatus() {
    printz(msgDrive)
    kSetlfs(15, bootDev, 15)
    kSetnam(0, addrOf(cmdProbeX))
    if (kOpen()) {
        kClose(15)
        printz(msgNoDrive)
        chrout(13)
        return
    }
    kChkin(15)
    var n: ubyte = 0
    var s0: ubyte = 0
    var s1: ubyte = 0
    while (n < 63) {
        val ch: ubyte = kChrin()
        val st: ubyte = kReadst()
        if (ch == 13 || ch == 10 || ch == 0) break
        if (n == 0) s0 = ch
        if (n == 1) s1 = ch
        chrout(ch)
        n++
        if (st != 0) break
    }
    kClrchn()
    kClose(15)
    chrout(13)
    if (s0 == a'6' && s1 == a'2') {
        printz(msgUpdate)
        chrout(13)
    }
}

private fun fail() {
    val st: ubyte = kReadst()
    chrout(13)
    printz(errMsg)
    printDec(st)
    chrout(13)
    printDriveStatus()
    while (true) {}
}

private fun loading(name: ubyte[]) {
    bootStep++
    chrout(a'[')
    printDec(bootStep)
    chrout(a'/')
    printDec(LOAD_STEPS)
    chrout(a']')
    chrout(32)
    printz(msgLoading)
    printz(name)
    printz(msgDots)
}

private fun loadedOk() {
    printz(msgOk)
    chrout(13)
}

// Scratch area at $C000 (free during BASIC text-mode boot; kernel overwrites it later).
private const val PROBE_ADDR: uword = 0xc000
private const val SAVED7_ADDR: uword = 0xc010
private const val SAVED15_ADDR: uword = 0xc020
private var probe: ubyte[16]^0xc000
private var saved7: ubyte[16]^0xc010
private var saved15: ubyte[16]^0xc020

private fun fillProbe(value: ubyte) {
    var i: ubyte = 0
    while (i < 16) {
        probe[i] = value
        i++
    }
}

// 0 = REU >= 1 MiB detected, 1 = no REU, 2 = REU smaller than 1 MiB.
private fun checkReu(): ubyte {
    // Preserve the two banks used by the probe.
    swapIn(SAVED7_ADDR, udword(7, 0), 16)
    swapIn(SAVED15_ADDR, udword(15, 0), 16)

    // Presence: stash 0x5A in bank 7, overwrite the probe, then fetch it back.
    fillProbe(0x5a)
    swapOut(PROBE_ADDR, udword(7, 0), 16)
    fillProbe(0xa5)
    swapIn(PROBE_ADDR, udword(7, 0), 16)
    var i: ubyte = 0
    while (i < 16) {
        if (probe[i] != 0x5a) return 1
        i++
    }

    // Size: bank 15 must not alias bank 7. Smaller REUs decode fewer bank
    // bits, so 15 wraps onto 7 and overwrites it.
    fillProbe(0x5a)
    swapOut(PROBE_ADDR, udword(7, 0), 16)
    fillProbe(0xa5)
    swapOut(PROBE_ADDR, udword(15, 0), 16)
    swapIn(PROBE_ADDR, udword(7, 0), 16)
    i = 0
    while (i < 16) {
        if (probe[i] != 0x5a) return 2
        i++
    }

    // Restore original REU bytes.
    swapOut(SAVED7_ADDR, udword(7, 0), 16)
    swapOut(SAVED15_ADDR, udword(15, 0), 16)
    return 0
}

// Best-effort: enable Meatloaf native UTF-8 passthrough on channel 15 so
// uppercase/UTF-8 filenames (SYSFONT, KERNEL, etc.) are not case-flipped by
// PETSCII->UTF-8 translation on case-sensitive HTTP/Linux servers.
// Probes `X?` first and ONLY sends `UTF8:1` if the drive answers `09,...`
// (Meatloaf/SD2IEC), because a real 1541 treats `UT...` as `U4` (RAM jump)!
private fun enableUtf8Mode() {
    // Clear any stale boot path in REU Bank 0:$7F80 from a previous session.
    bootPathBuf[0] = 0
    swapOut(addrOf(bootPathBuf), udword(0, BOOT_PATH_REU_OFF), 1)

    kSetlfs(15, bootDev, 15)
    kSetnam(2, addrOf(cmdProbeX))
    if (kOpen()) {
        kClose(15)
        return
    }
    kChkin(15)
    val c0: ubyte = kChrin()
    val c1: ubyte = kChrin()
    var guard: ubyte = 0
    while (kReadst() == 0 && guard < 64) {
        if (kChrin() == 13) break
        guard++
    }
    kClrchn()
    kClose(15)
    if (c0 != a'0' || c1 != a'9') return

    kSetlfs(15, bootDev, 15)
    kSetnam(6, addrOf(cmdUtf8On))
    kOpen()
    kClose(15)
    kClrchn()

    // Query boot URL/directory via SD2IEC/Meatloaf `PWD` and stash it in REU
    // Bank 0:$7F80 so system apps can always be loaded on demand even if the
    // user later navigates the boot drive to another directory or URL.
    kSetlfs(15, bootDev, 15)
    kSetnam(3, addrOf(cmdPwd))
    if (!kOpen()) {
        kChkin(15)
        var n: ubyte = 0
        while (n < 94) {
            val ch: ubyte = kChrin()
            val st: ubyte = kReadst()
            if (ch == 13 || ch == 10 || ch == 0) break
            bootPathBuf[n] = ch
            n++
            if (st != 0) break
        }
        kClrchn()
        kClose(15)
        // Reject CBM DOS numeric error replies like "31,SYNTAX ERROR,00,00".
        if (n >= 3 && bootPathBuf[2] == a',' && bootPathBuf[0] >= a'0' && bootPathBuf[0] <= a'9') {
            n = 0
        }
        if (n > 0 && bootPathBuf[n - 1] != a'/' && n < 94) {
            bootPathBuf[n] = a'/'
            n++
        }
        bootPathBuf[n] = 0
        swapOut(addrOf(bootPathBuf), udword(0, BOOT_PATH_REU_OFF), 96)
    } else {
        kClose(15)
    }
}

// Load PRG [nameAddr]/[nameLen] from [bootDev] to $6000 and DMA the payload
// into REU [bank]:[dstOff].
private fun loadToReu(bank: ubyte, dstOff: uword, nameAddr: uword, nameLen: ubyte): bool {
    kSetlfs(1, bootDev, 0)
    kSetnam(nameLen, nameAddr)
    var endAddr: uword = 0
    if (kLoad(0, LOAD_BASE, endAddr)) return false
    if (endAddr <= LOAD_BASE) return false
    swapOut(LOAD_BASE, udword(bank.toUword(), dstOff), endAddr - LOAD_BASE)
    return true
}

private const val WPROC_STAGE_BASE: uword = 0x3000
private var wprocStageHdr: ubyte[16]^0x3000

// Load a `.wproc` binary (resident image + optional REU ext at bank:$C000)
// via KERNAL LOAD into free RAM starting at $3000 ($3000-$BFFF = 36 KiB max,
// safely above boot.prg's image/BSS and below $C000 trampoline / $D000 I/O)
// and DMA both regions into REU [bank].
private fun loadToReuBank(bank: ubyte, nameAddr: uword, nameLen: ubyte): bool {
    kSetlfs(1, bootDev, 0)
    kSetnam(nameLen, nameAddr)
    var endAddr: uword = 0
    if (kLoad(0, WPROC_STAGE_BASE, endAddr)) return false
    if (endAddr <= WPROC_STAGE_BASE + 16) return false
    val total: uword = endAddr - WPROC_STAGE_BASE
    val flags: ubyte = wprocStageHdr[3]
    val loadEnd: uword = uword(wprocStageHdr[7], wprocStageHdr[6])
    val resLen: uword = if (loadEnd > LOAD_BASE && loadEnd <= 0xc000) loadEnd - LOAD_BASE else total
    if (resLen > total) return false
    swapOut(WPROC_STAGE_BASE, udword(bank.toUword(), LOAD_BASE), resLen)
    if ((flags & 0x10) != 0) {
        val extLen: uword = uword(wprocStageHdr[15], wprocStageHdr[14])
        if (extLen > 0) {
            if (resLen + extLen > total || extLen > 0x3f80) return false
            swapOut(WPROC_STAGE_BASE + resLen, udword(bank.toUword(), 0xc000), extLen)
        }
    }
    return true
}

// Relocated at $C000 by main() after KERNEL has been loaded to $6000.
// Copies $5800 bytes from $6000 down to $0801 and jumps to the kernel entry.
// Source ($6000) is above the destination ($0801..$6000), so the forward copy
// never overwrites a byte before it has been read.
private var trampoline: ubyte[38] = [
    0x78,                   // sei
    0xa9, 0x00, 0x85, 0xfb, // lda #$00; sta $fb
    0xa9, 0x60, 0x85, 0xfc, // lda #$60; sta $fc
    0xa9, 0x01, 0x85, 0xfd, // lda #$01; sta $fd
    0xa9, 0x08, 0x85, 0xfe, // lda #$08; sta $fe
    0xa2, 0x58,             // ldx #$58  (0x5800 / 256 bytes)
    0xa0, 0x00,             // ldy #$00
    0xb1, 0xfb,             // lda ($fb),y
    0x91, 0xfd,             // sta ($fd),y
    0xc8,                   // iny
    0xd0, 0xf9,             // bne copy
    0xe6, 0xfc,             // inc $fc
    0xe6, 0xfe,             // inc $fe
    0xca,                   // dex
    0xd0, 0xf2,             // bne copy
    0x4c, 0x80, 0x09        // jmp $0980 (kernel _start)
]

private var trampolineDest: ubyte[38]^0xc000

fun main() {
    val dev: ubyte = kernalLastDev
    bootDev = if (dev >= 8 && dev <= 30) dev else 8

    vicBorderColor = COLOR_LIGHT_BLUE
    vicBackgroundColor = COLOR_LIGHT_BLUE
    chrout(5) // white current text color
    chrout(147) // clear screen
    printz(msgTitle)
    chrout(13)
    printz(msgDev)
    printDec(bootDev)
    chrout(13)

    printz(msgCheck)
    val reuState: ubyte = checkReu()
    if (reuState != 0) {
        chrout(13)
        if (reuState == 1) {
            printz(msgNoReu)
        } else {
            printz(msgNeed1Mb)
        }
        while (true) {}
    }
    printz(msgOk)
    chrout(13)

    enableUtf8Mode()

    // Clear stale "WL" headers in Bank 6 shared library slots 0..7 and
    // stale "WP" headers in dynamic app banks 7..15 from prior runs.
    fillProbe(0)
    var clrSlot: ubyte = 0
    while (clrSlot < 8) {
        swapOut(PROBE_ADDR, udword(6, uword(clrSlot shl 5, 0)), 4)
        clrSlot++
    }
    var clrBank: ubyte = 7
    while (clrBank <= 15) {
        swapOut(PROBE_ADDR, udword(clrBank.toUword(), LOAD_BASE), 2)
        clrBank++
    }

    loading(fnFont)
    if (!loadToReu(0, 0x8000, addrOf(fnFont), 7)) fail()
    loadedOk()
    // Optional default WKM1 keymap & WMD1 mouse driver into REU Bank 0 ($9A00/$9D00).
    loading(fnKeymap)
    if (loadToReu(0, 0x9a00, addrOf(fnKeymap), 9)) loadedOk() else chrout(13)
    loading(fnMouseDrv)
    if (loadToReu(0, 0x9d00, addrOf(fnMouseDrv), 5)) loadedOk() else chrout(13)
    // Shared libraries (.wlib) into REU Bank 6 slots 0..3 ($0000, $2000, $4000, $6000).
    loading(fnGuiKit)
    if (!loadToReu(6, 0x0000, addrOf(fnGuiKit), 6)) fail()
    loadedOk()
    loading(fnIecLib)
    if (!loadToReu(6, 0x2000, addrOf(fnIecLib), 6)) fail()
    loadedOk()
    loading(fnClipLib)
    if (!loadToReu(6, 0x4000, addrOf(fnClipLib), 7)) fail()
    loadedOk()
    loading(fnDecLib)
    if (!loadToReu(6, 0x6000, addrOf(fnDecLib), 6)) fail()
    loadedOk()
    loading(msgServer)
    if (!loadToReuBank(5, addrOf(fnServer), 10)) fail()
    loadedOk()

    // Load KERNEL payload (PRG header stripped) to $6000 for the trampoline.
    loading(fnKernel)
    kSetlfs(1, bootDev, 0)
    kSetnam(6, addrOf(fnKernel))
    var endAddr: uword = 0
    if (kLoad(0, LOAD_BASE, endAddr)) fail()
    if (endAddr - LOAD_BASE > KERNEL_COPY_BYTES) fail()
    loadedOk()
    printz(msgStart)
    chrout(13)

    // Pass detected boot device to kernel & file manager in resident $02D8.
    guiBootDevOut = bootDev

    var i: ubyte = 0
    while (i < 38) {
        trampolineDest[i] = trampoline[i]
        i++
    }
    asm("jmp $c000")
    while (true) {}
}
