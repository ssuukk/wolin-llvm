package wolin.gui

import c64.reu.*

// Per-process REU code overlay loader for `--os-gui-proc` binaries.
//
// Master images of `.ovl0`..`.ovl7` live in the process's own 64 KiB REU bank
// starting right after `.reu_rodata` at `+$C000` (up to `+$FF7F`, 16,256 B max)
// and are paged on demand into the shared C64 RAM overlay window at
// `__ovl_win_base` (default `$B000-$BFFF`, 4 KiB).
//
// Because `OsSwitchRuntime` swaps `$6000..__proc_mem_end` on every process
// switch, preemption mid-overlay automatically preserves and restores the
// mapped overlay with zero kernel changes.
//
// Nested overlay calls (resident -> ovl A -> resident -> ovl B -> return) are
// supported via `procOvlEnter`/`procOvlLeave`: returning to resident keeps the
// last overlay cached in RAM (`ovlLoaded`) so repeated calls hit with zero DMA.
//
// Link order: `stdlib/c64/reu.kt stdlib/wolin/gui/client/overlay.kt`

const val PROC_OVL_NONE: ubyte = 0xff

internal external fun __ovlWinBase(): uword
internal external fun __ovlReuOff(id: ubyte): uword
internal external fun __ovlSize(id: ubyte): uword

private fun procOvlSysCurTask^0x090c(): ubyte^CPU.A
private fun procOvlSysTaskInfo^0x0954(tid: ubyte^CPU.A): uword^CPU.AX

private var ovlWprocHdr0: ubyte^0x6000
private var ovlWprocHdr1: ubyte^0x6001
private var ovlSysVecCurTask: ubyte^0x090c
private var ovlSysVecTaskInfo: ubyte^0x0954
private var ovlIrqMask: bool^CPU.I

@section(".bss") private var ovlBank: ubyte = 0
@section(".bss") private var ovlLoaded: ubyte = 0
@section(".bss") private var ovlActive: ubyte = 0

noinline fun procOvlInitBank(bank: ubyte) {
    ovlBank = bank
    ovlLoaded = PROC_OVL_NONE
    ovlActive = PROC_OVL_NONE
}

private noinline fun procOvlEnsureInit() {
    if (ovlBank != 0) return
    var bank: ubyte = 2
    if (ovlWprocHdr0 == 0x57 && ovlWprocHdr1 == 0x50 &&
        ovlSysVecCurTask == 0x4c && ovlSysVecTaskInfo == 0x4c
    ) {
        val b: ubyte = procOvlSysTaskInfo(procOvlSysCurTask()).hi
        if (b >= 5) bank = b
    }
    procOvlInitBank(bank)
}

private noinline fun procOvlLoad(id: ubyte) {
    procOvlEnsureInit()
    val len: uword = __ovlSize(id)
    if (len == 0) {
        ovlLoaded = id
        return
    }
    val reuOff: uword = __ovlReuOff(id)
    val c64Base: uword = __ovlWinBase()
    val savedI: bool = ovlIrqMask
    ovlIrqMask = true
    defer { ovlIrqMask = savedI }
    asm("")
    reuAddressControl = ReuAddressControl.COUNT_BOTH
    reuC64Base = c64Base
    reuBaseLow = reuOff.lo
    reuBaseHigh = reuOff.hi
    reuBaseBank = ovlBank
    reuTransferLength = len
    reuCommand = ReuCommand.FETCH
    asm("")
    ovlLoaded = id
}

// Ensure overlay [id] (0..7) is mapped into the overlay window and return the
// caller's active overlay ID to pass to `procOvlLeave`.
noinline fun procOvlEnter(id: ubyte): ubyte {
    procOvlEnsureInit()
    val prev: ubyte = ovlActive
    if (ovlLoaded != id) {
        procOvlLoad(id)
    }
    ovlActive = id
    return prev
}

// Restore the caller's overlay if returning into an outer overlay; when
// returning to resident code (`prev == PROC_OVL_NONE`), leave the loaded
// overlay cached in RAM so subsequent calls avoid redundant REU DMAs.
noinline fun procOvlLeave(prev: ubyte) {
    ovlActive = prev
    if (prev != PROC_OVL_NONE && ovlLoaded != prev) {
        procOvlLoad(prev)
    }
}
