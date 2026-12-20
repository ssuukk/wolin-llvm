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
 * 6502 VICE integration tests for the streaming HTML stripper (`html_strip.kt`)
 * used by `examples/gui_os/app_web.kt`.
 */
class HtmlStripRunTest {

    @Test fun `streaming HTML stripper handles head, title, scripts, headings, bold, lists, hr, and UTF-8 entities across chunk boundaries`() {
        val dir = Files.createTempDirectory("wolinc-html-strip-it")
        val stdlib = Path.of("stdlib")
        val src = dir.resolve("html_test.kt")
        src.writeText(
            """
            package test.html
            import wolin.gui.*

            var outMeta: ubyte[16]^0xc000
            var outTitle: ubyte[48]^0xc010
            var outDoc: ubyte[256]^0xc040
            var outPlain: ubyte[64]^0xc140

            private val SAMPLE: string = a"<!DOCTYPE html><html><head><title>  My &amp; Page  </title><style>body{color:red}</style><script>if(a<b){var s='</fake>';}</script></head><body><!-- secret comment --><h1 title=\"a > b\">Hello   World</h1><p>Normal <b>bold <strong>nested</strong></b> &mdash; &#39;ok&#39; &#x0142; <code>x&lt;1</code></p><ul><li>One</li></ul><hr></body>trailing junk"
            private val PLAIN: string = a"Line1\r\nLine2\tEnd"
            private var chunk: ubyte[7]

            fun main() {
                // 1. Feed SAMPLE in 7-byte chunks to exercise mid-tag, mid-entity, mid-comment splits.
                htmlReset(false)
                var i: uword = 0
                while (SAMPLE[i] != 0) {
                    var n: ubyte = 0
                    while (n < 7 && SAMPLE[i] != 0) {
                        chunk[n] = SAMPLE[i]
                        n++
                        i++
                    }
                    htmlFeedChunk(chunk, n)
                }
                htmlFinish()

                outMeta[0] = htmlTitleLen
                outMeta[1] = htmlDocLen.lo
                outMeta[2] = htmlDocLen.hi
                outMeta[3] = if (htmlDocTruncated) 1 else 0

                var t: ubyte = 0
                while (t < htmlTitleLen && t < 48) {
                    outTitle[t] = htmlTitleBuf[t]
                    t++
                }
                var d: uword = 0
                while (d < htmlDocLen && d < 256) {
                    outDoc[d.toUbyte()] = htmlDocBuf[d]
                    d++
                }

                // 2. Verify plain-text passthrough mode.
                htmlReset(true)
                var p: uword = 0
                while (PLAIN[p] != 0) {
                    htmlFeedByte(PLAIN[p])
                    p++
                }
                htmlFinish()
                outMeta[4] = htmlDocLen.lo
                var k: ubyte = 0
                while (k < htmlDocLen.lo && k < 64) {
                    outPlain[k] = htmlDocBuf[k.toUword()]
                    k++
                }

                outMeta[15] = 0x42
                while (true) {}
            }
            """.trimIndent(),
        )

        val prg = dir.resolve("html_test.prg")
        val rc = runCli(
            listOf(
                "-o", prg.toString(),
                stdlib.resolve("wolin/gui/client/html_strip.kt").toString(),
                src.toString(),
            ),
        )
        assertEquals(0, rc, "failed to compile html_strip VICE test")

        val mem = ViceRunner().run(prg, 0xc000, 0xc17f, 2_500L)
        assertEquals(0x42, mem[15].toInt() and 0xff, "done sentinel not reached")

        val titleLen = mem[0].toInt() and 0xff
        val title = String(mem, 0x10, titleLen, Charsets.UTF_8)
        assertEquals("My & Page", title, "title should decode &amp; and collapse/trim spaces")

        val docLen = (mem[1].toInt() and 0xff) or ((mem[2].toInt() and 0xff) shl 8)
        assertEquals(0, mem[3].toInt() and 0xff, "should not be truncated")
        assertTrue(docLen in 40..255, "unexpected docLen=$docLen")

        val docBytes = mem.copyOfRange(0x40, 0x40 + docLen)
        val docText = String(docBytes, Charsets.UTF_8)

        // Verify stripped text content, inline style tokens, UTF-8 entities, and skipped junk.
        assertTrue(!docText.contains("color:red"), "style content leaked: $docText")
        assertTrue(!docText.contains("fake"), "script content leaked: $docText")
        assertTrue(!docText.contains("secret comment"), "HTML comment leaked: $docText")
        assertTrue(!docText.contains("trailing junk"), "post-</body> content leaked: $docText")

        val expected = buildString {
            append('\u0003') // HTML_TOK_H1
            append("Hello World")
            append('\u0002') // HTML_TOK_BOLD_OFF
            append("\n\n")
            append("Normal ")
            append('\u0001') // HTML_TOK_BOLD_ON
            append("bold nested")
            append('\u0002') // HTML_TOK_BOLD_OFF
            append(" \u2014 'ok' \u0142 ") // em-dash, &#39;, Polish ł (&#x0142;)
            append('\u0006') // HTML_TOK_MONO_ON
            append("x<1")
            append('\u0007') // HTML_TOK_MONO_OFF
            append("\n\n\u2022 One\n\n")
            append('\u0005') // HTML_TOK_HR
        }
        assertEquals(expected, docText, "stripped HTML output mismatch")

        val plainLen = mem[4].toInt() and 0xff
        val plainText = String(mem, 0x140, plainLen, Charsets.UTF_8)
        assertEquals("Line1\nLine2  End", plainText, "plain-text mode mismatch")
    }
}
