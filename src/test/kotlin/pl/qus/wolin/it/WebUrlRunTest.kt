package pl.qus.wolin.it

import org.junit.jupiter.api.Test
import pl.qus.wolin.driver.runCli
import pl.qus.wolin.test.ViceRunner
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.writeText
import kotlin.test.assertEquals

/**
 * 6502 VICE integration tests for URL normalization, RFC-style relative URL
 * resolution, and GET search URL encoding (`web_url.kt`).
 */
class WebUrlRunTest {

    @Test fun `normalizes URLs, resolves relative hrefs, rejects non-HTTP schemes, and encodes search queries`() {
        val dir = Files.createTempDirectory("wolinc-web-url-it")
        val stdlib = Path.of("stdlib")
        val src = dir.resolve("web_url_test.kt")
        src.writeText(
            """
            package test.weburl
            import wolin.gui.*

            // Output slots in 0xC000..0xC290 (10 slots x 64 bytes each + meta at 0xC280)
            var outMem: ubyte[uword, 640]^0xc000
            var meta: ubyte[16]^0xc280

            private var bBase: ubyte[64]
            private var bHref: ubyte[64]
            private var bOut: ubyte[64]
            private var bParam: ubyte[16]
            private var bQuery: ubyte[32]

            private noinline fun loadStr(var dst: ubyte[], s: string): ubyte {
                var i: ubyte = 0
                while (s[i] != 0 && i < 63) {
                    dst[i] = s[i]
                    i++
                }
                dst[i] = 0
                return i
            }

            private noinline fun copyToSlot(slotIdx: ubyte, src: ubyte[], len: ubyte) {
                val base: uword = slotIdx.toUword() shl 6
                var i: ubyte = 0
                while (i < len && i < 63) {
                    outMem[base + i.toUword()] = src[i]
                    i++
                }
                outMem[base + i.toUword()] = 0
            }

            fun main() {
                // 0: normalize bare host
                var n0: ubyte = loadStr(bOut, a"  68k.news/index.php ")
                n0 = webNormalizeUrl(bOut, n0, 63)
                meta[0] = n0
                copyToSlot(0, bOut, n0)

                val baseLen: ubyte = loadStr(bBase, a"https://example.org/a/b/page.html?x=1")

                // 1: absolute https URL with fragment stripped
                var hl: ubyte = loadStr(bHref, a"https://other.io/hi#sec")
                var r: ubyte = webResolveUrl(bBase, baseLen, bHref, hl, bOut, 63)
                meta[1] = r; copyToSlot(1, bOut, r)

                // 2: protocol-relative //
                hl = loadStr(bHref, a"//cdn.example.org/img")
                r = webResolveUrl(bBase, baseLen, bHref, hl, bOut, 63)
                meta[2] = r; copyToSlot(2, bOut, r)

                // 3: root-relative /
                hl = loadStr(bHref, a"/news/top.html")
                r = webResolveUrl(bBase, baseLen, bHref, hl, bOut, 63)
                meta[3] = r; copyToSlot(3, bOut, r)

                // 4: directory-relative with ./
                hl = loadStr(bHref, a"./next.html?p=2")
                r = webResolveUrl(bBase, baseLen, bHref, hl, bOut, 63)
                meta[4] = r; copyToSlot(4, bOut, r)

                // 5: parent-relative ../
                hl = loadStr(bHref, a"../c/doc.html")
                r = webResolveUrl(bBase, baseLen, bHref, hl, bOut, 63)
                meta[5] = r; copyToSlot(5, bOut, r)

                // 6: query-only ?
                hl = loadStr(bHref, a"?page=3#top")
                r = webResolveUrl(bBase, baseLen, bHref, hl, bOut, 63)
                meta[6] = r; copyToSlot(6, bOut, r)

                // 7: fragment-only & javascript: should return 0
                hl = loadStr(bHref, a"#section1")
                meta[7] = webResolveUrl(bBase, baseLen, bHref, hl, bOut, 63)
                hl = loadStr(bHref, a"javascript:void(0)")
                meta[8] = webResolveUrl(bBase, baseLen, bHref, hl, bOut, 63)

                // 8: relative against root-less base (no trailing slash)
                val b2Len: ubyte = loadStr(bBase, a"http://frogfind.com")
                hl = loadStr(bHref, a"read.php?a=1")
                r = webResolveUrl(bBase, b2Len, bHref, hl, bOut, 63)
                meta[9] = r; copyToSlot(8, bOut, r)

                // 9: GET search URL encoding (spaces -> +, special -> %HH)
                val actLen: ubyte = loadStr(bBase, a"http://frogfind.com/")
                val pLen: ubyte = loadStr(bParam, a"q")
                val qLen: ubyte = loadStr(bQuery, a"c64 & wolin+os")
                r = webBuildSearchUrl(bBase, actLen, bParam, pLen, bQuery, qLen, bOut, 63)
                meta[10] = r; copyToSlot(9, bOut, r)

                meta[15] = 0x55
                while (true) {}
            }
            """.trimIndent(),
        )

        val prg = dir.resolve("web_url_test.prg")
        val rc = runCli(
            listOf(
                "-o", prg.toString(),
                stdlib.resolve("wolin/gui/client/web_url.kt").toString(),
                src.toString(),
            ),
        )
        assertEquals(0, rc, "failed to compile web_url VICE test")

        val mem = ViceRunner().run(prg, 0xc000, 0xc290, 2_500L)
        assertEquals(0x55, mem[0x280 + 15].toInt() and 0xff, "done sentinel not reached")

        fun slot(idx: Int, metaIdx: Int): String {
            val len = mem[0x280 + metaIdx].toInt() and 0xff
            return String(mem, idx * 0x40, len, Charsets.UTF_8)
        }

        assertEquals("http://68k.news/index.php", slot(0, 0))
        assertEquals("https://other.io/hi", slot(1, 1))
        assertEquals("https://cdn.example.org/img", slot(2, 2))
        assertEquals("https://example.org/news/top.html", slot(3, 3))
        assertEquals("https://example.org/a/b/next.html?p=2", slot(4, 4))
        assertEquals("https://example.org/a/c/doc.html", slot(5, 5))
        assertEquals("https://example.org/a/b/page.html?page=3", slot(6, 6))
        assertEquals(0, mem[0x280 + 7].toInt() and 0xff, "#fragment-only should return 0")
        assertEquals(0, mem[0x280 + 8].toInt() and 0xff, "javascript: should return 0")
        assertEquals("http://frogfind.com/read.php?a=1", slot(8, 9))
        assertEquals("http://frogfind.com/?q=c64+%26+wolin%2Bos", slot(9, 10))
    }
}
