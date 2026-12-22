package wolin.gui

import c64.reu.*
import c64.ultimate.*
import wolin.os.*

// No-KERNAL ($01 = $35) IEC + JiffyDOS + Meatloaf I/O service and .wproc loader.
//
// Backed by `tools/c64-iec-bridge/libc64_iec_bridge.a` (selectively adapted from
// sebastien.bechet's MIT-licensed `c64-nokernal`) linked via:
//   --rust-archive tools/c64-iec-bridge/libc64_iec_bridge.a
//   --rust-map     tools/c64-iec-bridge/c64-iec.map
//
// All bus operations are serialized by `guiIecMutex` and automatically drop
// Ultimate 64 turbo speed to 1 MHz (with badlines enabled) around IEC transfers,
// restoring the caller's turbo setting immediately afterwards.

enum IecStatus {
    OK = 0,
    NOT_PRESENT = 1,
    TIMEOUT = 2,
    INTERRUPTED = 3
}

const val GUI_IEC_LOAD_CHANNEL: ubyte = 0
const val GUI_IEC_CMD_CHANNEL: ubyte = 15
const val GUI_IEC_STAGE_SIZE: uword = 64

// --- Raw Rust/6502 bridge imports (mapped via tools/c64-iec-bridge/c64-iec.map) ---

internal external fun __iecInit()
internal external fun __iecAnyDevice(): ubyte
internal external fun __iecOpen(device: ubyte, channel: ubyte, nameAddr: uword, nameLen: ubyte): ubyte
internal external fun __iecClose(device: ubyte, channel: ubyte): ubyte
internal external fun __iecWrite(
    device: ubyte,
    channel: ubyte,
    dataAddr: uword,
    dataLen: uword,
    eoiLast: ubyte
): ubyte
internal external fun __iecRead(device: ubyte, channel: ubyte, dstAddr: uword, maxLen: uword): uword
internal external fun __iecLastStatus(): ubyte
internal external fun __iecLastEof(): ubyte

// --- Resident I/O service state ---

@section(".bss") internal var guiIecMutex: Mutex
@section(".bss") internal var guiIecReady: bool = false
@section(".bss") private var guiIecStage: ubyte[64]
@section(".bss") private var guiIecSavedCtrl: ubyte = 0
@section(".bss") private var guiIecSavedEn: ubyte = 0
@section(".bss") var guiIecLastError: ubyte = 0

private noinline fun guiIecDispatchSyscall(opDev: ubyte, chan: ubyte, len: ubyte): uword {
    val op: ubyte = opDev ushr 5
    val dev: ubyte = opDev & 0x1f
    if (op == GuiIecOp.OPEN) {
        return uword(0, guiIecOpen(dev, chan, 0x0300, len))
    } else if (op == GuiIecOp.CLOSE) {
        return uword(0, guiIecClose(dev, chan))
    } else if (op == GuiIecOp.READ) {
        val n: uword = guiIecRead(dev, chan, 0x0300, len.toUword())
        val eof: ubyte = if (guiIecLastEof()) 1 else 0
        return uword((guiIecLastError shl 4) | eof, n.lo)
    } else if (op == GuiIecOp.WRITE) {
        return uword(0, guiIecWrite(dev, chan, 0x0300, len.toUword(), true))
    } else if (op == GuiIecOp.EXEC) {
        val nameAddr: uword = if ((len & 0x80) != 0) 0x0640 else 0x0300
        val tid: ubyte = osLoadGuiProcessFromIec(dev, nameAddr, len & 0x7f, chan)
        return uword((guiIecLastError shl 4) | (osLoadLastError & 0x0f), tid)
    } else if (op == GuiIecOp.PROBE) {
        return uword(0, if (guiIecAnyDevice()) 1 else 0)
    } else if (op == GuiIecOp.BOOT_PATH) {
        val dst: uword = if ((len & 0x80) != 0) 0x0640 else 0x0300
        osLock()
        swapIn(dst, udword(0, 0x9980), 96)
        osUnlock()
        var p: ubyte[96]^dst
        var n: ubyte = 0
        while (n < 95 && p[n] != 0) n++
        return uword(0, n)
    }
    return uword(0x10, 1)
}

noinline fun guiIecInit() {
    osLock()
    if (!guiIecReady) {
        guiIecMutex.init()
        guiIecSyscallHandler = guiIecDispatchSyscall
        guiIecSyscallReady = true
        guiIecReady = true
    }
    osUnlock()
    __iecInit()
}

// Acquire IEC bus mutex, defer preemption, and drop Ultimate 64 turbo to 1 MHz.
// Keeping osLockDepth > 0 while at 1 MHz keeps 50 Hz osTicks ticking without
// ever preempting mid-IEC transaction or thrashing 30+ ms REU swaps at 1 MHz.
private noinline fun guiIecBegin() {
    if (!guiIecReady) {
        guiIecInit()
    }
    guiIecMutex.lock()
    osPreemptDisable()
    val sc: ubyte = turboControl
    val se: ubyte = turboEnableBit
    guiIecSavedCtrl = sc
    guiIecSavedEn = se
    if (sc != 0xff) {
        turboControl = TurboSpeedU64.MHZ_1 | TurboBadline.ENABLED
    } else if (se != 0xff) {
        turboEnableBit = TurboEnableWrite.SLOW
    }
}

private noinline fun guiIecEnd() {
    val sc: ubyte = guiIecSavedCtrl
    if (sc != 0xff) {
        turboControl = sc
    } else if (guiIecSavedEn != 0xff) {
        turboEnableBit = guiIecSavedEn & 0x01
    }
    osPreemptEnable()
    guiIecMutex.unlock()
}

fun guiIecLastStatus(): ubyte {
    return __iecLastStatus()
}

fun guiIecLastEof(): bool {
    return __iecLastEof() != 0
}

noinline fun guiIecAnyDevice(): bool {
    guiIecBegin()
    val present: bool = __iecAnyDevice() != 0
    guiIecEnd()
    return present
}

noinline fun guiIecOpen(device: ubyte, channel: ubyte, nameAddr: uword, nameLen: ubyte): ubyte {
    guiIecBegin()
    val err: ubyte = __iecOpen(device, channel, nameAddr, nameLen)
    guiIecLastError = err
    guiIecEnd()
    return err
}

noinline fun guiIecClose(device: ubyte, channel: ubyte): ubyte {
    guiIecBegin()
    val err: ubyte = __iecClose(device, channel)
    guiIecLastError = err
    guiIecEnd()
    return err
}

noinline fun guiIecWrite(
    device: ubyte,
    channel: ubyte,
    dataAddr: uword,
    dataLen: uword,
    eoiLast: bool = true
): ubyte {
    guiIecBegin()
    val err: ubyte = __iecWrite(device, channel, dataAddr, dataLen, if (eoiLast) 1 else 0)
    guiIecLastError = err
    guiIecEnd()
    return err
}

noinline fun guiIecRead(device: ubyte, channel: ubyte, dstAddr: uword, maxLen: uword): uword {
    guiIecBegin()
    val n: uword = __iecRead(device, channel, dstAddr, maxLen)
    guiIecLastError = __iecLastStatus()
    guiIecEnd()
    return n
}

// Send a CBM DOS or Meatloaf command on channel 15 (e.g. "CD:...", "AUTH:...").
fun guiIecCommand(device: ubyte, cmdAddr: uword, cmdLen: uword): ubyte {
    return guiIecWrite(device, GUI_IEC_CMD_CHANNEL, cmdAddr, cmdLen, true)
}

// Read the drive/Meatloaf status string from channel 15 (e.g. "00, OK,00,00").
fun guiIecReadStatus(device: ubyte, dstAddr: uword, maxLen: uword): uword {
    return guiIecRead(device, GUI_IEC_CMD_CHANNEL, dstAddr, maxLen)
}

// Load a standalone `--os-gui-proc` `.wproc` binary from IEC [device] (e.g.
// device 8 1541/Meatloaf, PETSCII filename at [nameAddr]/[nameLen]) directly
// into a newly allocated REU bank and spawn it at priority [prio].
//
// Streams the 16-byte .wproc header -> bank:$6000, resident body ->
// bank:$6010..loadEnd, and any trailing REU extension (`.reu_rodata` +
// `.ovl0..7`) -> bank:$C000..$FF7F without touching C64 KERNAL ROM ($01 = $35).
noinline fun osLoadGuiProcessFromIec(
    device: ubyte,
    nameAddr: uword,
    nameLen: ubyte,
    prio: ubyte
): ubyte {
    osLoadLastError = 0
    val bank: ubyte = osAllocProcBank()
    if (bank == 0) {
        osLoadLastError = 1
        return TASK_NONE
    }
    if (guiIecOpen(device, GUI_IEC_LOAD_CHANNEL, nameAddr, nameLen) != IecStatus.OK) {
        osFreeProcBank(bank)
        return TASK_NONE
    }

    // Read the 2-byte PRG load address ($00, $60 -> $6000).
    val hdrGot: uword = guiIecRead(device, GUI_IEC_LOAD_CHANNEL, addrOf(guiIecStage), 2)
    if (hdrGot < 2 || guiIecLastError != IecStatus.OK ||
        guiIecStage[0] != 0x00 || guiIecStage[1] != 0x60
    ) {
        osLoadLastError = if (hdrGot < 2) 5 else 4
        guiIecClose(device, GUI_IEC_LOAD_CHANNEL)
        osFreeProcBank(bank)
        return TASK_NONE
    }

    // Single streaming loop:
    //   1) $6000..$6010: 16-byte .wproc header (inspect loadEnd in guiIecStage)
    //   2) $6010..loadEnd: resident image
    //   3) $C000..$FF80: optional trailing .reu_rodata / .ovl0..7 extension
    var dstOff: uword = 0x6000
    var limit: uword = 0x6010
    var ok: bool = true
    while (!guiIecLastEof()) {
        val rem: uword = limit - dstOff
        if (rem == 0) {
            if (dstOff == 0x6010) {
                limit = uword(guiIecStage[7], guiIecStage[6])
                if (limit >= 0x6010 && limit <= 0xc000) continue
            } else if (dstOff < 0xc000) {
                dstOff = 0xc000
                limit = 0xff80
                continue
            }
            osLoadLastError = 3
            ok = false
            break
        }
        val want: uword = if (rem > GUI_IEC_STAGE_SIZE) GUI_IEC_STAGE_SIZE else rem
        val got: uword = guiIecRead(device, GUI_IEC_LOAD_CHANNEL, addrOf(guiIecStage), want)
        if (guiIecLastError != IecStatus.OK) {
            ok = false
            break
        }
        if (got == 0) break
        osLock()
        osReuXfer(addrOf(guiIecStage), bank, dstOff, got, ReuCommand.STASH)
        osUnlock()
        dstOff = dstOff + got
    }
    guiIecClose(device, GUI_IEC_LOAD_CHANNEL)

    if (!ok || dstOff <= 0x6010) {
        if (osLoadLastError == 0) osLoadLastError = 5
        osFreeProcBank(bank)
        return TASK_NONE
    }
    val tid: ubyte = osLoadProcessFromReu(bank, prio)
    if (tid == TASK_NONE) {
        osFreeProcBank(bank)
    }
    return tid
}
