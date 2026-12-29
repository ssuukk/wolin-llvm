package pl.qus.wolin.ir

import org.junit.jupiter.api.Test
import pl.qus.wolin.driver.SdkLocator
import pl.qus.wolin.driver.compileToPrgFile
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.exists
import kotlin.io.path.readText
import kotlin.io.path.writeText
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class FixDecIrTest {

    @Test fun `fixdec compiles all exported APIs without any IEEE-754 float helpers`() {
        val fixdec = Path.of("stdlib/wolin/fixdec.kt")
        assertTrue(fixdec.exists(), "stdlib/wolin/fixdec.kt must exist")

        val sdk = SdkLocator.locate(
            env = System.getenv(),
            globRoots = listOf(Path.of(System.getProperty("user.home"), ".local/share/rust-mos")),
        )
        val dir = Files.createTempDirectory("wolinc-fixdec-ir")
        val workDir = Files.createTempDirectory("wolinc-fixdec-ll")
        try {
            val main = dir.resolve("main.kt")
            main.writeText(
                """
                package app
                import wolin.*

                var a: Dec
                var b: Dec
                var r: Dec
                var buf: ubyte[24]
                var s1: ubyte[6] = a"12.34"
                var out: ubyte[8]^0xC000

                fun main() {
                    decZero(a)
                    decFromU32(42, b)
                    out[0] = decParse(s1, 5, a)
                    out[1] = decAdd(a, b, r)
                    out[2] = decSub(r, b, r)
                    out[3] = decMul(a, b, r)
                    out[4] = decDiv(r, b, r)
                    decNeg(r)
                    decAbs(r)
                    out[5] = (decCmp(a, b) + 1).toUbyte()
                    out[6] = if (decIsZero(a)) 1 else 0
                    out[7] = decFormat(r, buf, 24)
                    out[7] = decPlain(r, buf, 24)
                    while (true) {}
                }
                """.trimIndent(),
            )
            val output = dir.resolve("fixdec.prg").toAbsolutePath()
            val llFiles = compileToPrgFile(listOf(fixdec, main), output, sdk, workDir)
            assertNotNull(llFiles, "fixdec program should compile cleanly")
            val combinedIr = llFiles.joinToString("\n") { it.readText() }
            val expectedFuncs = listOf(
                "decZero",
                "decFromU32",
                "decParse",
                "decFormat",
                "decPlain",
                "decAdd",
                "decSub",
                "decMul",
                "decDiv",
                "decNeg",
                "decAbs",
                "decCmp",
                "decIsZero",
            )
            for (fn in expectedFuncs) {
                assertTrue(combinedIr.contains("wolin.fixdec.$fn"), "IR should define $fn")
            }
            val forbidden = listOf("__addsf3", "__subsf3", "__mulsf3", "__divsf3", "__floatsisf", "__fixsfsi", " float ")
            for (sym in forbidden) {
                assertFalse(combinedIr.contains(sym), "IR must not contain float symbol '$sym'")
            }
            val mapFile = Path.of("$output.map")
            if (mapFile.exists()) {
                val mapText = mapFile.readText()
                for (sym in listOf("__addsf3", "__subsf3", "__mulsf3", "__divsf3", "__floatsisf", "__fixsfsi", "sfsi", "sf3")) {
                    assertFalse(mapText.contains(sym), "Link map must not contain float symbol '$sym'")
                }
            }
        } finally {
            dir.toFile().deleteRecursively()
            workDir.toFile().deleteRecursively()
        }
    }
}
