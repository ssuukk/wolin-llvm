// examples/gui_os/app_devscan.kt - Headless IEC bus device scanner (`DEVSCAN`)
//
// Probes IEC device numbers 8..30 once per session via `iecScanDevices()` in
// `IECLIB` (TALK + SECOND $6F turnaround + UNTALK), caches the resulting
// presence bitmask in resident page-2 RAM ($02ED-$02F1), then exits and frees
// its REU bank. Intended to run from `STARTUP` right before `TIMESYNC`.

package demo.app_devscan

import wolin.gui.*
import wolin.os.*

fun main() {
    iecScanDevices()
    sysExit()
    while (true) {}
}
