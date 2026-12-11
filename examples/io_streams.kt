// io_streams.kt — structured trait-based I/O with `stdlib/c64/io/channel.kt`
// and `stdlib/c64/io/file.kt`.
//
// Build:
//   wolin-build examples/io_streams.yml
//
// Demonstrates:
//   - Named enums (`IoDevice`, `SecondaryAddr`, `IoError`, `IoStatus`)
//   - RAM-backed `MemStream` with `Writer`, `Reader`, and `IoStream` traits
//   - Streaming between any `Reader` and `Writer` via `copyStream`
//   - C64 KERNAL `File` channel handling with safe `clrchn()` restoration
//   - Iterating through a two-column CSV file via `Reader.readUntil` / `readLine`

package demo.io

import c64.io.*
import c64.kernal.chrout
import c64.petscii.Petscii
import wolin.*

var srcBuf: ubyte[128]
var dstBuf: ubyte[128]
var scratch: ubyte[32]
var col2Buf: ubyte[64]
var col1Buf: ubyte[32]

var src: MemStream
var dst: MemStream
var diskFile: File
var csvFile: File

// Write a small key/value payload through the `Writer` trait.
fun writeSample(w: Writer) {
    w.writeLine("host:c64")
    w.writeLine("mode:iec")
    w.writeLine("status:ok")
}

// Print a NUL-terminated `ubyte[]` buffer to the C64 screen.
fun printBuf(buf: ubyte[], maxLen: uword) {
    var i: uword = 0
    while (i < maxLen && buf[i] != 0) {
        chrout(buf[i])
        i++
    }
}

// Parse two-column delimited records (`col1<delim>col2\r`) through `Reader`.
fun dumpTwoColumn(r: Reader, delim: ubyte, sep: string) {
    while (!r.isEof() && !r.hasError()) {
        val c1Len: uword = r.readUntil(col1Buf, 32, delim)
        if (c1Len == 0 && r.isEof()) {
            break
        }
        r.readLine(col2Buf, 64)
        print("  ")
        printBuf(col1Buf, 32)
        print(sep)
        printBuf(col2Buf, 64)
        chrout(Petscii.RETURN)
    }
}

fun main() {
    println("wolin channel.kt demo")
    println("-----------------")

    // 1. Stage data in RAM with `MemStream` and copy through `Reader`/`Writer`.
    src.attach(addrOf(srcBuf), 128)
    dst.attach(addrOf(dstBuf), 128)
    writeSample(src)
    src.rewind()

    val copied: uword = copyStream(src, dst, scratch, 32)
    println("copied ${copied} bytes via copystream:")

    dst.rewind()
    dumpTwoColumn(dst, ':', " = ")
    dst.close()
    src.close()

    // 2. Query drive 8 status channel (SA=15) via `File` + `Reader` trait.
    println("")
    println("reading drive 8 status:")
    if (diskFile.open(IoDevice.DISK, SecondaryAddr.CMD, "")) {
        val n: uword = diskFile.readLine(col2Buf, 64)
        if (n > 0) {
            print("  ")
            printBuf(col2Buf, 64)
            chrout(Petscii.RETURN)
        } else {
            println("  no data (err=${diskFile.error()} st=${diskFile.status()})")
        }
        diskFile.close()
    } else {
        println("  open failed (err=${diskFile.error()} st=${diskFile.status()})")
    }

    // 3. Iterate through a two-column CSV file on drive 8 (e.g. "alice,1200\rbob,950").
    println("")
    println("reading scores.csv:")
    if (csvFile.open(IoDevice.DISK, SecondaryAddr.DATA, "scores.csv,s,r")) {
        dumpTwoColumn(csvFile, ',', " -> ")
        if (csvFile.hasError()) {
            println("  read error (err=${csvFile.error()} st=${csvFile.status()})")
        }
        csvFile.close()
    } else {
        println("  open failed (err=${csvFile.error()} st=${csvFile.status()})")
    }

    // 4. Demonstrate clean error reporting on an absent IEC device.
    var absent: File
    if (!absent.open(12, SecondaryAddr.DATA, "test")) {
        if (absent.error() == IoError.DEV_NOT_PRESENT) {
            println("dev 12 absent (ioerror.dev_not_present)")
        } else {
            println("dev 12 err=${absent.error()}")
        }
    }

    while (true) {}
}
