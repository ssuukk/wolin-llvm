package c64.reu

// Commodore RAM Expansion Unit (1700 / 1764 / 1750 and compatible) control
// registers at $df00-$df0a, plus DMA helpers for moving memory between C64
// RAM and the REU.
//
// The RAM Expansion Controller (REC) runs a transfer during the store into
// the command register. The CPU is halted for the whole transfer, so the
// command has finished when that store returns and no status polling is
// needed.
//
// reuTransferLength is the hardware length: 0 means 65536 bytes. A transfer
// that runs past $ffff wraps to $0000 in C64 RAM; one that runs past the end
// of the installed REU wraps to REU address 0.
//
// All commands here execute immediately (command bit 4 set) and let the
// address registers advance to the byte after the block. Exceptions are
// `fill`, which fixes the REU address, and the FIX_* values in
// ReuAddressControl.

// --- Registers, $df00-$df0a ---

// Status register (read-only): bit 7 interrupt pending, 6 end of block,
// 5 fault (compare found a difference), 4 size (1 = 256 KiB), 3-0 version.
// Reading clears the interrupt and fault flags.
val reuStatus: ubyte^0xdf00

// Command register. Writing runs the command; see ReuCommand.
var reuCommand: ubyte^0xdf01

// C64 base address, low byte then high byte.
var reuC64Base: uword^0xdf02

// REU base address: low and high offset, then the 64 KiB bank number.
// Only the bits the installed RAM needs are decoded; larger REUs use more
// bank bits.
var reuBaseLow: ubyte^0xdf04
var reuBaseHigh: ubyte^0xdf05
var reuBaseBank: ubyte^0xdf06

// Transfer length in bytes; 0 means 65536.
var reuTransferLength: uword^0xdf07

// Interrupt mask: bit 7 enable, 6 end-of-block, 5 verify error. Interrupts
// are pointless here because the CPU is halted for the whole transfer.
var reuInterruptMask: ubyte^0xdf09

// Address control: bit 7 fixes the C64 address, bit 6 fixes the REU address.
// Bits 5-0 are unused and read back as 1. See ReuAddressControl.
var reuAddressControl: ubyte^0xdf0a

// --- Enums ---

// Command register values: bit 7 executes, bit 4 starts immediately, and
// bits 1-0 select the transfer direction.
enum ReuCommand {
    STASH = 0x90,   // C64 RAM -> REU
    FETCH = 0x91,   // REU -> C64 RAM
    SWAP = 0x92,    // exchange C64 RAM and REU
    COMPARE = 0x93  // compare, setting the fault bit on a difference
}

// The address-control values. A fixed address makes the REC reuse the same
// byte instead of walking through memory.
enum ReuAddressControl {
    COUNT_BOTH = 0x3f,
    FIX_REU = 0x7f,
    FIX_C64 = 0xbf,
    FIX_BOTH = 0xff
}

// --- Staging area ---

// REU address used as scratch by `fill` and `copy`. The default is the
// start of bank 0.
//
// `fill` writes one byte there. `copy` uses `length` bytes, up to 64 KiB,
// so the area from reuScratch must be free for that many bytes. Set this
// before the first call when the REU already holds data at the default.
var reuScratch: udword = 0x000000

private var reuIrqMask: bool^CPU.I

// --- Helpers ---

// Set the three REU base-address registers. The low 24 bits of reuAddr are
// used; higher bits are ignored by the REC.
fun setReuAddress(reuAddr: udword) {
    reuBaseLow = reuAddr.lo.lo
    reuBaseHigh = reuAddr.lo.hi
    reuBaseBank = reuAddr.hi.toUbyte()
}

// Run one DMA command after loading both base addresses and the length.
// This is the primitive the named helpers use; it is also the way to run
// ReuCommand.SWAP or ReuCommand.COMPARE.
noinline fun transfer(c64Addr: uword, reuAddr: udword, length: uword, command: ReuCommand) {
    val savedI: bool = reuIrqMask
    reuIrqMask = true
    defer { reuIrqMask = savedI }
    asm("") // the DMA reads the caller's memory: finish those writes first
    reuAddressControl = ReuAddressControl.COUNT_BOTH
    reuC64Base = c64Addr
    setReuAddress(reuAddr)
    reuTransferLength = length
    reuCommand = command
    asm("") // the DMA wrote memory: later loads must not move before it
}

// Copy `length` bytes from the REU to C64 RAM at c64Addr.
noinline fun swapIn(c64Addr: uword, reuAddr: udword, length: uword) {
    transfer(c64Addr, reuAddr, length, ReuCommand.FETCH)
}

// Copy `length` bytes from C64 RAM at c64Addr to the REU address.
noinline fun swapOut(c64Addr: uword, reuAddr: udword, length: uword) {
    transfer(c64Addr, reuAddr, length, ReuCommand.STASH)
}

// Fill `length` bytes of C64 RAM at c64Addr with `value`, using DMA.
//
// The value is staged in the REU at reuScratch, then the REU address is
// fixed so every transfer cycle reads that same byte.
fun fill(c64Addr: uword, length: uword, value: ubyte) {
    val savedI: bool = reuIrqMask
    reuIrqMask = true
    defer { reuIrqMask = savedI }
    volatile var staged: ubyte = value
    transfer(addrOf(staged), reuScratch, 1, ReuCommand.STASH)
    setReuAddress(reuScratch)
    reuC64Base = c64Addr
    reuAddressControl = ReuAddressControl.FIX_REU
    reuTransferLength = length
    reuCommand = ReuCommand.FETCH
    asm("") // the DMA wrote memory: later loads must not move before it
    reuAddressControl = ReuAddressControl.COUNT_BOTH
}

// Copy `length` bytes from src to dest in C64 RAM, staging the block in the
// REU at reuScratch. DMA makes this much faster than a byte loop.
//
// Because the whole block reaches the REU before it is written back, the
// ranges may overlap: this is also a safe move.
fun copy(dest: uword, src: uword, length: uword) {
    val savedI: bool = reuIrqMask
    reuIrqMask = true
    defer { reuIrqMask = savedI }
    transfer(src, reuScratch, length, ReuCommand.STASH)
    transfer(dest, reuScratch, length, ReuCommand.FETCH)
}
