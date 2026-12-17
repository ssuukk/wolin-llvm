//! Minimal no-KERNAL IEC + JiffyDOS C-ABI bridge for Wolin OS (`--os-gui-kernel`).
//!
//! Selectively adapted from `c64-nokernal` (https://codeberg.org/sbechet/c64-nokernal,
//! MIT License, Copyright (c) 2026 sebastien.bechet).
//!
//! Zero KERNAL ROM usage ($01 = $35), zero heap allocation, zero zero-page
//! ownership. Timing-critical bit-banged byte TX/RX and JiffyDOS fast transfer
//! live in `src/iec.s` and `src/jiffy.s`.

#![no_std]

use core::ptr::{read_volatile, write_volatile};

#[panic_handler]
fn panic(_: &core::panic::PanicInfo) -> ! {
    loop {}
}

// --- Hardware registers (CIA2 $DD00 IEC bus + Timer B, VIC-II $D012/$D015) ---

const CIA2_PRA: *mut u8 = 0xDD00 as *mut u8;
const CIA2_DDRA: *mut u8 = 0xDD02 as *mut u8;
const CIA2_TB_LO: *mut u8 = 0xDD06 as *mut u8;
const CIA2_TB_HI: *mut u8 = 0xDD07 as *mut u8;
const CIA2_CRB: *mut u8 = 0xDD0F as *mut u8;
const CIA_CRB_ONESHOT_GO: u8 = 0x19;

const VIC_RASTER_LOW: *const u8 = 0xD012 as *const u8;
const VIC_SPRITE_ENABLE: *mut u8 = 0xD015 as *mut u8;

const ATN_OUT: u8 = 0x08;
const CLK_OUT: u8 = 0x10;
const DATA_OUT: u8 = 0x20;
const CLK_IN: u8 = 0x40;
const DATA_IN: u8 = 0x80;

const TX_EOI: u8 = 1;
const TX_PROBE: u8 = 2;
const TX_FAST: u8 = 4;

const ATN_RETRIES: u8 = 25;

// Status codes returned to Wolin.
pub const IEC_OK: u8 = 0;
pub const IEC_ERR_NOT_PRESENT: u8 = 1;
pub const IEC_ERR_TIMEOUT: u8 = 2;
pub const IEC_ERR_INTERRUPTED: u8 = 3;

static mut LAST_STATUS: u8 = IEC_OK;
static mut LAST_EOF: u8 = 0;

extern "C" {
    fn mos_irq_save() -> u8;
    fn mos_cli();
    fn c64_iec_in(fast: u8) -> u16;
    fn c64_iec_tx(byte: u8, flags: u8) -> u8;
}

#[inline(always)]
unsafe fn poke(addr: *mut u8, val: u8) {
    write_volatile(addr, val);
}

#[inline(always)]
unsafe fn peek(addr: *const u8) -> u8 {
    read_volatile(addr)
}

#[inline(always)]
unsafe fn critical<R>(f: impl FnOnce() -> R) -> R {
    let was_masked = (mos_irq_save() & 0x04) != 0;
    let r = f();
    if !was_masked {
        mos_cli();
    }
    r
}

#[inline(always)]
unsafe fn pull(mask: u8) {
    poke(CIA2_PRA, peek(CIA2_PRA as *const u8) | mask);
}

#[inline(always)]
unsafe fn release(mask: u8) {
    poke(CIA2_PRA, peek(CIA2_PRA as *const u8) & !mask);
}

unsafe fn timer_start(us: u16) {
    poke(CIA2_TB_LO, (us & 0xFF) as u8);
    poke(CIA2_TB_HI, (us >> 8) as u8);
    poke(CIA2_CRB, CIA_CRB_ONESHOT_GO);
}

#[inline(always)]
unsafe fn timer_expired() -> bool {
    (peek(CIA2_CRB as *const u8) & 0x01) == 0
}

#[inline(never)]
unsafe fn delay_us(us: u16) {
    timer_start(us);
    while !timer_expired() {}
}

#[inline(never)]
unsafe fn wait_line(us: u16, line: u8, high: bool) -> u8 {
    let want = if high { line } else { 0 };
    timer_start(us);
    loop {
        if (peek(CIA2_PRA as *const u8) & line) == want {
            return IEC_OK;
        }
        if timer_expired() {
            return IEC_ERR_TIMEOUT;
        }
    }
}

#[inline(never)]
unsafe fn tx(byte: u8, flags: u8) -> (u8, bool) {
    match c64_iec_tx(byte, flags) {
        0 => (IEC_OK, false),
        1 => (IEC_OK, true),
        3 => (IEC_ERR_INTERRUPTED, false),
        _ => (IEC_ERR_TIMEOUT, false),
    }
}

#[inline(never)]
unsafe fn rx(fast: bool) -> (u8, u8, bool) {
    let r = c64_iec_in(if fast { 1 } else { 0 });
    let byte = (r & 0xFF) as u8;
    match (r >> 8) as u8 {
        0 => (IEC_OK, byte, false),
        1 => (IEC_OK, byte, true),
        3 => (IEC_ERR_INTERRUPTED, byte, false),
        _ => (IEC_ERR_TIMEOUT, byte, false),
    }
}

#[inline(never)]
unsafe fn atn_start() -> u8 {
    let mut attempt: u8 = 0;
    while attempt < ATN_RETRIES {
        // Guard the 1 ms ATN response window against preemptive OS ticks.
        let ok = critical(|| {
            pull(ATN_OUT);
            pull(CLK_OUT);
            release(DATA_OUT);
            if wait_line(1000, DATA_IN, false) == IEC_OK {
                delay_us(1000);
                true
            } else {
                release(ATN_OUT | CLK_OUT);
                false
            }
        });
        if ok {
            return IEC_OK;
        }
        attempt = attempt.wrapping_add(1);
        if attempt < ATN_RETRIES {
            let jitter = ((peek(VIC_RASTER_LOW) & 0x1F) as u16) * 20;
            delay_us(300 + jitter);
        }
    }
    IEC_ERR_NOT_PRESENT
}

#[inline(never)]
unsafe fn attention(cmd: u8) -> (u8, bool) {
    let err = atn_start();
    if err != IEC_OK {
        return (err, false);
    }
    tx(cmd, TX_PROBE)
}

#[inline(never)]
unsafe fn listen_secondary(code: u8) -> u8 {
    let (err, _) = tx(code, TX_PROBE);
    if err != IEC_OK {
        return err;
    }
    release(ATN_OUT);
    delay_us(20);
    IEC_OK
}

#[inline(never)]
unsafe fn talk_secondary(code: u8) -> u8 {
    let (err, _) = tx(code, TX_PROBE);
    if err != IEC_OK {
        return err;
    }
    critical(|| {
        pull(DATA_OUT);
        release(ATN_OUT);
        release(CLK_OUT);
        if wait_line(5000, CLK_IN, false) == IEC_OK {
            IEC_OK
        } else {
            IEC_ERR_NOT_PRESENT
        }
    })
}

#[inline(never)]
unsafe fn bus_idle(cmd: u8) -> u8 {
    let err = atn_start();
    if err != IEC_OK {
        release(ATN_OUT | CLK_OUT | DATA_OUT);
        return err;
    }
    let (err2, _) = tx(cmd, TX_PROBE);
    release(ATN_OUT);
    delay_us(20);
    release(CLK_OUT | DATA_OUT);
    err2
}

#[inline(never)]
unsafe fn listen_send(device: u8, sa_code: u8, data_addr: u16, data_len: u16, eoi_last: bool) -> u8 {
    let (err, fast) = attention(0x20 | (device & 0x1F));
    if err != IEC_OK {
        if err != IEC_ERR_NOT_PRESENT {
            let _ = bus_idle(0x3F);
        }
        return err;
    }
    let mut res = listen_secondary(sa_code);
    if res == IEC_OK && data_len > 0 {
        let mode = if fast { TX_FAST } else { 0 };
        let sprites = peek(VIC_SPRITE_ENABLE as *const u8);
        if fast {
            poke(VIC_SPRITE_ENABLE, 0);
        }
        let ptr = data_addr as *const u8;
        let last = data_len - 1;
        let mut i: u16 = 0;
        while i < data_len {
            let b = read_volatile(ptr.add(i as usize));
            let flags = mode | if eoi_last && i == last { TX_EOI } else { 0 };
            let (tx_err, _) = tx(b, flags);
            if tx_err != IEC_OK {
                res = tx_err;
                break;
            }
            i += 1;
        }
        poke(VIC_SPRITE_ENABLE, sprites);
    }
    let unl = bus_idle(0x3F);
    if res != IEC_OK { res } else { unl }
}

// --- Public C-ABI exports linked by Wolin via --rust-archive / --rust-map ---

#[no_mangle]
pub unsafe extern "C" fn iec_init() {
    poke(CIA2_DDRA, 0x3F); // bits 0-5 outputs (preserves VIC bank bits 0-1), 6-7 inputs
    release(ATN_OUT | CLK_OUT | DATA_OUT);
    LAST_STATUS = IEC_OK;
    LAST_EOF = 0;
}

#[no_mangle]
pub unsafe extern "C" fn iec_any_device() -> u8 {
    let ok = atn_start() == IEC_OK;
    release(ATN_OUT | CLK_OUT | DATA_OUT);
    if ok { 1 } else { 0 }
}

#[no_mangle]
pub unsafe extern "C" fn iec_open(device: u8, channel: u8, name_addr: u16, name_len: u8) -> u8 {
    let err = listen_send(device, 0xF0 | (channel & 0x0F), name_addr, name_len as u16, true);
    LAST_STATUS = err;
    LAST_EOF = 0;
    err
}

#[no_mangle]
pub unsafe extern "C" fn iec_close(device: u8, channel: u8) -> u8 {
    let err = listen_send(device, 0xE0 | (channel & 0x0F), 0, 0, false);
    LAST_STATUS = err;
    err
}

#[no_mangle]
pub unsafe extern "C" fn iec_write(
    device: u8,
    channel: u8,
    data_addr: u16,
    data_len: u16,
    eoi_last: u8,
) -> u8 {
    if data_len == 0 {
        LAST_STATUS = IEC_OK;
        return IEC_OK;
    }
    let err = listen_send(device, 0x60 | (channel & 0x0F), data_addr, data_len, eoi_last != 0);
    LAST_STATUS = err;
    err
}

#[no_mangle]
pub unsafe extern "C" fn iec_read(
    device: u8,
    channel: u8,
    dst_addr: u16,
    max_len: u16,
) -> u16 {
    LAST_EOF = 0;
    if max_len == 0 {
        LAST_STATUS = IEC_OK;
        return 0;
    }
    let (err, fast) = attention(0x40 | (device & 0x1F));
    if err != IEC_OK {
        if err != IEC_ERR_NOT_PRESENT {
            let _ = bus_idle(0x5F);
        }
        LAST_STATUS = err;
        return 0;
    }
    let sprites = peek(VIC_SPRITE_ENABLE as *const u8);
    poke(VIC_SPRITE_ENABLE, 0);

    let mut n: u16 = 0;
    let mut eof = false;
    let mut res = talk_secondary(0x60 | (channel & 0x0F));
    if res == IEC_OK {
        let dst = dst_addr as *mut u8;
        while n < max_len {
            let (rx_err, b, is_eoi) = rx(fast);
            if rx_err != IEC_OK {
                res = rx_err;
                break;
            }
            write_volatile(dst.add(n as usize), b);
            n += 1;
            if is_eoi {
                eof = true;
                break;
            }
        }
    }

    poke(VIC_SPRITE_ENABLE, sprites);
    let unt = bus_idle(0x5F);
    LAST_EOF = if eof { 1 } else { 0 };
    LAST_STATUS = if res != IEC_OK { res } else { unt };
    n
}

#[no_mangle]
pub unsafe extern "C" fn iec_last_status() -> u8 {
    LAST_STATUS
}

#[no_mangle]
pub unsafe extern "C" fn iec_last_eof() -> u8 {
    LAST_EOF
}
