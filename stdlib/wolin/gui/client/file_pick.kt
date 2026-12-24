package wolin.gui

import c64.reu.*
import wolin.os.*

// Shared protocol for the standalone `PICKER` .wproc.
//
// Bank 0 request/result blocks:
//   [0..1]  'F','P' magic
//   [2]     status (result only: FILE_REQ_ACCEPT/CANCEL)
//   [2]     mode   (request only: FILE_REQ_OPEN/FILE_REQ_SAVE)
//   [3]     IEC device (8..30)
//   [4]     filename byte length (<= FILE_PICK_MAX_NAME)
//   [5..52] filename bytes (ASCII/UTF-8, no NUL required)
//
// The request and result blocks are staged through $0300 under the GUI batch
// lock and copied to/from Bank 0:$7E00/$7E40 with direct REU DMA (`swapOut`/
// `swapIn` disable IRQs for the transfer; the batch mutex protects $0300).

const val FILE_REQ_OPEN: ubyte = 0
const val FILE_REQ_SAVE: ubyte = 1

const val FILE_REQ_NONE: ubyte = 0
const val FILE_REQ_CHANGED: ubyte = 1
const val FILE_REQ_ACCEPT: ubyte = 2
const val FILE_REQ_CANCEL: ubyte = 3
const val FILE_REQ_ERROR: ubyte = 4

const val FILE_PICK_MAX_NAME: ubyte = 48
const val FILE_PICK_MAGIC_0: ubyte = 0x46 // 'F'
const val FILE_PICK_MAGIC_1: ubyte = 0x50 // 'P'

const val FILE_PICK_BLOCK_REQ: ubyte = 0
const val FILE_PICK_BLOCK_RES: ubyte = 1

@section(".bss") var filePickLastDevice: ubyte
@section(".bss") var filePickLastLen: ubyte
@section(".bss") private var filePickPathBuf: ubyte[128]

private noinline fun filePickZeroBlock(var block: ubyte[]) {
    var i: ubyte = 0
    while (i < GUI_FILE_PICK_BLOCK_SIZE) {
        block[i] = 0
        i++
    }
}

noinline fun filePickStoreBlock(which: ubyte, src: ubyte[], len: ubyte): ubyte {
    if (len == 0 || len > GUI_FILE_PICK_BLOCK_SIZE) return 1
    val off: uword = if (which == FILE_PICK_BLOCK_REQ) GUI_FILE_PICK_REQ_REU_OFF else GUI_FILE_PICK_RES_REU_OFF
    withBatch {
        var i: ubyte = 0
        while (i < len) {
            guiSysBatchBuf[i.toUword()] = src[i]
            i++
        }
        // `swapOut` disables IRQs for the DMA; the batch mutex protects $0300.
        swapOut(0x0300, udword(0, off), len.toUword())
    }
    return 0
}

noinline fun filePickLoadBlock(which: ubyte, var dst: ubyte[], len: ubyte): ubyte {
    if (len == 0 || len > GUI_FILE_PICK_BLOCK_SIZE) return 1
    val off: uword = if (which == FILE_PICK_BLOCK_REQ) GUI_FILE_PICK_REQ_REU_OFF else GUI_FILE_PICK_RES_REU_OFF
    withBatch {
        swapIn(0x0300, udword(0, off), len.toUword())
        var i: ubyte = 0
        while (i < len) {
            dst[i] = guiSysBatchBuf[i.toUword()]
            i++
        }
    }
    return 0
}

noinline fun filePickLaunch(
    mode: ubyte,
    device: ubyte,
    nameBuf: ubyte[],
    nameLen: ubyte,
    bootDev: ubyte
): uword {
    var block: ubyte[64]
    filePickZeroBlock(block)
    block[0] = FILE_PICK_MAGIC_0
    block[1] = FILE_PICK_MAGIC_1
    block[2] = mode
    block[3] = device
    var n: ubyte = nameLen
    if (n > FILE_PICK_MAX_NAME) n = FILE_PICK_MAX_NAME
    block[4] = n
    var i: ubyte = 0
    while (i < n) {
        block[(5 + i).toUbyte()] = nameBuf[i]
        i++
    }
    if (filePickStoreBlock(FILE_PICK_BLOCK_REQ, block, GUI_FILE_PICK_BLOCK_SIZE) != 0) {
        return 0xffff
    }

    // Invalidate any previous result before starting the picker.
    filePickZeroBlock(block)
    if (filePickStoreBlock(FILE_PICK_BLOCK_RES, block, GUI_FILE_PICK_BLOCK_SIZE) != 0) {
        return 0xffff
    }

    val launchDev: ubyte = if (bootDev >= 8 && bootDev <= 30) bootDev else 8

    val blen: ubyte = iecReadBootPath(filePickPathBuf, 120)
    val plen: ubyte = iecPathAppendStr(filePickPathBuf, blen, a"PICKER", 127)
    return iecStageExec(launchDev, 2, filePickPathBuf, plen)
}

noinline fun filePickPublishResult(
    status: ubyte,
    device: ubyte,
    nameBuf: ubyte[],
    nameLen: ubyte
): bool {
    var block: ubyte[64]
    filePickZeroBlock(block)
    block[0] = FILE_PICK_MAGIC_0
    block[1] = FILE_PICK_MAGIC_1
    block[2] = status
    block[3] = device
    var n: ubyte = nameLen
    if (n > FILE_PICK_MAX_NAME) n = FILE_PICK_MAX_NAME
    if (status != FILE_REQ_ACCEPT) n = 0
    block[4] = n
    var i: ubyte = 0
    while (i < n) {
        block[(5 + i).toUbyte()] = nameBuf[i]
        i++
    }
    return filePickStoreBlock(FILE_PICK_BLOCK_RES, block, GUI_FILE_PICK_BLOCK_SIZE) == 0
}

// Launch `PICKER`, wait for its result, and copy the accepted name into
// `outName` (NUL terminated). Returns FILE_REQ_ACCEPT, FILE_REQ_CANCEL, or
// FILE_REQ_ERROR when the picker could not be launched.
noinline fun filePickRun(
    mode: ubyte,
    device: ubyte,
    nameBuf: ubyte[],
    nameLen: ubyte,
    bootDev: ubyte,
    var outName: ubyte[],
    maxName: ubyte
): ubyte {
    filePickLastDevice = device
    filePickLastLen = 0

    val launch: uword = filePickLaunch(mode, device, nameBuf, nameLen, bootDev)
    val tid: ubyte = launch.lo
    if (tid == 0xff) {
        return FILE_REQ_ERROR
    }

    var block: ubyte[64]
    while (true) {
        val st: ubyte = filePickLoadBlock(FILE_PICK_BLOCK_RES, block, GUI_FILE_PICK_BLOCK_SIZE)
        if (st == 0 && block[0] == FILE_PICK_MAGIC_0 && block[1] == FILE_PICK_MAGIC_1) {
            val status: ubyte = block[2]
            val dev: ubyte = block[3]
            val rawLen: ubyte = block[4]
            var n: ubyte = rawLen
            if (n > FILE_PICK_MAX_NAME) n = FILE_PICK_MAX_NAME
            if (n > maxName) n = maxName
            filePickLastDevice = dev
            filePickLastLen = 0
            if (status == FILE_REQ_ACCEPT) {
                var i: ubyte = 0
                while (i < n) {
                    outName[i] = block[(5 + i).toUbyte()]
                    i++
                }
                outName[n] = 0
                filePickLastLen = n
            }
            return status
        }
        val info: uword = sysGuiTaskInfo(tid)
        if ((info.lo & 0x0f) == 0) {
            // Picker exited without publishing a result (crash/early close).
            return FILE_REQ_CANCEL
        }
        sysSleep(2)
    }
    return FILE_REQ_CANCEL
}
