package pl.qus.wolin.it

import org.junit.jupiter.api.Test
import pl.qus.wolin.driver.SdkLocator
import pl.qus.wolin.driver.compileToPrgFile
import pl.qus.wolin.test.ViceRunner
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.writeText
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class OsRunTest {

    private fun runOsProgram(
        source: String,
        extraStdlib: List<String> = emptyList(),
        settleMillis: Long = 3_500L,
        readEnd: Int = 0x041F,
    ): ByteArray {
        val dir = Files.createTempDirectory("wolinc-os-it")
        val main = dir.resolve("main.kt")
        main.writeText(source)
        val stdlib = Path.of("stdlib")
        val inputs = listOf(
            stdlib.resolve("c64/cia.kt"),
            stdlib.resolve("c64/reu.kt"),
            stdlib.resolve("c64/ultimate.kt"),
            stdlib.resolve("wolin/os/kernel.kt"),
            stdlib.resolve("wolin/os/sync.kt"),
            stdlib.resolve("wolin/os/mailbox.kt"),
        ) + extraStdlib.map { stdlib.resolve(it) } + listOf(main)
        val output = dir.resolve("out.prg").toAbsolutePath()
        val sdk = SdkLocator.locate(
            env = System.getenv(),
            globRoots = listOf(Path.of(System.getProperty("user.home"), ".local/share/rust-mos")),
        )
        val workDir = Files.createTempDirectory("wolinc-os-it-ir")
        try {
            val linked = compileToPrgFile(
                inputs = inputs,
                output = output,
                sdk = sdk,
                workDir = workDir,
                os = true,
            ) ?: error("wolinc failed to compile OS test")
            assertTrue(linked.isNotEmpty())
            return ViceRunner().run(
                output,
                0x0400,
                readEnd,
                settleMillis,
                listOf("-reu", "-reusize", "512"),
            )
        } finally {
            workDir.toFile().deleteRecursively()
        }
    }

    @Test fun `cooperative yield interleaves tasks, passes uword arg, and returns into osTaskExit`() {
        val mem = runOsProgram(
            """
            package app
            import wolin.os.*

            var out: ubyte[32]^0x0400
            var traceIdx: ubyte = 0
            var doneCount: ubyte = 0

            fun taskA(arg: uword) {
                out[0] = arg.lo
                out[1] = arg.hi
                var i: ubyte = 0
                while (i < 4) {
                    out[8 + traceIdx] = 1
                    traceIdx++
                    i++
                    osYield()
                }
                doneCount++
                out[4] = doneCount
            }

            fun taskB(arg: uword) {
                out[2] = arg.lo
                out[3] = arg.hi
                var i: ubyte = 0
                while (i < 4) {
                    out[8 + traceIdx] = 2
                    traceIdx++
                    i++
                    osYield()
                }
                doneCount++
                out[4] = doneCount
            }

            fun main() {
                if (osInit(tickLatch = 19704, quantum = 50)) {
                    osSpawn(taskA, 0x1122, 2)
                    osSpawn(taskB, 0x3344, 2)
                    osStart()
                }
            }
            """.trimIndent(),
        )
        assertEquals(0x22.toByte(), mem[0])
        assertEquals(0x11.toByte(), mem[1])
        assertEquals(0x44.toByte(), mem[2])
        assertEquals(0x33.toByte(), mem[3])
        assertEquals(2.toByte(), mem[4])
        assertEquals(
            listOf<Byte>(1, 2, 1, 2, 1, 2, 1, 2),
            (8..15).map { mem[it] },
        )
    }

    @Test fun `preemptive CIA1 timer ticks slice CPU-bound tasks in both KERNAL and all-RAM modes`() {
        fun testMode(useKernal: Boolean) {
            val mem = runOsProgram(
                """
                package app
                import wolin.os.*

                var out: ubyte[16]^0x0400
                volatile var countA: ubyte = 0
                volatile var countB: ubyte = 0

                fun burnA(arg: uword) {
                    while (countA < 20) {
                        var d: uword = 0
                        while (d < 400) { d++ }
                        countA++
                        out[0] = countA
                    }
                    out[2] = 1
                }

                fun burnB(arg: uword) {
                    while (countB < 20) {
                        var d: uword = 0
                        while (d < 400) { d++ }
                        countB++
                        out[1] = countB
                    }
                    out[3] = 1
                }

                fun main() {
                    if (osInit(useKernalIrq = $useKernal, tickLatch = 4000, quantum = 1)) {
                        osSpawn(burnA, 0, 2)
                        osSpawn(burnB, 0, 2)
                        osStart()
                    }
                }
                """.trimIndent(),
            )
            assertEquals(20.toByte(), mem[0], "mode useKernal=$useKernal taskA count")
            assertEquals(20.toByte(), mem[1], "mode useKernal=$useKernal taskB count")
            assertEquals(1.toByte(), mem[2], "mode useKernal=$useKernal taskA done")
            assertEquals(1.toByte(), mem[3], "mode useKernal=$useKernal taskB done")
        }
        testMode(useKernal = true)
        testMode(useKernal = false)
    }

    @Test fun `preemptive tasks share noinline function with static and soft stack frames without corruption`() {
        val mem = runOsProgram(
            """
            package app
            import wolin.os.*

            var out: ubyte[16]^0x0400
            var expectedA: uword = 0
            var expectedB: uword = 0

            noinline fun computeHash(seed: uword, rounds: ubyte): uword {
                var buf: uword[4]
                buf[0] = seed
                buf[1] = seed + 0x1357
                buf[2] = seed xor 0x2468
                buf[3] = (seed shl 1) + 17
                var acc: uword = seed
                var r: ubyte = 0
                while (r < rounds) {
                    val idx: ubyte = r & 3
                    val div: uword = (buf[idx] + r.toUword() + 13) / 7
                    val rem: uword = (acc + buf[(idx + 1) & 3]) % 11
                    buf[idx] = (buf[idx] xor div) + rem + r.toUword()
                    acc = (acc + buf[idx]) xor (div shl 2)
                    r++
                }
                return acc + buf[0] + buf[3]
            }

            fun workerA(arg: uword) {
                var ok: ubyte = 0
                var fail: ubyte = 0
                var i: ubyte = 0
                while (i < 20) {
                    val got: uword = computeHash(0x0321, 12)
                    if (got == expectedA) ok++ else fail++
                    i++
                }
                out[0] = ok
                out[1] = fail
            }

            fun workerB(arg: uword) {
                var ok: ubyte = 0
                var fail: ubyte = 0
                var i: ubyte = 0
                while (i < 20) {
                    val got: uword = computeHash(0x0765, 12)
                    if (got == expectedB) ok++ else fail++
                    i++
                }
                out[2] = ok
                out[3] = fail
            }

            fun main() {
                expectedA = computeHash(0x0321, 12)
                expectedB = computeHash(0x0765, 12)
                if (osInit(useKernalIrq = false, tickLatch = 3500, quantum = 1)) {
                    osSpawn(workerA, 0, 2)
                    osSpawn(workerB, 0, 2)
                    osStart()
                }
            }
            """.trimIndent(),
        )
        assertEquals(20.toByte(), mem[0])
        assertEquals(0.toByte(), mem[1])
        assertEquals(20.toByte(), mem[2])
        assertEquals(0.toByte(), mem[3])
    }

    @Test fun `priority preemption, osSleep, and Semaphore timeout work accurately`() {
        val mem = runOsProgram(
            """
            package app
            import wolin.os.*

            var out: ubyte[16]^0x0400
            var semTimeout: Semaphore
            var semSignal: Semaphore
            volatile var lowProgress: ubyte = 0

            fun highTask(arg: uword) {
                val t0: uword = osTicks()
                osSleep(8)
                val t1: uword = osTicks()
                val elapsed: uword = t1 - t0
                out[0] = if (elapsed >= 8) 1 else 0
                out[1] = if (lowProgress > 0) 1 else 0

                // Wait on unsignaled semaphore with timeout 5 -> must time out.
                val w1: bool = semTimeout.wait(5)
                out[2] = if (!w1) 1 else 0

                // Wait on semaphore that lowTask will signal -> must succeed.
                val w2: bool = semSignal.wait(100)
                out[3] = if (w2) 1 else 0
                out[4] = 0x55
            }

            fun lowTask(arg: uword) {
                var signaled: bool = false
                while (true) {
                    if (lowProgress < 250) {
                        lowProgress++
                    }
                    if (!signaled && osTicks() >= 18) {
                        signaled = true
                        semSignal.signal()
                    }
                }
            }

            fun main() {
                if (osInit(useKernalIrq = false, tickLatch = 4000, quantum = 1)) {
                    semTimeout.init(0)
                    semSignal.init(0)
                    osSpawn(highTask, 0, 4)
                    osSpawn(lowTask, 0, 1)
                    osStart()
                }
            }
            """.trimIndent(),
        )
        assertEquals(1.toByte(), mem[0], "osSleep elapsed >= 8 ticks")
        assertEquals(1.toByte(), mem[1], "low-priority task ran during sleep")
        assertEquals(1.toByte(), mem[2], "semTimeout timed out cleanly")
        assertEquals(1.toByte(), mem[3], "semSignal woke highTask")
        assertEquals(0x55.toByte(), mem[4], "highTask finished")
    }

    @Test fun `Mutex osWithLock, EventFlags, and Mailbox transfer messages cleanly under preemption`() {
        val mem = runOsProgram(
            """
            package app
            import wolin.os.*

            var out: ubyte[16]^0x0400
            var mtx: Mutex
            var flags: EventFlags
            var mbox: Mailbox
            volatile var sharedCounter: ubyte = 0
            volatile var mtxDone: ubyte = 0

            fun incrementGuarded(early: bool): ubyte {
                osWithLock(mtx) {
                    val v: ubyte = sharedCounter
                    var d: uword = 0
                    while (d < 200) { d++ }
                    sharedCounter = v + 1
                    if (early) {
                        return 1
                    }
                }
                return 0
            }

            fun mtxWorker(arg: uword) {
                var i: ubyte = 0
                while (i < 15) {
                    incrementGuarded((i & 1) == 0)
                    i++
                }
                osWithLock(mtx) {
                    mtxDone++
                    if (mtxDone == 2) {
                        out[0] = sharedCounter
                        flags.set(0x0001)
                    }
                }
            }

            fun producer(arg: uword) {
                // Send 32 messages (2x ring capacity) so send blocks until consumer drains.
                var i: uword = 1
                while (i <= 32) {
                    mbox.send(i)
                    i++
                }
                flags.set(0x0002)
            }

            fun consumer(arg: uword) {
                var sum: uword = 0
                var count: ubyte = 0
                while (count < 32) {
                    var msg: uword = 0
                    if (mbox.recv(msg, 200)) {
                        sum += msg
                        count++
                    }
                }
                out[1] = count
                out[2] = sum.lo
                out[3] = sum.hi
                val got: uword = flags.waitAll(0x0003, true, 200)
                out[4] = got.lo
                out[5] = flags.get().lo
            }

            fun main() {
                if (osInit(useKernalIrq = false, tickLatch = 3500, quantum = 1)) {
                    mtx.init()
                    flags.init()
                    mbox.init()
                    osSpawn(mtxWorker, 1, 2)
                    osSpawn(mtxWorker, 2, 2)
                    osSpawn(producer, 0, 2)
                    osSpawn(consumer, 0, 2)
                    osStart()
                }
            }
            """.trimIndent(),
        )
        assertEquals(30.toByte(), mem[0], "Mutex preserved all 30 increments")
        assertEquals(32.toByte(), mem[1], "Mailbox received all 32 items")
        // Sum 1..32 = 528 = 0x0210
        assertEquals(0x10.toByte(), mem[2], "Mailbox sum lo")
        assertEquals(0x02.toByte(), mem[3], "Mailbox sum hi")
        assertEquals(0x03.toByte(), mem[4], "EventFlags waitAll matched 0x0003")
        assertEquals(0x00.toByte(), mem[5], "EventFlags clearOnExit cleared bits")
    }

    @Test fun `preemption-safe own T, Rc, and stack-interp format cleanly with zero heap leak`() {
        val mem = runOsProgram(
            """
            package app
            import wolin.*
            import wolin.os.*

            var out: ubyte[16]^0x0400
            var doneSem: Semaphore

            struct Box {
                var id: ubyte
                var val16: uword
            }

            impl Box : Drop {
                fun drop() {}
            }

            noinline fun checkFormat(tag: ubyte, n: ubyte): bool {
                val s: string = "T${'$'}{tag}:${'$'}{n}"
                return s[0] == 'T' && s[1] == ('0' + tag) && s[2] == ':' && s[3] == ('0' + n)
            }

            fun allocWorker(arg: uword) {
                val tag: ubyte = arg.lo
                var ok: ubyte = 0
                var i: ubyte = 0
                while (i < 8) {
                    val o: own Box = heapNew<Box> { b ->
                        b.id = tag
                        b.val16 = i.toUword() + 10
                    }
                    val r1: Rc<Box> = rcNew<Box> { b ->
                        b.id = tag
                        b.val16 = o.val16 + 1
                    }
                    val r2: Rc<Box> = r1
                    if (r2.id == tag && checkFormat(tag, i)) {
                        ok++
                    }
                    i++
                }
                out[tag] = ok
                doneSem.signal()
            }

            fun coordinator(arg: uword) {
                doneSem.wait()
                doneSem.wait()
                val used: uword = heapBytesUsed()
                out[4] = used.lo
                out[5] = used.hi
                out[6] = 0x77
            }

            fun main() {
                heapInit()
                if (osInit(useKernalIrq = false, tickLatch = 3500, quantum = 1)) {
                    doneSem.init(0)
                    osSpawn(allocWorker, 1, 2)
                    osSpawn(allocWorker, 2, 2)
                    osSpawn(coordinator, 0, 3)
                    osStart()
                }
            }
            """.trimIndent(),
            extraStdlib = listOf("wolin/heap.kt"),
        )
        assertEquals(8.toByte(), mem[1], "worker 1 all 8 iterations ok")
        assertEquals(8.toByte(), mem[2], "worker 2 all 8 iterations ok")
        assertEquals(0.toByte(), mem[4], "heapBytesUsed lo == 0")
        assertEquals(0.toByte(), mem[5], "heapBytesUsed hi == 0")
        assertEquals(0x77.toByte(), mem[6], "coordinator completed")
    }

    @Test fun `task exit reclaims TCB and REU slots across 20 sequential spawns`() {
        val mem = runOsProgram(
            """
            package app
            import wolin.os.*

            var out: ubyte[16]^0x0400
            var doneSem: Semaphore
            var ranCount: ubyte = 0

            fun shortChild(arg: uword) {
                ranCount++
                doneSem.signal()
            }

            fun spawner(arg: uword) {
                var i: ubyte = 0
                while (i < 20) {
                    val tid: ubyte = osSpawn(shortChild, i.toUword(), 3)
                    if (tid == TASK_NONE) {
                        out[1] = 0xff
                        return
                    }
                    doneSem.wait()
                    i++
                }
                out[0] = ranCount
                out[1] = 1
            }

            fun main() {
                if (osInit(useKernalIrq = false, tickLatch = 4000, quantum = 1)) {
                    doneSem.init(0)
                    osSpawn(spawner, 0, 2)
                    osStart()
                }
            }
            """.trimIndent(),
        )
        assertEquals(20.toByte(), mem[0], "all 20 sequential children ran")
        assertEquals(1.toByte(), mem[1], "no spawn failed")
    }

    @Test fun `soft-stack overflow triggers osPanic with STACK_OVERFLOW`() {
        val mem = runOsProgram(
            """
            package app
            import wolin.os.*

            var out: ubyte[16]^0x0400

            fun onPanic(code: ubyte) {
                out[0] = code
                out[1] = 0xaa
            }

            noinline fun touchAndYield(var buf: ubyte[], n: uword): ubyte {
                buf[0] = 7
                buf[n - 1] = 9
                osYield()
                return buf[0] + buf[n - 1]
            }

            noinline fun blowStack(depth: ubyte): ubyte {
                var pad: ubyte[uword, 600]
                if (depth == 0) {
                    return touchAndYield(pad, 600)
                }
                val r: ubyte = blowStack(depth - 1)
                return r + touchAndYield(pad, 600)
            }

            fun badTask(arg: uword) {
                out[4] = 0x99
                out[2] = blowStack(4)
                out[5] = 0x88
            }

            fun main() {
                if (osInit(useKernalIrq = false, tickLatch = 19704, quantum = 10)) {
                    osSetPanicHandler(onPanic)
                    osSpawn(badTask, 0, 2)
                    osStart()
                }
            }
            """.trimIndent(),
        )
        val dump = mem.take(8).map { it.toInt() and 0xff }
        assertEquals(1.toByte(), mem[0], "OsError.STACK_OVERFLOW == 1, mem=$dump")
        assertEquals(0xaa.toByte(), mem[1], "custom panic handler ran, mem=$dump")
    }

    @Test fun `reuReserveBlocks protects OS Bank 1 from reuAlloc and reuOwn on a 128KB REU`() {
        val dir = Files.createTempDirectory("wolinc-os-reu-reserve")
        val main = dir.resolve("main.kt")
        main.writeText(
            """
            package app
            import wolin.*
            import wolin.os.*

            var out: ubyte[16]^0x0400
            var doneSem: Semaphore
            volatile var violation: ubyte = 0

            struct ReuRec {
                var tag: ubyte
                var payload: uword
            }

            impl ReuRec : Drop {
                fun drop() {}
            }

            fun reuWorker(arg: uword) {
                val tag: ubyte = arg.lo
                var ok: ubyte = 0
                var i: ubyte = 0
                while (i < 6) {
                    val r: reuOwn ReuRec = reuNew<ReuRec> { v ->
                        v.tag = tag
                        v.payload = i.toUword() + 100
                    }
                    if (r.tag == tag && r.payload == i.toUword() + 100) {
                        ok++
                    }
                    i++
                }
                // Also allocate raw REU blocks and confirm none ever land in Bank 1 (>= 256).
                var handles: udword[8]
                var count: ubyte = 0
                while (count < 8) {
                    val h: udword = reuAlloc(4096)
                    if (h == REU_NULL) {
                        break
                    }
                    if (h.lo >= 256) {
                        violation = 1
                    }
                    handles[count] = h
                    count++
                }
                var k: ubyte = 0
                while (k < count) {
                    reuFree(handles[k])
                    k++
                }
                out[tag] = ok
                doneSem.signal()
            }

            fun coordinator(arg: uword) {
                doneSem.wait()
                doneSem.wait()
                // Exhaust all remaining free blocks in Bank 0 -> must NEVER spill into Bank 1!
                var blocks: udword[32]
                var n: ubyte = 0
                while (n < 32) {
                    val h: udword = reuAlloc(4096)
                    if (h == REU_NULL) {
                        break
                    }
                    if (h.lo >= 256) {
                        violation = 2
                    }
                    blocks[n] = h
                    n++
                }
                // Confirm Bank 0 was actually exhausted (< 16 blocks free) while Bank 1 stayed intact.
                val extraOk: bool = reuAlloc(4096) == REU_NULL
                var j: ubyte = 0
                while (j < n) {
                    reuFree(blocks[j])
                    j++
                }
                val freeAfter: udword = reuFreeBlocks()
                out[3] = violation
                out[4] = if (extraOk) 1 else 0
                out[5] = freeAfter.lo.lo
                out[6] = freeAfter.lo.hi
                out[7] = 0x5a
            }

            fun main() {
                val heapOk: bool = reuHeapInit()
                // Reserve Bank 1 (blocks 256..511) for wolin.os task slots.
                val resOk: bool = reuReserveBlocks(256, OS_REU_SLOT_BLOCKS)
                val dupFail: bool = !reuReserveBlocks(256, 1)
                out[0] = if (heapOk && resOk && dupFail) 1 else 0
                if (osInit(reuBase = 0x010000, useKernalIrq = false, tickLatch = 3500, quantum = 1)) {
                    doneSem.init(0)
                    osSpawn(reuWorker, 1, 2)
                    osSpawn(reuWorker, 2, 2)
                    osSpawn(coordinator, 0, 3)
                    osStart()
                }
            }
            """.trimIndent(),
        )
        val stdlib = Path.of("stdlib")
        val output = dir.resolve("out.prg").toAbsolutePath()
        val sdk = SdkLocator.locate(
            env = System.getenv(),
            globRoots = listOf(Path.of(System.getProperty("user.home"), ".local/share/rust-mos")),
        )
        val workDir = Files.createTempDirectory("wolinc-os-reu-reserve-ir")
        val mem = try {
            compileToPrgFile(
                inputs = listOf(
                    stdlib.resolve("c64/cia.kt"),
                    stdlib.resolve("c64/reu.kt"),
                    stdlib.resolve("c64/ultimate.kt"),
                    stdlib.resolve("wolin/heap.kt"),
                    stdlib.resolve("wolin/reu_heap.kt"),
                    stdlib.resolve("wolin/os/kernel.kt"),
                    stdlib.resolve("wolin/os/sync.kt"),
                    stdlib.resolve("wolin/os/mailbox.kt"),
                    main,
                ),
                output = output,
                sdk = sdk,
                workDir = workDir,
                os = true,
            ) ?: error("wolinc failed to compile OS + REU reserve test")
            ViceRunner().run(
                output,
                0x0400,
                0x041F,
                4_000L,
                listOf("-reu", "-reusize", "128"),
            )
        } finally {
            workDir.toFile().deleteRecursively()
        }
        val dump = mem.take(8).map { it.toInt() and 0xff }
        assertEquals(1.toByte(), mem[0], "reuHeapInit + reuReserveBlocks + duplicate reject, mem=$dump")
        assertEquals(6.toByte(), mem[1], "reuWorker 1 all 6 reuOwn iterations ok, mem=$dump")
        assertEquals(6.toByte(), mem[2], "reuWorker 2 all 6 reuOwn iterations ok, mem=$dump")
        assertEquals(0.toByte(), mem[3], "no allocation ever touched Bank 1 (>= 256), mem=$dump")
        assertEquals(1.toByte(), mem[4], "Bank 0 exhausted cleanly without spilling into Bank 1, mem=$dump")
        // 128 KiB REU = 512 blocks - 2 (scratch + 1 BAM page) - 256 (OS Bank 1) = 254 free blocks!
        assertEquals(254.toByte(), mem[5], "free blocks lo == 254 after freeing, mem=$dump")
        assertEquals(0.toByte(), mem[6], "free blocks hi == 0 after freeing, mem=$dump")
        assertEquals(0x5a.toByte(), mem[7], "coordinator finished intact, mem=$dump")
    }

    @Test fun `osSetTaskProcess isolates shared C64 RAM window across REU banks`() {
        val mem = runOsProgram(
            """
            package app
            import c64.reu.*
            import wolin.os.*

            var out: ubyte[16]^0x0400
            // Both tasks read and write the EXACT SAME C64 RAM window ($8000-$81FF),
            // backed by REU Bank 2 for task A and REU Bank 3 for task B.
            var procWin: ubyte[uword]^0x8000

            fun procTaskA(arg: uword) {
                var ok: ubyte = 0
                var i: ubyte = 0
                while (i < 6) {
                    procWin[0] = 0x10 + i
                    procWin[511] = 0xa0 + i
                    osYield()
                    if (procWin[0] == (0x10 + i) && procWin[511] == (0xa0 + i)) {
                        ok++
                    }
                    i++
                }
                out[0] = ok
            }

            fun procTaskB(arg: uword) {
                var ok: ubyte = 0
                var i: ubyte = 0
                while (i < 6) {
                    procWin[0] = 0x20 + i
                    procWin[511] = 0xb0 + i
                    osYield()
                    if (procWin[0] == (0x20 + i) && procWin[511] == (0xb0 + i)) {
                        ok++
                    }
                    i++
                }
                out[1] = ok
            }

            fun main() {
                if (osInit(useKernalIrq = false, tickLatch = 19704, quantum = 20)) {
                    // Pre-zero the 2-page window in both Bank 2 ($028000) and Bank 3 ($038000).
                    fill(0x8000, 512, 0)
                    swapOut(0x8000, 0x028000, 512)
                    swapOut(0x8000, 0x038000, 512)

                    val tidA: ubyte = osSpawn(procTaskA, 0, 2)
                    val tidB: ubyte = osSpawn(procTaskB, 0, 2)
                    val okA: bool = osSetTaskProcess(tidA, 2, 0x80, 2)
                    val okB: bool = osSetTaskProcess(tidB, 3, 0x80, 2)
                    out[2] = if (okA && okB) 1 else 0
                    osStart()
                }
            }
            """.trimIndent(),
        )
        assertEquals(6.toByte(), mem[0], "procTaskA kept its isolated $8000-$81FF bank across yields")
        assertEquals(6.toByte(), mem[1], "procTaskB kept its isolated $8000-$81FF bank across yields")
        assertEquals(1.toByte(), mem[2], "osSetTaskProcess succeeded for both tasks")
    }
}
