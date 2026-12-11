package pl.qus.wolin.sema

import org.junit.jupiter.api.Test
import pl.qus.wolin.ast.Ast
import pl.qus.wolin.driver.ProgramBuilder
import pl.qus.wolin.driver.SourceFile
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.assertFailsWith

class StdlibVisibilityTest {
    private fun stdlib(vararg paths: String): List<SourceFile> =
        paths.map { path ->
            SourceFile(
                path.substringAfterLast('/'),
                Files.readString(Path.of(path)),
                Path.of(path).parent,
            )
        }

    private fun compileWithStdlib(vararg stdlibPaths: String, user: String): Ast.Program =
        ProgramBuilder().build(
            stdlib(*stdlibPaths) + SourceFile("user.kt", "package app\n$user"),
        )

    @Test fun `documented heap API is public from another package`() {
        compileWithStdlib(
            "stdlib/wolin/heap.kt",
            user = "import wolin.heapAlloc\nfun f() { val p: uword = heapAlloc(4) }",
        )
    }

    @Test fun `heap internals are hidden from another package`() {
        assertFailsWith<SemaException> {
            compileWithStdlib(
                "stdlib/wolin/heap.kt",
                user = "import wolin.rdByte\nfun f() { val b: ubyte = rdByte(0) }",
            )
        }
    }

    @Test fun `documented io API is public`() {
        compileWithStdlib(
            "stdlib/c64/kernal.kt", "stdlib/wolin/mem.kt",
            "stdlib/wolin/string.kt", "stdlib/c64/io/channel.kt", "stdlib/c64/io/file.kt",
            user = "import c64.io.*\nimport wolin.*\nfun f() { var s: File; s.open(IoDevice.DISK, SecondaryAddr.DATA, \"x\") }",
        )
    }

    @Test fun `io internals are hidden`() {
        assertFailsWith<SemaException> {
            compileWithStdlib(
                "stdlib/c64/kernal.kt", "stdlib/wolin/mem.kt",
                "stdlib/wolin/string.kt", "stdlib/c64/io/channel.kt", "stdlib/c64/io/file.kt",
                user = "import c64.io.ioAllocLfn\nfun f() { val l: ubyte = ioAllocLfn() }",
            )
        }
    }

    @Test fun `documented meatloaf API is public`() {
        compileWithStdlib(
            "stdlib/c64/kernal.kt", "stdlib/wolin/mem.kt",
            "stdlib/wolin/string.kt", "stdlib/c64/io/channel.kt", "stdlib/c64/io/file.kt",
            "stdlib/c64/io/meatloaf.kt",
            user = "import c64.io.*\nimport wolin.*\nfun f() { var h: HttpClient; h.open(IoDevice.DISK, \"https://example.com\") }",
        )
    }

    @Test fun `meatloaf internals are hidden`() {
        assertFailsWith<SemaException> {
            compileWithStdlib(
                "stdlib/c64/kernal.kt", "stdlib/wolin/mem.kt",
                "stdlib/wolin/string.kt", "stdlib/c64/io/channel.kt", "stdlib/c64/io/file.kt",
                "stdlib/c64/io/meatloaf.kt",
                user = "import c64.io.*\nimport wolin.*\nfun f() { var h: HttpClient; h.sendCmd(\"m\") }",
            )
        }
    }
}
