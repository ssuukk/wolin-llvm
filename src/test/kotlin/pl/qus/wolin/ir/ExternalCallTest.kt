package pl.qus.wolin.ir

import org.junit.jupiter.api.Test
import pl.qus.wolin.sema.TypeKind
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ExternalCallTest {
    @Test fun `rom call with 0 args clobbers all hardware registers, tracked flags, and memory`() {
        val b = IrBuilder()
        b.startFunction("f", IrType.Void)
        val res = ExternalCalls().emitCall(b, 0xffcc, emptyList())
        assertNull(res)
        b.ret(null)
        b.endFunction()
        val ir = b.render()
        assertTrue(ir.contains("call void asm sideeffect \"jsr \$\$ffcc\", \"~{a},~{x},~{y},~{c},~{v},~{memory}\"()"), ir)
    }

    @Test fun `rom call with 1 input ties input to dummy output and clobbers other registers`() {
        val b = IrBuilder()
        b.startFunction("f", IrType.Void, listOf(IrValue("%c", IrType.I8)))
        ExternalCalls().emitCall(b, 0xffd2, listOf(IrValue("%c", IrType.I8) to "CPU.A"))
        b.ret(null)
        b.endFunction()
        val ir = b.render()
        assertTrue(ir.contains("call i8 asm sideeffect \"jsr \$\$ffd2\", \"=a,0,~{x},~{y},~{c},~{v},~{memory}\"(i8 %c)"), ir)
    }

    @Test fun `rom call pins arguments in their declared registers with tied clobbers`() {
        val b = IrBuilder()
        b.startFunction("f", IrType.Void)
        ExternalCalls().emitCall(b, 0xffba, listOf(
            IrValue("%a", IrType.I8) to "CPU.A",
            IrValue("%y", IrType.I8) to "CPU.Y",
            IrValue("%x", IrType.I8) to "CPU.X",
        ))
        b.ret(null)
        b.endFunction()
        val ir = b.render()
        assertTrue(ir.contains("jsr \$\$ffba"), ir)
        assertTrue(ir.contains("\"=a,=y,=x,0,1,2,~{c},~{v},~{memory}\"(i8 %a, i8 %y, i8 %x)"), ir)
        assertFalse(ir.contains("~{a}"), "input register A must be tied, not in clobber list:\n$ir")
    }

    @Test fun `rom call returning ubyte in A with X input extracts result and clobbers Y`() {
        val b = IrBuilder()
        b.startFunction("f", IrType.I8, listOf(IrValue("%lfn", IrType.I8)))
        val res = ExternalCalls().emitCall(
            b,
            0xffc6,
            listOf(IrValue("%lfn", IrType.I8) to "CPU.X"),
            TypeKind.UBYTE,
            "CPU.A",
        )
        b.ret(res)
        b.endFunction()
        val ir = b.render()
        assertTrue(ir.contains("call { i8, i8 } asm sideeffect \"jsr \$\$ffc6\", \"=a,=x,1,~{y},~{c},~{v},~{memory}\"(i8 %lfn)"), ir)
        assertTrue(ir.contains("extractvalue { i8, i8 } %v0, 0"), ir)
        assertEquals(IrType.I8, res?.type)
    }

    @Test fun `rom call returning bool reads carry atomically in same asm block`() {
        val b = IrBuilder()
        b.startFunction("f", IrType.I1, listOf(IrValue("%lfn", IrType.I8)))
        val res = ExternalCalls().emitCall(
            b,
            0xffc3,
            listOf(IrValue("%lfn", IrType.I8) to "CPU.A"),
            TypeKind.BOOL,
            "CPU.C",
        )
        b.ret(res)
        b.endFunction()
        val ir = b.render()
        assertTrue(ir.contains("call i8 asm sideeffect \"jsr \$\$ffc3\\0Aphp\\0Apla\\0Aand #1\", \"=a,0,~{x},~{y},~{c},~{v},~{memory}\"(i8 %lfn)"), ir)
        assertTrue(ir.contains("icmp ne i8 %v0, 0"), ir)
        assertEquals(IrType.I1, res?.type)
    }

    @Test fun `rom call with preInsn and out flag uses free register to capture P`() {
        val b = IrBuilder()
        b.startFunction("f", IrType.I8, listOf(IrValue("%lfn", IrType.I8)))
        val res = ExternalCalls().emitCallWithOuts(
            b,
            0xffc6,
            listOf(IrValue("%lfn", IrType.I8) to "CPU.X"),
            TypeKind.UBYTE,
            "CPU.A",
            outParams = listOf(ExternalCalls.OutParamSpec("CPU.C", TypeKind.BOOL)),
            preInsn = "sec",
        )
        b.ret(res.returnValue)
        b.endFunction()
        val ir = b.render()
        assertTrue(ir.contains("\"sec\\0Ajsr \$\$ffc6\\0Apha\\0Aphp\\0Apla\\0Atax\\0Apla\""), ir)
        assertTrue(ir.contains("\"=a,=x,1,~{y},~{c},~{v},~{memory}\"(i8 %lfn)"), ir)
        assertEquals(1, res.outValues.size)
        assertEquals(IrType.I1, res.outValues[0].type)
    }

    @Test fun `rom call capturing all 3 registers and a flag uses scratch stack slot`() {
        val b = IrBuilder()
        b.startFunction("f", IrType.I1, listOf(IrValue("%inA", IrType.I8)))
        val scratch = b.alloca(IrType.I8)
        val res = ExternalCalls().emitCallWithOuts(
            b,
            0xff00,
            listOf(IrValue("%inA", IrType.I8) to "CPU.A"),
            TypeKind.BOOL,
            "CPU.C",
            outParams = listOf(
                ExternalCalls.OutParamSpec("CPU.A", TypeKind.UBYTE),
                ExternalCalls.OutParamSpec("CPU.XY", TypeKind.UWORD),
            ),
            pScratchSlot = scratch,
        )
        b.ret(res.returnValue)
        b.endFunction()
        val ir = b.render()
        assertTrue(ir.contains("\"=a,=x,=y,0,r,~{c},~{v},~{memory}\"(i8 %inA, ptr %v0)"), ir)
        assertTrue(ir.contains("sta (\$4),y"), ir)
        assertEquals(2, res.outValues.size)
        assertEquals(IrType.I8, res.outValues[0].type)
        assertEquals(IrType.I16, res.outValues[1].type)
        assertEquals(IrType.I1, res.returnValue?.type)
    }
}
