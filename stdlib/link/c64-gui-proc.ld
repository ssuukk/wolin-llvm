/* C64 no-KERNAL hires graphical OS user process (.wproc) linker script.
 *
 * Memory layout:
 *   $0002-$0021  LLVM-MOS imaginary registers __rc0..__rc31 (swapped per task)
 *   $0080-$00F9  Process-private .zp.data, .zp.bss, .zp.noinit (122 bytes)
 *   $6000-$600F  .wproc header ("WP", flags bit 3 = GUI, bit 4 = REU ext)
 *   $6010-$BFFF  Resident code, rodata, data, bss, noinit (24 KiB max)
 *                When overlays (.ovl0..ovl7) are used, the top of the window
 *                (__ovl_win_base..$BFFF, default $B000-$BFFF = 4 KiB) is
 *                reserved as the shared code-overlay slot.
 *   $C800-$CFFF  Active task soft stack (2 KiB, outside the swapped window)
 *
 * Optional per-process REU extension (loaded at procBank:$C000..$FF7F, 16,256 B max):
 *   .reu_rodata  Static read-only tables/strings directly addressed at $C000+
 *                within procReuBank (read via procReuRead(addrOf(sym), ...)).
 *   .ovl0..ovl7  Up to 8 mutually exclusive code overlays linked at VMA
 *                __ovl_win_base ($B000) and stored contiguously in procBank:$C000+.
 *
 * Output is a PRG-style image: two-byte load address $6000, followed by the
 * resident image ($6000..__proc_load_end), followed immediately by any non-empty
 * REU extension bytes (.reu_rodata + .ovl0..ovl7, length in header bytes 14..15).
 * When no .reu_rodata or .ovl* sections are used, __reu_ext_size == 0 and the
 * output is byte-for-byte identical to a plain .wproc image.
 */

__rc0 = 0x0002;
INCLUDE imag-regs.ld

__proc_zp_start = 0x0080;
__proc_zp_end = 0x00FA;
__proc_header_start = 0x6000;
__proc_ram_limit = DEFINED(__wlib_enabled) ? 0xA000 : 0xC000;
__ovl_win_base = DEFINED(__ovl_win_base_param) ? __ovl_win_base_param : (DEFINED(__wlib_enabled) ? 0x9000 : 0xB000);
__ovl_win_size = __proc_ram_limit - __ovl_win_base;

MEMORY {
    zp         : ORIGIN = 0x0080, LENGTH = 0x007A
    ram (rw)   : ORIGIN = 0x6000, LENGTH = 0x6000
    reu_rodata : ORIGIN = 0xC000, LENGTH = 0x3F80
    ovl0 (rx)  : ORIGIN = __ovl_win_base + 0x010000, LENGTH = __ovl_win_size
    ovl1 (rx)  : ORIGIN = __ovl_win_base + 0x020000, LENGTH = __ovl_win_size
    ovl2 (rx)  : ORIGIN = __ovl_win_base + 0x030000, LENGTH = __ovl_win_size
    ovl3 (rx)  : ORIGIN = __ovl_win_base + 0x040000, LENGTH = __ovl_win_size
    ovl4 (rx)  : ORIGIN = __ovl_win_base + 0x050000, LENGTH = __ovl_win_size
    ovl5 (rx)  : ORIGIN = __ovl_win_base + 0x060000, LENGTH = __ovl_win_size
    ovl6 (rx)  : ORIGIN = __ovl_win_base + 0x070000, LENGTH = __ovl_win_size
    ovl7 (rx)  : ORIGIN = __ovl_win_base + 0x080000, LENGTH = __ovl_win_size
}

REGION_ALIAS("c_readonly", ram)
REGION_ALIAS("c_writeable", ram)

SECTIONS {
    .wproc_header 0x6000 : {
        BYTE(0x57)
        BYTE(0x50)
        BYTE(0x01)
        BYTE(__proc_flags)
        SHORT(_start)
        SHORT(__proc_load_end)
        SHORT(__proc_mem_end)
        SHORT(__zp_data_load_start)
        BYTE(__zp_data_size)
        BYTE(__zp_bss_size)
        SHORT(__reu_ext_size)
        __proc_header_end = .;
    } >ram

    . = 0x6010;
    /DISCARD/ : { *(.init.250) }
    INCLUDE text.ld
    INCLUDE rodata.ld
    INCLUDE zp-data.ld
    INCLUDE data.ld
    __proc_load_end = .;
    . = ALIGN(., 2);

    INCLUDE zp-bss.ld
    .zp (NOLOAD) : {
        __zp_noinit_start = .;
        INCLUDE zp-noinit-sections.ld
        __zp_noinit_end = .;
    } >zp
    __zp_noinit_size = __zp_noinit_end - __zp_noinit_start;

    INCLUDE bss.ld

    .noinit (NOLOAD) : {
        __noinit_start = .;
        *(.noinit .noinit.* NULL INIT ZPSAVE)
        __noinit_end = .;
        __heap_start = ALIGN(., 2);
    } >c_writeable
    __noinit_size = __noinit_end - __noinit_start;

    .reu_rodata 0xC000 : { *(.reu_rodata .reu_rodata.*) } >reu_rodata
    .ovl0 __ovl_win_base + 0x010000 : { *(.ovl0 .ovl0.*) } >ovl0
    .ovl1 __ovl_win_base + 0x020000 : { *(.ovl1 .ovl1.*) } >ovl1
    .ovl2 __ovl_win_base + 0x030000 : { *(.ovl2 .ovl2.*) } >ovl2
    .ovl3 __ovl_win_base + 0x040000 : { *(.ovl3 .ovl3.*) } >ovl3
    .ovl4 __ovl_win_base + 0x050000 : { *(.ovl4 .ovl4.*) } >ovl4
    .ovl5 __ovl_win_base + 0x060000 : { *(.ovl5 .ovl5.*) } >ovl5
    .ovl6 __ovl_win_base + 0x070000 : { *(.ovl6 .ovl6.*) } >ovl6
    .ovl7 __ovl_win_base + 0x080000 : { *(.ovl7 .ovl7.*) } >ovl7

    __ovl0_size = SIZEOF(.ovl0);
    __ovl1_size = SIZEOF(.ovl1);
    __ovl2_size = SIZEOF(.ovl2);
    __ovl3_size = SIZEOF(.ovl3);
    __ovl4_size = SIZEOF(.ovl4);
    __ovl5_size = SIZEOF(.ovl5);
    __ovl6_size = SIZEOF(.ovl6);
    __ovl7_size = SIZEOF(.ovl7);

    __ovl_max01 = MAX(__ovl0_size, __ovl1_size);
    __ovl_max23 = MAX(__ovl2_size, __ovl3_size);
    __ovl_max45 = MAX(__ovl4_size, __ovl5_size);
    __ovl_max67 = MAX(__ovl6_size, __ovl7_size);
    __ovl_max03 = MAX(__ovl_max01, __ovl_max23);
    __ovl_max47 = MAX(__ovl_max45, __ovl_max67);
    __ovl_max_size = MAX(__ovl_max03, __ovl_max47);

    __ovl0_reu_off = 0xC000 + SIZEOF(.reu_rodata);
    __ovl1_reu_off = __ovl0_reu_off + __ovl0_size;
    __ovl2_reu_off = __ovl1_reu_off + __ovl1_size;
    __ovl3_reu_off = __ovl2_reu_off + __ovl2_size;
    __ovl4_reu_off = __ovl3_reu_off + __ovl3_size;
    __ovl5_reu_off = __ovl4_reu_off + __ovl4_size;
    __ovl6_reu_off = __ovl5_reu_off + __ovl5_size;
    __ovl7_reu_off = __ovl6_reu_off + __ovl6_size;
    __reu_ext_end  = __ovl7_reu_off + __ovl7_size;
    __reu_ext_size = __reu_ext_end - 0xC000;

    __proc_flags = 0x08 | (__reu_ext_size > 0 ? 0x10 : 0);
    __proc_mem_end = __ovl_max_size > 0
        ? ALIGN(__ovl_win_base + __ovl_max_size, 256)
        : ALIGN(__noinit_end, 256);

    ASSERT(__ovl_max_size == 0 || __noinit_end <= __ovl_win_base,
           "GUI process resident image overlaps overlay window")
    ASSERT(__proc_mem_end <= __proc_ram_limit, "GUI process exceeds RAM limit ($BFFF, or $9FFF with --wlib)")
    ASSERT(__reu_ext_end <= 0xFF80, "GUI process REU extension exceeds $C000-$FF7F (16,256 B)")
}

NOCROSSREFS(.ovl0 .ovl1 .ovl2 .ovl3 .ovl4 .ovl5 .ovl6 .ovl7)

__stack = 0xD000;

OUTPUT_FORMAT {
    SHORT(ORIGIN(ram))
    TRIM(ram)
    TRIM(reu_rodata)
    TRIM(ovl0)
    TRIM(ovl1)
    TRIM(ovl2)
    TRIM(ovl3)
    TRIM(ovl4)
    TRIM(ovl5)
    TRIM(ovl6)
    TRIM(ovl7)
}
