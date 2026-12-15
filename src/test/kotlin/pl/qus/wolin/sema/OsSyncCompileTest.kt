package pl.qus.wolin.sema

import org.junit.jupiter.api.Test
import pl.qus.wolin.driver.runCli
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.exists
import kotlin.io.path.writeText
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class OsSyncCompileTest {

    @Test fun `Semaphore, Mutex withLock, EventFlags, osWithKernal, and Mailbox compile and link`() {
        val dir = Files.createTempDirectory("wolinc-os-sync-compile")
        val app = dir.resolve("app.kt")
        app.writeText(
            """
            package demo.ossync

            import wolin.os.*

            var sem: Semaphore
            var mtx: Mutex
            var flags: EventFlags
            var mbox: Mailbox
            var sink: uword^0x0400

            fun guardedEarlyReturn(flag: bool): ubyte {
                osWithLock(mtx) {
                    if (flag) {
                        return 1
                    }
                    sink = 2
                }
                return 0
            }

            fun producer(arg: uword) {
                sem.signal()
                flags.set(0x0003)
                mbox.send(0x1234)
                osWithKernal {
                    sink = arg
                }
            }

            fun consumer(arg: uword) {
                val ok: bool = sem.wait(10)
                val got: uword = flags.waitAll(0x0003, true, 10)
                var msg: uword = 0
                val rok: bool = mbox.recv(msg, 10)
                val r: ubyte = guardedEarlyReturn(ok && rok)
                sink = got + msg + r.toUword()
            }

            fun main() {
                if (osInit()) {
                    sem.init(0)
                    mtx.init()
                    flags.init()
                    mbox.init()
                    osSpawn(producer, 1, 2)
                    osSpawn(consumer, 2, 1)
                    osStart()
                }
            }
            """.trimIndent(),
        )
        val prg = dir.resolve("app.prg")
        val rc = runCli(
            listOf(
                "--os",
                "-o",
                prg.toString(),
                Path.of("stdlib/c64/cia.kt").toString(),
                Path.of("stdlib/c64/reu.kt").toString(),
                Path.of("stdlib/c64/ultimate.kt").toString(),
                Path.of("stdlib/wolin/os/kernel.kt").toString(),
                Path.of("stdlib/wolin/os/sync.kt").toString(),
                Path.of("stdlib/wolin/os/mailbox.kt").toString(),
                app.toString(),
            ),
        )
        assertEquals(0, rc)
        assertTrue(prg.exists())
    }
}
