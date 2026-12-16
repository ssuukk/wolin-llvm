// multiprocess_os/kernel.kt - resident wolin.os kernel loading two `.wproc` apps.
//
// Both apps are loaded from disk (device 8) with `osLoadProcessFromFile` into
// separate REU banks and run as fixed-address `$5000` processes:
//   APPA: sends five values through syscall mailbox 1
//   APPB: receives them and prints the digits with sysPrintCh

package demo.os

import wolin.os.*

var status: ubyte[16]^0x0400
var nameA: ubyte[4] = [65, 80, 80, 65] // "APPA" PETSCII
var nameB: ubyte[4] = [65, 80, 80, 66] // "APPB" PETSCII

fun supervisor(arg: uword) {
    while (true) {
        osYield()
    }
}

fun main() {
    if (osInit()) {
        val bankA: ubyte = osAllocProcBank()
        if (bankA != 0) {
            status[0] = osLoadProcessFromFile(bankA, addrOf(nameA), 4, 2, 8)
        }
        val bankB: ubyte = osAllocProcBank()
        if (bankB != 0) {
            status[1] = osLoadProcessFromFile(bankB, addrOf(nameB), 4, 2, 8)
        }
        osSpawn(supervisor, 0, 1)
        osStart()
    }
    while (true) {}
}
