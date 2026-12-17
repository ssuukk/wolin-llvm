package wolin.gui

// Core client-side Widget contract for `wolin.gui`.
//
// Widgets are plain value-storage structs (zero heap allocation) that know how
// to serialize their visuals into a [DrawBatch] and react to client-relative
// [GuiEvent]s. Returning `true` from `onEvent` signals that the widget's visual
// state changed and the hosting window should redraw.

trait Widget {
    fun draw(var b: DrawBatch^)
    fun onEvent(ev: GuiEvent^): bool
}

// Helper for pixel-rect hit testing against a client-relative mouse event.
internal fun guiHitRect(ev: GuiEvent^, x: uword, y: ubyte, w: uword, h: ubyte): bool {
    return ev.x >= x && ev.x < x + w && ev.y >= y && ev.y < y + h
}
