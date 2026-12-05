package pl.qus.wolin.it

import pl.qus.wolin.driver.SdkLocator
import pl.qus.wolin.driver.compileToPrgFile
import pl.qus.wolin.test.ViceRunner
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.writeText
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * A fixed-address function is a declaration: the address already belongs to
 * something else — a KERNAL routine, for instance. The compiler emits the
 * ROM call as the function's body, so a call site stays an ordinary call.
 *
 * `setLfs` (KERNAL $FFBA) is the ROM routine used here. It pins its three
 * arguments to A, Y and X in declaration order and writes the device number
 * (the X argument) to $BA. That write is directly observable and needs no
 * screen editor, so it is a clean way to prove the ROM call reaches the
 * routine with its arguments in the right registers.
 *
 * (The corpus's `chrout` would need the KERNAL screen editor's cursor set up
 * before its character reaches screen RAM; VICE's `-autostart` skips that
 * setup, so its character lands in the KERNAL's cursor buffer instead.
 * `setLfs` sidesteps that.)
 */
class RomCallTest {
    @Test fun `a fixed address function is emitted as a jsr to its address`() {
        val ir = emitIr("""
            fun setLfs^0xffba(lfn: ubyte^CPU.A, channel: ubyte^CPU.Y, dev: ubyte^CPU.X)

            fun main() {
                setLfs(5, 9, 8)
                while (true) {}
            }
        """)
        // The asm escape is a double dollar sign.
        val jsr = "jsr ${'$'}${'$'}ffba"
        assertTrue(ir.contains(jsr), "the ROM call must be emitted:\n$ir")
        // The constraint list ties each parameter register to an output so
        // LLVM knows A, Y and X are overwritten, plus flags and memory.
        assertTrue(ir.contains("\"=a,=y,=x,0,1,2,~{c},~{v},~{memory}\""), "constraints must follow declaration order with clobbers:\n$ir")
    }

    @Test fun `a rom call reaches the routine with its argument in its register`() {
        val bytes = runProgram("""
            fun setLfs^0xffba(lfn: ubyte^CPU.A, channel: ubyte^CPU.Y, dev: ubyte^CPU.X)

            fun main() {
                setLfs(5, 9, 8)
                var dev: ubyte^0xba
                var out: ubyte^0x400
                out = dev
                while (true) {}
            }
        """)
        // The device argument reached the ROM and was written to $BA.
        assertEquals(8, bytes[0].toInt() and 0xFF)
    }

    @Test fun `a different device argument reaches the rom`() {
        val bytes = runProgram("""
            fun setLfs^0xffba(lfn: ubyte^CPU.A, channel: ubyte^CPU.Y, dev: ubyte^CPU.X)

            fun main() {
                setLfs(5, 9, 11)
                var dev: ubyte^0xba
                var out: ubyte^0x400
                out = dev
                while (true) {}
            }
        """)
        // A different argument value must reach the ROM: the result tracks
        // the argument, not a constant.
        assertEquals(11, bytes[0].toInt() and 0xFF)
    }

    @Test fun `inlined rom calls preserve caller locals and carry condition`() {
        val bytes = runProgram("""
            inline fun setLfs^0xffba(lfn: ubyte^CPU.A, channel: ubyte^CPU.Y, dev: ubyte^CPU.X)
            inline fun screen^0xffed(): uword^CPU.XY
            inline fun close^0xffc3(lfn: ubyte^CPU.A): bool

            fun compute(a: ubyte, b: ubyte, c: ubyte): ubyte {
                val lt = a < b
                setLfs(a, b, c)
                val sz = screen()
                val err = close(a)
                var total = a + b + c
                if (lt) total += 10
                if (err) total += 1
                if (sz > 0) total += 2
                return total
            }

            fun main() {
                var out: ubyte^0x400 = 0
                out = compute(3, 5, 8)
                while (true) {}
            }
        """)
        // 3 + 5 + 8 = 16; lt (3 < 5) adds 10 -> 26; close(3) succeeds (Carry clear -> err=false);
        // screen() returns non-zero 40x25 size -> adds 2 -> 28.
        assertEquals(28, bytes[0].toInt() and 0xFF)
    }

    @Test fun `setnam passes length in A and pointer in XY`() {
        val bytes = runProgram("""
            fun setnam^0xffbd(len: ubyte^CPU.A, name: uword^CPU.XY)

            fun main() {
                var fname: ubyte[4] = [65, 66, 67, 0]
                val ptr = addrOf(fname)
                setnam(3, ptr)
                var zpLen: ubyte^0xb7
                var zpAddr: uword^0xbb
                var outLen: ubyte^0x400
                var outLo: ubyte^0x401
                var outHi: ubyte^0x402
                outLen = zpLen
                outLo = (zpAddr & 0xff).toUbyte()
                outHi = (zpAddr ushr 8).toUbyte()
                while (true) {}
            }
        """)
        assertEquals(3, bytes[0].toInt() and 0xFF)
        val addr = (bytes[1].toInt() and 0xFF) or ((bytes[2].toInt() and 0xFF) shl 8)
        assertTrue(addr >= 0x0800, "expected RAM address in \$BB/\$BC, got $addr")
    }

    @Test fun `bool CPU C parameter drives dual-mode membot set and read`() {
        val bytes = runProgram("""
            fun membot^0xff9c(read: bool^CPU.C, addr: uword^CPU.XY): uword^CPU.XY

            fun main() {
                val orig = membot(true, 0)
                membot(false, 0x1234)
                val updated = membot(true, 0)
                membot(false, orig)
                var out0: uword^0x400 = updated
                var out2: uword^0x402 = membot(true, 0)
                while (true) {}
            }
        """)
        val updated = (bytes[0].toInt() and 0xFF) or ((bytes[1].toInt() and 0xFF) shl 8)
        val restored = (bytes[2].toInt() and 0xFF) or ((bytes[3].toInt() and 0xFF) shl 8)
        assertEquals(0x1234, updated)
        assertEquals(0x0800, restored)
    }

    @Test fun `bool CPU C parameter drives dual-mode plot set and read`() {
        val bytes = runProgram("""
            fun plot^0xfff0(get: bool^CPU.C, row: ubyte^CPU.X, col: ubyte^CPU.Y): uword^CPU.XY

            fun main() {
                plot(false, 12, 7)
                val pos = plot(true, 0, 0)
                var outRow: ubyte^0x400 = (pos & 0xff).toUbyte()
                var outCol: ubyte^0x401 = (pos ushr 8).toUbyte()
                while (true) {}
            }
        """)
        assertEquals(12, bytes[0].toInt() and 0xFF)
        assertEquals(7, bytes[1].toInt() and 0xFF)
    }

    @Test fun `out parameters capture multi-result ROM outputs including 3 regs plus flag`() {
        val bytes = runProgram("""
            fun rdtim^0xffde(out lo: ubyte^CPU.Y): uword^CPU.AX
            fun chkin^0xffc6(lfn: ubyte^CPU.X, out err: bool^CPU.C): ubyte^CPU.A
            fun plot^0xfff0(get: bool^CPU.C, out row: ubyte^CPU.X, out col: ubyte^CPU.Y, out err: bool^CPU.C): ubyte^CPU.A

            fun main() {
                var lo: ubyte = 99
                val hiMid = rdtim(lo)
                var err1: bool = false
                val status = chkin(9, err1)
                var r: ubyte = 0
                var c: ubyte = 0
                var err2: bool = false
                val dummy = plot(true, r, c, err2)
                var out0: ubyte^0x400 = if (err1) 1 else 0
                var out1: ubyte^0x401 = status
                var out2: ubyte^0x402 = if (lo != 99 || hiMid >= 0) 1 else 0
                var out3: ubyte^0x403 = if (err2 && dummy >= 0 && r < 25 && c < 40) 1 else 0
                while (true) {}
            }
        """)
        // chkin(9) fails (file not open) -> Carry set (err1=true), error code 3 (file not open) in A.
        assertEquals(1, bytes[0].toInt() and 0xFF)
        assertEquals(3, bytes[1].toInt() and 0xFF)
        assertEquals(1, bytes[2].toInt() and 0xFF)
        assertEquals(1, bytes[3].toInt() and 0xFF)
    }

    @Test fun `stdlib kernal setnam chkin membot and rdtim work across modules`() {
        val dir = Files.createTempDirectory("wolinc-kernal-it")
        val main = dir.resolve("main.wtk")
        main.writeText(
            """
            package app
            import c64.kernal.*

            fun main() {
                var fname: ubyte[4] = [65, 66, 67, 0]
                setnam(3, addrOf(fname))
                var err: bool = false
                val st = chkin(9, err)
                var hi: ubyte = 0
                val loMid = rdtim(hi)
                val bot = membot(true, 0)
                var zpLen: ubyte^0xb7
                var out0: ubyte^0x400 = zpLen
                var out1: ubyte^0x401 = if (err) st else 0
                var out2: uword^0x402 = bot
                var out4: ubyte^0x404 = if (hi >= 0 && loMid >= 0) 1 else 0
                while (true) {}
            }
            """.trimIndent(),
        )
        val output = dir.resolve("out.prg").toAbsolutePath()
        val sdk = SdkLocator.locate(
            env = System.getenv(),
            globRoots = listOf(Path.of(System.getProperty("user.home"), ".local/share/rust-mos")),
        )
        val workDir = Files.createTempDirectory("wolinc-kernal-ir")
        val bytes = try {
            val linked = compileToPrgFile(
                listOf(Path.of("stdlib/c64/kernal.wtk"), main),
                output, sdk, workDir,
            )
            check(linked != null) { "failed to compile with kernal.wtk" }
            ViceRunner().run(output, 0x0400, 0x040F)
        } finally {
            workDir.toFile().deleteRecursively()
        }
        assertEquals(3, bytes[0].toInt() and 0xFF)
        assertEquals(3, bytes[1].toInt() and 0xFF)
        assertEquals(0x0800, (bytes[2].toInt() and 0xFF) or ((bytes[3].toInt() and 0xFF) shl 8))
        assertEquals(1, bytes[4].toInt() and 0xFF)
    }
}
