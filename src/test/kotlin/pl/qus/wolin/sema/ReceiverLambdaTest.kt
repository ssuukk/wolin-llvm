package pl.qus.wolin.sema

import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import pl.qus.wolin.ast.Ast
import pl.qus.wolin.driver.CompilerPipeline
import pl.qus.wolin.driver.Diagnostics
import pl.qus.wolin.driver.SdkLocator
import pl.qus.wolin.driver.compileToPrgFile
import pl.qus.wolin.parser.ParserFacade
import pl.qus.wolin.test.ViceRunner
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.writeText
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class ReceiverLambdaTest {

    private fun check(src: String): Ast.Program {
        val diag = Diagnostics()
        val tree = ParserFacade(diag).parse(src, "t.kt")
        check(tree != null) { "syntax errors: ${diag.messages}" }
        return TypeChecker().check(AstBuilder().build(tree))
    }

    @Test fun `receiver lambda on non-inline function is rejected`() {
        val e = assertThrows<SemaException> {
            check(
                """
                struct B { var x: ubyte }
                fun run(body: B.() -> unit) {}
                """.trimIndent(),
            )
        }
        assertTrue(e.message!!.contains("inline fun"), e.message)
    }

    @Test fun `nested receiver lambdas on inline methods and extensions compile to IR`() {
        val src = """
            struct ItemBuilder {
                var sum: ubyte
            }
            impl ItemBuilder {
                fun item(id: ubyte) { this.sum = this.sum + id }
            }
            struct MenuBuilder {
                var total: ubyte
            }
            impl MenuBuilder {
                inline fun menu(body: ItemBuilder.() -> unit) {
                    var ib: ItemBuilder
                    ib.sum = 0
                    ib.body()
                    this.total = this.total + ib.sum
                }
            }
            inline fun buildMenu(body: MenuBuilder.() -> unit): ubyte {
                var mb: MenuBuilder
                mb.total = 0
                mb.body()
                return mb.total
            }
            fun main() {
                val res: ubyte = buildMenu {
                    menu {
                        item(10)
                        item(20)
                    }
                    menu {
                        item(12)
                    }
                }
                while (true) {}
            }
        """.trimIndent()
        val ir = CompilerPipeline().compileToIr(src, "t.kt")
        assertTrue(ir.contains("define void @\"t.main\""), ir)
    }

    @Test fun `nested receiver lambdas execute cleanly in VICE`() {
        val dir = Files.createTempDirectory("wolinc-recv-lambda-it")
        val src = dir.resolve("t.kt")
        src.writeText(
            """
            var out: ubyte[4]^0x0200

            struct ItemBuilder {
                var sum: ubyte
            }
            impl ItemBuilder {
                fun item(id: ubyte) { this.sum = this.sum + id }
            }
            struct MenuBuilder {
                var total: ubyte
                var count: ubyte
            }
            impl MenuBuilder {
                inline fun menu(body: ItemBuilder.() -> unit) {
                    var ib: ItemBuilder
                    ib.sum = 0
                    ib.body()
                    this.total = this.total + ib.sum
                    this.count++
                }
            }
            inline fun buildMenu(body: MenuBuilder.() -> unit): ubyte {
                var mb: MenuBuilder
                mb.total = 0
                mb.count = 0
                body(mb) // also exercise direct body(receiver) call syntax!
                out[1] = mb.count
                return mb.total
            }
            fun main() {
                var bonus: ubyte = 5
                out[0] = buildMenu {
                    menu {
                        item(10)
                        item(20)
                    }
                    menu {
                        item(7 + bonus)
                    }
                }
                out[3] = 0x55
                while (true) {}
            }
            """.trimIndent(),
        )
        val prg = dir.resolve("t.prg").toAbsolutePath()
        val sdk = SdkLocator.locate(
            explicit = null,
            env = System.getenv(),
            globRoots = listOf(Path.of(System.getProperty("user.home"), ".local/share/rust-mos")),
        )
        val workDir = Files.createTempDirectory("wolinc-recv-lambda-ir")
        try {
            val linked = compileToPrgFile(listOf(src), prg, sdk, workDir)
            assertTrue(linked != null && linked.isNotEmpty())
            val mem = ViceRunner().run(prg, 0x0200, 0x0203)
            assertEquals(42, mem[0].toInt() and 0xff, "10 + 20 + (7 + 5) = 42")
            assertEquals(2, mem[1].toInt() and 0xff, "2 menus")
            assertEquals(0x55, mem[3].toInt() and 0xff, "sentinel")
        } finally {
            workDir.toFile().deleteRecursively()
        }
    }
}
