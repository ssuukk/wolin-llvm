package c64.petscii

// PETSCII control codes.
//
// Bytes $00-$1F and $80-$9F are the PETSCII control range: most change
// the screen state (cursor, colours, reverse video, character set), while
// others report special keys (RUN/STOP, function keys). None draws a
// normal character. The values here are the bytes GETIN returns from the
// keyboard and CHROUT accepts.
//
// Names and values follow the C64 PETSCII table at
// https://sta.c64.org/cbm64pet.html and the C64 Programmer's Reference
// Guide. The entries are compile-time constants: every use inlines the
// ubyte, so `key == Petscii.RETURN` compiles to a compare with 13 and the
// enum occupies no storage.
enum Petscii {
    NULL = 0x00,
    STOP = 0x03,                     // RUN/STOP key
    WHITE = 0x05,
    DISABLE_SHIFT_CBM = 0x08,        // disable Shift+C=
    ENABLE_SHIFT_CBM = 0x09,         // enable Shift+C=
    RETURN = 0x0d,
    CHARSET_LOWER_UPPER = 0x0e,      // switch to lowercase/uppercase charset
    CURSOR_DOWN = 0x11,
    REVERSE_ON = 0x12,
    HOME = 0x13,                     // cursor to row 0, column 0 (no clear)
    DELETE = 0x14,                   // DEL / backspace
    RED = 0x1c,
    CURSOR_RIGHT = 0x1d,
    GREEN = 0x1e,
    BLUE = 0x1f,
    ORANGE = 0x81,
    RUN = 0x83,                      // Shift+RUN/STOP
    F1 = 0x85,
    F3 = 0x86,
    F5 = 0x87,
    F7 = 0x88,
    F2 = 0x89,
    F4 = 0x8a,
    F6 = 0x8b,
    F8 = 0x8c,
    SHIFT_RETURN = 0x8d,
    CHARSET_UPPER_GRAPHICS = 0x8e,   // switch to uppercase/graphics charset
    BLACK = 0x90,
    CURSOR_UP = 0x91,
    REVERSE_OFF = 0x92,
    CLEAR = 0x93,                    // clear screen and home
    INSERT = 0x94,
    BROWN = 0x95,
    PINK = 0x96,
    DARK_GREY = 0x97,
    GREY = 0x98,
    LIGHT_GREEN = 0x99,
    LIGHT_BLUE = 0x9a,
    LIGHT_GREY = 0x9b,
    PURPLE = 0x9c,
    CURSOR_LEFT = 0x9d,
    YELLOW = 0x9e,
    CYAN = 0x9f
}
