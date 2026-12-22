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
 * 6502 VICE integration tests for the streaming `hq` document & link-span
 * builder (`web_doc.kt`) used by `examples/gui_os/app_web.kt`.
 */
class WebDocRunTest {

    @Test fun `builds styled UTF-8 document from chunked hq streams, deduplicates nested blocks, and maps clickable link spans`() {
        val dir = Files.createTempDirectory("wolinc-web-doc-it")
        val stdlib = Path.of("stdlib")
        val src = dir.resolve("web_doc_test.kt")
        src.writeText(
            """
            package test.webdoc
            import wolin.gui.*

            var outMeta: ubyte[32]^0xc000
            var outTitle: ubyte[48]^0xc020
            var outDoc: ubyte[uword, 256]^0xc050
            var outLinks: ubyte[32]^0xc150
            var outLinksOnly: ubyte[128]^0xc170

            private val TITLE_STR: string = u"  Wolin Łódź  "
            // Simulate hq[*]:tag -> h1, p, li, p (duplicate of li!), hr, pre
            private val TAGS_STR: string = a"h1\rp\rli\rp\rhr\rpre"
            // Simulate hq[*] -> corresponding CR-separated blocks (hr has empty text)
            private val BLOCKS_STR: string = a"Wolin News\rSee More info and a go link\rHeadline One\rHeadline One\r\rcode(1)"
            // Simulate hq[*] a[href] -> domIdx 0 is empty (image link), 1="More info", 2="go", 3="Headline One"
            private val LINKS_STR: string = a"\rMore info\rgo\rHeadline One"
            // Simulate Links-Only mode: domIdx 0 empty, 1="Alpha", 2="Beta"
            private val ONLY_STR: string = a"\rAlpha\rBeta"

            private var chunk: ubyte[5]

            private noinline fun feedTags(s: string) {
                var i: uword = 0
                while (s[i] != 0) {
                    var n: ubyte = 0
                    while (n < 5 && s[i] != 0) {
                        chunk[n] = s[i]; n++; i++
                    }
                    webDocFeedTagsChunk(chunk, n)
                }
            }

            private noinline fun feedBlocks(s: string) {
                var i: uword = 0
                while (s[i] != 0) {
                    var n: ubyte = 0
                    while (n < 5 && s[i] != 0) {
                        chunk[n] = s[i]; n++; i++
                    }
                    webDocFeedBlocksChunk(chunk, n)
                }
            }

            private noinline fun feedLinks(s: string) {
                var i: uword = 0
                while (s[i] != 0) {
                    var n: ubyte = 0
                    while (n < 5 && s[i] != 0) {
                        chunk[n] = s[i]; n++; i++
                    }
                    webDocFeedLinksChunk(chunk, n)
                }
            }

            private noinline fun feedLinksOnly(s: string) {
                var i: uword = 0
                while (s[i] != 0) {
                    var n: ubyte = 0
                    while (n < 5 && s[i] != 0) {
                        chunk[n] = s[i]; n++; i++
                    }
                    webDocFeedLinksOnlyChunk(chunk, n)
                }
            }

            fun main() {
                webDocReset()

                // Title in 5-byte chunks
                var i: uword = 0
                while (TITLE_STR[i] != 0) {
                    var n: ubyte = 0
                    while (n < 5 && TITLE_STR[i] != 0) {
                        chunk[n] = TITLE_STR[i]; n++; i++
                    }
                    webDocFeedTitleChunk(chunk, n)
                }
                webDocFinishTitle()

                // Pass 1: tags
                webDocBeginTags()
                feedTags(TAGS_STR)
                webDocFinishTags()

                // Pass 2: blocks
                webDocBeginBlocks()
                feedBlocks(BLOCKS_STR)
                webDocFinishBlocks()

                // Pass 3: links
                webDocBeginLinks()
                feedLinks(LINKS_STR)
                webDocFinishLinks()

                outMeta[0] = webTitleLen
                outMeta[1] = webDocLen.lo
                outMeta[2] = webDocLen.hi
                outMeta[3] = webLinkCount
                outMeta[4] = webBlockTagCount

                var t: ubyte = 0
                while (t < webTitleLen && t < 48) {
                    outTitle[t] = webTitleBuf[t]
                    t++
                }
                var d: uword = 0
                while (d < webDocLen && d < 256) {
                    outDoc[d] = webDocByteAt(d)
                    d++
                }

                // Dump first 4 link records: [startLo, startHi, endLo, endHi, domLo, domHi]
                var k: ubyte = 0
                while (k < webLinkCount && k < 4) {
                    val base: ubyte = k * 6
                    val ls: uword = webLinkGetStart(k)
                    val le: uword = webLinkGetEnd(k)
                    val ld: uword = webLinkGetDomIdx(k)
                    outLinks[base] = ls.lo
                    outLinks[base + 1] = ls.hi
                    outLinks[base + 2] = le.lo
                    outLinks[base + 3] = le.hi
                    outLinks[base + 4] = ld.lo
                    outLinks[base + 5] = ld.hi
                    k++
                }

                // Test webLinkAtOffset hit and miss
                outMeta[5] = webLinkAtOffset(webLinkGetStart(0))
                outMeta[6] = webLinkAtOffset(webLinkGetEnd(0))
                outMeta[7] = webLinkAtOffset(webLinkGetStart(1))
                outMeta[8] = webLinkAtOffset(webLinkGetStart(2))

                // Now test Links-Only mode (should preserve domIdx 1 and 2!)
                webDocBeginLinksOnly()
                feedLinksOnly(ONLY_STR)
                webDocFinishLinksOnly()

                outMeta[9] = webDocLen.lo
                outMeta[10] = webLinkCount
                outMeta[11] = webLinkGetDomIdx(0).lo
                outMeta[12] = webLinkGetDomIdx(1).lo
                var j: ubyte = 0
                while (j < webDocLen.lo && j < 128) {
                    outLinksOnly[j] = webDocByteAt(j.toUword())
                    j++
                }

                outMeta[31] = 0x77
                while (true) {}
            }
            """.trimIndent(),
        )

        val prg = dir.resolve("web_doc_test.prg")
        val rc = runCli(
            listOf(
                "-o", prg.toString(),
                stdlib.resolve("c64/reu.kt").toString(),
                stdlib.resolve("wolin/gui/client/reu_buf.kt").toString(),
                stdlib.resolve("wolin/gui/client/web_doc.kt").toString(),
                src.toString(),
            ),
        )
        assertEquals(0, rc, "failed to compile web_doc VICE test")

        val mem = ViceRunner().run(prg, 0xc000, 0xc1ff, 4_000L, listOf("-reu", "-reusize", "512"))
        assertEquals(0x77, mem[31].toInt() and 0xff, "done sentinel not reached")

        val titleLen = mem[0].toInt() and 0xff
        val title = String(mem, 0x20, titleLen, Charsets.UTF_8)
        assertEquals("Wolin Łódź", title)

        val docLen = (mem[1].toInt() and 0xff) or ((mem[2].toInt() and 0xff) shl 8)
        val linkCount = mem[3].toInt() and 0xff
        val tagCount = mem[4].toInt() and 0xff
        assertEquals(6, tagCount, "should record 6 block tags")
        assertEquals(3, linkCount, "should match 3 non-empty links")

        val docBytes = mem.copyOfRange(0x50, 0x50 + docLen)
        val docText = String(docBytes, Charsets.UTF_8)

        // Verify duplicate "Headline One" (<li><p>) was suppressed once!
        val expected = buildString {
            append('\u0003') // WEB_TOK_H1
            append("Wolin News\n\n")
            append("See More info and a go link\n\n")
            append("\u2022 Headline One\n")
            append('\u0005') // WEB_TOK_HR
            append('\n')
            append('\u0006') // WEB_TOK_MONO_ON
            append("code(1)")
            append('\u0007') // WEB_TOK_MONO_OFF
        }
        assertEquals(expected, docText)

        fun linkTuple(idx: Int): Triple<Int, Int, Int> {
            val o = 0x150 + idx * 6
            val s = (mem[o].toInt() and 0xff) or ((mem[o + 1].toInt() and 0xff) shl 8)
            val e = (mem[o + 2].toInt() and 0xff) or ((mem[o + 3].toInt() and 0xff) shl 8)
            val d = (mem[o + 4].toInt() and 0xff) or ((mem[o + 5].toInt() and 0xff) shl 8)
            return Triple(s, e, d)
        }

        val (s0, e0, d0) = linkTuple(0)
        assertEquals("More info", String(docBytes, s0, e0 - s0, Charsets.UTF_8))
        assertEquals(1, d0, "domIdx should skip empty link 0")

        val (s1, e1, d1) = linkTuple(1)
        assertEquals("go", String(docBytes, s1, e1 - s1, Charsets.UTF_8))
        assertEquals(2, d1)

        val (s2, e2, d2) = linkTuple(2)
        assertEquals("Headline One", String(docBytes, s2, e2 - s2, Charsets.UTF_8))
        assertEquals(3, d2)

        assertEquals(0, mem[5].toInt() and 0xff, "webLinkAtOffset(start0) == 0")
        assertEquals(0xff, mem[6].toInt() and 0xff, "webLinkAtOffset(end0) == 0xff (exclusive)")
        assertEquals(1, mem[7].toInt() and 0xff, "webLinkAtOffset(start1) == 1")
        assertEquals(2, mem[8].toInt() and 0xff, "webLinkAtOffset(start2) == 2")

        // Verify Links-Only mode
        val onlyLen = mem[9].toInt() and 0xff
        val onlyCount = mem[10].toInt() and 0xff
        assertEquals(2, onlyCount)
        assertEquals(1, mem[11].toInt() and 0xff, "Links-Only domIdx[0] should be 1")
        assertEquals(2, mem[12].toInt() and 0xff, "Links-Only domIdx[1] should be 2")
        val onlyText = String(mem, 0x170, onlyLen, Charsets.UTF_8)
        assertEquals("\u2022 Alpha\n\u2022 Beta", onlyText)
    }
}
