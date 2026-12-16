// multiprocess_os/app_b.kt - process B: receives digits on mailbox 1 and prints them.

package demo.proc_b

import wolin.os.*

fun main() {
    var count: ubyte = 0
    while (count < 5) {
        var msg: uword = 0
        if (sysRecv(1, msg)) {
            sysPrintCh(48 + msg.lo)
            count++
        }
    }
    sysPrintCh(13)
    sysExit()
    while (true) {}
}
