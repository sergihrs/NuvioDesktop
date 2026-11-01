package com.nuvio.app.features.player

import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

// Names from OpenSubtitles' hash matches for one 1080p file of a 1995 movie: of 35, only the subtitles made for
// that release were in sync; the others ended up to 6 minutes early.
class SubtitleReleaseMatchTest {
    private val video = "Before.Sunrise.1995.1080p.BluRay.x264-[YTS.AM].mp4"

    @Test
    fun sameReleaseByReleaseOrFileName() {
        assertTrue(isSubtitleForRelease("Before.Sunrise.1995.1080p.BluRay.x264-[YTS.AM]", null, video))
        assertTrue(isSubtitleForRelease(null, "Before.Sunrise.1995.1080p.BluRay.x264-.YTS.AM.srt", video))
        assertTrue(isSubtitleForRelease(null, "Movie.2020.1080p.WEB-DL-GRP_track3_eng.srt", "Movie.2020.1080p.WEB-DL-GRP.mkv"))
    }

    @Test
    fun otherReleasesAreNot() {
        assertFalse(isSubtitleForRelease("Before Sunrise (1995) 720p [Team Nanban]", "Before Sunrise (1995) 720p [Team Nanban].eng.srt", video))
        assertFalse(isSubtitleForRelease("Before.Sunrise.1995.1080p.BluRay.x264-DEPTH", "Before.Sunrise.1995.1080p.BluRay.x264-DEPTH_track4_eng.srt", video))
    }

    @Test
    fun noFileNameNoMatch() {
        assertFalse(isSubtitleForRelease("Before.Sunrise.1995.1080p.BluRay.x264-[YTS.AM]", null, null))
        assertFalse(isSubtitleForRelease("Before.Sunrise.1995.1080p.BluRay.x264-[YTS.AM]", null, " "))
    }
}
