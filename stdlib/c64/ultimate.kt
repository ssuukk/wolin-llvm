package c64.ultimate

// Ultimate 64 / Ultimate 64 Elite-II turbo control registers.
//
// The registers are only decoded when the Turbo Mode selector in the
// Ultimate menu is set to `U64 Turbo Registers` or `Turbo Enable Bit`; with
// any other selection they read back as $FF. The selector itself is not
// readable. Register support requires firmware 1.33 or later.
//
// Each name is a fixed-address `ubyte` window on one register: a read
// fetches the register, a write stores it. The bit assignments follow the
// Ultimate documentation, "Turbo mode settings".

// U64 turbo control ($d031), available in `U64 Turbo Registers` and
// `Turbo Enable Bit` modes.
//
// Bits 0-3 are the CPU speed index (see TurboSpeedU64 for a U64 and
// TurboSpeedU64E2 for an Elite-II; the two tables differ above 4 MHz).
// Bit 7 selects the badline timing: 0 keeps badlines, 1 disables them.
// Bits 4-6 are unused.
//
// The CPU and memory subsystem run at 48 MHz (U64) or 64 MHz (Elite-II);
// the speed index only selects how many of its time slots the CPU gets.
// The VIC still takes its slots, and disabling badlines does not change the
// BA signal on the cartridge port, so cartridge and SID-socket accesses
// remain subject to the normal badline limits.
var turboControl: ubyte^0xd031

// Turbo enable bit ($d030), available only in `Turbo Enable Bit` mode.
//
// Write bit 0: 0 selects 1 MHz with badlines, 1 uses the settings from the
// menu (see TurboEnableWrite). Read bit 0: 0 means turbo is off, 1 means
// turbo is on (see TurboEnableRead). The other bits are unused.
var turboEnableBit: ubyte^0xd030

// C128 VIC-IIe keyboard extra lines register ($D02F). Used only to detect a
// C128/C128D in C64 mode before touching $D030, which is the C128 2 MHz
// clock-speed register (bit 0) and blanks the VIC display when set.
var vicKeyboardLines: ubyte^0xd02f

// SuperCPU-compatible software speed select, normal ($d07a); write-only,
// and only decoded in the `U64 Turbo Registers` and `Turbo Enable Bit`
// modes. Writing any value selects normal speed.
var softwareSpeedSelectNormal: ubyte^0xd07a

// SuperCPU-compatible software speed select, turbo ($d07b); write-only,
// and only decoded in the `U64 Turbo Registers` and `Turbo Enable Bit`
// modes. Writing any value selects the SuperCPU turbo speed (20 MHz).
var softwareSpeedSelectTurbo: ubyte^0xd07b

// SuperCPU mode detect register ($d0bc); read-only, and only decoded when
// separately enabled in the menu. The Ultimate documentation does not
// define the bits it returns.
val superCpuModeDetect: ubyte^0xd0bc

// --- Enums ---

// The bits of turboControl ($d031): bit 7 is the badline timing, bits 3-0
// are the speed index.
//
// Badline timing is active low in the sense that bit 7 clear means badlines
// are enabled. Combine one value from either enum with
// `|`: `turboControl = TurboSpeedU64.MHZ_48 | TurboBadline.DISABLED`.
enum TurboBadline {
    ENABLED = 0x00,
    DISABLED = 0x80
}

// The speed index of turboControl ($d031) on an Ultimate 64: the value in
// bits 3-0 selects 1-48 MHz.
enum TurboSpeedU64 {
    MHZ_1 = 0,
    MHZ_2 = 1,
    MHZ_3 = 2,
    MHZ_4 = 3,
    MHZ_5 = 4,
    MHZ_6 = 5,
    MHZ_8 = 6,
    MHZ_10 = 7,
    MHZ_12 = 8,
    MHZ_14 = 9,
    MHZ_16 = 10,
    MHZ_20 = 11,
    MHZ_24 = 12,
    MHZ_32 = 13,
    MHZ_40 = 14,
    MHZ_48 = 15
}

// The speed index of turboControl ($d031) on an Ultimate 64 Elite-II: the
// value in bits 3-0 selects 1-64 MHz. The table differs from TurboSpeedU64
// from index 4 up, so pick the one that matches the machine.
enum TurboSpeedU64E2 {
    MHZ_1 = 0,
    MHZ_2 = 1,
    MHZ_3 = 2,
    MHZ_4 = 3,
    MHZ_6 = 4,
    MHZ_8 = 5,
    MHZ_10 = 6,
    MHZ_12 = 7,
    MHZ_14 = 8,
    MHZ_16 = 9,
    MHZ_20 = 10,
    MHZ_24 = 11,
    MHZ_32 = 12,
    MHZ_40 = 13,
    MHZ_48 = 14,
    MHZ_64 = 15
}

// The values written to bit 0 of turboEnableBit ($d030).
enum TurboEnableWrite {
    SLOW = 0x00,
    MENU = 0x01
}

// The values read from bit 0 of turboEnableBit ($d030).
enum TurboEnableRead {
    OFF = 0x00,
    ON = 0x01
}

// --- Helpers ---

// Set the CPU speed and the badline timing with one write to turboControl.
//
// [speed] is a TurboSpeedU64 or TurboSpeedU64E2 value for the machine in
// use; [badline] selects whether badline timing stays enabled.
fun setTurbo(speed: ubyte, badline: TurboBadline = TurboBadline.DISABLED) {
    turboControl = speed | badline
}

// True on a C128/C128D (C64 or C128 mode): $D02F and $D030 are both readable
// VIC-IIe registers there and retain written zero bits; on a C64 both read
// $FF. On a U64 in Turbo Enable Bit mode $D030 is non-FF but $D02F stays $FF.
fun isC128(): bool {
    val saved2f: ubyte = vicKeyboardLines
    val saved30: ubyte = turboEnableBit
    turboEnableBit = 0
    vicKeyboardLines = 0
    val r30: ubyte = turboEnableBit
    val r2f: ubyte = vicKeyboardLines
    vicKeyboardLines = saved2f
    if (r30 != 0xff && r2f != 0xff) {
        // C128 detected: leave $D030 bit 0 clear (1 MHz) so the VIC stays visible.
        turboEnableBit = saved30 & 0xfe
        return true
    }
    turboEnableBit = saved30
    return false
}
