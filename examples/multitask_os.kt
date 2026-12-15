// multitask_os.kt - REU-backed preemptive & cooperative multitasking demo.
//
// Runs four concurrent tasks on the C64 under `wolin.os`:
//   - Producer A (prio 2): computes values and sends `(1 << 8) | n` to a Mailbox
//   - Producer B (prio 2): computes values and sends `(2 << 8) | n` to a Mailbox
//   - Display    (prio 3): receives Mailbox messages and prints rows under osWithKernal
//   - Heartbeat  (prio 4): pulses the VIC border colour every 25 ticks via osSleep
//
// Build:
//   tools/wolin-build/target/release/wolin-build examples/multitask_os.yml
//
// Run in VICE (requires REU):
//   x64sc -reu -reusize 512 -autostart examples/multitask_os.prg

package demo.multitask

import c64.vic.*
import wolin.*
import wolin.os.*

var mbox: Mailbox

fun producerA(arg: uword) {
    var n: ubyte = 0
    while (true) {
        mbox.send(uword(1, n))
        n++
        osSleep(10)
    }
}

fun producerB(arg: uword) {
    var n: ubyte = 0
    while (true) {
        mbox.send(uword(2, n))
        n += 3
        osSleep(15)
    }
}

fun displayTask(arg: uword) {
    while (true) {
        val msg: uword = mbox.recvBlocking()
        val id: ubyte = msg.hi
        val value: ubyte = msg.lo
        val ticks: uword = osTicks()
        osWithKernal {
            if (id == 1) {
                printAt(4, 2, "TASK A COUNT: ${value}   ", 5)
            } else {
                printAt(6, 2, "TASK B COUNT: ${value}   ", 7)
            }
            printAt(9, 2, "OS TICKS:     ${ticks}   ", 14)
        }
    }
}

fun heartbeatTask(arg: uword) {
    var phase: bool = false
    while (true) {
        borderColor = if (phase) 14 else 6
        phase = !phase
        osSleep(25)
    }
}

fun main() {
    clearScreen()
    borderColor = 6
    backgroundColor0 = 0
    printAt(1, 2, "WOLIN.OS REU MULTITASKING DEMO", 1)

    if (!osInit(useKernalIrq = true, tickLatch = DEFAULT_TICK_LATCH_PAL, quantum = 2)) {
        printAt(4, 2, "ERROR: NO REU DETECTED!", 2)
        while (true) {
            nop()
        }
    }

    mbox.init()
    osSpawn(producerA, 0, 2)
    osSpawn(producerB, 0, 2)
    osSpawn(displayTask, 0, 3)
    osSpawn(heartbeatTask, 0, 4)
    osStart()
}
