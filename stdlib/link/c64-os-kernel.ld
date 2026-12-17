/* C64 REU-backed multitasking OS resident kernel linker script.
 *
 * Memory layout:
 *   $0002-$0021  LLVM-MOS imaginary registers __rc0..__rc31 (swapped per task)
 *   $0022-$004F  Kernel .zp.data, .zp.bss, .zp.noinit (46 bytes)
 *   $0050-$008F  Process-private zero page (owned by process images)
 *   $0090-$00FA  KERNAL ZP (preserved when $01 = $36)
 *   $00FB-$00FE  Unswapped OS switcher scratch (4 Commodore-reserved user ZP bytes)
 *   $0100-$01FF  Hardware 6502 stack (active slice swapped per task)
 *   $02A7-$02A8  Unswapped OS switcher temp A/P save (free page-2 RAM)
 *   $0801-$08FF  BASIC header + boot
 *   $0900-$097F  Fixed syscall jump table (.kernel_syscalls, 42 x 3-byte entries)
 *   $0980-$4FFF  Resident kernel code, rodata, data, bss, noinit, system tasks
 *   $5000-$C7FF  Process window (swapped per process, not part of this image)
 *   $C800-$CFFF  Active task soft stack (2 KiB, growing down from $D000)
 *   $D000-$DFFF  VIC-II / SID / CIA / REU I/O
 *   $E000-$FFFF  KERNAL ROM ($01 = $36)
 */

__basic_zp_start = 0x0002;
__basic_zp_end = 0x0050;

__rc0 = __basic_zp_start;
INCLUDE imag-regs.ld

__basic_zp_size = __basic_zp_end - __basic_zp_start;
__os_proc_zp_start = 0x0050;
__os_proc_zp_size = 0x0040;
__os_proc_window_base = 0x5000;
__os_proc_window_end = 0xC800;
__os_proc_min_bank = 2;
__kernel_syscalls_start = 0x0900;
__kernel_text_start = 0x0980;

MEMORY {
    zp       : ORIGIN = __rc31 + 1, LENGTH = __basic_zp_end - (__rc31 + 1)
    ram (rw) : ORIGIN = 0x0801, LENGTH = 0x47FF
}

INPUT(basic-header.o)
INPUT(unmap-basic.o)

REGION_ALIAS("c_readonly", ram)
REGION_ALIAS("c_writeable", ram)

SECTIONS {
    .basic_header : { *(.basic_header) }

    INCLUDE zp-data.ld
    INCLUDE zp-bss.ld

    .zp (NOLOAD) : {
        __zp_noinit_start = .;
        INCLUDE zp-noinit-sections.ld
        __zp_noinit_end = .;
    } >zp
    __zp_noinit_size = __zp_noinit_end - __zp_noinit_start;

    .kernel_syscalls 0x0900 : {
        KEEP(*(.kernel_syscalls))
        . = 0x0980;
        __kernel_syscalls_end = .;
    } >ram
    ASSERT(__kernel_syscalls_end == 0x0980, "syscall table overflows $0900-$097F")

    INCLUDE text.ld
    INCLUDE rodata.ld
    INCLUDE data.ld
    INCLUDE bss.ld

    .noinit (NOLOAD) : {
        __noinit_start = .;
        *(.noinit .noinit.* NULL INIT ZPSAVE)
        __noinit_end = .;
        __heap_start = ALIGN(., 2);
    } >c_writeable
    __noinit_size = __noinit_end - __noinit_start;
}

__stack = 0xD000;

OUTPUT_FORMAT {
    SHORT(ORIGIN(ram))
    TRIM(ram)
}
