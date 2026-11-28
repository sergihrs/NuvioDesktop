package com.nuvio.app.features.p2p

import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class P2pFileChoiceTest {
    @Test
    fun theListedIndexWinsWhenItsFileHasTheHintedName() {
        val name = "[Anime Time] One Piece - 0001 - I'm Luffy! The Man Who's Gonna Be King of the Pirates!.mkv"

        // The engine streamed "Episode 001-206 Uncropped (480p)/$name" for the index of the 1080p one.
        assertTrue(nameHintPassedOverIndex(name, "[Anime Time] One Piece (0001-1071)/Season 01 - East Blue/$name"))
        // An index holding another file, a link without a name or an index the torrent lacks: the engine's pick stays.
        assertFalse(nameHintPassedOverIndex(name, "[Anime Time] One Piece (0001-1071)/Season 01 - East Blue/Other.mkv"))
        assertFalse(nameHintPassedOverIndex(null, "Season 01 - East Blue/$name"))
        assertFalse(nameHintPassedOverIndex(name, null))
    }
}
