package pl.qus.wolin.it

import pl.qus.wolin.driver.SdkLocator
import pl.qus.wolin.driver.compileToPrgFile
import pl.qus.wolin.sema.PetsciiConverter
import pl.qus.wolin.test.ViceRunner
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.exists
import kotlin.io.path.writeText
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * End-to-end 6502 execution tests for `stdlib/wolin/string.wtk`.
 *
 * Each test compiles `stdlib/wolin/string.wtk` alongside a test program, runs
 * it under VICE, and inspects RAM results directly.
 */
class StringLibTest {

    private fun runStringProgram(
        mainBody: String,
        declarations: String = "",
        rangeStart: Int = 0xC000,
        rangeEnd: Int = 0xC0FF,
    ): ByteArray {
        val dir = Files.createTempDirectory("wolinc-strlib")
        val main = dir.resolve("main.wtk")
        main.writeText(
            "package app\n" +
                "import wolin.*\n" +
                declarations + "\n" +
                "fun main() {\n" +
                mainBody + "\n" +
                "    while (true) {}\n" +
                "}\n",
        )
        val stringLib = Path.of("stdlib/wolin/string.wtk")
        check(stringLib.exists()) { "stdlib/wolin/string.wtk is missing" }
        val output = dir.resolve("out.prg").toAbsolutePath()
        val sdk = SdkLocator.locate(
            env = System.getenv(),
            globRoots = listOf(Path.of(System.getProperty("user.home"), ".local/share/rust-mos")),
        )
        val workDir = Files.createTempDirectory("wolinc-strlib-ir")
        try {
            val linked = compileToPrgFile(
                listOf(stringLib, main),
                output,
                sdk,
                workDir,
            )
            check(linked != null) { "program with string.wtk failed to compile" }
            return ViceRunner().run(output, rangeStart, rangeEnd)
        } finally {
            workDir.toFile().deleteRecursively()
        }
    }

    private fun assertPetsciiZ(mem: ByteArray, offset: Int, sourceText: String) {
        val expected = sourceText.codePoints().toArray()
            .map { PetsciiConverter.unicodeToPetscii(it) ?: error("unmapped char in $sourceText") }
        for (i in expected.indices) {
            assertEquals(
                expected[i] and 0xFF,
                mem[offset + i].toInt() and 0xFF,
                "byte $i of \"$sourceText\"",
            )
        }
        assertEquals(0, mem[offset + expected.size].toInt() and 0xFF, "missing NUL after \"$sourceText\"")
    }

    private fun byteAt(mem: ByteArray, offset: Int): Int = mem[offset].toInt() and 0xFF

    private fun wordAt(mem: ByteArray, offset: Int): Int =
        (mem[offset].toInt() and 0xFF) or ((mem[offset + 1].toInt() and 0xFF) shl 8)

    @Test fun `strLen and strIsEmpty work for strings and bounded buffers`() {
        val mem = runStringProgram(
            declarations = """
                var out: ubyte[ubyte]^0xC000
                var buf: ubyte[8] = "abc"
                var unterminated: ubyte[4] = ['a', 'b', 'c', 'd']
                var emptyBuf: ubyte[4] = ""
                fun putWord(at: ubyte, v: uword) {
                    out[at] = v.lo
                    out[at + 1] = v.hi
                }
            """.trimIndent(),
            mainBody = """
                putWord(0, strLen("hello", 16))
                putWord(2, strLen("", 16))
                putWord(4, strLen("hello", 3))
                putWord(6, strLen("hello", 0))
                putWord(8, strLen(buf, 8))
                putWord(10, strLen(unterminated, 4))
                out[12] = if (strIsEmpty("")) 1 else 0
                out[13] = if (strIsEmpty("x")) 1 else 0
                out[14] = if (strIsEmpty(emptyBuf)) 1 else 0
                out[15] = if (strIsEmpty(buf)) 1 else 0
            """.trimIndent(),
        )
        assertEquals(5, wordAt(mem, 0))
        assertEquals(0, wordAt(mem, 2))
        assertEquals(3, wordAt(mem, 4))
        assertEquals(0, wordAt(mem, 6))
        assertEquals(3, wordAt(mem, 8))
        assertEquals(4, wordAt(mem, 10))
        assertEquals(1, byteAt(mem, 12))
        assertEquals(0, byteAt(mem, 13))
        assertEquals(1, byteAt(mem, 14))
        assertEquals(0, byteAt(mem, 15))
    }

    @Test fun `strCopy strCopyN strCat and strSub copy safely with length bounds`() {
        val mem = runStringProgram(
            declarations = """
                var out: ubyte[ubyte]^0xC000
                var b0: ubyte[16]
                var b1: ubyte[5]
                var b2: ubyte[16]
                var b3: ubyte[8]
                var b4: ubyte[8]
                var b5: ubyte[8]
                var srcArr: ubyte[8] = "wolin"
                var guard: ubyte[4] = [0xAA, 0xBB, 0xCC, 0xDD]
                var unterminated: ubyte[4] = ['x', 'y', 'z', 'w']
                fun storeAt(dstOff: ubyte, buf: ubyte[], len: uword) {
                    var i: uword = 0
                    while (i <= len) {
                        out[dstOff + i.toUbyte()] = buf[i]
                        i++
                    }
                }
            """.trimIndent(),
            mainBody = """
                // Normal copy + cat
                val l0: uword = strCopy(b0, "hi ", 16)
                val l0b: uword = strCat(b0, srcArr, 16)
                storeAt(0, b0, l0b)

                // Truncated copy always NUL-terminates
                val l1: uword = strCopy(b1, "abcdefgh", 5)
                storeAt(16, b1, l1)

                // strCopyN
                val l2: uword = strCopyN(b2, "c64basic", 3, 16)
                storeAt(24, b2, l2)

                // strCat truncated to dstSize - 1
                strCopy(b3, "12345", 8)
                val l3: uword = strCat(b3, "67890", 8)
                storeAt(32, b3, l3)

                // strSub normal and past-end
                val l4: uword = strSub(b4, "abcdef", 2, 3, 8)
                storeAt(40, b4, l4)
                strCopy(b5, "old", 8)
                val l5: uword = strSub(b5, srcArr, 20, 3, 8)
                storeAt(48, b5, l5)

                // Zero-size dst must not touch guard[0]
                val lzero: uword = strCopy(guard, "zzz", 0)
                val lcatUnt: uword = strCat(unterminated, "!", 4)
                out[56] = l0.toUbyte()
                out[57] = l0b.toUbyte()
                out[58] = l1.toUbyte()
                out[59] = l2.toUbyte()
                out[60] = l3.toUbyte()
                out[61] = l4.toUbyte()
                out[62] = l5.toUbyte()
                out[63] = lzero.toUbyte()
                out[64] = guard[0]
                out[65] = lcatUnt.toUbyte()
                out[66] = unterminated[3]
            """.trimIndent(),
        )
        assertPetsciiZ(mem, 0, "hi wolin")
        assertPetsciiZ(mem, 16, "abcd")
        assertPetsciiZ(mem, 24, "c64")
        assertPetsciiZ(mem, 32, "1234567")
        assertPetsciiZ(mem, 40, "cde")
        assertPetsciiZ(mem, 48, "")
        assertEquals(3, byteAt(mem, 56))
        assertEquals(8, byteAt(mem, 57))
        assertEquals(4, byteAt(mem, 58))
        assertEquals(3, byteAt(mem, 59))
        assertEquals(7, byteAt(mem, 60))
        assertEquals(3, byteAt(mem, 61))
        assertEquals(0, byteAt(mem, 62))
        assertEquals(0, byteAt(mem, 63))
        assertEquals(0xAA, byteAt(mem, 64))
        assertEquals(4, byteAt(mem, 65))
        assertEquals(PetsciiConverter.unicodeToPetscii('w'.code)!! and 0xFF, byteAt(mem, 66))
    }

    @Test fun `strCmp strEq strCaseCmp and strCaseEq handle all overloads and PETSCII case`() {
        val mem = runStringProgram(
            declarations = """
                var out: byte[ubyte]^0xC000
                var bufA: ubyte[8] = "C64"
                var bufB: ubyte[8] = "c64"
                var bufC: ubyte[8] = "c65"
            """.trimIndent(),
            mainBody = """
                out[0] = strCmp("abc", "abc", 8)
                out[1] = strCmp("abc", "abd", 8)
                out[2] = strCmp("abd", "abc", 8)
                out[3] = strCmp("ab", "abc", 8)
                out[4] = strCmp("abc", "abd", 2)
                // High-byte PETSCII check: 'A' is 0xC1 (193), 'a' is 0x41 (65)
                out[5] = strCmp("A", "a", 4)
                out[6] = if (strEq(bufA, "C64", 8)) 1 else 0
                out[7] = if (strEq("C64", bufB, 8)) 1 else 0
                out[8] = if (strEq(bufA, bufB, 8)) 1 else 0
                out[9] = strCaseCmp("Hello", "hELLO", 8)
                out[10] = strCaseCmp(bufA, bufB, 8)
                out[11] = strCaseCmp(bufA, bufC, 8)
                out[12] = if (strCaseEq("WiN", bufB, 8)) 1 else 0
                out[13] = if (strCaseEq(bufA, "c64", 8)) 1 else 0
                out[14] = if (strCaseEq(bufA, bufB, 8)) 1 else 0
            """.trimIndent(),
        )
        assertEquals(0, mem[0].toInt())
        assertEquals(-1, mem[1].toInt())
        assertEquals(1, mem[2].toInt())
        assertEquals(-1, mem[3].toInt())
        assertEquals(0, mem[4].toInt())
        assertEquals(1, mem[5].toInt())
        assertEquals(1, mem[6].toInt())
        assertEquals(0, mem[7].toInt())
        assertEquals(0, mem[8].toInt())
        assertEquals(0, mem[9].toInt())
        assertEquals(0, mem[10].toInt())
        assertEquals(-1, mem[11].toInt())
        assertEquals(0, mem[12].toInt())
        assertEquals(1, mem[13].toInt())
        assertEquals(1, mem[14].toInt())
    }

    @Test fun `strChr strRChr strStr strContains strStartsWith and strEndsWith work safely`() {
        val mem = runStringProgram(
            declarations = """
                var out: ubyte[ubyte]^0xC000
                var buf: ubyte[16] = "bananas"
                var sub: ubyte[8] = "ana"
                fun putWord(at: ubyte, v: uword) {
                    out[at] = v.lo
                    out[at + 1] = v.hi
                }
            """.trimIndent(),
            mainBody = """
                putWord(0, strChr("bananas", 'a', 16))
                putWord(2, strRChr("bananas", 'a', 16))
                putWord(4, strChr("bananas", 'z', 16))
                putWord(6, strChr("bananas", 's', 4))
                putWord(8, strChr("hi", 0, 8))
                putWord(10, strStr(buf, sub, 16))
                putWord(12, strStr("hello world", "world", 16))
                putWord(14, strStr("hello world", "world", 8))
                putWord(16, strStr("hello", "", 4))
                out[18] = if (strContains(buf, "nan", 16)) 1 else 0
                out[19] = if (strContains(buf, "xyz", 16)) 1 else 0
                out[20] = if (strStartsWith(buf, "ban", 16)) 1 else 0
                out[21] = if (strStartsWith("ban", "banana", 16)) 1 else 0
                out[22] = if (strStartsWith("ban", "ban", 2)) 1 else 0
                out[23] = if (strEndsWith(buf, "nas", 16)) 1 else 0
                out[24] = if (strEndsWith(buf, "ban", 16)) 1 else 0
                out[25] = if (strEndsWith("hi", "hello", 16)) 1 else 0
            """.trimIndent(),
        )
        assertEquals(1, wordAt(mem, 0))
        assertEquals(5, wordAt(mem, 2))
        assertEquals(0xFFFF, wordAt(mem, 4))
        assertEquals(0xFFFF, wordAt(mem, 6))
        assertEquals(2, wordAt(mem, 8))
        assertEquals(1, wordAt(mem, 10))
        assertEquals(6, wordAt(mem, 12))
        assertEquals(0xFFFF, wordAt(mem, 14))
        assertEquals(0, wordAt(mem, 16))
        assertEquals(1, byteAt(mem, 18))
        assertEquals(0, byteAt(mem, 19))
        assertEquals(1, byteAt(mem, 20))
        assertEquals(0, byteAt(mem, 21))
        assertEquals(0, byteAt(mem, 22))
        assertEquals(1, byteAt(mem, 23))
        assertEquals(0, byteAt(mem, 24))
        assertEquals(0, byteAt(mem, 25))
    }

    @Test fun `in-place buffer mutations and char predicates work with PETSCII`() {
        val mem = runStringProgram(
            declarations = """
                var out: ubyte[ubyte]^0xC000
                var bCase: ubyte[16] = "AbC12!"
                var bCase2: ubyte[16] = "AbC12!"
                var bRev: ubyte[16] = "wolin"
                var bTrim: ubyte[16] = "  hi \t\r\n"
                var bSpaces: ubyte[8] = "   "
                var bFill: ubyte[8]
                fun storeAt(dstOff: ubyte, buf: ubyte[], maxLen: uword) {
                    val n: uword = strLen(buf, maxLen)
                    var i: uword = 0
                    while (i <= n) {
                        out[dstOff + i.toUbyte()] = buf[i]
                        i++
                    }
                }
            """.trimIndent(),
            mainBody = """
                strToUpper(bCase, 16)
                storeAt(0, bCase, 16)

                strToLower(bCase2, 16)
                storeAt(16, bCase2, 16)

                strReverse(bRev, 16)
                storeAt(32, bRev, 16)

                val trimmedLen: uword = strTrim(bTrim, 16)
                storeAt(48, bTrim, 16)

                val spacesLen: uword = strTrim(bSpaces, 8)
                storeAt(56, bSpaces, 8)

                val filled: uword = strFill(bFill, '*', 10, 6)
                storeAt(64, bFill, 6)

                strClear(bRev, 16)
                out[72] = bRev[0]
                out[73] = trimmedLen.toUbyte()
                out[74] = spacesLen.toUbyte()
                out[75] = filled.toUbyte()
                out[76] = if (isDigit('7') && !isDigit('a')) 1 else 0
                out[77] = if (isAlpha('Z') && isAlpha('m') && !isAlpha('5')) 1 else 0
                out[78] = if (isAlnum('9') && isHexDigit('F') && !isHexDigit('g')) 1 else 0
                out[79] = if (isSpace(' ') && isSpace('\r') && !isSpace('x')) 1 else 0
            """.trimIndent(),
        )
        assertPetsciiZ(mem, 0, "ABC12!")
        assertPetsciiZ(mem, 16, "abc12!")
        assertPetsciiZ(mem, 32, "nilow")
        assertPetsciiZ(mem, 48, "hi")
        assertPetsciiZ(mem, 56, "")
        assertPetsciiZ(mem, 64, "*****")
        assertEquals(0, byteAt(mem, 72))
        assertEquals(2, byteAt(mem, 73))
        assertEquals(0, byteAt(mem, 74))
        assertEquals(5, byteAt(mem, 75))
        assertEquals(1, byteAt(mem, 76))
        assertEquals(1, byteAt(mem, 77))
        assertEquals(1, byteAt(mem, 78))
        assertEquals(1, byteAt(mem, 79))
    }

    @Test fun `number formatting and parsing handle edge cases and length bounds`() {
        val mem = runStringProgram(
            declarations = """
                var out: ubyte[ubyte]^0xC000
                var b0: ubyte[8]
                var b1: ubyte[8]
                var b2: ubyte[8]
                var b3: ubyte[4]
                var b4: ubyte[4]
                var b5: ubyte[8]
                var b6: ubyte[8]
                var numBuf: ubyte[8] = "  4096"
                fun storeAt(dstOff: ubyte, buf: ubyte[], maxLen: uword) {
                    val n: uword = strLen(buf, maxLen)
                    var i: uword = 0
                    while (i <= n) {
                        out[dstOff + i.toUbyte()] = buf[i]
                        i++
                    }
                }
                fun putWord(at: ubyte, v: uword) {
                    out[at] = v.lo
                    out[at + 1] = v.hi
                }
            """.trimIndent(),
            mainBody = """
                uwordToStr(b0, 0, 8)
                storeAt(0, b0, 8)

                uwordToStr(b1, 65535, 8)
                storeAt(8, b1, 8)

                wordToStr(b2, -32768, 8)
                storeAt(16, b2, 8)

                // Truncated formatting keeps leading digits and NUL-terminates
                uwordToStr(b3, 12345, 4)
                storeAt(24, b3, 4)

                ubyteToHex(b4, 0x9F, 4)
                storeAt(32, b4, 4)

                uwordToHex(b5, 0xD020, 8)
                storeAt(40, b5, 8)

                uwordToHex(b6, 0xABCD, 3)
                storeAt(48, b6, 3)

                putWord(56, strToUword("12345", 8))
                putWord(58, strToUword("12345", 3))
                putWord(60, strToUword(numBuf, 8))
                putWord(62, strToWord(" -42", 8).toUword())
                putWord(64, strToWord("-32768", 8).toUword())
                putWord(66, strToWord("+77", 8).toUword())
            """.trimIndent(),
        )
        assertPetsciiZ(mem, 0, "0")
        assertPetsciiZ(mem, 8, "65535")
        assertPetsciiZ(mem, 16, "-32768")
        assertPetsciiZ(mem, 24, "123")
        assertPetsciiZ(mem, 32, "9F")
        assertPetsciiZ(mem, 40, "D020")
        assertPetsciiZ(mem, 48, "AB")
        assertEquals(12345, wordAt(mem, 56))
        assertEquals(123, wordAt(mem, 58))
        assertEquals(4096, wordAt(mem, 60))
        assertEquals((-42).toShort().toInt() and 0xFFFF, wordAt(mem, 62))
        assertEquals((-32768).toShort().toInt() and 0xFFFF, wordAt(mem, 64))
        assertEquals(77, wordAt(mem, 66))
    }
}
