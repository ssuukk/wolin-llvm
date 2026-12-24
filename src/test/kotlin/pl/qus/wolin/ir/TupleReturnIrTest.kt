package pl.qus.wolin.ir

import org.junit.jupiter.api.Test
import pl.qus.wolin.ast.Ast
import pl.qus.wolin.driver.CompilerPipeline
import pl.qus.wolin.driver.ProgramBuilder
import pl.qus.wolin.driver.SourceFile
import kotlin.test.assertTrue

class TupleReturnIrTest {

    private fun ir(src: String): String = CompilerPipeline().compileToIr(src.trimIndent(), "t.kt")

    @Test fun `tuple function uses hidden out pointer and void return`() {
        val out = ir("""
            fun read2(): (ubyte, ubyte) {
                return (1, 2)
            }
            fun main() {
                val (a, b) = read2()
            }
        """)
        assertTrue(out.contains("define void @\"t.read2\$\"(ptr %__tuple_out)"), out)
        val body = out.substringAfter("define void @\"t.read2\$\"(ptr %__tuple_out)").substringBefore("}")
        assertTrue(body.contains("store i8 1, ptr %__tuple_out"), body)
        assertTrue(body.contains("getelementptr i8, ptr %__tuple_out, i16 1"), body)
        assertTrue(body.contains("ret void"), body)
        val main = out.substringAfter("define void @\"t.main\"").substringBefore("}")
        assertTrue(main.contains("call void @\"t.read2\$\"(ptr "), main)
        assertTrue(main.contains("load i8, ptr "), main)
    }

    @Test fun `word component stores and loads at packed offset two`() {
        val out = ir("""
            fun pair(): (uword, ubyte) {
                var w: uword = 0x1234
                var q: ubyte = 7
                return (w, q)
            }
            fun main() {
                val (w, q) = pair()
            }
        """)
        val body = out.substringAfter("define void @\"t.pair\$\"(ptr %__tuple_out)").substringBefore("}")
        assertTrue(body.contains("store i16 "), body)
        assertTrue(body.contains("getelementptr i8, ptr %__tuple_out, i16 2"), body)
        val main = out.substringAfter("define void @\"t.main\"").substringBefore("}")
        assertTrue(main.contains("load i16, ptr "), main)
        assertTrue(main.contains("getelementptr i8, ptr "), main)
    }

    @Test fun `each return site stores components and returns void`() {
        val out = ir("""
            fun pick(c: bool): (ubyte, ubyte) {
                if (c) {
                    return (1, 2)
                }
                return (3, 4)
            }
        """)
        val body = out.substringAfter("define void @\"t.pick\$bool\"(i1 %c, ptr %__tuple_out)").substringBefore("}")
        assertTrue(body.contains("store i8 1, ptr %__tuple_out"), body)
        assertTrue(body.contains("store i8 3, ptr %__tuple_out"), body)
        assertTrue(body.windowed(8).count { it == "ret void" } >= 2, body)
    }

    @Test fun `cross-file tuple function emits foreign declaration with hidden pointer`() {
        val program = ProgramBuilder().build(
            listOf(
                SourceFile(
                    "lib.kt",
                    """
                    package lib
                    fun read2(): (ubyte, ubyte) { return (1, 2) }
                    """.trimIndent(),
                ),
                SourceFile(
                    "app.kt",
                    """
                    package app
                    import lib.read2
                    fun main() {
                        val (a, b) = read2()
                    }
                    """.trimIndent(),
                ),
            ),
        )
        val appScope = program.files.last()
        val appIr = ModuleEmitter().emitFile(
            Ast.Program(
                globals = appScope.globals,
                functions = appScope.functions,
                structs = program.structs,
                enums = appScope.enums,
                traits = program.traits,
                impls = appScope.impls,
                imports = appScope.imports,
                resolved = program.resolved,
                packageName = appScope.packageName,
                visibleGlobals = appScope.visibleGlobals,
                methods = program.methods,
                vtables = program.vtables,
            ),
            appScope.mangledPrefix,
        )
        assertTrue(appIr.contains("declare void @\"lib.lib.read2\$\"(ptr %__tuple_out)"), appIr)
        assertTrue(appIr.contains("call void @\"lib.lib.read2\$\"(ptr "), appIr)
    }
}
