package c64.kernal

// C64 KERNAL routines. Each is a fixed-address function: the wrapper `jsr`s
// to the address with the parameters in their declared registers, and (when a
// return type is declared) reads the result back from the named register. A
// pair lists its registers low byte first: CPU.AX = A low / X high, CPU.XY =
// X low / Y high.
//
// v1 limitations (see REFERENCE.md, "ROM calls"):
// - An error signalled only by the Carry flag is returned as `bool` (the
//   Carry bit itself). Where the kernal leaves a status byte, check READST.
// - Dual-mode routines (MEMBOT, MEMTOP, PLOT) select read vs set with the
//   Carry flag, which v1 cannot set; they are declared for the READ mode.

// --- I/O status and file control ---

// READST ($FFB7): the current I/O status word in A.
fun readst^0xffb7(): ubyte^CPU.A

// SETLFS ($FFBA): set the logical file number, device, and secondary
// address for the next open.
fun setlfs^0xffba(lfn: ubyte^CPU.A, dev: ubyte^CPU.X, sa: ubyte^CPU.Y)

// SETNAM ($FFBD): set the filename length (A) and address (X low / Y high).
fun setnam^0xffbd(len: ubyte^CPU.A, name: uword^CPU.XY)

// SECOND ($FF93): set the secondary address (must be ORed with $60).
fun second^0xff93(sa: ubyte^CPU.A)

// KOPEN ($FFC0): open file configured by SETLFS/SETNAM/SECOND. Returns
// the Carry error bit directly: false on success (Carry clear), true on
// error (Carry set). Named `kopen` to keep `open` clear. The 1-parameter
// overload captures the Carry error status in `err` and returns the
// KERNAL error code from A.
fun kopen^0xffc0(): bool
fun kopen^0xffc0(out err: bool^CPU.C): ubyte^CPU.A

// CLOSE ($FFC3): close the logical file. Returns the Carry error bit:
// false on success (Carry clear), true on error (Carry set).
fun close^0xffc3(lfn: ubyte^CPU.A): bool

// CLRCHN ($FFCC): close the input and output channels.
fun clrchn^0xffcc()

// CHKIN ($FFC6): set the logical file as the input channel. Returns the
// error code from A (valid when Carry is set). The 2-parameter overload
// captures the Carry error status in `err`.
fun chkin^0xffc6(lfn: ubyte^CPU.X): ubyte^CPU.A
fun chkin^0xffc6(lfn: ubyte^CPU.X, out err: bool^CPU.C): ubyte^CPU.A

// CHKOUT ($FFC9): set the logical file as the output channel. Returns the
// error code from A (valid when Carry is set).
fun chkout^0xffc9(lfn: ubyte^CPU.X): ubyte^CPU.A
fun chkout^0xffc9(lfn: ubyte^CPU.X, out err: bool^CPU.C): ubyte^CPU.A

// CHRIN ($FFCF): the next character from the input channel in A.
fun chrin^0xffcf(): ubyte^CPU.A

// CHROUT ($FFD2): output the byte in A as a character. Status via READST.
fun chrout^0xffd2(c: ubyte^CPU.A)

// CIOUT ($FFA8): transmit the byte in A over the serial bus. Status via
// READST.
fun ciout^0xffa8(c: ubyte^CPU.A)

// ACPTR ($FFA5): the data byte received from the serial bus in A. Error
// status via READST.
fun acptr^0xffa5(): ubyte^CPU.A

// LISTEN ($FFB1): command the device to listen. Status via READST.
fun listen^0xffb1(dev: ubyte^CPU.A)

// TALK ($FFB4): command the device to talk. Status via READST.
fun talk^0xffb4(dev: ubyte^CPU.A)

// TKSA ($FF96): set the secondary address after TALK. Status via READST.
fun tksa^0xff96(sa: ubyte^CPU.A)

// UNLSN ($FFAE): unlisten. Status via READST.
fun unlsn^0xffae()

// UNTALK ($FFAB): untalk. Status via READST.
fun untalk^0xffab()

// LOAD ($FFD5): load the file configured by SETLFS/SETNAM/SECOND. Status
// via READST.
fun load^0xffd5()

// SAVE ($FFD8): save from the page in A to the address in X:Y. Returns the
// Carry error bit: false on success (Carry clear), true on error (Carry set).
fun save^0xffd8(start: ubyte^CPU.A, endLo: ubyte^CPU.X, endHi: ubyte^CPU.Y): bool

// --- Memory ---

// MEMBOT ($FF9C): read (`read = true`, Carry set) or set (`read = false`,
// Carry clear) the bottom of memory, X low / Y high.
fun membot^0xff9c(): uword^CPU.XY
fun membot^0xff9c(read: bool^CPU.C, addr: uword^CPU.XY): uword^CPU.XY

// MEMTOP ($FF99): read (`read = true`, Carry set) or set (`read = false`,
// Carry clear) the top of memory, X low / Y high.
fun memtop^0xff99(): uword^CPU.XY
fun memtop^0xff99(read: bool^CPU.C, addr: uword^CPU.XY): uword^CPU.XY

// RAMTAS ($FF87): set the top of RAM / start of the tape area. No value.
fun ramtas^0xff87()

// IOBASE ($FFF3): the I/O base address, X low / Y high ($DC00 on a C64).
fun iobase^0xfff3(): uword^CPU.XY

// IOINIT ($FF84): initialise the I/O area. No value.
fun ioinit^0xff84()

// CINT ($FF81): initialise the machine (interrupts, clocks, I/O). No value.
fun cint^0xff81()

// CLALL ($FFE7): close all open files. No value.
fun clall^0xffe7()

// --- Screen and keyboard ---

// SCREEN ($FFED): the screen size, X = columns / Y = rows (40 x 25).
fun screen^0xffed(): uword^CPU.XY

// PLOT ($FFF0): read (`get = true`, Carry set) or set (`get = false`,
// Carry clear) the cursor position, X = row / Y = column.
fun plot^0xfff0(): uword^CPU.XY
fun plot^0xfff0(get: bool^CPU.C, row: ubyte^CPU.X, col: ubyte^CPU.Y): uword^CPU.XY

// GETIN ($FFE4): a character from the keyboard queue in A, or 0 if empty.
// The input channel must be set with CHKIN.
fun getin^0xffe4(): ubyte^CPU.A

// SCNKEY ($FF9F): poll the keyboard into the keyboard queue. No value.
fun scnkey^0xff9f()

// STOP ($FFE1): 0 in A if the STOP key is not pressed, non-zero if it is.
fun stop^0xffe1(): ubyte^CPU.A

// --- Timing ---

// RDTIM ($FFDE): the jiffy clock (24 bits: A low, X middle, Y high). The
// 1-parameter overload captures the high byte (Y) in `hi`.
fun rdtim^0xffde(): uword^CPU.AX
fun rdtim^0xffde(out hi: ubyte^CPU.Y): uword^CPU.AX

// SETTIM ($FFDB): set the jiffy clock to the 16-bit value in A (high) : X
// (low).
fun settim^0xffdb(hi: ubyte^CPU.A, lo: ubyte^CPU.X)

// UDTIM ($FFEA): advance the jiffy clock to the next frame. No value.
fun udtim^0xffea()

// --- Misc ---

// SETMSG ($FF90): set the control/error message flags.
fun setmsg^0xff90(flags: ubyte^CPU.A)

