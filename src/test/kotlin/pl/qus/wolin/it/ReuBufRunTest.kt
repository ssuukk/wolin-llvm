package pl.qus.wolin.it

import org.junit.jupiter.api.Test
import pl.qus.wolin.driver.runCli
import pl.qus.wolin.test.ViceRunner
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.writeText
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * 6502 VICE integration tests for the per-process REU buffer library
 * (`stdlib/wolin/gui/client/reu_buf.kt`): two-region arena allocator across
 * +$0200..+$5FFF and +$C000..+$FF7F, 4x128 B LRU write-back cache coherency,
 * ReuByteBuf insertGap/deleteRange/fillRange/readSlice/writeSlice, and
 * ReuSlotTable fixed-stride records.
 */
class ReuBufRunTest {

    @Test fun `arena allocates across low and high regions, maintains cache coherency, and handles overlap moves and slot tables`() {
        val dir = Files.createTempDirectory("wolinc-reu-buf-it")
        val stdlib = Path.of("stdlib")
        val src = dir.resolve("reu_buf_test.kt")
        src.writeText(
            """
            package test.reubuf
            import c64.reu.*
            import wolin.gui.*

            var outMeta: ubyte[64]^0xc000
            var outBuf: ubyte[64]^0xc040
            var outSlot: ubyte[32]^0xc080

            private var bufA: ReuByteBuf
            private var bufB: ReuByteBuf
            private var slots: ReuSlotTable
            private var tmpSrc: ubyte[16] = a"Hello REU World"
            private var tmpDst: ubyte[32]
            private var url0: ubyte[16] = a"http://one.test"
            private var url1: ubyte[16] = a"http://two.test"

            fun main() {
                procReuInitBank(3)
                outMeta[0] = procReuBank
                val free0: uword = procReuFreeBytes()
                outMeta[1] = free0.lo
                outMeta[2] = free0.hi

                // 1. Allocate 16 KiB from Region A (0x0200..0x4200) and 12 KiB spilling to Region B (0xC000..0xF000)
                val okA: bool = bufA.ensureAlloc(16384)
                val okB: bool = bufB.ensureAlloc(12288)
                val okS: bool = slots.ensureAlloc(16, 128) // 2048 B fits in remaining Region A (0x4200..0x4A00)
                outMeta[3] = if (okA && okB && okS) 1 else 0
                outMeta[4] = bufA.base.lo
                outMeta[5] = bufA.base.hi
                outMeta[6] = bufB.base.lo
                outMeta[7] = bufB.base.hi
                outMeta[8] = slots.base.lo
                outMeta[9] = slots.base.hi

                // Idempotent ensureAlloc must NOT leak arena space
                val prevBaseA: uword = bufA.base
                bufA.ensureAlloc(16384)
                outMeta[10] = if (bufA.base == prevBaseA) 1 else 0

                // 2. Append slice + byte writes + cache eviction across >4 pages (1024 B span)
                bufA.appendSlice(tmpSrc, 15)
                bufA.set(5, a'-') // cached write -> "Hello-REU World"
                // Touch 5 distinct 128 B pages in bufB to force LRU eviction of bufA's dirty page
                var pg: uword = 0
                while (pg < 6) {
                    bufB.set(pg shl 7, (0x41 + pg.lo))
                    pg++
                }
                // Verify bufA's dirty write survived eviction and coherent readSlice sees it
                val got: ubyte = bufA.readSlice(0, tmpDst, 15)
                outMeta[11] = got
                outMeta[12] = bufB.get(0)   // 'A'
                outMeta[13] = bufB.get(640) // 'F' (page 5 * 128)

                // 3. insertGap (shift right with overlap) + fillRange + deleteRange (shift left)
                bufA.insertGap(6, 4) // "Hello-____REU World" (len 19)
                bufA.fillRange(6, 4, a'*')
                outMeta[14] = bufA.len.lo
                bufA.deleteRange(10, 14) // remove "REU " -> "Hello-****World" (len 15)
                outMeta[15] = bufA.len.lo
                bufA.readSlice(0, tmpDst, 15)
                var i: ubyte = 0
                while (i < 15) {
                    outBuf[i] = tmpDst[i]
                    i++
                }

                // 4. Large >512 B overlapping move across multi-chunk bounce buffer (700 bytes)
                bufB.clear()
                var k: uword = 0
                while (k < 700) {
                    bufB.append((k & 0x7f).toUbyte())
                    k++
                }
                bufB.insertGap(10, 5)
                bufB.fillRange(10, 5, 0xee)
                bufB.deleteRange(10, 15)
                var moveOk: ubyte = 1
                k = 0
                while (k < 700) {
                    if (bufB.get(k) != (k & 0x7f).toUbyte()) {
                        moveOk = 0
                        break
                    }
                    k++
                }
                outMeta[16] = moveOk

                // 5. ReuSlotTable write & read
                slots.writeSlot(0, url0, 15)
                slots.writeSlot(15, url1, 15)
                slots.readSlot(15, tmpDst, 15)
                i = 0
                while (i < 15) {
                    outSlot[i] = tmpDst[i]
                    i++
                }

                outMeta[63] = 0x6b
                while (true) {}
            }
            """.trimIndent(),
        )

        val prg = dir.resolve("reu_buf_test.prg")
        val rc = runCli(
            listOf(
                "-o", prg.toString(),
                stdlib.resolve("c64/reu.kt").toString(),
                stdlib.resolve("wolin/gui/client/reu_buf.kt").toString(),
                src.toString(),
            ),
        )
        assertEquals(0, rc, "failed to compile reu_buf VICE test")

        val mem = ViceRunner().run(prg, 0xc000, 0xc0bf, 4_000L, listOf("-reu", "-reusize", "512"))
        assertEquals(0x6b, mem[63].toInt() and 0xff, "done sentinel not reached")

        assertEquals(3, mem[0].toInt() and 0xff, "procReuBank == 3")
        val free0 = (mem[1].toInt() and 0xff) or ((mem[2].toInt() and 0xff) shl 8)
        assertEquals(40320, free0, "initial free REU arena == 40,320 B (~39.4 KiB)")
        assertEquals(1, mem[3].toInt() and 0xff, "all 3 allocations succeeded")

        val baseA = (mem[4].toInt() and 0xff) or ((mem[5].toInt() and 0xff) shl 8)
        val baseB = (mem[6].toInt() and 0xff) or ((mem[7].toInt() and 0xff) shl 8)
        val baseS = (mem[8].toInt() and 0xff) or ((mem[9].toInt() and 0xff) shl 8)
        assertEquals(0x0200, baseA, "bufA starts at Region A 0x0200")
        assertEquals(0xc000, baseB, "bufB spills cleanly into Region B 0xC000")
        assertEquals(0x4200, baseS, "slots fits in remaining Region A 0x4200")
        assertEquals(1, mem[10].toInt() and 0xff, "ensureAlloc is idempotent")

        assertEquals(15, mem[11].toInt() and 0xff, "readSlice returned 15 bytes")
        assertEquals('A'.code, mem[12].toInt() and 0xff, "bufB page 0")
        assertEquals('F'.code, mem[13].toInt() and 0xff, "bufB page 5")

        assertEquals(19, mem[14].toInt() and 0xff, "len after insertGap == 19")
        assertEquals(15, mem[15].toInt() and 0xff, "len after deleteRange == 15")
        assertEquals("Hello-****World", String(mem, 0x40, 15, Charsets.UTF_8))

        assertEquals(1, mem[16].toInt() and 0xff, "700-byte multi-chunk overlap move preserved every byte")
        assertEquals("http://two.test", String(mem, 0x80, 15, Charsets.UTF_8))
    }
}
