package wolin.gui

import wolin.os.*

// Shared application launch helper for Files and Launcher.
//
// Launches a boot-path-relative IEC target via `guiIecOpExec`, with an optional
// REU resident-bank fallback. Preserves the drive CWD when booted from a
// Meatloaf URL/subdir so launching from `/Apps` does not disturb the browser.

const val GUI_LAUNCH_OK: ubyte = 0
const val GUI_LAUNCH_NO_TASK: ubyte = 1
const val GUI_LAUNCH_FAILED: ubyte = 2

@section(".bss") private var launchCwdBuf: ubyte[64]
@section(".bss") private var launchPathBuf: ubyte[128]

noinline fun guiLaunchApp(
    dev: ubyte,
    target: ubyte[],
    targetOff: ubyte,
    targetLen: ubyte,
    reuFallbackBank: ubyte
): ubyte {
    // REU-only mode (no IEC drive attached): launch pre-packed REU bank directly.
    // When IEC/Meatloaf IS present, always load from the boot device so dynamic
    // app banks (7..15) are never mis-launched as a stale pre-packed slot.
    if (!guiIecOpProbe()) {
        if (reuFallbackBank != 0 && sysExecReu(reuFallbackBank, 2) != 0xff) {
            return GUI_LAUNCH_OK
        }
        return GUI_LAUNCH_FAILED
    }

    val blen: ubyte = iecReadBootPath(launchPathBuf, 120)
    var savedCwdLen: ubyte = 0
    if (blen > 0) {
        if (iecWriteCh15(dev, a"PWD") == 0) {
            val r: uword = iecReadCh15Raw(dev, launchCwdBuf, 63)
            var n: ubyte = r.lo
            while (n > 0 && (launchCwdBuf[(n - 1).toUword()] == 13 || launchCwdBuf[(n - 1).toUword()] == 10)) {
                n--
            }
            if (n > 0 && !(n >= 3 && launchCwdBuf[2] == a',' && launchCwdBuf[0] >= a'0' && launchCwdBuf[0] <= a'9')) {
                savedCwdLen = n
            }
        }
    }

    val plen: ubyte = iecPathCopySlice(
        launchPathBuf,
        blen,
        target,
        targetOff.toUword(),
        targetLen.toUword(),
        120
    )
    val res: uword = iecStageExec(dev, 2, launchPathBuf, plen)
    if (savedCwdLen > 0) {
        iecWriteCh15Prefixed(dev, a"CD:", launchCwdBuf, savedCwdLen, false, true)
    }

    val tid: ubyte = res.lo
    val loadErr: ubyte = res.hi & 0x0f
    if (tid != 0xff) return GUI_LAUNCH_OK
    if (loadErr == 1 || loadErr == 6) return GUI_LAUNCH_NO_TASK
    return GUI_LAUNCH_FAILED
}
