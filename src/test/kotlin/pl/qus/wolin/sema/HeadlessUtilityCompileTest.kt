package pl.qus.wolin.sema

import org.junit.jupiter.api.Test
import pl.qus.wolin.driver.runCli
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.readBytes
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class HeadlessUtilityCompileTest {

    @Test fun `TIMESYNC is a compact headless wproc`() {
        val dir = Files.createTempDirectory("wolinc-timesync-test")
        val stdlib = Path.of("stdlib")
        val out = dir.resolve("app_timesync.prg")
        val rc = runCli(
            listOf(
                "--os-gui-proc",
                "-o", out.toString(),
                stdlib.resolve("wolin/os/syscalls.kt").toString(),
                stdlib.resolve("wolin/gui/syscalls.kt").toString(),
                stdlib.resolve("wolin/gui/client/fmt.kt").toString(),
                stdlib.resolve("wolin/gui/client/iec_client.kt").toString(),
                Path.of("examples/gui_os/app_timesync.kt").toString(),
            ),
        )
        assertEquals(0, rc, "app_timesync.wproc should compile cleanly")
        val size = out.readBytes().size
        assertTrue(size in 100 until 2048, "headless TIMESYNC should be small, got $size bytes")
    }

    @Test fun `START boot script runner is a compact headless wproc`() {
        val dir = Files.createTempDirectory("wolinc-bootrun-test")
        val stdlib = Path.of("stdlib")
        val out = dir.resolve("app_bootrun.prg")
        val rc = runCli(
            listOf(
                "--os-gui-proc",
                "-o", out.toString(),
                stdlib.resolve("wolin/os/syscalls.kt").toString(),
                stdlib.resolve("wolin/gui/syscalls.kt").toString(),
                stdlib.resolve("wolin/gui/client/fmt.kt").toString(),
                stdlib.resolve("wolin/gui/client/iec_client.kt").toString(),
                Path.of("examples/gui_os/app_bootrun.kt").toString(),
            ),
        )
        assertEquals(0, rc, "app_bootrun.wproc should compile cleanly")
        val size = out.readBytes().size
        assertTrue(size in 100 until 4096, "headless START should be compact, got $size bytes")
    }
}
