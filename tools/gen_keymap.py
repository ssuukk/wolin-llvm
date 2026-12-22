#!/usr/bin/env python3
"""
Generate Wolin OS pluggable UTF-8 keyboard map binaries (`WKM1` format).

WKM1 Binary Layout (528 bytes, loaded at REU Bank 0:$9A00):
  +$00..$01  magic       'W', 'K' (0x57, 0x4B)
  +$02       version     1
  +$03       flags       0
  +$04..$0B  name        8-byte space-padded ASCII layout ID (e.g. "US      ")
  +$0C..$0F  reserved    0
  +$10..$8F  plane[0]    64 x u16 LE  Normal (unshifted)
  +$90..$10F plane[1]    64 x u16 LE  Shift (GuiMod.SHIFT)
  +$110..$18F plane[2]   64 x u16 LE  C= / AltGr (GuiMod.CBM)
  +$190..$20F plane[3]   64 x u16 LE  C= + Shift (GuiMod.CBM | GuiMod.SHIFT)

Each entry is a Unicode BMP codepoint (u16 LE), or 0x0000 for unmapped /
modifier keys, or a GuiKey control code (0x0008, 0x000D, 0x001B, 0x0080..0x0088).
"""

from __future__ import annotations
import argparse
import pathlib
import struct

# Base US C64 CIA1 8x8 matrix (col * 8 + row):
US_NORMAL = [
    # col 0: DEL, RET, CRSR-R, F7, F1, F3, F5, CRSR-D
    0x08, 0x0D, 0x83, 0x88, 0x85, 0x86, 0x87, 0x81,
    # col 1: 3, w, a, 4, z, s, e, LSHIFT
    0x33, 0x77, 0x61, 0x34, 0x7A, 0x73, 0x65, 0x00,
    # col 2: 5, r, d, 6, c, f, t, x
    0x35, 0x72, 0x64, 0x36, 0x63, 0x66, 0x74, 0x78,
    # col 3: 7, y, g, 8, b, h, u, v
    0x37, 0x79, 0x67, 0x38, 0x62, 0x68, 0x75, 0x76,
    # col 4: 9, i, j, 0, m, k, o, n
    0x39, 0x69, 0x6A, 0x30, 0x6D, 0x6B, 0x6F, 0x6E,
    # col 5: +, p, l, -, ., :, @, ,
    0x2B, 0x70, 0x6C, 0x2D, 0x2E, 0x3A, 0x40, 0x2C,
    # col 6: \, *, ;, HOME, RSHIFT, =, ^, /
    0x5C, 0x2A, 0x3B, 0x84, 0x00, 0x3D, 0x5E, 0x2F,
    # col 7: 1, _, CTRL, 2, SPACE, C=, q, ESC
    0x31, 0x5F, 0x00, 0x32, 0x20, 0x00, 0x71, 0x1B,
]

US_SHIFT = [
    # col 0: DEL, RET, CRSR-L, F7, F1, F3, F5, CRSR-U
    0x08, 0x0D, 0x82, 0x88, 0x85, 0x86, 0x87, 0x80,
    # col 1: #, W, A, $, Z, S, E, LSHIFT
    0x23, 0x57, 0x41, 0x24, 0x5A, 0x53, 0x45, 0x00,
    # col 2: %, R, D, &, C, F, T, X
    0x25, 0x52, 0x44, 0x26, 0x43, 0x46, 0x54, 0x58,
    # col 3: ', Y, G, (, B, H, U, V
    0x27, 0x59, 0x47, 0x28, 0x42, 0x48, 0x55, 0x56,
    # col 4: ), I, J, 0, M, K, O, N
    0x29, 0x49, 0x4A, 0x30, 0x4D, 0x4B, 0x4F, 0x4E,
    # col 5: +, P, L, _, >, [, {, <
    0x2B, 0x50, 0x4C, 0x5F, 0x3E, 0x5B, 0x7B, 0x3C,
    # col 6: |, }, ], HOME, RSHIFT, =, ~, ?
    0x7C, 0x7D, 0x5D, 0x84, 0x00, 0x3D, 0x7E, 0x3F,
    # col 7: !, ~, CTRL, ", SPACE, C=, Q, ESC
    0x21, 0x7E, 0x00, 0x22, 0x20, 0x00, 0x51, 0x1B,
]

# Standard C= punctuation overrides (keeps full ASCII printable set reachable on C64):
US_CBM_OVERRIDES: dict[int, int] = {
    24: 0x60,  # C= + 7 -> `
    43: 0x5F,  # C= + - -> _
    45: 0x7B,  # C= + : -> {
    46: 0x60,  # C= + @ -> `
    48: 0x7C,  # C= + £ -> |
    49: 0x7D,  # C= + * -> }
    50: 0x7D,  # C= + ; -> }
    54: 0x7E,  # C= + ↑ -> ~
    57: 0x60,  # C= + ← -> `
}

# Useful CIA1 matrix index aliases for layout definitions:
KEY_IDX: dict[str, int] = {
    "a": 10, "b": 28, "c": 20, "d": 18, "e": 14, "f": 21, "g": 26, "h": 29,
    "i": 33, "j": 34, "k": 37, "l": 42, "m": 36, "n": 39, "o": 38, "p": 41,
    "q": 62, "r": 17, "s": 13, "t": 22, "u": 30, "v": 31, "w": 9,  "x": 23,
    "y": 25, "z": 12,
    "-": 43, ":": 45, "@": 46, "pound": 48, "*": 49, ";": 50, "=": 53,
}


def make_plane(base: list[int], overrides: dict[int, int] | None = None) -> list[int]:
    p = list(base)
    if overrides:
        for idx, cp in overrides.items():
            p[idx] = cp
    assert len(p) == 64
    return p


def build_us() -> tuple[str, list[list[int]]]:
    p0 = make_plane(US_NORMAL)
    p1 = make_plane(US_SHIFT)
    p2 = make_plane([0] * 64, US_CBM_OVERRIDES)
    p3 = [0] * 64
    return "US", [p0, p1, p2, p3]


def build_pl() -> tuple[str, list[list[int]]]:
    """Polish programmers layout: US base + C= / C=+Shift for ą ć ę ł ń ó ś ź ż."""
    p0 = make_plane(US_NORMAL)
    p1 = make_plane(US_SHIFT)
    cbm = dict(US_CBM_OVERRIDES)
    cbm_shift: dict[int, int] = {}
    polish = {
        "a": ("ą", "Ą"),
        "c": ("ć", "Ć"),
        "e": ("ę", "Ę"),
        "l": ("ł", "Ł"),
        "n": ("ń", "Ń"),
        "o": ("ó", "Ó"),
        "s": ("ś", "Ś"),
        "x": ("ź", "Ź"),
        "z": ("ż", "Ż"),
    }
    for k, (lo_ch, hi_ch) in polish.items():
        cbm[KEY_IDX[k]] = ord(lo_ch)
        cbm_shift[KEY_IDX[k]] = ord(hi_ch)
    p2 = make_plane([0] * 64, cbm)
    p3 = make_plane([0] * 64, cbm_shift)
    return "PL", [p0, p1, p2, p3]


def build_de() -> tuple[str, list[list[int]]]:
    """German QWERTZ layout with direct ä/ö/ü/ß keys + C= fallbacks."""
    p0 = make_plane(US_NORMAL, {
        KEY_IDX["z"]: ord("y"),
        KEY_IDX["y"]: ord("z"),
        KEY_IDX[":"]: ord("ö"),
        KEY_IDX[";"]: ord("ä"),
        KEY_IDX["@"]: ord("ü"),
        KEY_IDX["-"]: ord("ß"),
    })
    p1 = make_plane(US_SHIFT, {
        KEY_IDX["z"]: ord("Y"),
        KEY_IDX["y"]: ord("Z"),
        KEY_IDX[":"]: ord("Ö"),
        KEY_IDX[";"]: ord("Ä"),
        KEY_IDX["@"]: ord("Ü"),
        KEY_IDX["-"]: ord("?"),
    })
    cbm = dict(US_CBM_OVERRIDES)
    cbm.update({
        KEY_IDX[":"]: ord(":"),
        KEY_IDX[";"]: ord(";"),
        KEY_IDX["@"]: ord("@"),
        KEY_IDX["-"]: ord("-"),
        KEY_IDX["a"]: ord("ä"),
        KEY_IDX["o"]: ord("ö"),
        KEY_IDX["u"]: ord("ü"),
        KEY_IDX["s"]: ord("ß"),
    })
    cbm_shift = {
        KEY_IDX[":"]: ord("{"),
        KEY_IDX[";"]: ord("}"),
        KEY_IDX["-"]: ord("_"),
        KEY_IDX["a"]: ord("Ä"),
        KEY_IDX["o"]: ord("Ö"),
        KEY_IDX["u"]: ord("Ü"),
    }
    p2 = make_plane([0] * 64, cbm)
    p3 = make_plane([0] * 64, cbm_shift)
    return "DE", [p0, p1, p2, p3]


LAYOUTS = {
    "us": build_us,
    "pl": build_pl,
    "de": build_de,
}


def pack_wkm1(name: str, planes: list[list[int]]) -> bytes:
    assert len(planes) == 4
    name_bytes = name.encode("ascii")[:8].ljust(8, b" ")
    out = bytearray(struct.pack("<2sBB8s4s", b"WK", 1, 0, name_bytes, b"\x00\x00\x00\x00"))
    for p in planes:
        assert len(p) == 64
        for cp in p:
            assert 0 <= cp <= 0xFFFF
            out.extend(struct.pack("<H", cp))
    assert len(out) == 528
    return bytes(out)


def main() -> None:
    ap = argparse.ArgumentParser(description="Generate Wolin OS WKM1 UTF-8 keymap files.")
    ap.add_argument("--out-dir", type=pathlib.Path, required=True, help="Output directory")
    ap.add_argument("--layouts", nargs="*", default=list(LAYOUTS.keys()), choices=list(LAYOUTS.keys()))
    args = ap.parse_args()

    args.out_dir.mkdir(parents=True, exist_ok=True)
    for key in args.layouts:
        name, planes = LAYOUTS[key]()
        blob = pack_wkm1(name, planes)
        stem = f"keymap_{key}"
        bin_path = args.out_dir / f"{stem}.bin"
        prg_path = args.out_dir / f"{stem}.prg"
        bin_path.write_bytes(blob)
        prg_path.write_bytes(b"\x00\x60" + blob)
        print(f"Wrote {bin_path} ({len(blob)} bytes, WKM1 '{name}')")


if __name__ == "__main__":
    main()
