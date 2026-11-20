package com.nuvio.app.features.player.desktop

/** Set once the app is closing (window close or JVM shutdown); players are then left to the exit path. */
internal object DesktopAppExit {
    @Volatile
    var inProgress: Boolean = false
        private set

    /** The exit began with the window's close request, not with a signal such as SIGTERM. */
    @Volatile
    var startedByWindowClose: Boolean = false
        private set

    fun begin() {
        inProgress = true
    }

    fun beginWindowClose() {
        startedByWindowClose = true
        begin()
    }
}
