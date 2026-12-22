/* C64 no-KERNAL hires graphical OS resident kernel linker script.
 *
 * Memory layout ($01 = $35: BASIC and KERNAL ROMs permanently unmapped):
 *   $0002-$0021  LLVM-MOS imaginary registers __rc0..__rc31 (swapped per task)
 *   $0022-$007F  Resident kernel/GUI .zp.data, .zp.bss, .zp.noinit (94 bytes)
 *   $0080-$00F9  Process-private zero page (122 bytes, swapped per process)
 *   $00FB-$00FE  Unswapped OS switcher scratch
 *   $0100-$01FF  Hardware 6502 stack (active slice swapped per task)
 *   $0200-$07FF  Resident input state, syscall scratch, GUI cmd batch, event queues
 *   $0801-$08FF  BASIC boot header + crt0
 *   $0900-$092F  Fixed OS syscall jump table (.kernel_syscalls, 16 vectors)
 *   $0930-$097F  Fixed GUI/IO syscall jump table (.gui_syscalls, 26 vectors)
 *   $0980-$5CFF  Resident microkernel, Input Driver, Cursor, Event Queues, I/O service
 *   $5D00-$5FFF  Fixed 768-byte resident mouse driver slot (WMD1)
 *   $6000-$BFFF  Contiguous process window (24 KiB: Bank 5 gui_server + Banks 6+ apps)
 *   $C000-$C3FF  VIC Bank 3 hires screen matrix (40x25 colors + sprite ptrs)
 *   $C400-$C7FF  VIC Bank 3 hardware sprite shapes (16 x 64 B)
 *   $C800-$CFFF  Active task soft stack (2 KiB, growing down from $D000)
 *   $D000-$DFFF  VIC-II / SID / CIA / REU / U64 I/O
 *   $E000-$FF3F  VIC Bank 3 hires bitmap (320x200, direct CPU R/W)
 *   $FFFA-$FFFF  Hardware NMI / RESET / IRQ vectors
 */

__basic_zp_start = 0x0002;
__basic_zp_end = 0x0080;

__rc0 = __basic_zp_start;
INCLUDE imag-regs.ld

__basic_zp_size = __basic_zp_end - __basic_zp_start;
__os_proc_zp_start = 0x0080;
__os_proc_zp_size = 0x007A;
__os_proc_window_base = 0x6000;
__os_proc_window_end = 0xC000;
__os_proc_min_bank = 5;
__kernel_syscalls_start = 0x0900;
__gui_syscalls_start = 0x0930;
__kernel_text_start = 0x0980;
__gui_screen_start = 0xC000;
__gui_sprites_start = 0xC400;
__gui_bitmap_start = 0xE000;
__gui_mouse_drv_start = 0x5D00;
__gui_mouse_drv_end = 0x6000;

MEMORY {
    zp       : ORIGIN = __rc31 + 1, LENGTH = __basic_zp_end - (__rc31 + 1)
    ram (rw) : ORIGIN = 0x0801, LENGTH = 0x54FF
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
        ASSERT(. <= 0x0930, "kernel syscall table overflows $0900-$092F")
        . = 0x0930;
        KEEP(*(.gui_syscalls))
        ASSERT(. <= 0x0980, "GUI syscall table overflows $0930-$097F")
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
