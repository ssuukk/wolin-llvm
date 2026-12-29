package pl.qus.wolin.it

import org.junit.jupiter.api.Test
import pl.qus.wolin.driver.SdkLocator
import pl.qus.wolin.driver.compileToPrgFile
import pl.qus.wolin.test.ViceRunner
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.exists
import kotlin.io.path.readText
import kotlin.io.path.writeText
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class MutableScalarParamRunTest {

    private fun sdk() = SdkLocator.locate(
        env = System.getenv(),
        globRoots = listOf(Path.of(System.getProperty("user.home"), ".local/share/rust-mos")),
    )

    @Test fun `var and out scalar params mutate locals globals fields array elements and recurse on 6502`() {
        val dir = Files.createTempDirectory("wolinc-scalar-param-it")
        val workDir = Files.createTempDirectory("wolinc-scalar-param-it-ll")
        try {
            val main = dir.resolve("main.kt")
            main.writeText(
                """
                package sp

                var out: ubyte[16]^0xC000

                struct Cursor {
                    var pos: uword
                    var done: bool
                }

                var gVal: word = 100
                var gArr: ubyte[4]
                var gCur: Cursor

                noinline fun advance(var pos: uword, step: ubyte) {
                    pos = pos + step.toUword()
                }

                noinline fun setResult(out value: word, out ok: bool) {
                    value = -300
                    ok = true
                }

                noinline fun addU32(var acc: udword, delta: udword) {
                    acc = acc + delta
                }

                noinline fun bumpElem(var elem: ubyte) {
                    elem = elem + 7
                }

                noinline fun countdown(var n: ubyte, var sum: uword) {
                    if (n == 0) return
                    sum = sum + n.toUword()
                    n = n - 1
                    countdown(n, sum)
                }

                impl Cursor {
                    noinline fun stepAndReport(step: ubyte, out prev: uword) {
                        prev = this.pos
                        advance(this.pos, step)
                        this.done = true
                    }
                }

                fun main() {
                    var localPos: uword = 0x1230
                    advance(localPos, 5)

                    var localWord: word = 0
                    var localOk: bool = false
                    setResult(localWord, localOk)

                    var big: udword = 0x00010000
                    addU32(big, 0x00020304)

                    gArr[2] = 10
                    bumpElem(gArr[2])

                    gCur.pos = 500
                    gCur.done = false
                    var prevPos: uword = 0
                    gCur.stepAndReport(12, prevPos)

                    var n: ubyte = 5
                    var sum: uword = 0
                    countdown(n, sum)

                    // 0..1: localPos = 0x1235
                    out[0] = localPos.lo
                    out[1] = localPos.hi
                    // 2..3: localWord = -300 (0xFED4)
                    val lw = localWord.toUword()
                    out[2] = lw.lo
                    out[3] = lw.hi
                    // 4: localOk = 1
                    out[4] = if (localOk) 1 else 0
                    // 5..8: big = 0x00030304
                    out[5] = (big & 0xFF).toUbyte()
                    out[6] = ((big ushr 8) & 0xFF).toUbyte()
                    out[7] = ((big ushr 16) & 0xFF).toUbyte()
                    out[8] = ((big ushr 24) & 0xFF).toUbyte()
                    // 9: gArr[2] = 17
                    out[9] = gArr[2]
                    // 10..11: prevPos = 500 (0x01F4), gCur.pos = 512 (0x0200), gCur.done = 1
                    out[10] = prevPos.lo
                    out[11] = gCur.pos.hi
                    out[12] = if (gCur.done) 1 else 0
                    // 13..14: n = 0, sum = 15
                    out[13] = n
                    out[14] = sum.lo
                    out[15] = 0xAA
                    while (true) {}
                }
                """.trimIndent(),
            )
            val prg = dir.resolve("sp.prg").toAbsolutePath()
            val linked = compileToPrgFile(listOf(main), prg, sdk(), workDir)
            assertNotNull(linked, "Mutable scalar param program should compile and link")

            val mem = ViceRunner().run(prg, 0xC000, 0xC00F, 2_000L).map { it.toInt() and 0xFF }
            assertEquals(0xAA, mem[15], "sentinel")
            assertEquals(0x35, mem[0], "localPos.lo")
            assertEquals(0x12, mem[1], "localPos.hi")
            assertEquals(0xD4, mem[2], "localWord.lo (-300 = 0xFED4)")
            assertEquals(0xFE, mem[3], "localWord.hi (-300 = 0xFED4)")
            assertEquals(1, mem[4], "localOk")
            assertEquals(0x04, mem[5], "big byte 0")
            assertEquals(0x03, mem[6], "big byte 1")
            assertEquals(0x03, mem[7], "big byte 2")
            assertEquals(0x00, mem[8], "big byte 3")
            assertEquals(17, mem[9], "gArr[2] = 10 + 7")
            assertEquals(0xF4, mem[10], "prevPos.lo (500 = 0x01F4)")
            assertEquals(0x02, mem[11], "gCur.pos.hi (512 = 0x0200)")
            assertEquals(1, mem[12], "gCur.done")
            assertEquals(0, mem[13], "recursive countdown n")
            assertEquals(15, mem[14], "recursive countdown sum = 5+4+3+2+1")
        } finally {
            dir.toFile().deleteRecursively()
            workDir.toFile().deleteRecursively()
        }
    }

    @Test fun `var and out scalar params work across wlib exports and overlay thunks`() {
        val dir = Files.createTempDirectory("wolinc-scalar-param-wlib")
        val libWork = Files.createTempDirectory("wolinc-scalar-param-lib-ll")
        val appWork = Files.createTempDirectory("wolinc-scalar-param-app-ll")
        try {
            val libSrc = dir.resolve("lib.kt")
            libSrc.writeText(
                """
                package mylib
                fun stepCursor(var pos: uword, out rem: ubyte): bool {
                    pos = pos + 4
                    rem = (pos & 3).toUbyte()
                    return true
                }
                """.trimIndent(),
            )
            val wlibOut = dir.resolve("mylib.wlib").toAbsolutePath()
            val libLls = compileToPrgFile(
                inputs = listOf(libSrc),
                output = wlibOut,
                sdk = sdk(),
                workDir = libWork,
                osGuiLibSlot = 0,
                wlibExportFiles = listOf("lib.kt"),
                stackInterp = true,
            )
            assertNotNull(libLls, "wlib with var/out scalar params should link")
            val exportsPath = dir.resolve("mylib.wlib.exports")
            assertTrue(exportsPath.exists(), "wlib exports file should be emitted")
            val exportsText = exportsPath.readText()
            assertTrue(exportsText.contains("mylib.lib.stepCursor\$var_u16\$out_u8"), exportsText)

            val appSrc = dir.resolve("app.kt")
            appSrc.writeText(
                """
                package myapp
                import mylib.*

                @overlay(1)
                fun ovlAdvance(var cur: uword, out r: ubyte): bool {
                    return stepCursor(cur, r)
                }

                fun main() {
                    var c: uword = 10
                    var r: ubyte = 0
                    val ok = ovlAdvance(c, r)
                    if (ok) { c = c + r.toUword() }
                }
                """.trimIndent(),
            )
            val appOut = dir.resolve("app.prg").toAbsolutePath()
            val std = Path.of("stdlib")
            val appLls = compileToPrgFile(
                inputs = listOf(
                    std.resolve("c64/reu.kt"),
                    std.resolve("wolin/os/syscalls.kt"),
                    std.resolve("wolin/gui/syscalls.kt"),
                    std.resolve("wolin/gui/client/overlay.kt"),
                    libSrc,
                    appSrc,
                ),
                output = appOut,
                sdk = sdk(),
                workDir = appWork,
                osGuiProc = true,
                stackInterp = true,
                wlibFiles = listOf(exportsPath),
            )
            assertNotNull(appLls, "--os-gui-proc app calling wlib + @overlay var/out scalar params should link")
        } finally {
            dir.toFile().deleteRecursively()
            libWork.toFile().deleteRecursively()
            appWork.toFile().deleteRecursively()
        }
    }
}
