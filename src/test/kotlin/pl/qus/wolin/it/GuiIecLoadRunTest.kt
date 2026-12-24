package pl.qus.wolin.it

import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import pl.qus.wolin.driver.SdkLocator
import pl.qus.wolin.driver.compileToPrgFile
import pl.qus.wolin.driver.runCli
import pl.qus.wolin.test.ViceRunner
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.exists
import kotlin.io.path.readBytes
import kotlin.io.path.writeBytes
import kotlin.io.path.writeText
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Phase 4 integration test: boots a no-KERNAL (`$01 = $35`) `--os-gui-kernel`
 * linked against `tools/c64-iec-bridge/libc64_iec_bridge.a` (selectively adapted
 * from `c64-nokernal`) with VIC Bank 3 hires + `gui_server.wproc` running,
 * attaches a real `.d64` image on VICE true-drive 1541 device 8, and verifies:
 *   1. `guiIecAnyDevice()` detects device 8 without KERNAL ROM.
 *   2. `guiIecReadStatus(8, ...)` reads the 1541 channel 15 status string.
 *   3. `guiIecOpen`/`guiIecRead`/`guiIecClose` reads a SEQ file (`HELLO.TXT`) with EOI.
 *   4. `osLoadGuiProcessFromIec(8, "DISKAPP", ...)` streams a standalone
 *      `--os-gui-proc` `.wproc` off the `.d64` straight into REU Bank 6 and
 *      spawns it; the loaded app creates a GUI window and draws to VIC Bank 3.
 *   5. CPU port `$01` stays `$35` throughout (zero KERNAL ROM usage).
 */
class GuiIecLoadRunTest {

    private fun locateC1541(): Path? {
        val candidates = listOf(
            Path.of(System.getProperty("user.home"), ".local/bin/c1541"),
            Path.of("/usr/bin/c1541"),
            Path.of("/usr/local/bin/c1541"),
        )
        return candidates.firstOrNull { Files.isExecutable(it) }
    }

    private fun buildGuiServer(dir: Path, stdlib: Path): ByteArray {
        val srvSrc = dir.resolve("gui_server.kt")
        srvSrc.writeText(
            """
            package wolin.gui.server_app
            import wolin.gui.*

            fun main() {
                guiServerRun()
            }
            """.trimIndent(),
        )
        val srvPrg = dir.resolve("gui_server.prg")
        val rc = runCli(
            listOf(
                "--os-gui-proc",
                "-o", srvPrg.toString(),
                stdlib.resolve("c64/cia.kt").toString(),
                stdlib.resolve("c64/vic.kt").toString(),
                stdlib.resolve("c64/reu.kt").toString(),
                stdlib.resolve("wolin/os/syscalls.kt").toString(),
                stdlib.resolve("wolin/gui/vic_bank3.kt").toString(),
                stdlib.resolve("wolin/gui/syscalls.kt").toString(),
                stdlib.resolve("wolin/gui/client/overlay.kt").toString(),
                stdlib.resolve("wolin/gui/font_reu.kt").toString(),
                stdlib.resolve("wolin/gui/font_render.kt").toString(),
                stdlib.resolve("wolin/gui/surface.kt").toString(),
                stdlib.resolve("wolin/gui/draw2d.kt").toString(),
                stdlib.resolve("wolin/gui/compositor.kt").toString(),
                stdlib.resolve("wolin/gui/desktop.kt").toString(),
                stdlib.resolve("wolin/gui/menubar.kt").toString(),
                stdlib.resolve("wolin/gui/window_manager.kt").toString(),
                srvSrc.toString(),
            ),
        )
        assertEquals(0, rc, "failed to compile gui_server.wproc")
        val bytes = srvPrg.readBytes()
        return bytes.copyOfRange(2, bytes.size)
    }

    private fun packWprocPayload(payload: ByteArray, reuImage: ByteArray, bank: Int) {
        val flags = payload[3].toInt() and 0xff
        val loadEnd = (payload[6].toInt() and 0xff) or ((payload[7].toInt() and 0xff) shl 8)
        val resLen = loadEnd - 0x6000
        val extLen = if ((flags and 0x10) != 0) {
            (payload[14].toInt() and 0xff) or ((payload[15].toInt() and 0xff) shl 8)
        } else {
            0
        }
        payload.copyInto(reuImage, destinationOffset = (bank shl 16) + 0x6000, startIndex = 0, endIndex = resLen)
        if (extLen > 0) {
            payload.copyInto(reuImage, destinationOffset = (bank shl 16) + 0xC000, startIndex = resLen, endIndex = resLen + extLen)
        }
    }

    @Test fun `no-KERNAL IEC reads file and loads wproc from real D64 disk in VICE`() {
        val archive = Path.of("tools/c64-iec-bridge/libc64_iec_bridge.a").toAbsolutePath()
        val rustMap = Path.of("tools/c64-iec-bridge/c64-iec.map").toAbsolutePath()
        assumeTrue(archive.exists(), "tools/c64-iec-bridge/libc64_iec_bridge.a not built")
        val c1541 = locateC1541()
        assumeTrue(c1541 != null, "c1541 tool not installed")

        val dir = Files.createTempDirectory("wolinc-gui-iec-it")
        val stdlib = Path.of("stdlib")

        // 1. Build gui_server.wproc and pack into REU Bank 5 (Bank 6 left empty for disk load!).
        val srvPayload = buildGuiServer(dir, stdlib)
        val reuImage = ByteArray(1024 * 1024)
        Path.of("examples/gui_os/sysfont.bin").readBytes().copyInto(reuImage, destinationOffset = 0x8000)
        packWprocPayload(srvPayload, reuImage, 5)
        val reuFile = dir.resolve("gui_p4_reu.bin")
        reuFile.writeBytes(reuImage)

        // 2. Build a standalone --os-gui-proc app that will live ONLY on the .d64 disk!
        val appSrc = dir.resolve("diskapp.kt")
        appSrc.writeText(
            """
            package app.diskapp
            import wolin.gui.*
            import wolin.os.*

            var aout: ubyte[16]^0x0220

            fun main() {
                // Create window at col=6, row=4, wCols=12, hRows=6, WHITE on BLUE (0x16)
                guiSysBatchBuf[0] = 6
                guiSysBatchBuf[1] = 4
                guiSysBatchBuf[2] = 12
                guiSysBatchBuf[3] = 6
                guiSysBatchBuf[4] = 0x16
                guiSysBatchBuf[5] = 0x03
                guiSysBatchBuf[6] = 4
                guiSysBatchBuf[7] = 0x44 // 'D'
                guiSysBatchBuf[8] = 0x69 // 'i'
                guiSysBatchBuf[9] = 0x73 // 's'
                guiSysBatchBuf[10] = 0x6b // 'k'
                val wid: ubyte = sysGuiCreateWindow(0, GuiWinFlag.CHROME)

                var p: uword = 0
                guiSysBatchBuf[p] = GuiDrawOp.CLEAR; p++
                guiSysBatchBuf[p] = 0x16; p++
                sysGuiDraw(wid, p)

                aout[0] = wid
                aout[1] = 0x5a
                sysSend(5, uword(0, wid))
                while (true) {
                    var ev: GuiEvent
                    guiWaitEvent(ev, 0)
                }
            }
            """.trimIndent(),
        )
        val appPrg = dir.resolve("diskapp.prg")
        val appRc = runCli(
            listOf(
                "--os-gui-proc",
                "-o", appPrg.toString(),
                stdlib.resolve("wolin/os/syscalls.kt").toString(),
                stdlib.resolve("wolin/gui/syscalls.kt").toString(),
                appSrc.toString(),
            ),
        )
        assertEquals(0, appRc, "failed to compile diskapp.wproc")

        // 3. Create real .d64 disk image containing HELLO.TXT (SEQ) and DISKAPP (PRG).
        val helloHost = dir.resolve("hello.txt")
        helloHost.writeBytes("WOLIN-IEC!".toByteArray(Charsets.US_ASCII))
        val d64File = dir.resolve("gui_p4.d64")
        val c1541Proc = ProcessBuilder(
            c1541!!.toString(),
            "-format", "wolin,01", "d64", d64File.toString(),
            "-attach", d64File.toString(),
            "-write", helloHost.toString(), "hello.txt,s",
            "-write", appPrg.toString(), "diskapp,p",
        ).redirectErrorStream(true).start()
        val c1541Out = c1541Proc.inputStream.readBytes().toString(Charsets.UTF_8)
        assertEquals(0, c1541Proc.waitFor(), "c1541 failed:\n$c1541Out")

        // 4. Compile no-KERNAL --os-gui-kernel with c64-iec-bridge archive.
        val kernelSrc = dir.resolve("kernel.kt")
        kernelSrc.writeText(
            """
            package demo.gui_iec
            import wolin.gui.*
            import wolin.os.*

            var kout: ubyte[32]^0x0200
            var cpuPort: ubyte^0x0001

            // PETSCII uppercase strings for 1541 DOS
            private var fnameSeq: ubyte[13] = [
                0x48, 0x45, 0x4c, 0x4c, 0x4f, 0x2e, 0x54, 0x58, 0x54, 0x2c, 0x53, 0x2c, 0x52
            ] // "HELLO.TXT,S,R"
            private var fnameApp: ubyte[7] = [
                0x44, 0x49, 0x53, 0x4b, 0x41, 0x50, 0x50
            ] // "DISKAPP"

            @section(".bss") private var statusBuf: ubyte[32]
            @section(".bss") private var fileBuf: ubyte[16]

            fun loaderTask(arg: uword) {
                guiIecInit()
                // (a) Probe bus presence
                kout[0] = if (guiIecAnyDevice()) 1 else 0

                // (b) Read 1541 channel 15 status (e.g. "73,CBM DOS..." or "00, OK,00,00")
                val stLen: uword = guiIecReadStatus(8, addrOf(statusBuf), 32)
                kout[1] = stLen.lo
                kout[2] = statusBuf[0]
                kout[3] = statusBuf[1]

                // (c) Open & read HELLO.TXT (SEQ) on channel 2
                val openErr: ubyte = guiIecOpen(8, 2, addrOf(fnameSeq), 13)
                kout[4] = openErr
                val fLen: uword = guiIecRead(8, 2, addrOf(fileBuf), 16)
                val fEof: bool = guiIecLastEof()
                guiIecClose(8, 2)
                kout[5] = fLen.lo
                kout[6] = if (fEof) 1 else 0
                // Copy first 10 bytes of HELLO.TXT into kout[16..25]
                var i: ubyte = 0
                while (i < 10) {
                    kout[16 + i] = fileBuf[i]
                    i++
                }

                // (d) Load & spawn DISKAPP (.wproc) straight off .d64 into REU Bank 6!
                val tid: ubyte = osLoadGuiProcessFromIec(8, addrOf(fnameApp), 7, 2)
                kout[7] = tid
                kout[8] = guiIecLastError
                kout[9] = osLoadLastError

                // (e) Wait for DISKAPP to create its window & draw to VIC Bank 3
                var msg: uword = 0
                if (tid != TASK_NONE && sysRecv(5, msg)) {
                    osSleep(2)
                    kout[10] = msg.lo
                    kout[11] = guiScreen[guiCellOffset(6, 6)] // WHITE on BLUE == 0x16 (row 4+2=6)
                    kout[12] = cpuPort                        // must still be $35!
                    kout[15] = 0xaa
                }
                while (true) {
                    osSleep(10)
                }
            }

            fun main() {
                guiInitVideo()
                guiCursorInit()
                if (osInit(useKernalIrq = false)) {
                    guiEventsInit()
                    val srvBank: ubyte = osAllocProcBank() // Bank 5
                    if (srvBank == 5) {
                        osLoadProcessFromReu(srvBank, 5)
                    }
                    osSpawn(loaderTask, 0, 3)
                    osStart()
                }
                while (true) {}
            }
            """.trimIndent(),
        )

        val kernelPrg = dir.resolve("gui_p4_kernel.prg").toAbsolutePath()
        val sdk = SdkLocator.locate(
            explicit = null,
            env = System.getenv(),
            globRoots = listOf(Path.of(System.getProperty("user.home"), ".local/share/rust-mos")),
        )
        val workDir = Files.createTempDirectory("wolinc-gui-p4-ir")
        try {
            val inputs = listOf(
                stdlib.resolve("c64/cia.kt"),
                stdlib.resolve("c64/vic.kt"),
                stdlib.resolve("c64/sid.kt"),
                stdlib.resolve("c64/reu.kt"),
                stdlib.resolve("c64/ultimate.kt"),
                stdlib.resolve("wolin/os/kernel.kt"),
                stdlib.resolve("wolin/os/sync.kt"),
                stdlib.resolve("wolin/os/mailbox.kt"),
                stdlib.resolve("wolin/os/loader.kt"),
                stdlib.resolve("wolin/os/syscall_impl.kt"),
                stdlib.resolve("wolin/os/syscalls.kt"),
                stdlib.resolve("wolin/gui/vic_bank3.kt"),
                stdlib.resolve("wolin/gui/cursor_sprites.kt"),
                stdlib.resolve("wolin/gui/syscalls.kt"),
                stdlib.resolve("wolin/gui/events.kt"),
                stdlib.resolve("wolin/gui/input_driver.kt"),
                stdlib.resolve("wolin/gui/syscall_impl.kt"),
                stdlib.resolve("wolin/gui/iec_io.kt"),
                kernelSrc,
            )
            val linked = compileToPrgFile(
                inputs = inputs,
                output = kernelPrg,
                sdk = sdk,
                workDir = workDir,
                rustArchives = listOf(archive),
                rustMap = rustMap,
                osGuiKernel = true,
            ) ?: error("wolinc failed to compile Phase 4 IEC microkernel")
            assertTrue(linked.isNotEmpty())

            val mem = ViceRunner().run(
                kernelPrg,
                0x0200,
                0x022F,
                15_000L,
                listOf(
                    "-autostartprgmode", "1",
                    "-drive8type", "1541",
                    "-drive8truedrive",
                    "-8", d64File.toString(),
                    "-reu", "-reusize", "1024", "-reuimage", reuFile.toString(),
                ),
            )
            val dump = mem.map { it.toInt() and 0xff }
            assertEquals(1, dump[0], "guiIecAnyDevice() should detect 1541 on bus; dump=$dump")
            assertTrue(dump[1] >= 10, "channel 15 status should have >= 10 bytes; dump=$dump")
            assertEquals(0, dump[4], "guiIecOpen(HELLO.TXT) should return OK; dump=$dump")
            assertEquals(10, dump[5], "HELLO.TXT length should be 10; dump=$dump")
            assertEquals(1, dump[6], "HELLO.TXT read should hit EOI; dump=$dump")
            val text = dump.subList(16, 26).map { it.toChar() }.joinToString("")
            assertEquals("WOLIN-IEC!", text, "HELLO.TXT contents mismatch; dump=$dump")
            assertTrue(dump[7] != 0xff && dump[7] > 0, "osLoadGuiProcessFromIec should spawn a valid tid; dump=$dump")
            assertEquals(0, dump[8], "guiIecLastError should be 0; dump=$dump")
            assertEquals(0, dump[9], "osLoadLastError should be 0; dump=$dump")
            assertEquals(0xaa, dump[15], "kernel completion sentinel missing; dump=$dump")
            assertEquals(0, dump[10], "DISKAPP window id should be 0; dump=$dump")
            assertEquals(0x16, dump[11], "live VIC Bank 3 screen cell (6,6) should be 0x16 (WHITE on BLUE); dump=$dump")
            assertEquals(0x35, dump[12], "CPU port $01 must remain $35 (no KERNAL ROM); dump=$dump")
            assertEquals(0x5a, dump[32 + 1], "DISKAPP sentinel $5A missing; dump=$dump")
        } finally {
            workDir.toFile().deleteRecursively()
        }
    }

    /** Build a binary BASIC V2 directory stream (as returned by 1541/SD2IEC/Meatloaf `"$"`). */
    private fun buildBasicDirStream(lines: List<Pair<Int, ByteArray>>): ByteArray {
        val out = mutableListOf<Byte>()
        // 2-byte load address ($0401)
        out += 0x01.toByte()
        out += 0x04.toByte()
        var addr = 0x0401
        for ((blocks, content) in lines) {
            val nextAddr = addr + 4 + content.size + 1
            out += (nextAddr and 0xff).toByte()
            out += ((nextAddr shr 8) and 0xff).toByte()
            out += (blocks and 0xff).toByte()
            out += ((blocks shr 8) and 0xff).toByte()
            for (b in content) out += b
            out += 0x00.toByte()
            addr = nextAddr
        }
        // End-of-program link ($00 $00)
        out += 0x00.toByte()
        out += 0x00.toByte()
        return out.toByteArray()
    }

    /** Encode an ASCII string into shifted PETSCII matching Meatloaf / Wolin conventions. */
    private fun toShiftedPetscii(s: String): ByteArray = ByteArray(s.length) { i ->
        val c = s[i].code
        when {
            c in 0x41..0x5a -> (c + 0x80).toByte() // 'A'..'Z' -> $C1..$DA
            c in 0x61..0x7a -> (c - 0x20).toByte() // 'a'..'z' -> $41..$5A
            else -> c.toByte()
        }
    }

    @Test fun `Meatloaf directory parser skips NFO lines and parses long quote-delimited filenames across chunks in VICE`() {
        val dir = Files.createTempDirectory("wolinc-meatloaf-parser-it")
        val stdlib = Path.of("stdlib")

        val longName = "My Super Long Game Archive.d64" // 30 chars (> 16-char CBM DOS limit!)
        val dirStream = buildBasicDirStream(
            listOf(
                // Header line (RVS ON + disk/volume label)
                0 to (byteArrayOf(0x12) + toShiftedPetscii("\"Meatloaf SD     \" ml 2a")),
                // Two Meatloaf NFO info lines (uppercase and lowercase PETSCII) -> MUST BE SKIPPED!
                0 to toShiftedPetscii("   \"MEATLOAF.CC/C64/GAMES\"  NFO"),
                0 to toShiftedPetscii("   \"url: http://meatloaf.cc\" nfo"),
                // 30-char mixed-case filename of type D64 -> DIR/container kind
                664 to toShiftedPetscii(" \"$longName\" D64"),
                // Subdirectory entry
                0 to toShiftedPetscii("   \"SubFolder\"         DIR"),
                // PRG entry with block size 42
                42 to toShiftedPetscii("  \"WolinApp\"          PRG"),
                // SEQ entry with splat and lock marker
                3 to toShiftedPetscii("   \"notes.txt\"        *SEQ<"),
                // Footer line (BLOCKS FREE)
                512 to toShiftedPetscii("BLOCKS FREE."),
            ),
        )
        val streamLiteral = dirStream.joinToString(", ") { "0x%02x".format(it.toInt() and 0xff) }

        val src = dir.resolve("parser_test.kt")
        src.writeText(
            """
            package test.meatloaf_parser
            import wolin.gui.*

            var out: ubyte[64]^0x0400

            private const val STREAM_LEN: uword = ${dirStream.size}
            private val streamData: ubyte[uword, ${dirStream.size}] = [$streamLiteral]
            @section(".bss") private var chunk: ubyte[17]
            @section(".bss") private var asciiTmp: ubyte[48]

            fun main() {
                iecDirParserReset()
                // Feed in odd 17-byte chunks to stress state transitions across chunk boundaries.
                var off: uword = 0
                while (off < STREAM_LEN) {
                    var n: ubyte = 0
                    while (n < 17 && off < STREAM_LEN) {
                        chunk[n] = streamData[off]
                        n++
                        off++
                    }
                    if (!iecDirParserFeed(chunk, n)) break
                }

                out[0] = iecDirCount                     // expect 4 (2 NFO lines skipped!)
                out[1] = iecDirTotalSeen.lo              // expect 4
                out[2] = if (iecDirHasFreeBlocks) 1 else 0 // expect 1
                out[3] = iecDirFreeBlocks.lo             // 512 -> lo = 0
                out[4] = iecDirFreeBlocks.hi             // 512 -> hi = 2
                out[5] = iecDirHeaderLen                 // "Meatloaf SD" -> 11
                out[6] = iecEntryNameLen(0)              // 30 chars (> 16!)
                out[7] = iecEntryKind(0)                 // IecEntryKind.DIR (2) for D64
                out[8] = iecEntryKind(1)                 // IecEntryKind.DIR (2) for DIR
                out[9] = iecEntryKind(2)                 // IecEntryKind.PRG (3) for PRG
                out[10] = iecEntryBlocks(2).lo           // 42
                out[11] = iecEntryKind(3)                // IecEntryKind.FILE (4) for SEQ
                out[12] = iecEntryBlocks(3).lo           // 3
                // Convert entry 0 (30-char long filename) to ASCII into out[16..45]
                val dispLen: ubyte = iecEntryNameToAscii(0, asciiTmp, 47)
                out[13] = dispLen                        // expect 30
                var k: ubyte = 0
                while (k < dispLen && k < 32) {
                    out[16 + k] = asciiTmp[k]
                    k++
                }
                // Check ASCII -> PETSCII encoding on 'h' -> 0x48 and 'D' -> 0xC4
                out[14] = iecAsciiCharToPetscii(a'h')    // expect 0x48
                out[15] = iecAsciiCharToPetscii(a'D')    // expect 0xC4
                out[63] = 0x55
                while (true) {}
            }
            """.trimIndent(),
        )

        val prg = dir.resolve("parser_test.prg")
        val rc = runCli(
            listOf(
                "-o", prg.toString(),
                stdlib.resolve("c64/reu.kt").toString(),
                stdlib.resolve("wolin/os/syscalls.kt").toString(),
                stdlib.resolve("wolin/gui/syscalls.kt").toString(),
                stdlib.resolve("wolin/gui/client/reu_buf.kt").toString(),
                stdlib.resolve("wolin/gui/client/fmt.kt").toString(),
                stdlib.resolve("wolin/gui/client/iec_client.kt").toString(),
                stdlib.resolve("wolin/gui/client/iec_dir.kt").toString(),
                src.toString(),
            ),
        )
        assertEquals(0, rc, "failed to compile Meatloaf parser test")

        val mem = ViceRunner().run(prg, 0x0400, 0x043F, 4_000L, listOf("-autostartprgmode", "1", "-reu", "-reusize", "512"))
        val dump = mem.map { it.toInt() and 0xff }
        assertEquals(0x55, dump[63], "parser sentinel missing; dump=$dump")
        assertEquals(4, dump[0], "should have 4 entries after skipping 2 NFO lines; dump=$dump")
        assertEquals(4, dump[1], "totalSeen should be 4; dump=$dump")
        assertEquals(1, dump[2], "should detect BLOCKS FREE footer; dump=$dump")
        assertEquals(512, dump[3] or (dump[4] shl 8), "freeBlocks should be 512; dump=$dump")
        assertEquals(11, dump[5], "header 'Meatloaf SD' length == 11; dump=$dump")
        assertEquals(30, dump[6], "long Meatloaf filename length == 30 (> 16); dump=$dump")
        assertEquals(2, dump[7], "D64 entry classified as DIR (2); dump=$dump")
        assertEquals(2, dump[8], "DIR entry classified as DIR (2); dump=$dump")
        assertEquals(3, dump[9], "PRG entry classified as PRG (3); dump=$dump")
        assertEquals(42, dump[10], "PRG entry blocks == 42; dump=$dump")
        assertEquals(4, dump[11], "SEQ entry classified as FILE (4); dump=$dump")
        assertEquals(3, dump[12], "SEQ entry blocks == 3; dump=$dump")
        assertEquals(30, dump[13], "converted ASCII display length == 30; dump=$dump")
        val parsedName = dump.subList(16, 46).map { it.toChar() }.joinToString("")
        assertEquals(longName, parsedName, "long mixed-case filename mismatch; dump=$dump")
        assertEquals(0x48, dump[14], "ASCII 'h' -> PETSCII 0x48")
        assertEquals(0xc4, dump[15], "ASCII 'D' -> PETSCII 0xC4")
    }

    @Test fun `user-space wproc browses real D64 directory via sysGuiIec, sends CD command, and launches PRG off disk in VICE`() {
        val archive = Path.of("tools/c64-iec-bridge/libc64_iec_bridge.a").toAbsolutePath()
        val rustMap = Path.of("tools/c64-iec-bridge/c64-iec.map").toAbsolutePath()
        assumeTrue(archive.exists(), "tools/c64-iec-bridge/libc64_iec_bridge.a not built")
        val c1541 = locateC1541()
        assumeTrue(c1541 != null, "c1541 tool not installed")

        val dir = Files.createTempDirectory("wolinc-gui-iec-browser-it")
        val stdlib = Path.of("stdlib")

        // 1. Build gui_server.wproc (Bank 5).
        val srvPayload = buildGuiServer(dir, stdlib)

        // 2. Build a standalone target app (`DISKAPP`) placed ONLY on the .d64 disk.
        val diskAppSrc = dir.resolve("diskapp.kt")
        diskAppSrc.writeText(
            """
            package app.diskapp
            import wolin.gui.*
            import wolin.os.*

            var win = GuiWindow()

            fun main() {
                win.open(col = 8, row = 4, wCols = 12, hRows = 6, title = a"FromDisk", fgBg = 0x05, chrome = 0x01)
                win.draw {
                    clear(0x05) // BLACK on GREEN
                }
                sysSend(6, 0x77)
                while (true) {
                    var ev: GuiEvent
                    guiWaitEvent(ev, 0)
                }
            }
            """.trimIndent(),
        )
        val diskAppPrg = dir.resolve("diskapp.prg")
        val diskAppRc = runCli(
            listOf(
                "--os-gui-proc",
                "-o", diskAppPrg.toString(),
                stdlib.resolve("wolin/os/syscalls.kt").toString(),
                stdlib.resolve("wolin/gui/syscalls.kt").toString(),
                stdlib.resolve("wolin/gui/client/batch.kt").toString(),
                diskAppSrc.toString(),
            ),
        )
        assertEquals(0, diskAppRc, "failed to compile diskapp.wproc")

        // 3. Build a user-space browser `.wproc` (Bank 6) using `iec_dir.kt` + `sysGuiIec` ($0960).
        val browserSrc = dir.resolve("browser_client.kt")
        browserSrc.writeText(
            """
            package app.browser_client
            import wolin.gui.*
            import wolin.os.*

            var bout: ubyte[32]^0x0210
            @section(".bss") private var tmpName: ubyte[48]
            private var cdArg: ubyte[4] = [a't', a'e', a's', a't']

            fun main() {
                // (a) Probe IEC bus via sysGuiIec
                bout[0] = if (guiIecOpProbe()) 1 else 0

                // (b) Load real D64 "$" directory via sysGuiIec
                val dirErr: ubyte = iecDirLoad(8)
                bout[1] = dirErr
                bout[2] = iecDirCount
                bout[3] = if (iecDirHasFreeBlocks) 1 else 0
                bout[4] = iecDirFreeBlocks.lo
                bout[5] = iecDirFreeBlocks.hi

                // (c) Inspect parsed entries: find HELLO.TXT (SEQ -> FILE) and DISKAPP (PRG)
                var diskAppIdx: ubyte = 0xff
                var foundSeq: ubyte = 0
                var i: ubyte = 0
                while (i < iecDirCount) {
                    val nLen: ubyte = iecEntryNameToAscii(i, tmpName, 47)
                    val kind: ubyte = iecEntryKind(i)
                    if (kind == IecEntryKind.FILE && nLen == 9 && tmpName[0] == a'H') {
                        foundSeq = 1
                    }
                    if (kind == IecEntryKind.PRG && nLen == 7 && tmpName[0] == a'D') {
                        diskAppIdx = i
                    }
                    i++
                }
                bout[6] = foundSeq
                bout[7] = diskAppIdx

                // (d) Send channel 15 command via iecCdAsciiPath and verify channel 15 status readback
                val cdErr: ubyte = iecCdAsciiPath(8, cdArg, 4)
                bout[8] = cdErr
                bout[9] = iecDirStatusLen

                // (e) Launch DISKAPP straight off the .d64 via sysGuiIec EXEC!
                if (diskAppIdx != 0xff) {
                    val res: uword = iecExecEntry(8, diskAppIdx, 2)
                    bout[10] = res.lo // spawned tid
                    bout[11] = res.hi // error nibble
                } else {
                    bout[10] = 0xff
                }
                sysSend(5, 1)
                while (true) {
                    var ev: GuiEvent
                    guiWaitEvent(ev, 0)
                }
            }
            """.trimIndent(),
        )
        val browserPrg = dir.resolve("browser_client.prg")
        val browserRc = runCli(
            listOf(
                "--os-gui-proc",
                "-o", browserPrg.toString(),
                stdlib.resolve("c64/reu.kt").toString(),
                stdlib.resolve("wolin/os/syscalls.kt").toString(),
                stdlib.resolve("wolin/gui/syscalls.kt").toString(),
                stdlib.resolve("wolin/gui/client/reu_buf.kt").toString(),
                stdlib.resolve("wolin/gui/client/fmt.kt").toString(),
                stdlib.resolve("wolin/gui/client/iec_client.kt").toString(),
                stdlib.resolve("wolin/gui/client/iec_dir.kt").toString(),
                browserSrc.toString(),
            ),
        )
        assertEquals(0, browserRc, "failed to compile browser_client.wproc")

        // 4. Create real .d64 disk image with HELLO.TXT (SEQ) and DISKAPP (PRG).
        val helloHost = dir.resolve("hello.txt")
        helloHost.writeBytes("HELLO-D64!".toByteArray(Charsets.US_ASCII))
        val d64File = dir.resolve("browser.d64")
        val c1541Proc = ProcessBuilder(
            c1541!!.toString(),
            "-format", "wolin,01", "d64", d64File.toString(),
            "-attach", d64File.toString(),
            "-write", helloHost.toString(), "hello.txt,s",
            "-write", diskAppPrg.toString(), "diskapp,p",
        ).redirectErrorStream(true).start()
        val c1541Out = c1541Proc.inputStream.readBytes().toString(Charsets.UTF_8)
        assertEquals(0, c1541Proc.waitFor(), "c1541 failed:\n$c1541Out")

        // 5. Pack REU image: Bank 0 = sysfont, Bank 5 = gui_server, Bank 6 = browser_client.
        val reuImage = ByteArray(1024 * 1024)
        Path.of("examples/gui_os/sysfont.bin").readBytes().copyInto(reuImage, destinationOffset = 0x8000)
        packWprocPayload(srvPayload, reuImage, 5)
        val browserRaw = browserPrg.readBytes()
        browserRaw.copyOfRange(2, browserRaw.size).copyInto(reuImage, destinationOffset = (6 shl 16) + 0x6000)
        val reuFile = dir.resolve("browser_reu.bin")
        reuFile.writeBytes(reuImage)

        // 6. Compile kernel with c64-iec-bridge and run in VICE true-drive 1541 mode!
        val kernelSrc = dir.resolve("kernel.kt")
        kernelSrc.writeText(
            """
            package demo.gui_iec_browser
            import wolin.gui.*
            import wolin.os.*

            var kout: ubyte[16]^0x0200

            fun monitorTask(arg: uword) {
                guiIecInit()
                // Spawn browser_client from REU Bank 6
                osLoadProcessFromReu(6, 2)
                var m: uword = 0
                if (sysRecv(5, m)) {
                    kout[0] = 1
                }
                if (sysRecv(6, m)) {
                    osSleep(3)
                    kout[1] = m.lo                               // expect 0x77 from DISKAPP
                    kout[2] = guiScreen[guiCellOffset(8, 6)]     // BLACK on GREEN == 0x05 (row 4+2=6)
                    kout[15] = 0xcc
                }
                while (true) {
                    osSleep(10)
                }
            }

            fun main() {
                guiInitVideo()
                if (osInit(useKernalIrq = false)) {
                    guiEventsInit()
                    val srvBank: ubyte = osAllocProcBank() // Bank 5
                    if (srvBank == 5) osLoadProcessFromReu(srvBank, 5)
                    val brBank: ubyte = osAllocProcBank()  // Reserve Bank 6 so IEC load picks Bank 7!
                    osSpawn(monitorTask, 0, 3)
                    osStart()
                }
                while (true) {}
            }
            """.trimIndent(),
        )

        val kernelPrg = dir.resolve("browser_kernel.prg").toAbsolutePath()
        val sdk = SdkLocator.locate(
            explicit = null,
            env = System.getenv(),
            globRoots = listOf(Path.of(System.getProperty("user.home"), ".local/share/rust-mos")),
        )
        val workDir = Files.createTempDirectory("wolinc-gui-iec-browser-ir")
        try {
            val inputs = listOf(
                stdlib.resolve("c64/cia.kt"),
                stdlib.resolve("c64/vic.kt"),
                stdlib.resolve("c64/sid.kt"),
                stdlib.resolve("c64/reu.kt"),
                stdlib.resolve("c64/ultimate.kt"),
                stdlib.resolve("wolin/os/kernel.kt"),
                stdlib.resolve("wolin/os/sync.kt"),
                stdlib.resolve("wolin/os/mailbox.kt"),
                stdlib.resolve("wolin/os/loader.kt"),
                stdlib.resolve("wolin/os/syscall_impl.kt"),
                stdlib.resolve("wolin/os/syscalls.kt"),
                stdlib.resolve("wolin/gui/vic_bank3.kt"),
                stdlib.resolve("wolin/gui/cursor_sprites.kt"),
                stdlib.resolve("wolin/gui/syscalls.kt"),
                stdlib.resolve("wolin/gui/events.kt"),
                stdlib.resolve("wolin/gui/input_driver.kt"),
                stdlib.resolve("wolin/gui/syscall_impl.kt"),
                stdlib.resolve("wolin/gui/iec_io.kt"),
                kernelSrc,
            )
            val linked = compileToPrgFile(
                inputs = inputs,
                output = kernelPrg,
                sdk = sdk,
                workDir = workDir,
                rustArchives = listOf(archive),
                rustMap = rustMap,
                osGuiKernel = true,
            ) ?: error("wolinc failed to compile IEC browser test kernel")
            assertTrue(linked.isNotEmpty())

            val mem = ViceRunner().run(
                kernelPrg,
                0x0200,
                0x022F,
                20_000L,
                listOf(
                    "-autostartprgmode", "1",
                    "-drive8type", "1541",
                    "-drive8truedrive",
                    "-8", d64File.toString(),
                    "-reu", "-reusize", "1024", "-reuimage", reuFile.toString(),
                ),
            )
            val dump = mem.map { it.toInt() and 0xff }
            // kout ($0200..$020F)
            assertEquals(1, dump[0], "browser_client completed; dump=$dump")
            assertEquals(0x77, dump[1], "DISKAPP launched from D64 signaled 0x77; dump=$dump")
            assertEquals(0x05, dump[2], "DISKAPP window rendered BLACK on GREEN (0x05) at (8,6); dump=$dump")
            assertEquals(0xcc, dump[15], "kernel completion sentinel missing; dump=$dump")
            // bout ($0210..$021F)
            val b = dump.subList(16, 32)
            assertEquals(1, b[0], "guiIecOpProbe() detected 1541; b=$b")
            assertEquals(0, b[1], "iecDirLoad(8) returned OK; b=$b")
            assertEquals(2, b[2], "D64 directory has 2 files (HELLO.TXT + DISKAPP); b=$b")
            assertEquals(1, b[3], "BLOCKS FREE footer parsed; b=$b")
            assertTrue((b[4] or (b[5] shl 8)) > 600, "freeBlocks on D64 > 600; b=$b")
            assertEquals(1, b[6], "HELLO.TXT parsed as SEQ/FILE; b=$b")
            assertTrue(b[7] != 0xff, "DISKAPP parsed as PRG; b=$b")
            assertEquals(0, b[8], "iecCdAsciiPath channel 15 write returned OK; b=$b")
            assertTrue(b[9] >= 10, "channel 15 status readback returned >= 10 bytes; b=$b")
            assertTrue(b[10] != 0xff && b[10] > 0, "iecExecEntry spawned valid tid for DISKAPP; b=$b")
            assertEquals(0, b[11], "iecExecEntry had zero errors; b=$b")
        } finally {
            workDir.toFile().deleteRecursively()
        }
    }

    @Test fun `BOOT and KERNEL cold-boot Wolin GUI OS from Drive 9 when Drive 8 is absent`() {
        val meatloafD64 = Path.of("examples/gui_os/meatloaf.d64").toAbsolutePath()
        assumeTrue(meatloafD64.exists(), "examples/gui_os/meatloaf.d64 not built (run examples/gui_os/build.sh)")

        val dir = Files.createTempDirectory("wolinc-gui-boot-dev9-it")
        // Tiny stub that executes KERNAL LOAD"BOOT",9 -> JMP $080D from $C000 (just like BASIC LOAD"BOOT",9 + RUN),
        // leaving KERNAL $00BA == 9 while Drive 8 is completely absent.
        val stubSrc = dir.resolve("load_boot_dev9.kt")
        stubSrc.writeText(
            """
            package test.boot_dev9

            private var loaderCode: ubyte[30] = [
                0xa9, 0x01,             // lda #0x01 (LFN 1)
                0xa2, 0x09,             // ldx #0x09 (device 9 -> sets KERNAL 0x00BA = 9)
                0xa0, 0x00,             // ldy #0x00 (SA 0)
                0x20, 0xba, 0xff,       // jsr SETLFS
                0xa9, 0x04,             // lda #0x04 (len 4)
                0xa2, 0x20,             // ldx #<0xc020
                0xa0, 0xc0,             // ldy #>0xc020
                0x20, 0xbd, 0xff,       // jsr SETNAM
                0xa9, 0x00,             // lda #0x00 (LOAD)
                0xa2, 0x01,             // ldx #<0x0801
                0xa0, 0x08,             // ldy #>0x0801
                0x20, 0xd5, 0xff,       // jsr LOAD
                0x4c, 0x0d, 0x08        // jmp 0x080d (boot.prg _start)
            ]
            private var bootName: ubyte[4] = [0x42, 0x4f, 0x4f, 0x54] // "BOOT"
            private var codeDst: ubyte[30]^0xc000
            private var nameDst: ubyte[4]^0xc020

            fun main() {
                var i: ubyte = 0
                while (i < 30) {
                    codeDst[i] = loaderCode[i]
                    i++
                }
                i = 0
                while (i < 4) {
                    nameDst[i] = bootName[i]
                    i++
                }
                asm("jmp ${'$'}c000")
                while (true) {}
            }
            """.trimIndent(),
        )
        val stubPrg = dir.resolve("load_boot_dev9.prg")
        val rc = runCli(listOf("-o", stubPrg.toString(), stubSrc.toString()))
        assertEquals(0, rc, "failed to compile Drive 9 boot loader stub")

        val extraArgs = listOf(
            "-autostartprgmode", "1",
            "-drive8type", "0",
            "-drive9type", "1541",
            "-drive9truedrive",
            "-9", meatloafD64.toString(),
            "-reu", "-reusize", "1024",
        )
        val runner = ViceRunner()
        val emu = runner.start(stubPrg, extraArgs)
        try {
            // Wait for monitor, then poll until Wolin GUI OS finishes loading from Drive 9 and opens Volumes window.
            val deadline = System.currentTimeMillis() + 35_000L
            var bootDev = 0
            var menuBarColor = 0
            var volumesClientColor = 0
            var desktopColor = 0
            Thread.sleep(2_000L)
            while (System.currentTimeMillis() < deadline) {
                try {
                    pl.qus.wolin.test.ViceMonitor("127.0.0.1", emu.port).use { mon ->
                        val devResp = mon.memGet(0x02d8, 0x02d8)
                        val scrResp = mon.memGet(0xc000, 0xc0ff)
                        bootDev = devResp[devResp.size - 1].toInt() and 0xff
                        // VIC Bank 3 screen matrix ($C000): (0,0)=menubar, (0,2)=desktop, (6,5)=Volumes client (col=5,row=3+2)
                        val scrBase = scrResp.size - 256
                        menuBarColor = scrResp[scrBase + 0].toInt() and 0xff
                        desktopColor = scrResp[scrBase + 80].toInt() and 0xff
                        volumesClientColor = scrResp[scrBase + 206].toInt() and 0xff // row 5 * 40 + col 6 = 206
                        mon.exit()
                    }
                    if (bootDev == 9 && menuBarColor == 0x01 && desktopColor == 0x0e && volumesClientColor == 0x01) {
                        break
                    }
                } catch (_: Exception) {
                    // Monitor may not be ready yet on initial poll.
                }
                Thread.sleep(500L)
            }
            assertEquals(9, bootDev, "guiBootDevice (\$02D8) should record Drive 9")
            assertEquals(0x01, menuBarColor, "16px Top Menu Bar should be BLACK on WHITE (0x01)")
            assertEquals(0x0e, desktopColor, "Desktop should be BLACK on LIGHT_BLUE (0x0E)")
            assertEquals(0x01, volumesClientColor, "Volumes browser window should open on Drive 9 cold boot (0x01)")
        } finally {
            emu.cleanupNow()
        }
    }

    @Test fun `Meatloaf native UTF-8 mode preserves Polish UTF-8 and case-sensitive filenames verbatim in VICE`() {
        val dir = Files.createTempDirectory("wolinc-meatloaf-utf8-it")
        val stdlib = Path.of("stdlib")

        val polishName = "Zażółć Gęślą.txt" // UTF-8 with multi-byte Polish letters (22 bytes)
        val polishBytes = polishName.toByteArray(Charsets.UTF_8)
        val dirStream = buildBasicDirStream(
            listOf(
                0 to (byteArrayOf(0x12) + "\"Wolin Żółw     \" ml 2a".toByteArray(Charsets.UTF_8)),
                0 to "   \"https://amaimon.meatloaf.cc/\" NFO".toByteArray(Charsets.UTF_8),
                12 to ("  \"$polishName\" TXT").toByteArray(Charsets.UTF_8),
                26 to "  \"SYSFONT\" PRG".toByteArray(Charsets.UTF_8),
                100 to "BLOCKS FREE.".toByteArray(Charsets.UTF_8),
            ),
        )
        val streamLiteral = dirStream.joinToString(", ") { "0x%02x".format(it.toInt() and 0xff) }

        val src = dir.resolve("utf8_parser_test.kt")
        src.writeText(
            """
            package test.meatloaf_utf8
            import wolin.gui.*

            var out: ubyte[64]^0x0400

            private const val STREAM_LEN: uword = ${dirStream.size}
            private val streamData: ubyte[uword, ${dirStream.size}] = [$streamLiteral]
            @section(".bss") private var chunk: ubyte[32]
            @section(".bss") private var dispTmp: ubyte[48]

            fun main() {
                iecDirUtf8Mode = true
                iecDirParserReset()
                var off: uword = 0
                while (off < STREAM_LEN) {
                    var n: ubyte = 0
                    while (n < 32 && off < STREAM_LEN) {
                        chunk[n] = streamData[off]
                        n++
                        off++
                    }
                    if (!iecDirParserFeed(chunk, n)) break
                }

                out[0] = iecDirCount                     // expect 2 (NFO skipped)
                out[1] = iecEntryKind(0)                 // FILE (4) for TXT
                out[2] = iecEntryKind(1)                 // PRG (3) for SYSFONT
                val len0: ubyte = iecEntryNameToAscii(0, dispTmp, 47)
                out[3] = len0                            // expect ${polishBytes.size} UTF-8 bytes
                var k: ubyte = 0
                while (k < len0 && k < 32) {
                    out[16 + k] = dispTmp[k]
                    k++
                }
                val len1: ubyte = iecEntryNameToAscii(1, dispTmp, 47)
                out[4] = len1                            // expect 7 ("SYSFONT")
                k = 0
                while (k < len1 && k < 8) {
                    out[48 + k] = dispTmp[k]
                    k++
                }
                out[63] = 0x77
                while (true) {}
            }
            """.trimIndent(),
        )

        val prg = dir.resolve("utf8_parser_test.prg")
        val rc = runCli(
            listOf(
                "-o", prg.toString(),
                stdlib.resolve("c64/reu.kt").toString(),
                stdlib.resolve("wolin/os/syscalls.kt").toString(),
                stdlib.resolve("wolin/gui/syscalls.kt").toString(),
                stdlib.resolve("wolin/gui/client/reu_buf.kt").toString(),
                stdlib.resolve("wolin/gui/client/fmt.kt").toString(),
                stdlib.resolve("wolin/gui/client/iec_client.kt").toString(),
                stdlib.resolve("wolin/gui/client/iec_dir.kt").toString(),
                src.toString(),
            ),
        )
        assertEquals(0, rc, "failed to compile UTF-8 parser test")

        val mem = ViceRunner().run(prg, 0x0400, 0x043F, 4_000L, listOf("-autostartprgmode", "1", "-reu", "-reusize", "512"))
        val dump = mem.map { it.toInt() and 0xff }
        assertEquals(0x77, dump[63], "sentinel missing; dump=$dump")
        assertEquals(2, dump[0], "should have 2 entries (NFO skipped); dump=$dump")
        assertEquals(4, dump[1], "TXT entry classified as FILE (4); dump=$dump")
        assertEquals(3, dump[2], "SYSFONT classified as PRG (3); dump=$dump")
        assertEquals(polishBytes.size, dump[3], "Polish UTF-8 byte length preserved verbatim; dump=$dump")
        val gotPolish = ByteArray(polishBytes.size) { mem[16 + it] }.toString(Charsets.UTF_8)
        assertEquals(polishName, gotPolish, "Polish UTF-8 filename preserved byte-for-byte without PETSCII mangling")
        assertEquals(7, dump[4], "SYSFONT length == 7")
        val gotSysfont = ByteArray(7) { mem[48 + it] }.toString(Charsets.UTF_8)
        assertEquals("SYSFONT", gotSysfont, "Uppercase SYSFONT preserved verbatim")
    }

    @Test fun `iec_dir stores 120 directory entries in REU beyond the old 48-entry cap`() {
        val dir = Files.createTempDirectory("wolinc-gui-iec-dir-reu-120")
        val stdlib = Path.of("stdlib")
        val src = dir.resolve("dir120_test.kt")
        src.writeText(
            """
            package test.iec_dir120
            import wolin.gui.*

            var out: ubyte[64]^0x0400
            private var line: ubyte[32]
            private var disp: ubyte[32]

            private fun emitEntry(idx: ubyte) {
                // BASIC V2 directory line: [nextLo=1, nextHi=1, blkLo, blkHi, '"', "F###", '"', ' ', "PRG", 0]
                var p: ubyte = 0
                line[p] = 0x01; p++; line[p] = 0x01; p++
                line[p] = idx + 1; p++; line[p] = 0x00; p++
                line[p] = 0x22; p++
                line[p] = a'F'; p++
                var v: ubyte = idx
                var d100: ubyte = 0
                while (v >= 100) { v = v - 100; d100++ }
                var d10: ubyte = 0
                while (v >= 10) { v = v - 10; d10++ }
                line[p] = a'0' + d100; p++
                line[p] = a'0' + d10; p++
                line[p] = a'0' + v; p++
                line[p] = 0x22; p++
                line[p] = a' '; p++
                line[p] = a'P'; p++; line[p] = a'R'; p++; line[p] = a'G'; p++
                line[p] = 0x00; p++
                iecDirParserFeed(line, p)
            }

            fun main() {
                iecDirUtf8Mode = true
                iecDirParserReset()
                // 2-byte load header + disk header line
                line[0] = 0x01; line[1] = 0x04
                line[2] = 0x01; line[3] = 0x01; line[4] = 0x00; line[5] = 0x00
                line[6] = 0x22; line[7] = a'D'; line[8] = 0x22; line[9] = 0x00
                iecDirParserFeed(line, 10)

                var i: ubyte = 0
                while (i < 120) {
                    emitEntry(i)
                    i++
                }
                // End of BASIC program ($00, $00)
                line[0] = 0x00; line[1] = 0x00
                iecDirParserFeed(line, 2)

                out[0] = iecDirCount            // expect 120
                out[1] = iecEntryKind(0)        // PRG (3)
                out[2] = iecEntryBlocks(0).lo   // 1
                out[3] = iecEntryKind(60)       // PRG (3)
                out[4] = iecEntryBlocks(60).lo  // 61
                out[5] = iecEntryKind(119)      // PRG (3)
                out[6] = iecEntryBlocks(119).lo // 120
                out[7] = iecEntryTypeChar(119, 0) // 'P'

                iecEntryNameToAscii(0, disp, 16)
                var k: ubyte = 0
                while (k < 4) { out[16 + k] = disp[k]; k++ }
                iecEntryNameToAscii(60, disp, 16)
                k = 0
                while (k < 4) { out[24 + k] = disp[k]; k++ }
                iecEntryNameToAscii(119, disp, 16)
                k = 0
                while (k < 4) { out[32 + k] = disp[k]; k++ }

                out[63] = 0x99
                while (true) {}
            }
            """.trimIndent(),
        )

        val prg = dir.resolve("dir120_test.prg")
        val rc = runCli(
            listOf(
                "-o", prg.toString(),
                stdlib.resolve("c64/reu.kt").toString(),
                stdlib.resolve("wolin/os/syscalls.kt").toString(),
                stdlib.resolve("wolin/gui/syscalls.kt").toString(),
                stdlib.resolve("wolin/gui/client/reu_buf.kt").toString(),
                stdlib.resolve("wolin/gui/client/fmt.kt").toString(),
                stdlib.resolve("wolin/gui/client/iec_client.kt").toString(),
                stdlib.resolve("wolin/gui/client/iec_dir.kt").toString(),
                src.toString(),
            ),
        )
        assertEquals(0, rc, "failed to compile 120-entry REU dir test")

        val mem = ViceRunner().run(prg, 0x0400, 0x043F, 4_000L, listOf("-autostartprgmode", "1", "-reu", "-reusize", "512"))
        val dump = mem.map { it.toInt() and 0xff }
        assertEquals(0x99, dump[63], "sentinel missing; dump=$dump")
        assertEquals(120, dump[0], "should store all 120 entries in REU")
        assertEquals(3, dump[1], "entry 0 is PRG")
        assertEquals(1, dump[2], "entry 0 blocks == 1")
        assertEquals(3, dump[3], "entry 60 is PRG")
        assertEquals(61, dump[4], "entry 60 blocks == 61")
        assertEquals(3, dump[5], "entry 119 is PRG")
        assertEquals(120, dump[6], "entry 119 blocks == 120")
        assertEquals('P'.code, dump[7], "entry 119 type[0] == 'P'")
        assertEquals("F000", String(mem, 16, 4, Charsets.UTF_8))
        assertEquals("F060", String(mem, 24, 4, Charsets.UTF_8))
        assertEquals("F119", String(mem, 32, 4, Charsets.UTF_8))
    }

    @Test fun `iec_dir supports bounded capacity and a synthetic parent entry in REU`() {
        val dir = Files.createTempDirectory("wolinc-gui-iec-dir-cap-parent")
        val stdlib = Path.of("stdlib")
        val stream = buildBasicDirStream(
            listOf(
                0 to toShiftedPetscii(" \"TEST DISK\"        "),
                1 to toShiftedPetscii(" \"A\" PRG"),
                2 to toShiftedPetscii(" \"B\" PRG"),
                3 to toShiftedPetscii(" \"C\" PRG"),
                4 to toShiftedPetscii(" \"D\" PRG"),
                5 to toShiftedPetscii(" \"E\" PRG"),
            ),
        )
        val streamLiteral = stream.joinToString(", ") { "0x%02x".format(it.toInt() and 0xff) }
        val src = dir.resolve("capacity_parent_test.kt")
        src.writeText(
            """
            package test.iec_dir_capacity_parent
            import wolin.gui.*

            var out: ubyte[64]^0x0400

            private const val STREAM_LEN: uword = ${stream.size}
            private val streamData: ubyte[uword, ${stream.size}] = [$streamLiteral]
            @section(".bss") private var chunk: ubyte[7]
            @section(".bss") private var tmp: ubyte[16]

            fun main() {
                // Capacity 4 includes the synthetic parent row, so 3 files fit.
                iecDirParserReset(4, true)
                var off: uword = 0
                while (off < STREAM_LEN) {
                    var n: ubyte = 0
                    while (n < 7 && off < STREAM_LEN) {
                        chunk[n] = streamData[off]
                        n++
                        off++
                    }
                    if (!iecDirParserFeed(chunk, n)) break
                }
                out[0] = iecDirCount
                out[1] = iecEntryKind(0)
                out[2] = iecEntryNameLen(0)
                out[3] = iecEntryKind(1)
                out[4] = iecEntryKind(3)
                out[5] = iecDirTotalSeen.lo
                out[6] = iecEntryKind(4) // out of range -> FILE (4)
                val pn: ubyte = iecEntryNameToAscii(0, tmp, 8)
                out[7] = pn
                out[8] = tmp[0]
                out[9] = tmp[1]
                out[10] = iecEntryNameToAscii(1, tmp, 8)
                out[11] = tmp[0]
                out[12] = iecEntryNameToAscii(3, tmp, 8)
                out[13] = tmp[0]
                // Exhaust the process REU arena, then verify a larger table
                // request is reported as empty instead of producing blank rows.
                var guard: uword = 0
                while (guard < 2000 && procReuAlloc(64) != 0) guard++
                iecDirParserReset(240, true)
                out[14] = iecDirCount
                out[15] = iecDirTable.maxSlots
                out[63] = 0x66
                while (true) {}
            }
            """.trimIndent(),
        )

        val prg = dir.resolve("capacity_parent_test.prg")
        val rc = runCli(
            listOf(
                "-o", prg.toString(),
                stdlib.resolve("c64/reu.kt").toString(),
                stdlib.resolve("wolin/os/syscalls.kt").toString(),
                stdlib.resolve("wolin/gui/syscalls.kt").toString(),
                stdlib.resolve("wolin/gui/client/reu_buf.kt").toString(),
                stdlib.resolve("wolin/gui/client/fmt.kt").toString(),
                stdlib.resolve("wolin/gui/client/iec_client.kt").toString(),
                stdlib.resolve("wolin/gui/client/iec_dir.kt").toString(),
                src.toString(),
            ),
        )
        assertEquals(0, rc, "failed to compile bounded capacity parser test")
        val mem = ViceRunner().run(prg, 0x0400, 0x043F, 4_000L, listOf("-autostartprgmode", "1", "-reu", "-reusize", "512"))
        val dump = mem.map { it.toInt() and 0xff }
        assertEquals(0x66, dump[63], "capacity/parent sentinel missing; dump=$dump")
        assertEquals(4, dump[0], "capacity 4 should hold parent + 3 entries; dump=$dump")
        assertEquals(0, dump[1], "slot 0 is the synthetic PARENT entry; dump=$dump")
        assertEquals(2, dump[2], "parent name length is 2; dump=$dump")
        assertEquals(3, dump[3], "slot 1 is the first PRG; dump=$dump")
        assertEquals(3, dump[4], "slot 3 is the third PRG; dump=$dump")
        assertEquals(5, dump[5], "totalSeen still counts all 5 files; dump=$dump")
        assertEquals(4, dump[6], "out-of-range entry returns FILE kind; dump=$dump")
        assertEquals(2, dump[7], "parent name conversion length is 2; dump=$dump")
        assertEquals('.'.code, dump[8], "parent name byte 0; dump=$dump")
        assertEquals('.'.code, dump[9], "parent name byte 1; dump=$dump")
        assertEquals(1, dump[10], "first file name length is 1; dump=$dump")
        assertEquals('A'.code, dump[11], "first file name is A; dump=$dump")
        assertEquals('C'.code, dump[13], "third file name is C; dump=$dump")
        assertEquals(0, dump[14], "failed table allocation must leave count at 0; dump=$dump")
        assertEquals(4, dump[15], "failed resize must keep the previous table size; dump=$dump")
    }
}
