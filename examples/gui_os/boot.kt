// examples/gui_os/boot.kt - BASIC V2 / KERNAL LOAD bootstrap for Wolin GUI OS
//
// Loaded from BASIC with `LOAD"BOOT",8` + `RUN` (or `LOAD"BOOT",8,1`).
// Loads GUI_SERVER + the four desktop apps from device 8 and stashes them
// into the same REU banks that gui_os.reu uses (5..9), then loads KERNEL
// to $6000 and copies it down to $0801 before jumping to $0980.
//
// All disk I/O goes through KERNAL LOAD ($FFD5), so standard IEC and
// JiffyDOS/Meatloaf both work without any Meatloaf-specific protocol.
// Expected files on device 8 (all PRG, exact PETSCII-uppercase names):
//   GUI_SERVER, HELLO, CLOCK, NOTES, CALC, KERNEL

package demo.gui_os_boot

import c64.reu.*

private const val LOAD_BASE: uword = 0x6000
private const val KERNEL_COPY_BYTES: uword = 0x5800

private var fnFont: ubyte[8] = a"SYSFONT"
private var fnServer: ubyte[11] = a"GUI_SERVER"
private var fnHello: ubyte[6] = a"HELLO"
private var fnClock: ubyte[6] = a"CLOCK"
private var fnNotes: ubyte[6] = a"NOTES"
private var fnCalc: ubyte[5] = a"CALC"
private var fnFiles: ubyte[6] = a"FILES"
private var fnTasks: ubyte[6] = a"TASKS"
private var fnKernel: ubyte[7] = a"KERNEL"
private var errMsg: ubyte[12] = a"LOAD ERROR!"
private var msgTitle: ubyte[13] = a"WOLIN GUI OS"
private var msgLoading: ubyte[9] = a"LOADING "
private var msgDots: ubyte[5] = a"... "
private var msgServer: ubyte[11] = a"GUI SERVER"
private var msgOk: ubyte[3] = a"OK"
private var msgStart: ubyte[16] = a"STARTING KERNEL"
private var msgCheck: ubyte[17] = a"CHECKING REU... "
private var msgNoReu: ubyte[24] = a"ERROR: REU NOT DETECTED"
private var msgNeed1Mb: ubyte[21] = a"ERROR: REU NEEDS 1MB"

private fun kSetlfs^0xffba(lfn: ubyte^CPU.A, dev: ubyte^CPU.X, sa: ubyte^CPU.Y)
private fun kSetnam^0xffbd(len: ubyte^CPU.A, name: uword^CPU.XY)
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

private fun fail() {
    printz(errMsg)
    while (true) {}
}

private fun loading(name: ubyte[]) {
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

// Load PRG [nameAddr]/[nameLen] from device 8 to $6000 and DMA the payload
// into REU [bank]:[dstOff].
private fun loadToReu(bank: ubyte, dstOff: uword, nameAddr: uword, nameLen: ubyte): bool {
    kSetlfs(1, 8, 0)
    kSetnam(nameLen, nameAddr)
    var endAddr: uword = 0
    if (kLoad(0, LOAD_BASE, endAddr)) return false
    if (endAddr <= LOAD_BASE) return false
    swapOut(LOAD_BASE, udword(bank.toUword(), dstOff), endAddr - LOAD_BASE)
    return true
}

private fun loadToReuBank(bank: ubyte, nameAddr: uword, nameLen: ubyte): bool {
    return loadToReu(bank, LOAD_BASE, nameAddr, nameLen)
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
    chrout(147) // clear screen
    printz(msgTitle)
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

    loading(fnFont)
    if (!loadToReu(0, 0x8000, addrOf(fnFont), 7)) fail()
    loadedOk()
    loading(msgServer)
    if (!loadToReuBank(5, addrOf(fnServer), 10)) fail()
    loadedOk()
    loading(fnHello)
    if (!loadToReuBank(6, addrOf(fnHello), 5)) fail()
    loadedOk()
    loading(fnClock)
    if (!loadToReuBank(7, addrOf(fnClock), 5)) fail()
    loadedOk()
    loading(fnNotes)
    if (!loadToReuBank(8, addrOf(fnNotes), 5)) fail()
    loadedOk()
    loading(fnCalc)
    if (!loadToReuBank(9, addrOf(fnCalc), 4)) fail()
    loadedOk()
    loading(fnFiles)
    if (!loadToReuBank(10, addrOf(fnFiles), 5)) fail()
    loadedOk()
    loading(fnTasks)
    if (!loadToReuBank(11, addrOf(fnTasks), 5)) fail()
    loadedOk()

    // Load KERNEL payload (PRG header stripped) to $6000 for the trampoline.
    loading(fnKernel)
    kSetlfs(1, 8, 0)
    kSetnam(6, addrOf(fnKernel))
    var endAddr: uword = 0
    if (kLoad(0, LOAD_BASE, endAddr)) fail()
    if (endAddr - LOAD_BASE > KERNEL_COPY_BYTES) fail()
    loadedOk()
    printz(msgStart)
    chrout(13)

    var i: ubyte = 0
    while (i < 38) {
        trampolineDest[i] = trampoline[i]
        i++
    }
    asm("jmp $c000")
    while (true) {}
}
