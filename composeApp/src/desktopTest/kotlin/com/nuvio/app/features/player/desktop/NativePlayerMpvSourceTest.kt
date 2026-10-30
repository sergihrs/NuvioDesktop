package com.nuvio.app.features.player.desktop

import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals

class NativePlayerMpvSourceTest {
    @Test
    fun `local file uris become paths and remote urls stay as they are`() {
        val subtitle = File(System.getProperty("java.io.tmpdir"), "My Movie.mkv.subtitles/0.srt")

        assertEquals(subtitle.absolutePath, subtitle.toURI().toString().toMpvSource())
        assertEquals("https://example.com/en.srt", "https://example.com/en.srt".toMpvSource())
    }
}
