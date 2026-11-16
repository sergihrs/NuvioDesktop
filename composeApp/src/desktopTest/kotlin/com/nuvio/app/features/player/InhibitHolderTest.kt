package com.nuvio.app.features.player

import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class InhibitHolderTest {
    @Test
    fun theInhibitHolderEndsWhenItsParentsPipeCloses() {
        val holder = ProcessBuilder(*InhibitHolderCommand).start()
        try {
            assertFalse(holder.waitFor(300, TimeUnit.MILLISECONDS), "the holder must wait while Nuvio runs")
            // What the kernel does to the pipe when Nuvio exits in any way, kill -9 included.
            holder.outputStream.close()
            assertTrue(holder.waitFor(5, TimeUnit.SECONDS), "the holder must end once Nuvio is gone")
        } finally {
            holder.destroyForcibly()
        }
    }
}
