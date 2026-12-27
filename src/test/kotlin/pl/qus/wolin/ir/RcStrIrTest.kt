package pl.qus.wolin.ir

import org.junit.jupiter.api.Test
import pl.qus.wolin.driver.ProgramBuilder
import pl.qus.wolin.driver.SourceFile
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.assertTrue

/** Rc-backed immutable string IR: API compiles and payload Drop frees backing bytes. */
class RcStrIrTest {
    private fun read(relative: String): String = Files.readString(Path.of(relative))

    private fun emit(program: pl.qus.wolin.ast.Ast.Program, fileName: String): String {
        val file = program.files.first { it.fileName == fileName }
        val one = pl.qus.wolin.ast.Ast.Program(
            globals = file.globals,
            functions = file.functions + file.monomorphizedFunctions,
            structs = program.structs,
            enums = file.enums,
            traits = program.traits,
            impls = file.impls,
            imports = file.imports,
            resolved = program.resolved,
            packageName = file.packageName,
            visibleGlobals = emptyList(),
            methods = program.methods,
            vtables = program.vtables,
            heapClosureRuntime = program.heapClosureRuntime,
        )
        return ModuleEmitter().emitFile(one, file.mangledPrefix)
    }

    @Test fun `RcStr API compiles and payload drop frees backing bytes`() {
        val program = ProgramBuilder().build(
            listOf(
                SourceFile("heap.kt", read("stdlib/wolin/heap.kt")),
                SourceFile("rcstr.kt", read("stdlib/wolin/rcstr.kt")),
                SourceFile(
                    "main.kt",
                    """
                    package app
                    import wolin.*

                    fun run(s: ubyte[]): ubyte {
                        val a: Rc<RcStr> = rcStrNew(s)
                        val b: Rc<RcStr> = a
                        val t: Rc<RcStr>? = rcStrTryNew(s)
                        val u: Rc<RcStr>? = rcStrTryNewBytes(s, 3)
                        val c: Rc<RcStr> = rcStrNewBytes(s, 4)
                        var buf: ubyte[8]
                        val n1: uword = rcStrCopyTo(b, buf, 8)
                        val n2: uword = rcStrCopyTo(c, buf, 1)
                        val l: uword = rcStrLen(a)
                        val ch: ubyte = rcStrByteAt(a, l)
                        val eq: bool = rcStrEq(a, c)
                        val x: ubyte = if (t == null || u == null) 0 else 1
                        return (n1 + n2 + l + ch.toUword()).toUbyte() + x + (if (eq) 1 else 0)
                    }
                    """.trimIndent(),
                ),
            ),
        )

        val appIr = emit(program, "main.kt")
        listOf(
            "rcStrNew",
            "rcStrTryNew",
            "rcStrTryNewBytes",
            "rcStrNewBytes",
            "rcStrCopyTo",
            "rcStrLen",
            "rcStrByteAt",
            "rcStrEq",
        ).forEach { name -> assertTrue(appIr.contains(name), "missing $name in app IR:\n$appIr") }

        val rcStrIr = emit(program, "rcstr.kt")
        val dropStart = rcStrIr.indexOf("RcStr.drop")
        assertTrue(dropStart >= 0, "RcStr.drop missing:\n$rcStrIr")
        val dropEnd = rcStrIr.indexOf("\ndefine ", dropStart + 1).let { if (it < 0) rcStrIr.length else it }
        val drop = rcStrIr.substring(dropStart, dropEnd)
        assertTrue(drop.contains("heapFree"), "RcStr.drop must free backing bytes:\n$drop")
    }
}
