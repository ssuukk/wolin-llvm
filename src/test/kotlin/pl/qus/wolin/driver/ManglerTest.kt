package pl.qus.wolin.driver

import org.junit.jupiter.api.Test
import pl.qus.wolin.ast.FunDecl
import pl.qus.wolin.ast.Param
import pl.qus.wolin.sema.Types
import pl.qus.wolin.sema.WolinType
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals

class ManglerTest {
    private fun fn(
        name: String,
        params: List<WolinType> = emptyList(),
        isExternal: Boolean = false,
        owner: String? = null,
    ) = FunDecl(
        name = name,
        params = params.mapIndexed { i, t -> Param("p$i", t, null) },
        retType = null,
        body = emptyList(),
        isInterrupt = false,
        fixedAddress = null,
        returnAt = emptyList(),
        isExternal = isExternal,
        owner = owner,
    )

    @Test fun `file stems drop wolin and kotlin suffixes`() {
        assertEquals("main", Mangler.fileStem("main.wtk"))
        assertEquals("main", Mangler.fileStem("main.ktk"))
        assertEquals("main", Mangler.fileStem("main.kt"))
    }

    @Test fun `symbols are mangled by package file and name`() {
        assertEquals("game.demo.main", Mangler.mangle("game", "demo", "main"))
    }

    @Test fun `0-arg main and external functions stay unmangled`() {
        assertEquals("t.main", Mangler.functionSymbol("t", fn("main")))
        assertEquals("t.main\$u8", Mangler.functionSymbol("t", fn("main", listOf(Types.ubyte))))
        assertEquals(
            "t.wol_add",
            Mangler.functionSymbol("t", fn("wol_add", listOf(Types.uword, Types.uword), isExternal = true)),
        )
    }

    @Test fun `free functions and methods encode parameter types`() {
        assertEquals("t.f\$", Mangler.functionSymbol("t", fn("f")))
        assertEquals("t.add\$u8\$u8", Mangler.functionSymbol("t", fn("add", listOf(Types.ubyte, Types.ubyte))))
        assertEquals("t.Counter.get\$", Mangler.methodSymbol("t", fn("get", owner = "Counter")))
        assertEquals(
            "t.Counter.bump\$u8",
            Mangler.methodSymbol("t", fn("bump", listOf(Types.ubyte), owner = "Counter")),
        )
    }

    @Test fun `typeTag is injective across structs, arrays, and function types`() {
        assertNotEquals(
            Mangler.typeTag(Types.struct("A_B")),
            Mangler.typeTag(Types.array(Types.struct("A"), Types.ubyte)),
        )
        assertNotEquals(
            Mangler.typeTag(Types.array(Types.ubyte, Types.ubyte, 4)),
            Mangler.typeTag(Types.array(Types.ubyte, Types.ubyte, null)),
        )
        assertNotEquals(
            Mangler.typeTag(Types.function(listOf(Types.ubyte), Types.uword)),
            Mangler.typeTag(Types.function(listOf(Types.ubyte, Types.uword), Types.unit)),
        )
    }
}
