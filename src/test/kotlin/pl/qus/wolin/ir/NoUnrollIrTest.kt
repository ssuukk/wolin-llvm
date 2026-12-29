package pl.qus.wolin.ir

import org.junit.jupiter.api.Test
import pl.qus.wolin.driver.ProgramBuilder
import pl.qus.wolin.driver.SdkLocator
import pl.qus.wolin.driver.SourceFile
import pl.qus.wolin.driver.compileToPrgFile
import pl.qus.wolin.sema.SemaException
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.readText
import kotlin.io.path.writeText
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class NoUnrollIrTest {

    private fun sdk() = SdkLocator.locate(
        env = System.getenv(),
        globRoots = listOf(Path.of(System.getProperty("user.home"), ".local/share/rust-mos")),
    )

    @Test fun `noUnroll on function emits llvm loop unroll disable metadata and validates`() {
        val dir = Files.createTempDirectory("wolinc-nounroll-fn")
        val workDir = Files.createTempDirectory("wolinc-nounroll-fn-ll")
        try {
            val src = dir.resolve("main.kt")
            src.writeText(
                """
                package test

                var acc: ubyte = 0

                @noUnroll
                fun sumAll(n: ubyte): ubyte {
                    var i: ubyte = 0
                    var s: ubyte = 0
                    while (i < n) {
                        s = s + i
                        i = i + 1
                    }
                    do {
                        s = s + 1
                        i = i - 1
                    } while (i > 0)
                    for (k in 0 until 5) {
                        s = s + k
                    }
                    return s
                }

                fun main() {
                    acc = sumAll(8)
                    while (true) {}
                }
                """.trimIndent(),
            )
            val output = dir.resolve("out.prg").toAbsolutePath()
            val llFiles = compileToPrgFile(listOf(src), output, sdk(), workDir)
            assertNotNull(llFiles, "@noUnroll function should validate and link cleanly")
            val mainIr = llFiles.first { it.fileName.toString().contains("main") }.readText()
            assertTrue(
                mainIr.contains("""!{!"llvm.loop.unroll.disable"}"""),
                "IR should define llvm.loop.unroll.disable metadata:\n$mainIr",
            )
            val loopTags = Regex("""!llvm\.loop !\d+""").findAll(mainIr).toList()
            assertTrue(
                loopTags.size >= 3,
                "Expected !llvm.loop metadata on while, do-while, and for back-edges (got ${loopTags.size}):\n$mainIr",
            )
        } finally {
            dir.toFile().deleteRecursively()
            workDir.toFile().deleteRecursively()
        }
    }

    @Test fun `noUnroll on individual loop tags only that loop`() {
        val dir = Files.createTempDirectory("wolinc-nounroll-stmt")
        val workDir = Files.createTempDirectory("wolinc-nounroll-stmt-ll")
        try {
            val src = dir.resolve("main.kt")
            src.writeText(
                """
                package test

                var out: ubyte = 0

                fun main() {
                    var i: ubyte = 0
                    var s: ubyte = 0
                    @noUnroll
                    while (i < 6) {
                        s = s + i
                        i = i + 1
                    }
                    @noUnroll
                    for (j in 0..4) {
                        s = s + j
                    }
                    while (i < 10) {
                        s = s + 1
                        i = i + 1
                    }
                    out = s
                }
                """.trimIndent(),
            )
            val output = dir.resolve("out.prg").toAbsolutePath()
            val llFiles = compileToPrgFile(listOf(src), output, sdk(), workDir)
            assertNotNull(llFiles, "@noUnroll loop statement should validate and link cleanly")
            val mainIr = llFiles.first { it.fileName.toString().contains("main") }.readText()
            assertTrue(mainIr.contains("""!{!"llvm.loop.unroll.disable"}"""))
            val loopTags = Regex("""!llvm\.loop !\d+""").findAll(mainIr).toList()
            assertTrue(
                loopTags.size == 2,
                "Expected exactly 2 !llvm.loop tags for the 2 annotated loops, got ${loopTags.size}:\n$mainIr",
            )
        } finally {
            dir.toFile().deleteRecursively()
            workDir.toFile().deleteRecursively()
        }
    }

    @Test fun `noUnroll rejects arguments and non-loop statements`() {
        val ex1 = assertFailsWith<SemaException> {
            ProgramBuilder().build(
                listOf(
                    SourceFile(
                        "bad1.kt",
                        """
                        @noUnroll(1)
                        fun f() {}
                        """.trimIndent(),
                    ),
                ),
            )
        }
        assertTrue(ex1.message!!.contains("@noUnroll"))

        val ex2 = assertFailsWith<SemaException> {
            ProgramBuilder().build(
                listOf(
                    SourceFile(
                        "bad2.kt",
                        """
                        fun f() {
                            @noUnroll
                            var x: ubyte = 1
                        }
                        """.trimIndent(),
                    ),
                ),
            )
        }
        // `var` is a declaration, not a loop — either rejected as property annotation or statement annotation
        assertFalse(ex2.message.isNullOrBlank())

        val ex3 = assertFailsWith<SemaException> {
            ProgramBuilder().build(
                listOf(
                    SourceFile(
                        "bad3.kt",
                        """
                        fun f() {
                            var x: ubyte = 1
                            @noUnroll
                            x = 2
                        }
                        """.trimIndent(),
                    ),
                ),
            )
        }
        assertTrue(ex3.message!!.contains("loop"))
    }
}
