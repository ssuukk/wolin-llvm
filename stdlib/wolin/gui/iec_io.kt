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

// Restore Ultimate 64 turbo speed (caller still holds osLockDepth & guiIecMutex).
private noinline fun guiIecRestoreTurbo() {
    val sc: ubyte = guiIecSavedCtrl
    if (sc != 0xff) {
        turboControl = sc
    } else if (guiIecSavedEn != 0xff) {
        turboEnableBit = guiIecSavedEn & 0x01
    }
}

private noinline fun guiIecEnd() {
    guiIecRestoreTurbo()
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

// Read up to [maxLen] (<= GUI_IEC_STAGE_SIZE) bytes from an open IEC channel
// and stash them straight into REU at [reuDst], keeping `guiIecStage` protected
// by `guiIecMutex` across both the IEC read and REU DMA stash.
private noinline fun guiIecReadChunkToReu(
    device: ubyte,
    channel: ubyte,
    reuDst: udword,
    maxLen: uword
): uword {
    guiIecBegin()
    val n: uword = __iecRead(device, channel, addrOf(guiIecStage), maxLen)
    guiIecLastError = __iecLastStatus()
    guiIecRestoreTurbo()
    if (n > 0) {
        swapOut(addrOf(guiIecStage), reuDst, n)
    }
    osPreemptEnable()
    guiIecMutex.unlock()
    return n
}

// Stream an already-open IEC channel directly into REU memory starting at
// [reuDst] (up to [maxBytes]). Returns total bytes transferred.
// Releases the IEC mutex + turbo guard between 128-byte chunks so the GUI
// cursor and windows stay responsive during large disk/HTTP transfers.
noinline fun guiIecReadToReu(
    device: ubyte,
    channel: ubyte,
    reuDst: udword,
    maxBytes: udword
): udword {
    var total: udword = 0
    var dst: udword = reuDst
    while (total < maxBytes) {
        val rem: udword = maxBytes - total
        val want: uword = if (rem > GUI_IEC_STAGE_SIZE.toUdword()) GUI_IEC_STAGE_SIZE else rem.toUword()
        val got: uword = guiIecReadChunkToReu(device, channel, dst, want)
        if (got > 0) {
            dst = dst + got.toUdword()
            total = total + got.toUdword()
        }
        if (guiIecLastError != IecStatus.OK || guiIecLastEof() || got == 0) {
            break
        }
    }
    return total
}

// Open a Meatloaf URL or disk file on [device]/[channel], stream its contents
// straight into REU memory at [reuDst] (up to [maxBytes]), and close the channel.
// Returns bytes transferred (0 on open error; inspect `guiIecLastError`).
noinline fun guiMeatloafFetchToReu(
    device: ubyte,
    channel: ubyte,
    urlAddr: uword,
    urlLen: ubyte,
    reuDst: udword,
    maxBytes: udword
): udword {
    val err: ubyte = guiIecOpen(device, channel, urlAddr, urlLen)
    if (err != IecStatus.OK) {
        return 0
    }
    val total: udword = guiIecReadToReu(device, channel, reuDst, maxBytes)
    guiIecClose(device, channel)
    return total
}

// Load a standalone `--os-gui-proc` `.wproc` binary from IEC [device] (e.g.
// device 8 1541/Meatloaf, PETSCII filename at [nameAddr]/[nameLen]) directly
// into a newly allocated REU bank and spawn it at priority [prio].
//
// Zero C64 KERNAL ROM usage ($01 = $35 throughout) and zero disturbance to the
// active $6000-$BFFF process RAM window. Returns the spawned task ID, or
// `TASK_NONE` on error (inspect `guiIecLastError` / `osLoadLastError`).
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
    val openErr: ubyte = guiIecOpen(device, GUI_IEC_LOAD_CHANNEL, nameAddr, nameLen)
    if (openErr != IecStatus.OK) {
        osFreeProcBank(bank)
        return TASK_NONE
    }

    // Read the 2-byte PRG load address ($00, $60 -> $6000).
    var hdr: ubyte[2]
    val hdrGot: uword = guiIecRead(device, GUI_IEC_LOAD_CHANNEL, addrOf(hdr), 2)
    if (hdrGot < 2 || guiIecLastError != IecStatus.OK) {
        osLoadLastError = 5
        guiIecClose(device, GUI_IEC_LOAD_CHANNEL)
        osFreeProcBank(bank)
        return TASK_NONE
    }
    val loadAddr: uword = uword(hdr[1], hdr[0])
    if (loadAddr != 0x6000) {
        osLoadLastError = 4
        guiIecClose(device, GUI_IEC_LOAD_CHANNEL)
        osFreeProcBank(bank)
        return TASK_NONE
    }

    // Stream payload into REU bank:$6000..$BFFF (max 24 KiB).
    var dstOff: uword = 0x6000
    var ok: bool = true
    while (!guiIecLastEof()) {
        val rem: uword = 0xc000 - dstOff
        if (rem == 0) {
            osLoadLastError = 3
            ok = false
            break
        }
        val want: uword = if (rem > GUI_IEC_STAGE_SIZE) GUI_IEC_STAGE_SIZE else rem
        val got: uword = guiIecReadChunkToReu(
            device,
            GUI_IEC_LOAD_CHANNEL,
            udword(bank.toUword(), dstOff),
            want
        )
        if (guiIecLastError != IecStatus.OK) {
            ok = false
            break
        }
        if (got > 0) {
            dstOff = dstOff + got
        } else {
            break
        }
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
