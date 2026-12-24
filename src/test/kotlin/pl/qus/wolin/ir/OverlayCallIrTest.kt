package pl.qus.wolin.ir

import org.junit.jupiter.api.Test
import pl.qus.wolin.driver.CompilerPipeline
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class OverlayCallIrTest {

    private fun ir(src: String): String = CompilerPipeline().compileToIr(src.trimIndent(), "t.kt")

    @Test fun `resident caller targets wrapper and wrapper enters and leaves overlay`() {
        val out = ir("""
            @overlay(2)
            fun helper(v: ubyte): ubyte {
                return v + 1
            }
            fun main() {
                var x: ubyte = helper(3)
                while (true) {}
            }
        """)
        assertTrue(out.contains("define internal i8 @\"t.helper\$u8__ovl_body\""), out)
        assertTrue(out.contains("section \".ovl2\""), out)
        assertTrue(out.contains("call i8 @\"wolin.gui.overlay.procOvlEnter\$u8\"(i8 2)"), out)
        assertTrue(out.contains("call i8 @\"t.helper\$u8__ovl_body\""), out)
        assertTrue(out.contains("call void @\"wolin.gui.overlay.procOvlLeave\$u8\"(i8"), out)
        assertTrue(out.contains("call i8 @\"t.helper\$u8\"(i8 3)"), out)
        assertFalse(out.contains("call i8 @\"t.helper\$u8__ovl_body\"(i8 3)"), out)
    }

    @Test fun `same-overlay helper call targets body directly and other overlay uses wrapper`() {
        val out = ir("""
            @overlay(0)
            private fun inner(v: ubyte): ubyte { return v + 2 }

            @overlay(0)
            fun outer(v: ubyte): ubyte { return inner(v) }

            @overlay(1)
            fun other(v: ubyte): ubyte { return outer(v) }
        """)
        assertTrue(out.contains("call i8 @\"t.inner\$u8__ovl_body\""), out)
        val otherBody = out.substringAfter("define internal i8 @\"t.other\$u8__ovl_body\"")
        assertTrue(otherBody.contains("call i8 @\"t.outer\$u8\"(i8 %v)"), out)
        assertFalse(otherBody.contains("call i8 @\"t.outer\$u8__ovl_body\""), out)
    }

    @Test fun `wrapper preserves non-void return value across leave`() {
        val out = ir("""
            @overlay(3)
            fun answer(): ubyte { return 42 }
        """)
        val wrapperStart = out.indexOf("define i8 @\"t.answer\$\"(")
        assertTrue(wrapperStart >= 0, out)
        val wrapper = out.substring(wrapperStart)
        val bodyCall = wrapper.indexOf("call i8 @\"t.answer\$__ovl_body\"()")
        val leave = wrapper.indexOf("procOvlLeave")
        val ret = wrapper.indexOf("ret i8 %")
        assertTrue(bodyCall in 0 until leave, wrapper)
        assertTrue(leave in 0 until ret, wrapper)
    }

    @Test fun `function address uses the resident wrapper symbol`() {
        val out = ir("""
            @overlay(4)
            fun target(v: ubyte): ubyte { return v }

            fun main() {
                var p: uword = target
                while (true) {}
            }
        """)
        assertTrue(out.contains("ptrtoint i8* @\"t.target\$u8\" to i16"), out)
        assertFalse(out.contains("ptrtoint i8* @\"t.target\$u8__ovl_body\" to i16"), out)
    }

    @Test fun `section annotation without overlay syntax gets an overlay wrapper`() {
        val out = ir("""
            @section(".ovl5")
            fun f(): ubyte { return 1 }

            fun main() {
                var x: ubyte = f()
                while (true) {}
            }
        """)
        assertTrue(out.contains("section \".ovl5\""), out)
        assertTrue(out.contains("procOvlEnter\$u8\"(i8 5)"), out)
    }
}
