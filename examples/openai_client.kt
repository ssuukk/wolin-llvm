// openai_client.kt — simple OpenAI-compatible chat client for C64 + Meatloaf.
//
// Build:
//   wolin-build examples/openai_client.yml
//
// Requires a Meatloaf ESP32 IEC device on device 8 talking to an OpenAI-
// compatible `/v1/chat/completions` endpoint on a local IP (e.g. llama.cpp
// `llama-server`, Ollama, LM Studio, vLLM, or LocalAI).
//
// Commands at the `you> ` prompt:
//   /url <http://...>   change endpoint URL
//   /model <name>       change model name
//   /key <token>        set Bearer API key (empty or `/key off` disables)
//   /clear              clear screen
//   /help               show commands and current settings
//   /quit               exit chat loop

package demo.openai

import c64.io.*
import c64.kernal.chrout
import c64.petscii.Petscii
import c64.vic.Color
import c64.vic.backgroundColor0
import c64.vic.borderColor
import wolin.*

val DEFAULT_URL: string = "http://192.168.1.100:8080/v1/chat/completions"
val DEFAULT_MODEL: string = "local-model"
val SYSTEM_PROMPT: string = "You are a helpful assistant on a Commodore 64. Keep replies concise."

const val URL_CAP: uword = 160
const val MODEL_CAP: uword = 64
const val AUTH_CAP: uword = 128
const val PROMPT_CAP: uword = 256
const val TX_CAP: uword = 1024

var urlBuf: ubyte[uword, 160]
var modelBuf: ubyte[64]
var authBuf: ubyte[128]
var promptBuf: ubyte[uword, 256]
var txBuf: ubyte[uword, 1024]

var txStream: MemStream
var http: HttpClient

// Print one PETSCII response byte via KERNAL `chrout`, normalizing LF/CRLF to
// `Petscii.RETURN` and dropping control bytes (`< $20` or `$80..$9F`).
fun printSafeByte(b: ubyte, prevCr: bool): bool {
    if (b == 0x0d) {
        chrout(Petscii.RETURN)
        return true
    }
    if (b == 0x0a) {
        if (!prevCr) {
            chrout(Petscii.RETURN)
        }
        return false
    }
    if (b == 0x09) {
        chrout(' ')
        chrout(' ')
    } else if (b >= 0x20 && (b < 0x80 || b > 0x9f)) {
        chrout(b)
    }
    return false
}

fun printBuf(buf: ubyte[], maxLen: uword) {
    var i: uword = 0
    while (i < maxLen && buf[i] != 0) {
        chrout(buf[i])
        i++
    }
}

fun showConfig() {
    chrout(Petscii.CYAN)
    print("url: ")
    chrout(Petscii.LIGHT_GREY)
    printBuf(urlBuf, URL_CAP)
    chrout(Petscii.RETURN)

    chrout(Petscii.CYAN)
    print("model: ")
    chrout(Petscii.LIGHT_GREY)
    printBuf(modelBuf, MODEL_CAP)
    print("  auth: ")
    println(if (authBuf[0] == 0) "none" else "bearer")
}

fun showBanner() {
    clearScreen()
    chrout(Petscii.YELLOW)
    println("wolin openai client (meatloaf iec)")
    println("----------------------------------")
    showConfig()
    chrout(Petscii.GREY)
    println("type /help for commands.")
    chrout(Petscii.RETURN)
}

fun showHelp() {
    chrout(Petscii.YELLOW)
    println("commands:")
    chrout(Petscii.LIGHT_GREY)
    println("  /url <http://...>  set endpoint")
    println("  /model <name>      set model")
    println("  /key <token|off>   set bearer key")
    println("  /clear             clear screen")
    println("  /quit              exit")
    showConfig()
}

fun setAuthKey(key: ubyte[], maxLen: uword) {
    strTrim(key, maxLen)
    if (key[0] == 0 || strCaseEq(key, "off", maxLen)) {
        strClear(authBuf, AUTH_CAP)
        chrout(Petscii.YELLOW)
        println("auth disabled.")
        return
    }
    strCopy(authBuf, "Bearer ", AUTH_CAP)
    strCat(authBuf, key, AUTH_CAP)
    chrout(Petscii.YELLOW)
    println("bearer key updated.")
}

// Build `{"model":"...","messages":[{"role":"system",...},{"role":"user",...}]}`
// in `txBuf` using `txStream` and `jsonWriteEscaped`.
fun buildRequestJson(): bool {
    txStream.attach(addrOf(txBuf), TX_CAP)
    writeString(txStream, "{\"model\":\"")
    jsonWriteEscaped(txStream, modelBuf, MODEL_CAP)
    writeString(txStream, "\",\"messages\":[{\"role\":\"system\",\"content\":\"")
    jsonWriteEscaped(txStream, SYSTEM_PROMPT)
    writeString(txStream, "\"},{\"role\":\"user\",\"content\":\"")
    jsonWriteEscaped(txStream, promptBuf, PROMPT_CAP)
    writeString(txStream, "\"}]}")
    return !hasError(txStream)
}

fun streamBodyText() {
    if (http.beginBody()) {
        var prevCr: bool = false
        while (true) {
            val ch: word = http.readByte()
            if (ch < 0) {
                break
            }
            prevCr = printSafeByte(ch.toUbyte(), prevCr)
        }
    }
    chrout(Petscii.RETURN)
}

fun streamJsonField(pointer: string): bool {
    if (!http.beginJson(pointer)) {
        return false
    }
    var prevCr: bool = false
    while (true) {
        val ch: word = http.readByte()
        if (ch < 0) {
            break
        }
        prevCr = printSafeByte(ch.toUbyte(), prevCr)
    }
    chrout(Petscii.RETURN)
    if (http.hasError()) {
        return false
    }
    return http.readStatus() != ML_JSON_ERR
}

fun reportTransportError(status: word) {
    chrout(Petscii.PINK)
    when (status) {
        -1 -> println("error: connection refused (-1)")
        -2 -> println("error: dns lookup failed (-2)")
        ML_HTTP_IO_ERR -> println("iec i/o error (ioerr=${http.error()})")
        else -> println("error: meatloaf status ${status}")
    }
}

fun sendChatRequest() {
    if (!buildRequestJson()) {
        chrout(Petscii.PINK)
        println("error: request exceeds ${TX_CAP} bytes")
        return
    }

    chrout(Petscii.GREY)
    println("thinking...")

    if (!http.open(IoDevice.DISK, urlBuf, URL_CAP)) {
        chrout(Petscii.PINK)
        println("open failed (ioerr=${http.error()})")
        return
    }

    http.method("post")
    http.header("content-type", "application/json")
    if (authBuf[0] != 0) {
        http.header("authorization", authBuf, AUTH_CAP)
    }
    http.body(txBuf, txStream.length())

    if (http.hasError()) {
        chrout(Petscii.PINK)
        println("write failed (ioerr=${http.error()})")
        http.close()
        return
    }

    val status: word = http.send()
    if (status == 200) {
        chrout(Petscii.LIGHT_GREEN)
        println("ai>")
        if (!streamJsonField("/choices/0/message/content")) {
            chrout(Petscii.PINK)
            if (http.hasError()) {
                println("read failed (ioerr=${http.error()})")
            } else {
                println("json pointer error (-99)")
            }
        }
    } else if (status > 0) {
        chrout(Petscii.PINK)
        println("http status ${status}:")
        streamBodyText()
    } else {
        reportTransportError(status)
    }

    http.close()
}

// Handle `/command` lines; returns true to continue chat loop, false to quit.
fun handleSlashCommand(): bool {
    if (strEq(promptBuf, "/quit", PROMPT_CAP)) {
        return false
    }
    if (strEq(promptBuf, "/clear", PROMPT_CAP)) {
        showBanner()
        return true
    }
    if (strEq(promptBuf, "/help", PROMPT_CAP)) {
        showHelp()
        return true
    }
    if (strStartsWith(promptBuf, "/url ", PROMPT_CAP)) {
        strCopy(urlBuf, slice(promptBuf, 5), URL_CAP)
        strTrim(urlBuf, URL_CAP)
        showConfig()
        return true
    }
    if (strStartsWith(promptBuf, "/model ", PROMPT_CAP)) {
        strCopy(modelBuf, slice(promptBuf, 7), MODEL_CAP)
        strTrim(modelBuf, MODEL_CAP)
        showConfig()
        return true
    }
    if (strEq(promptBuf, "/key", PROMPT_CAP)) {
        strClear(authBuf, AUTH_CAP)
        chrout(Petscii.YELLOW)
        println("auth disabled.")
        return true
    }
    if (strStartsWith(promptBuf, "/key ", PROMPT_CAP)) {
        setAuthKey(slice(promptBuf, 5), PROMPT_CAP - 5)
        return true
    }
    chrout(Petscii.PINK)
    println("unknown command. type /help")
    return true
}

fun main() {
    borderColor = Color.BLACK
    backgroundColor0 = Color.BLACK
    chrout(Petscii.CHARSET_LOWER_UPPER)

    strCopy(urlBuf, DEFAULT_URL, URL_CAP)
    strCopy(modelBuf, DEFAULT_MODEL, MODEL_CAP)
    strClear(authBuf, AUTH_CAP)

    showBanner()

    while (true) {
        chrout(Petscii.WHITE)
        print("you> ")
        val len: uword = inputLine(promptBuf, PROMPT_CAP)
        if (len == 0) {
            continue
        }
        if (promptBuf[0] == '/') {
            if (!handleSlashCommand()) {
                break
            }
            continue
        }
        sendChatRequest()
        chrout(Petscii.RETURN)
    }

    chrout(Petscii.YELLOW)
    println("bye.")
    while (true) {}
}
