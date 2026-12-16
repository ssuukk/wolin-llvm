// multiprocess_os/app_a.kt - process A: sends digits 1..5 on syscall mailbox 1.

package demo.proc_a

import wolin.os.*

fun main() {
    var n: ubyte = 1
    while (n <= 5) {
        sysSend(1, uword(0, n))
        sysSleep(5)
        n++
    }
    sysExit()
    while (true) {}
}
