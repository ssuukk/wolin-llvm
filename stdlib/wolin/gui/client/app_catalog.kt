package wolin.gui

// Single source of truth for launcher icons and the Files /Apps listing.
// Adding an app requires one catalogue entry and updating GUI_APP_COUNT.
// `system != 0` marks system utilities shown as "-- System" in Files.

struct GuiAppEntry {
    var label: string
    var target: string
    var bank: ubyte
    var glyph: ubyte
    var system: ubyte
}

const val GUI_APP_COUNT: ubyte = 13

const val GUI_APPS: GuiAppEntry[13] = [
    [a"Files", a"FILES", 10, 0, 0],
    [a"Hello", a"HELLO", 15, 1, 0],
    [a"Clock", a"CLOCK", 0, 4, 0],
    [a"Notes", a"NOTES", 0, 2, 0],
    [a"Calc", a"CALC", 0, 3, 0],
    [a"Web", a"WEB", 12, 6, 0],
    [a"Write", a"WRITE", 13, 7, 0],
    [a"Prefs", a"PREFS", 14, 8, 1],
    [a"Time Prefs", a"TIMEPREFS", 0, 4, 1],
    [a"WiFi Prefs", a"WIFIPREFS", 0, 6, 1],
    [a"Tasks", a"TASKS", 11, 5, 1],
    [a"Launcher", a"LAUNCHER", 9, 0, 0],
    [a"Sheet", a"SHEET", 7, 2, 0]
]
