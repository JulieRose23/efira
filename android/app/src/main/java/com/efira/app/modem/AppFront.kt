package com.efira.app.modem

/**
 * Whether the app's window has the focus. While it does, neither its notification nor its widgets can be on screen (a
 * shade pulled down over the app takes the focus), so they are not redrawn: SystemUI and the launcher do that work, for
 * every reading.
 */
object AppFront {
    @Volatile
    var focused = false
        internal set
}
