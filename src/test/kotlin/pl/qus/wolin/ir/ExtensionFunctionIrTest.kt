package pl.qus.wolin.ir

import org.junit.jupiter.api.Test
import pl.qus.wolin.driver.CompilerPipeline
import pl.qus.wolin.driver.Diagnostics
import pl.qus.wolin.driver.ProgramBuilder
import pl.qus.wolin.driver.SourceFile
import pl.qus.wolin.sema.TypeChecker
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class ExtensionFunctionIrTest {

    private fun ir(src: String): String = CompilerPipeline().compileToIr(src, "t.kt")

    @Test fun `trait extension packs concrete struct receiver and RTA preserves called vtable slot`() {
        val out = ir(
            """
            trait Stream {
                fun writeByte(b: ubyte): bool
                fun unused(): ubyte
            }
            struct Mem { var last: ubyte }
            impl Mem : Stream {
                fun writeByte(b: ubyte): bool { this.last = b; return true }
                fun unused(): ubyte { return 99 }
            }
            fun Stream.writeEscaped(b: ubyte): bool {
                return this.writeByte(b)
            }
            var m: Mem
            fun main() {
                m.writeEscaped(65)
                while (true) {}
            }
            """.trimIndent(),
        )
        // Extension symbol carries E_T6_Stream tag and takes ptr %this first.
        assertTrue(out.contains("define i1 @\"t.writeEscaped\$E_T6_Stream\$u8\"(ptr %this, i8 %b)"), out)
        // Call site packs @t.m and @"vt.t.Mem.Stream" into a temporary trait cell.
        assertTrue(out.contains("store ptr @t.m, ptr"), out)
        assertTrue(out.contains("store ptr @\"vt.t.Mem.Stream\", ptr"), out)
        // RTA keeps writeByte alive in the vtable and prunes unused to null.
        val vtLine = out.lines().first { it.contains("@\"vt.t.Mem.Stream\" =") }
        assertTrue(vtLine.contains("@\"t.Mem.writeByte\$u8\""), vtLine)
        assertTrue(vtLine.contains("ptr null"), vtLine)
    }

    @Test fun `generic bounded extension dispatches statically on concrete struct receiver`() {
        val out = ir(
            """
            trait Stream {
                fun writeByte(b: ubyte): bool
            }
            struct Mem { var last: ubyte }
            impl Mem : Stream {
                fun writeByte(b: ubyte): bool { this.last = b; return true }
            }
            fun <T : Stream> T.writeTwice(b: ubyte) {
                this.writeByte(b)
                this.writeByte(b)
            }
            var m: Mem
            fun main() {
                m.writeTwice<Mem>(42)
                while (true) {}
            }
            """.trimIndent(),
        )
        val fnHeader = "define void @\"t.writeTwice\$E_S3_Mem\$G_S3_Mem\$u8\"(ptr %this, i8 %b)"
        assertTrue(out.contains(fnHeader), out)
        val body = out.substringAfter(fnHeader).substringBefore("}")
        assertTrue(body.contains("call i1 @\"t.Mem.writeByte\$u8\"(ptr %this, i8"), body)
        assertFalse(body.contains("vt.t.Mem.Stream"), body)
    }

    @Test fun `cross-module extension call emits foreign declare with receiver parameter`() {
        val sources = listOf(
            SourceFile(
                "ext.kt",
                """
                package ext
                fun ubyte.addOne(): ubyte { return this + 1 }
                """.trimIndent(),
            ),
            SourceFile(
                "app.kt",
                """
                package app
                import ext.addOne
                var out: ubyte^0x0400 = 0
                fun main() {
                    val x: ubyte = 41
                    out = x.addOne()
                    while (true) {}
                }
                """.trimIndent(),
            ),
        )
        val program = TypeChecker().check(ProgramBuilder().build(sources))
        val appScope = program.files.first { it.fileName == "app.kt" }
        val appProgram = program.copy(
            globals = appScope.globals,
            functions = appScope.functions,
            structs = appScope.structs,
            enums = appScope.enums,
            traits = appScope.traits,
            impls = appScope.impls,
            imports = appScope.imports,
            visibleGlobals = appScope.visibleGlobals,
            monomorphizedFunctions = appScope.monomorphizedFunctions,
        )
        val emitter = ModuleEmitter(IrBuilder())
        val appIr = emitter.emitFile(appProgram, appScope.mangledPrefix)
        assertTrue(appIr.contains("declare i8 @\"ext.ext.addOne\$E_u8\$\"(i8 %this)"), appIr)
        assertTrue(appIr.contains("call i8 @\"ext.ext.addOne\$E_u8\$\"(i8 "), appIr)
    }
}
