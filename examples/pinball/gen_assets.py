#!/usr/bin/env python3
"""Generate binary VIC-II assets, 3-state flipper stamps, and trig/sqrt LUTs for C64 Ultimate Pinball."""

import math
import os

OUT_DIR = os.path.dirname(os.path.abspath(__file__))

# ---------------------------------------------------------------------------
# 1. Sprite shapes: 12x12 Ball + 24x21 Digits '0'..'9'
# ---------------------------------------------------------------------------

def make_ball_sprite():
    # 12x12 shaded steel pinball sitting at (0..11, 0..11) in top-left of 24x21 sprite
    rows = [
        "....XXXX....",
        "..XXXXXXXX..",
        ".XXXX..XXXX.",
        ".XXX....XXX.",
        "XXXX...XXXXX",
        "XXXXXXXXXXXX",
        "XXXXXXXXXXXX",
        "XXXXXXXXXXXX",
        ".XXXXXXXXXX.",
        ".XXXXXXXXXX.",
        "..XXXXXXXX..",
        "....XXXX....",
    ]
    buf = bytearray(64)
    for y, row in enumerate(rows):
        b0 = 0
        b1 = 0
        for x, ch in enumerate(row):
            if ch == 'X':
                if x < 8:
                    b0 |= (1 << (7 - x))
                else:
                    b1 |= (1 << (15 - x))
        buf[y * 3 + 0] = b0
        buf[y * 3 + 1] = b1
        buf[y * 3 + 2] = 0
    return buf


# Huge 24x21 7-segment arcade digits (with 1px gap on left/right so adjacent 24px sprites separate cleanly)
# Segments:
#   a: top bar
#   b: upper right
#   c: lower right
#   d: bottom bar
#   e: lower left
#   f: upper left
#   g: middle bar
SEGMENTS = {
    '0': "abcdef",
    '1': "bc",
    '2': "abged",
    '3': "abcdg",
    '4': "fgbc",
    '5': "afgcd",
    '6': "afgcde",
    '7': "abc",
    '8': "abcdefg",
    '9': "abcdfg",
}

def render_big_digit(ch):
    grid = [[0] * 24 for _ in range(21)]
    segs = SEGMENTS[ch]

    def fill_rect(x0, y0, x1, y1):
        for y in range(y0, y1 + 1):
            for x in range(x0, x1 + 1):
                if 0 <= x < 24 and 0 <= y < 21:
                    grid[y][x] = 1

    # Beveled horizontal/vertical 7-segment bars across 22x19 active region (x=1..22, y=1..19)
    if 'a' in segs:
        fill_rect(4, 1, 19, 3)
        fill_rect(5, 0, 18, 0)
    if 'd' in segs:
        fill_rect(4, 17, 19, 19)
        fill_rect(5, 20, 18, 20)
    if 'g' in segs:
        fill_rect(4, 9, 19, 11)
        fill_rect(5, 8, 18, 8)
        fill_rect(5, 12, 18, 12)
    if 'f' in segs:
        fill_rect(2, 2, 5, 9)
        fill_rect(1, 3, 1, 8)
    if 'e' in segs:
        fill_rect(2, 11, 5, 18)
        fill_rect(1, 12, 1, 17)
    if 'b' in segs:
        fill_rect(18, 2, 21, 9)
        fill_rect(22, 3, 22, 8)
    if 'c' in segs:
        fill_rect(18, 11, 21, 18)
        fill_rect(22, 12, 22, 17)

    buf = bytearray(64)
    for y in range(21):
        for byte_idx in range(3):
            val = 0
            for bit in range(8):
                if grid[y][byte_idx * 8 + bit]:
                    val |= (1 << (7 - bit))
            buf[y * 3 + byte_idx] = val
    return buf


# ---------------------------------------------------------------------------
# 2. Custom 256-char Hires Charset
# ---------------------------------------------------------------------------

def pattern(rows):
    """Convert 8 strings of 8 '.'/'#' chars into 8 bytes."""
    assert len(rows) == 8
    out = []
    for r in rows:
        assert len(r) == 8
        b = 0
        for i, c in enumerate(r):
            if c != '.':
                b |= (1 << (7 - i))
        out.append(b)
    return bytes(out)


def make_charset_and_flippers():
    chars = [bytearray(8) for _ in range(256)]

    def set_char(idx, rows):
        chars[idx] = bytearray(pattern(rows))

    # 0x20: Space / empty
    set_char(0x20, ["........"] * 8)

    # 0x21: Solid metallic rail
    set_char(0x21, [
        "########",
        "#......#",
        "#.####.#",
        "#.#..#.#",
        "#.#..#.#",
        "#.####.#",
        "#......#",
        "########",
    ])
    # 0x22: Left vertical rail
    set_char(0x22, ["###.##.."] * 8)
    # 0x23: Right vertical rail
    set_char(0x23, ["..##.###"] * 8)
    # 0x24: Top horizontal rail
    set_char(0x24, [
        "########",
        "########",
        "........",
        "########",
        "........",
        "........",
        "........",
        "........",
    ])
    # 0x25: Bottom horizontal rail
    set_char(0x25, [
        "........",
        "........",
        "........",
        "........",
        "########",
        "........",
        "########",
        "########",
    ])
    # 0x26: Top-left solid triangle bevel (wall in top-left, open bottom-right)
    set_char(0x26, [
        "########",
        "#######.",
        "######..",
        "#####...",
        "####....",
        "###.....",
        "##......",
        "#.......",
    ])
    # 0x27: Top-right solid triangle bevel (wall in top-right, open bottom-left)
    set_char(0x27, [
        "########",
        ".#######",
        "..######",
        "...#####",
        "....####",
        ".....###",
        "......##",
        ".......#",
    ])
    # 0x28: Bottom-left solid triangle funnel (wall in bottom-left, open top-right)
    set_char(0x28, [
        "#.......",
        "##......",
        "###.....",
        "####....",
        "#####...",
        "######..",
        "#######.",
        "########",
    ])
    # 0x29: Bottom-right solid triangle funnel (wall in bottom-right, open top-left)
    set_char(0x29, [
        ".......#",
        "......##",
        ".....###",
        "....####",
        "...#####",
        "..######",
        ".#######",
        "########",
    ])
    # 0x2A..0x2D: Smooth arch corner bevels (shallower curve)
    set_char(0x2A, [
        "########",
        "########",
        "######..",
        "####....",
        "##......",
        "#.......",
        "........",
        "........",
    ])
    set_char(0x2B, [
        "########",
        "#####...",
        "##......",
        "#.......",
        "........",
        "........",
        "........",
        "........",
    ])
    set_char(0x2C, [
        "########",
        "########",
        "..######",
        "....####",
        "......##",
        ".......#",
        "........",
        "........",
    ])
    set_char(0x2D, [
        "########",
        "...#####",
        "......##",
        ".......#",
        "........",
        "........",
        "........",
        "........",
    ])
    # 0x2E: Rubber post
    set_char(0x2E, [
        "..####..",
        ".######.",
        "##.##.##",
        "##....##",
        "##....##",
        "##.##.##",
        ".######.",
        "..####..",
    ])
    # 0x2F: Lane divider vertical bar
    set_char(0x2F, [
        "..####..",
        "..#..#..",
        "..#..#..",
        "..#..#..",
        "..#..#..",
        "..#..#..",
        "..#..#..",
        "..####..",
    ])
    # 0x30: Thin guide rail '\\' (left funnel)
    set_char(0x30, [
        "##......",
        "###.....",
        ".###....",
        "..###...",
        "...###..",
        "....###.",
        ".....###",
        "......##",
    ])
    # 0x31: Thin guide rail '/' (right funnel)
    set_char(0x31, [
        "......##",
        ".....###",
        "....###.",
        "...###..",
        "..###...",
        ".###....",
        "###.....",
        "##......",
    ])
    # 0x32: Slingshot diagonal '\\'
    set_char(0x32, [
        "###.....",
        "####....",
        ".####...",
        "..####..",
        "...####.",
        "....####",
        ".....###",
        "......##",
    ])
    # 0x33: Slingshot diagonal '/'
    set_char(0x33, [
        ".....###",
        "....####",
        "...####.",
        "..####..",
        ".####...",
        "####....",
        "###.....",
        "##......",
    ])

    # 0x34..0x3B: Gate & Plunger
    set_char(0x34, [  # Gate closed (solid striped)
        "########",
        "##.##.##",
        "########",
        "........",
        "........",
        "........",
        "........",
        "........",
    ])
    set_char(0x35, [  # Gate open (one-way wire)
        "#.#.#.#.",
        ".#.#.#.#",
        "........",
        "........",
        "........",
        "........",
        "........",
        "........",
    ])
    set_char(0x36, [  # Plunger head
        ".######.",
        "########",
        "########",
        ".######.",
        "...##...",
        "...##...",
        "...##...",
        "...##...",
    ])
    set_char(0x37, [  # Spring loose
        "..####..",
        ".#....#.",
        "..####..",
        ".#....#.",
        "..####..",
        ".#....#.",
        "..####..",
        "...##...",
    ])
    set_char(0x38, [  # Spring medium-1
        "........",
        ".######.",
        ".#....#.",
        ".######.",
        ".#....#.",
        ".######.",
        ".#....#.",
        ".######.",
    ])
    set_char(0x39, [  # Spring medium-2
        "........",
        "........",
        "########",
        "#..##..#",
        "########",
        "#..##..#",
        "########",
        "...##...",
    ])
    set_char(0x3A, [  # Spring compressed
        "........",
        "........",
        "........",
        "........",
        "########",
        "########",
        "########",
        "########",
    ])
    set_char(0x3B, [  # Plunger rod / bottom knob
        "...##...",
        "...##...",
        "..####..",
        ".######.",
        ".######.",
        "..####..",
        "........",
        "........",
    ])

    # 0x40..0x47: 2x2 Pop Bumper (idle & lit)
    set_char(0x40, [
        "....####",
        "..######",
        ".####...",
        ".##...##",
        "##...###",
        "##..##..",
        "##..#...",
        "##.#....",
    ])
    set_char(0x41, [
        "####....",
        "######..",
        "...####.",
        "##...##.",
        "###...##",
        "..##..##",
        "...#..##",
        "....#.##",
    ])
    set_char(0x42, [
        "##.#....",
        "##..#...",
        "##..##..",
        "##...###",
        ".##...##",
        ".####...",
        "..######",
        "....####",
    ])
    set_char(0x43, [
        "....#.##",
        "...#..##",
        "..##..##",
        "###...##",
        ".##...##",
        "...####.",
        "######..",
        "####....",
    ])
    # Lit pop bumper (solid bright ring + star center)
    set_char(0x44, [
        "....####",
        "..######",
        ".#######",
        ".#######",
        "######..",
        "#####.##",
        "#####..#",
        "######..",
    ])
    set_char(0x45, [
        "####....",
        "######..",
        "#######.",
        "#######.",
        "..######",
        "##.#####",
        "#..#####",
        "..######",
    ])
    set_char(0x46, [
        "######..",
        "#####..#",
        "#####.##",
        "######..",
        ".#######",
        ".#######",
        "..######",
        "....####",
    ])
    set_char(0x47, [
        "..######",
        "#..#####",
        "##.#####",
        "..######",
        "#######.",
        "#######.",
        "######..",
        "####....",
    ])

    # 0x48..0x4D: Rollovers A, B, C (off & on)
    letters_5x7 = {
        'A': ["..##..", ".#..#.", "#....#", "######", "#....#", "#....#", "#....#"],
        'B': ["#####.", "#....#", "#....#", "#####.", "#....#", "#....#", "#####."],
        'C': [".####.", "#....#", "#.....", "#.....", "#.....", "#....#", ".####."],
    }
    for idx_off, ch in enumerate(['A', 'B', 'C']):
        off_rows = [".##..##."] * 8  # placeholder
        # Make clean 8x8 frame with letter inside
        g_off = ["........"]
        g_on = ["########"]
        for r in letters_5x7[ch]:
            g_off.append("." + r + ".")
            inv = "".join('.' if c == '#' else '#' for c in r)
            g_on.append("#" + inv + "#")
        set_char(0x48 + idx_off, g_off)
        set_char(0x4B + idx_off, g_on)

    # 0x4E..0x4F: Drop Targets (up / down)
    set_char(0x4E, [
        "..####..",
        ".######.",
        ".##..##.",
        ".######.",
        ".##..##.",
        ".######.",
        ".######.",
        "..####..",
    ])
    set_char(0x4F, [
        "........",
        "........",
        "........",
        "........",
        "........",
        "..####..",
        ".#....#.",
        "..####..",
    ])

    # 0x50..0x53: Spinner frames
    set_char(0x50, [
        "........",
        "........",
        "........",
        "########",
        "########",
        "........",
        "........",
        "........",
    ])
    set_char(0x51, [
        "#.......",
        "##......",
        ".##.....",
        "..##....",
        "...##...",
        "....##..",
        ".....##.",
        "......##",
    ])
    set_char(0x52, [
        "...##...",
        "...##...",
        "...##...",
        "...##...",
        "...##...",
        "...##...",
        "...##...",
        "...##...",
    ])
    set_char(0x53, [
        ".......#",
        "......##",
        ".....##.",
        "....##..",
        "...##...",
        "..##....",
        ".##.....",
        "##......",
    ])

    # 0x54..0x58: Slingshot faces (clean solid-backed diagonal wedge) & apron chevrons
    set_char(0x54, [  # Left slingshot kicker face '\' (solid bottom-left triangle)
        "#.......",
        "##......",
        "###.....",
        "####....",
        "#####...",
        "######..",
        "#######.",
        "########",
    ])
    set_char(0x55, [  # Right slingshot kicker face '/' (solid bottom-right triangle)
        ".......#",
        "......##",
        ".....###",
        "....####",
        "...#####",
        "..######",
        ".#######",
        "########",
    ])
    set_char(0x56, [  # Decorative dot/star
        "........",
        "...##...",
        "..####..",
        ".######.",
        ".######.",
        "..####..",
        "...##...",
        "........",
    ])
    set_char(0x57, [  # Apron chevron left
        "####....",
        ".####...",
        "..####..",
        "...####.",
        "....####",
        "...####.",
        "..####..",
        ".####...",
    ])
    set_char(0x58, [  # Apron chevron right
        "....####",
        "...####.",
        "..####..",
        ".####...",
        "####....",
        ".####...",
        "..####..",
        "...####.",
    ])

    # 0x60..0x83: Compact 5x7 uppercase A-Z & 0-9 for table labels
    FONT_5X7 = {
        'A': [0x0E, 0x11, 0x11, 0x1F, 0x11, 0x11, 0x11],
        'B': [0x1E, 0x11, 0x11, 0x1E, 0x11, 0x11, 0x1E],
        'C': [0x0E, 0x11, 0x10, 0x10, 0x10, 0x11, 0x0E],
        'D': [0x1E, 0x11, 0x11, 0x11, 0x11, 0x11, 0x1E],
        'E': [0x1F, 0x10, 0x10, 0x1E, 0x10, 0x10, 0x1F],
        'F': [0x1F, 0x10, 0x10, 0x1E, 0x10, 0x10, 0x10],
        'G': [0x0E, 0x11, 0x10, 0x17, 0x11, 0x11, 0x0F],
        'H': [0x11, 0x11, 0x11, 0x1F, 0x11, 0x11, 0x11],
        'I': [0x0E, 0x04, 0x04, 0x04, 0x04, 0x04, 0x0E],
        'J': [0x07, 0x02, 0x02, 0x02, 0x12, 0x12, 0x0C],
        'K': [0x11, 0x12, 0x14, 0x18, 0x14, 0x12, 0x11],
        'L': [0x10, 0x10, 0x10, 0x10, 0x10, 0x10, 0x1F],
        'M': [0x11, 0x1B, 0x15, 0x15, 0x11, 0x11, 0x11],
        'N': [0x11, 0x19, 0x15, 0x13, 0x11, 0x11, 0x11],
        'O': [0x0E, 0x11, 0x11, 0x11, 0x11, 0x11, 0x0E],
        'P': [0x1E, 0x11, 0x11, 0x1E, 0x10, 0x10, 0x10],
        'Q': [0x0E, 0x11, 0x11, 0x11, 0x15, 0x12, 0x0D],
        'R': [0x1E, 0x11, 0x11, 0x1E, 0x14, 0x12, 0x11],
        'S': [0x0F, 0x10, 0x10, 0x0E, 0x01, 0x01, 0x1E],
        'T': [0x1F, 0x04, 0x04, 0x04, 0x04, 0x04, 0x04],
        'U': [0x11, 0x11, 0x11, 0x11, 0x11, 0x11, 0x0E],
        'V': [0x11, 0x11, 0x11, 0x11, 0x11, 0x0A, 0x04],
        'W': [0x11, 0x11, 0x11, 0x15, 0x15, 0x1B, 0x11],
        'X': [0x11, 0x11, 0x0A, 0x04, 0x0A, 0x11, 0x11],
        'Y': [0x11, 0x11, 0x0A, 0x04, 0x04, 0x04, 0x04],
        'Z': [0x1F, 0x01, 0x02, 0x04, 0x08, 0x10, 0x1F],
        '0': [0x0E, 0x11, 0x13, 0x15, 0x19, 0x11, 0x0E],
        '1': [0x04, 0x0C, 0x04, 0x04, 0x04, 0x04, 0x0E],
        '2': [0x0E, 0x11, 0x01, 0x06, 0x08, 0x10, 0x1F],
        '3': [0x1F, 0x02, 0x04, 0x06, 0x01, 0x11, 0x0E],
        '4': [0x02, 0x06, 0x0A, 0x12, 0x1F, 0x02, 0x02],
        '5': [0x1F, 0x10, 0x1E, 0x01, 0x01, 0x11, 0x0E],
        '6': [0x06, 0x08, 0x10, 0x1E, 0x11, 0x11, 0x0E],
        '7': [0x1F, 0x01, 0x02, 0x04, 0x08, 0x08, 0x08],
        '8': [0x0E, 0x11, 0x11, 0x0E, 0x11, 0x11, 0x0E],
        '9': [0x0E, 0x11, 0x11, 0x0F, 0x01, 0x02, 0x0C],
    }
    text_base = 0x60
    for i, ch in enumerate("ABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789"):
        glyph = FONT_5X7[ch]
        for r in range(7):
            chars[text_base + i][r] = (glyph[r] << 1)
        chars[text_base + i][7] = 0

    # 0x84..0x9B: 2x2-cell (16x16) block letters for the title screen logo.
    # Six letters, four 8x8 glyphs each, in row-major order (TL, TR, BL, BR).
    title_base = 0x84
    for li, ch in enumerate("PINBALL"):
        glyph = FONT_5X7[ch]
        grid = [[0] * 16 for _ in range(16)]
        for gy in range(7):
            for gx in range(5):
                if glyph[gy] & (1 << (4 - gx)):
                    for dy in range(2):
                        for dx in range(2):
                            grid[1 + gy * 2 + dy][3 + gx * 2 + dx] = 1
        for qy in range(2):
            for qx in range(2):
                cidx = title_base + li * 4 + qy * 2 + qx
                for r in range(8):
                    b = 0
                    for c in range(8):
                        if grid[qy * 8 + r][qx * 8 + c]:
                            b |= 1 << (7 - c)
                    chars[cidx][r] = b

    # 0x9C: slash, so the title screen can name the '/' right-flipper key
    set_char(0x9C, [
        "......#.",
        ".....#..",
        "....#...",
        "...#....",
        "..#.....",
        "........",
        "........",
        "........",
    ])

    # -----------------------------------------------------------------------
    # 3. Rasterize 3-state 8x4 Flippers (64x32 px) into tiles 0xA0..0xFF
    # -----------------------------------------------------------------------
    # Left flipper pivot inside 64x32 box: (7, 15), length 50 px, r0=4.5, r1=2.5
    # Right flipper is exact horizontal mirror around x=31.5.
    next_tile = 0xA0
    tile_cache = {}  # bytes(8) -> char idx (deduplicate identical tiles!)
    tile_cache[bytes(8)] = 0x20

    def raster_flipper(is_right, angle_deg):
        px0, py0 = (7.0, 15.0)
        length = 50.0
        rad = math.radians(angle_deg)
        dx = math.cos(rad)
        dy = math.sin(rad)
        px1 = px0 + length * dx
        py1 = py0 + length * dy

        # Upward normal vector of top surface in world space (negative Y is up)
        if is_right:
            # Before mirror, top surface points roughly up (-dy, -dx)? Wait: let's compute in mirrored space!
            m_px0, m_py0 = 63.0 - px0, py0
            m_px1, m_py1 = 63.0 - px1, py1
        else:
            m_px0, m_py0 = px0, py0
            m_px1, m_py1 = px1, py1

        seg_dx = m_px1 - m_px0
        seg_dy = m_py1 - m_py0
        seg_len2 = seg_dx * seg_dx + seg_dy * seg_dy
        seg_len = math.sqrt(seg_len2)
        ux, uy = seg_dx / seg_len, seg_dy / seg_len
        # Upward normal (vy < 0):
        nx, ny = uy, -ux
        if ny > 0:
            nx, ny = -nx, -ny
        norm_angle = math.atan2(ny, nx)
        if norm_angle < 0:
            norm_angle += 2 * math.pi
        norm_idx = int(round(norm_angle * 64.0 / (2 * math.pi))) % 64

        grid = [[0] * 64 for _ in range(32)]
        for y in range(32):
            for x in range(64):
                # Distance to tapered segment
                t = ((x - m_px0) * seg_dx + (y - m_py0) * seg_dy) / seg_len2
                if t < 0.0:
                    t = 0.0
                elif t > 1.0:
                    t = 1.0
                cx = m_px0 + t * seg_dx
                cy = m_py0 + t * seg_dy
                r = 4.6 * (1.0 - t) + 2.4 * t
                dist2 = (x - cx) ** 2 + (y - cy) ** 2
                if dist2 <= r * r:
                    # Leave slight hollow pinstripe for authentic rubber look if well inside
                    if dist2 <= (r - 2.1) ** 2 and 0.12 < t < 0.85:
                        grid[y][x] = 0 if ((int(t * 20) % 2) == 0) else 1
                    else:
                        grid[y][x] = 1

        stamp_chars = []
        stamp_norms = []
        nonlocal next_tile
        for ty in range(4):
            for tx in range(8):
                tile = bytearray(8)
                for row in range(8):
                    b = 0
                    for col in range(8):
                        if grid[ty * 8 + row][tx * 8 + col]:
                            b |= (1 << (7 - col))
                    tile[row] = b
                key = bytes(tile)
                if key in tile_cache:
                    ch_id = tile_cache[key]
                else:
                    assert next_tile < 256, f"Out of charset slots! next_tile={next_tile}"
                    ch_id = next_tile
                    next_tile += 1
                    chars[ch_id] = tile
                    tile_cache[key] = ch_id
                stamp_chars.append(ch_id)
                stamp_norms.append(norm_idx if ch_id != 0x20 else 0)
        return stamp_chars, stamp_norms

    # 3 states: 0 = rest (+20 deg down), 1 = mid (0 deg flat), 2 = up (-20 deg)
    angles = [20.0, 0.0, -20.0]
    left_stamps = [raster_flipper(False, a) for a in angles]
    right_stamps = [raster_flipper(True, a) for a in angles]
    print(f"Flipper tiles allocated: 0xA0..0x{next_tile-1:02X} ({next_tile - 0xA0} unique non-empty tiles)")

    raw_charset = bytearray()
    for c in chars:
        raw_charset.extend(c)
    assert len(raw_charset) == 2048
    return raw_charset, left_stamps, right_stamps


# ---------------------------------------------------------------------------
# 4. Compact 7x9 HUD glyphs for sprite7 (B1 x2) & sprite0 (INT/FLT/TLT)
# ---------------------------------------------------------------------------

HUD_GLYPH_MAP = {
    '0': [0x3E, 0x63, 0x67, 0x6F, 0x7B, 0x73, 0x63, 0x63, 0x3E],
    '1': [0x18, 0x38, 0x18, 0x18, 0x18, 0x18, 0x18, 0x18, 0x7E],
    '2': [0x3E, 0x63, 0x03, 0x06, 0x0C, 0x18, 0x30, 0x63, 0x7F],
    '3': [0x3E, 0x63, 0x03, 0x03, 0x1E, 0x03, 0x03, 0x63, 0x3E],
    '4': [0x06, 0x0E, 0x1E, 0x36, 0x66, 0x7F, 0x06, 0x06, 0x06],
    '5': [0x7F, 0x60, 0x60, 0x7E, 0x03, 0x03, 0x03, 0x63, 0x3E],
    '6': [0x3E, 0x63, 0x60, 0x7E, 0x63, 0x63, 0x63, 0x63, 0x3E],
    '7': [0x7F, 0x63, 0x03, 0x06, 0x0C, 0x18, 0x18, 0x18, 0x18],
    '8': [0x3E, 0x63, 0x63, 0x3E, 0x63, 0x63, 0x63, 0x63, 0x3E],
    '9': [0x3E, 0x63, 0x63, 0x63, 0x3F, 0x03, 0x03, 0x63, 0x3E],
    'B': [0x7E, 0x63, 0x63, 0x7E, 0x63, 0x63, 0x63, 0x63, 0x7E],
    'X': [0x63, 0x63, 0x36, 0x1C, 0x1C, 0x36, 0x63, 0x63, 0x63],
    'I': [0x7E, 0x18, 0x18, 0x18, 0x18, 0x18, 0x18, 0x18, 0x7E],
    'N': [0x63, 0x73, 0x7B, 0x6F, 0x67, 0x63, 0x63, 0x63, 0x63],
    'T': [0x7F, 0x18, 0x18, 0x18, 0x18, 0x18, 0x18, 0x18, 0x18],
    'F': [0x7F, 0x60, 0x60, 0x7E, 0x60, 0x60, 0x60, 0x60, 0x60],
    'L': [0x60, 0x60, 0x60, 0x60, 0x60, 0x60, 0x60, 0x60, 0x7F],
    ' ': [0x00] * 9,
}


def write_outputs():
    ball_buf = make_ball_sprite()
    with open(os.path.join(OUT_DIR, "ball_sprite.bin"), "wb") as f:
        f.write(ball_buf)

    digits_buf = bytearray()
    for d in "0123456789":
        digits_buf.extend(render_big_digit(d))
    assert len(digits_buf) == 640
    with open(os.path.join(OUT_DIR, "digits.bin"), "wb") as f:
        f.write(digits_buf)

    charset_buf, left_stamps, right_stamps = make_charset_and_flippers()
    with open(os.path.join(OUT_DIR, "charset.bin"), "wb") as f:
        f.write(charset_buf)

    # Emit assets.wtk
    cos_int = []
    sin_int = []
    cos_flt = []
    sin_flt = []
    def fmt_float(val):
        s = f"{val:.7f}"
        if s.startswith("0."):
            return s[1:]
        if s.startswith("-0."):
            return "-" + s[2:]
        return s

    for i in range(64):
        th = (2.0 * math.pi * i) / 64.0
        c = math.cos(th)
        s = math.sin(th)
        cos_int.append(int(round(c * 64.0)))
        sin_int.append(int(round(s * 64.0)))
        cos_flt.append(fmt_float(c))
        sin_flt.append(fmt_float(s))

    # Compact clamp scale LUTs:
    # INT: 64 entries indexed by min(63, (d2 - 4864) >> 7) in 2.6 byte (0..64)
    clamp_scale_int = [min(64, int(round((70.4 / math.sqrt(max(4956.0, 4864.0 + i * 128.0))) * 64.0))) for i in range(64)]
    # FLT: 32 entries indexed by min(31, (d2 - 19.0) * 2.0)
    clamp_scale_flt = [fmt_float(4.4 / math.sqrt(max(19.36, 19.0 + i * 0.5))) for i in range(32)]

    # Compact static table spans: [count, r0, c0, dr(+128), dc(+128), ch, colr, kind, norm]
    # Colors follow c64.vic.Color:
    BLACK, WHITE, RED, CYAN, PINK, GREEN, BLUE, YELLOW = 0, 1, 2, 3, 4, 5, 6, 7
    ORANGE, BROWN, LRED, DGRAY, MGRAY, LGREEN, LBLUE, LGRAY = 8, 9, 10, 11, 12, 13, 14, 15
    EMPTY, WALL, BUMPER, SLING_L, SLING_R, FLIP_L, FLIP_R, PLUNGER, GATE, TARGET, ROLLOVER, SPINNER, DRAIN = range(13)
    N_R, N_DR, N_D, N_DL, N_L, N_UL, N_U, N_UR = 0, 8, 16, 24, 32, 40, 48, 56

    spans = []
    def hline(r, c0, c1, ch, colr, kind, norm):
        spans.append((c1 - c0 + 1, r, c0, 0, 1, ch, colr, kind, norm))
    def vline(c, r0, r1, ch, colr, kind, norm):
        spans.append((r1 - r0 + 1, r0, c, 1, 0, ch, colr, kind, norm))
    def cell(r, c, ch, colr, kind, norm):
        spans.append((1, r, c, 0, 0, ch, colr, kind, norm))

    # Guard walls in masked cols 0 & 39 (visibly blank)
    vline(0, 0, 79, 0x20, BLACK, WALL, N_R)
    vline(39, 0, 79, 0x20, BLACK, WALL, N_L)
    # Visible frame
    hline(0, 1, 38, 0x21, BLUE, WALL, N_D)
    vline(1, 1, 79, 0x22, LBLUE, WALL, N_R)
    vline(38, 1, 79, 0x23, LBLUE, WALL, N_L)
    # Shooter divider & floor
    vline(35, 12, 77, 0x23, LBLUE, WALL, N_L)
    hline(78, 35, 38, 0x21, BLUE, WALL, N_U)
    hline(79, 35, 38, 0x21, BLUE, WALL, N_U)
    # Top-left arch
    hline(1, 2, 5, 0x21, BLUE, WALL, N_DR)
    cell(1, 6, 0x2b, LBLUE, WALL, 12)
    hline(2, 2, 4, 0x21, BLUE, WALL, N_DR)
    cell(2, 5, 0x26, LBLUE, WALL, N_DR)
    hline(3, 2, 3, 0x21, BLUE, WALL, N_DR)
    cell(3, 4, 0x26, LBLUE, WALL, N_DR)
    cell(4, 2, 0x21, BLUE, WALL, N_DR)
    cell(4, 3, 0x26, LBLUE, WALL, N_DR)
    cell(5, 2, 0x2a, LBLUE, WALL, 4)
    # Top-right arch (sealed through col 38 so fast plunger shots never snag the outer corner)
    hline(1, 34, 38, 0x21, BLUE, WALL, N_DL)
    cell(1, 33, 0x2d, LBLUE, WALL, 20)
    hline(2, 35, 38, 0x21, BLUE, WALL, N_DL)
    cell(2, 34, 0x27, LBLUE, WALL, N_DL)
    hline(3, 36, 38, 0x21, BLUE, WALL, N_DL)
    cell(3, 35, 0x27, LBLUE, WALL, N_DL)
    cell(4, 37, 0x27, LBLUE, WALL, N_DL)
    cell(4, 38, 0x21, BLUE, WALL, N_DL)
    # A-B-C rollovers
    for lc in (11, 15, 19, 23):
        cell(7, lc, 0x2e, YELLOW, WALL, N_U)
        vline(lc, 8, 12, 0x2f, CYAN, WALL, N_R)
        cell(13, lc, 0x2e, YELLOW, WALL, N_D)
    cell(10, 13, 0x48, LGREEN, ROLLOVER, N_U)
    cell(10, 17, 0x49, LGREEN, ROLLOVER, N_U)
    cell(10, 21, 0x4a, LGREEN, ROLLOVER, N_U)
    # Left orbit & spinner
    vline(6, 22, 36, 0x2f, CYAN, WALL, N_L)
    cell(21, 6, 0x2e, YELLOW, WALL, N_U)
    cell(37, 6, 0x2e, YELLOW, WALL, N_D)
    hline(30, 3, 5, 0x50, WHITE, SPINNER, N_D)
    # Right drop target backing & targets
    vline(34, 24, 36, 0x2f, BLUE, WALL, N_L)
    for tr in (25, 28, 31, 34):
        cell(tr, 33, 0x4e, LRED, TARGET, N_L)
    # Midfield posts
    cell(44, 5, 0x2e, YELLOW, WALL, N_UR)
    cell(44, 31, 0x2e, YELLOW, WALL, N_UL)
    # Inlane/outlane dividers
    cell(53, 3, 0x2e, YELLOW, WALL, N_U)
    vline(3, 54, 67, 0x2f, CYAN, WALL, N_R)
    cell(53, 33, 0x2e, YELLOW, WALL, N_U)
    vline(33, 54, 67, 0x2f, CYAN, WALL, N_L)
    # Inlanes (slight inward slope toward flippers so ball cannot stall on flat rails)
    spans.append((3, 68, 4, 1, 1, 0x30, CYAN, WALL, 54))
    hline(70, 7, 8, 0x24, CYAN, WALL, 51)
    spans.append((3, 68, 32, 1, -1, 0x31, CYAN, WALL, 42))
    hline(70, 27, 29, 0x24, CYAN, WALL, 45)
    # Outlane drains
    spans.append((7, 69, 2, 1, 1, 0x30, BLUE, WALL, 56))
    spans.append((7, 69, 34, 1, -1, 0x31, BLUE, WALL, 40))
    # Left slingshot
    vline(5, 55, 61, 0x22, ORANGE, WALL, N_L)
    hline(62, 5, 9, 0x25, ORANGE, WALL, N_D)
    cell(54, 5, 0x2e, YELLOW, WALL, N_U)
    cell(55, 6, 0x54, YELLOW, SLING_L, N_UR)
    cell(56, 6, 0x21, ORANGE, WALL, N_UR)
    cell(56, 7, 0x54, YELLOW, SLING_L, N_UR)
    cell(57, 6, 0x21, ORANGE, WALL, N_UR)
    cell(57, 7, 0x54, YELLOW, SLING_L, N_UR)
    cell(58, 7, 0x21, ORANGE, WALL, N_UR)
    cell(58, 8, 0x54, YELLOW, SLING_L, N_UR)
    cell(59, 8, 0x21, ORANGE, WALL, N_UR)
    cell(59, 9, 0x54, YELLOW, SLING_L, N_UR)
    cell(60, 9, 0x54, YELLOW, SLING_L, N_UR)
    cell(61, 9, 0x2e, YELLOW, WALL, N_R)
    # Right slingshot
    vline(31, 55, 61, 0x23, ORANGE, WALL, N_R)
    hline(62, 27, 31, 0x25, ORANGE, WALL, N_D)
    cell(54, 31, 0x2e, YELLOW, WALL, N_U)
    cell(55, 30, 0x55, YELLOW, SLING_R, N_UL)
    cell(56, 30, 0x21, ORANGE, WALL, N_UL)
    cell(56, 29, 0x55, YELLOW, SLING_R, N_UL)
    cell(57, 30, 0x21, ORANGE, WALL, N_UL)
    cell(57, 29, 0x55, YELLOW, SLING_R, N_UL)
    cell(58, 29, 0x21, ORANGE, WALL, N_UL)
    cell(58, 28, 0x55, YELLOW, SLING_R, N_UL)
    cell(59, 28, 0x21, ORANGE, WALL, N_UL)
    cell(59, 27, 0x55, YELLOW, SLING_R, N_UL)
    cell(60, 27, 0x55, YELLOW, SLING_R, N_UL)
    cell(61, 27, 0x2e, YELLOW, WALL, N_L)
    # Drain zone
    hline(77, 2, 34, 0x20, BLACK, DRAIN, N_U)
    hline(78, 2, 17, 0x57, DGRAY, DRAIN, N_U)
    hline(78, 18, 34, 0x58, DGRAY, DRAIN, N_U)
    hline(79, 2, 34, 0x21, BLUE, DRAIN, N_U)

    span_bytes = bytearray()
    for cnt, r0, c0, dr, dc, ch, colr, kind, norm in spans:
        span_bytes.extend([cnt, r0, c0, dr + 128, dc + 128, ch, colr, kind, norm])
    span_bytes.append(0)  # terminator
    with open(os.path.join(OUT_DIR, "table_spans.bin"), "wb") as f:
        f.write(span_bytes)
    print(f"Generated table_spans.bin: {len(spans)} spans = {len(span_bytes)} bytes")

    hud_order = "0123456789BXINTFL "
    hud_bytes = []
    for ch in hud_order:
        hud_bytes.extend(HUD_GLYPH_MAP[ch])

    def fmt_list(vals, per_line=8):
        lines = []
        for idx in range(0, len(vals), per_line):
            lines.append("    " + ", ".join(str(v) for v in vals[idx:idx + per_line]))
        return ",\n".join(lines)

    wtk = f"""// Auto-generated by gen_assets.py - do not edit by hand.
package demo.pinball

// VIC Bank 2 ($8000-$BFFF) top-packed graphic regions ($B000 Screen, $B400 Sprites, $B800 Charset)
// Charset incbins the populated char blocks (0x20..0x58, 0x60..0x9C, 0xA0..0xEA) to save .rodata
var charsetLow: ubyte[uword, 456]^0xb900 = incbin("charset.bin", 256, 456)
var charsetText: ubyte[uword, 488]^0xbb00 = incbin("charset.bin", 768, 488)
var charsetFlip: ubyte[uword, 600]^0xbd00 = incbin("charset.bin", 1280, 600)
var ballSprite: ubyte[64]^0xb400 = incbin("ball_sprite.bin")
var digitSprites: ubyte[uword, 640]^0xb440 = incbin("digits.bin")
var hudBallMultSprite: ubyte[64]^0xb6c0
var hudStatusSprite: ubyte[64]^0xb700

const val BALL_SPRITE_BLOCK: ubyte = 208
const val DIGIT_SPRITE_BASE: ubyte = 209
const val HUD_BALLMULT_BLOCK: ubyte = 219
const val HUD_STATUS_BLOCK: ubyte = 220

// Character IDs inside customCharset ($6800)
const val CH_EMPTY: ubyte = 0x20
const val CH_WALL_SOLID: ubyte = 0x21
const val CH_WALL_V_L: ubyte = 0x22
const val CH_WALL_V_R: ubyte = 0x23
const val CH_WALL_H_T: ubyte = 0x24
const val CH_WALL_H_B: ubyte = 0x25
const val CH_WALL_DIAG_TL: ubyte = 0x26
const val CH_WALL_DIAG_TR: ubyte = 0x27
const val CH_WALL_DIAG_BL: ubyte = 0x28
const val CH_WALL_DIAG_BR: ubyte = 0x29
const val CH_WALL_CURVE_TL1: ubyte = 0x2a
const val CH_WALL_CURVE_TL2: ubyte = 0x2b
const val CH_WALL_CURVE_TR1: ubyte = 0x2c
const val CH_WALL_CURVE_TR2: ubyte = 0x2d
const val CH_POST: ubyte = 0x2e
const val CH_LANE_SEP: ubyte = 0x2f
const val CH_GUIDE_L: ubyte = 0x30
const val CH_GUIDE_R: ubyte = 0x31
const val CH_SLING_DIAG_L: ubyte = 0x32
const val CH_SLING_DIAG_R: ubyte = 0x33
const val CH_GATE_CLOSED: ubyte = 0x34
const val CH_GATE_OPEN: ubyte = 0x35
const val CH_PLUNGER_HEAD: ubyte = 0x36
const val CH_PLUNGER_SPRING_0: ubyte = 0x37
const val CH_PLUNGER_SPRING_1: ubyte = 0x38
const val CH_PLUNGER_SPRING_2: ubyte = 0x39
const val CH_PLUNGER_SPRING_3: ubyte = 0x3a
const val CH_PLUNGER_ROD: ubyte = 0x3b

const val CH_BUMP_TL: ubyte = 0x40
const val CH_BUMP_TR: ubyte = 0x41
const val CH_BUMP_BL: ubyte = 0x42
const val CH_BUMP_BR: ubyte = 0x43
const val CH_BUMP_LIT_TL: ubyte = 0x44
const val CH_BUMP_LIT_TR: ubyte = 0x45
const val CH_BUMP_LIT_BL: ubyte = 0x46
const val CH_BUMP_LIT_BR: ubyte = 0x47

const val CH_ROLLOVER_A_OFF: ubyte = 0x48
const val CH_ROLLOVER_B_OFF: ubyte = 0x49
const val CH_ROLLOVER_C_OFF: ubyte = 0x4a
const val CH_ROLLOVER_A_ON: ubyte = 0x4b
const val CH_ROLLOVER_B_ON: ubyte = 0x4c
const val CH_ROLLOVER_C_ON: ubyte = 0x4d

const val CH_TARGET_UP: ubyte = 0x4e
const val CH_TARGET_DOWN: ubyte = 0x4f

const val CH_SPINNER_0: ubyte = 0x50
const val CH_SPINNER_1: ubyte = 0x51
const val CH_SPINNER_2: ubyte = 0x52
const val CH_SPINNER_3: ubyte = 0x53

const val CH_SLING_FACE_L: ubyte = 0x54
const val CH_SLING_FACE_R: ubyte = 0x55
const val CH_STAR: ubyte = 0x56
const val CH_CHEV_L: ubyte = 0x57
const val CH_CHEV_R: ubyte = 0x58

const val CH_TEXT_A: ubyte = 0x60
const val CH_TEXT_0: ubyte = 0x7a
const val CH_TEXT_SLASH: ubyte = 0x9c

// 7x9 compact HUD glyph bitmaps (index: 0..9, 10=B, 11=X, 12=I, 13=N, 14=T, 15=F, 16=L, 17=space)
@section(".rodata") const val HUD_GLYPHS: ubyte[162] = [
{fmt_list(hud_bytes, 9)}
]

const val HUD_GLYPH_B: ubyte = 10
const val HUD_GLYPH_X: ubyte = 11
const val HUD_GLYPH_I: ubyte = 12
const val HUD_GLYPH_N: ubyte = 13
const val HUD_GLYPH_T: ubyte = 14
const val HUD_GLYPH_F: ubyte = 15
const val HUD_GLYPH_L: ubyte = 16
const val HUD_GLYPH_SP: ubyte = 17

// 64-angle cosine LUTs (sin(idx) = cos((idx - 16) & 63))
@section(".rodata") const val COS_INT: byte[64] = [
{fmt_list(cos_int, 8)}
]

@section(".rodata") const val COS_FLT: float[64] = [
{fmt_list(cos_flt, 8)}
]

// Static 40x80 table initialization spans (terminated by count = 0)
@section(".rodata") const val TABLE_SPANS: ubyte[uword, {len(span_bytes)}] = incbin("table_spans.bin")

@section(".rodata") const val CLAMP_SCALE_INT: ubyte[64] = [
{fmt_list(clamp_scale_int, 16)}
]

@section(".rodata") const val CLAMP_SCALE_FLT: float[32] = [
{fmt_list(clamp_scale_flt, 8)}
]

// 3-state 8x4 Flipper Stamps (chars & surface normal angle indices 0..63)
@section(".rodata") const val FLIPPER_L0_CH: ubyte[32] = [
{fmt_list(left_stamps[0][0], 8)}
]
@section(".rodata") const val FLIPPER_L1_CH: ubyte[32] = [
{fmt_list(left_stamps[1][0], 8)}
]
@section(".rodata") const val FLIPPER_L2_CH: ubyte[32] = [
{fmt_list(left_stamps[2][0], 8)}
]

@section(".rodata") const val FLIPPER_L0_NORM: ubyte[32] = [
{fmt_list(left_stamps[0][1], 8)}
]
@section(".rodata") const val FLIPPER_L1_NORM: ubyte[32] = [
{fmt_list(left_stamps[1][1], 8)}
]
@section(".rodata") const val FLIPPER_L2_NORM: ubyte[32] = [
{fmt_list(left_stamps[2][1], 8)}
]

@section(".rodata") const val FLIPPER_R0_CH: ubyte[32] = [
{fmt_list(right_stamps[0][0], 8)}
]
@section(".rodata") const val FLIPPER_R1_CH: ubyte[32] = [
{fmt_list(right_stamps[1][0], 8)}
]
@section(".rodata") const val FLIPPER_R2_CH: ubyte[32] = [
{fmt_list(right_stamps[2][0], 8)}
]

@section(".rodata") const val FLIPPER_R0_NORM: ubyte[32] = [
{fmt_list(right_stamps[0][1], 8)}
]
@section(".rodata") const val FLIPPER_R1_NORM: ubyte[32] = [
{fmt_list(right_stamps[1][1], 8)}
]
@section(".rodata") const val FLIPPER_R2_NORM: ubyte[32] = [
{fmt_list(right_stamps[2][1], 8)}
]
"""
    with open(os.path.join(OUT_DIR, "assets.wtk"), "w") as f:
        f.write(wtk)
    print("Generated charset.bin, ball_sprite.bin, digits.bin, assets.wtk")


if __name__ == "__main__":
    write_outputs()
