package com.nuvio.app.features.downloads

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class DownloadGroupingTest {
    @Test
    fun downloadsAreGroupedPerTitleAndSortedByName() {
        val groups = listOf(
            download("e2", "tt2", "Zeta Show", season = 1, episode = 2),
            download("m1", "tt1", "alpha movie"),
            download("e1", "tt2", "Zeta Show", season = 1, episode = 1),
        ).groupedByTitle()

        assertEquals(listOf("tt1", "tt2"), groups.map { it.parentMetaId })
        assertFalse(groups[0].isShow)
        assertTrue(groups[1].isShow)
        assertEquals(listOf("e1", "e2"), groups[1].items.map { it.id })
    }

    @Test
    fun aTitleWithARunningDownloadIsMarkedAsDownloading() {
        val groups = listOf(
            download("e1", "tt2", "Show", season = 1, episode = 1),
            download("e2", "tt2", "Show", season = 1, episode = 2, status = DownloadStatus.Downloading),
            download("m1", "tt1", "Movie", status = DownloadStatus.Paused),
        ).groupedByTitle().associateBy { it.parentMetaId }

        assertTrue(groups.getValue("tt2").isDownloading)
        assertFalse(groups.getValue("tt1").isDownloading)
    }

    @Test
    fun theCardUsesTheFirstPosterThenTheBackdrop() {
        val withPoster = listOf(
            download("e1", "tt2", "Show", season = 1, episode = 1),
            download("e2", "tt2", "Show", season = 1, episode = 2, poster = "poster.jpg"),
        ).groupedByTitle().single()
        val withBackdrop = listOf(download("m1", "tt1", "Movie", background = "backdrop.jpg"))
            .groupedByTitle().single()
        val withoutArtwork = listOf(download("m2", "tt3", "Bare", poster = " ")).groupedByTitle().single()

        assertEquals("poster.jpg", withPoster.poster)
        assertEquals("backdrop.jpg", withBackdrop.poster)
        assertNull(withoutArtwork.poster)
    }

    @Test
    fun episodesAreSplitBySeasonWithSpecialsFirst() {
        val seasons = listOf(
            download("s2e1", "tt2", "Show", season = 2, episode = 1),
            download("s1e2", "tt2", "Show", season = 1, episode = 2),
            download("s0e1", "tt2", "Show", season = 0, episode = 1),
            download("s1e1", "tt2", "Show", season = 1, episode = 1),
        ).groupedBySeason()

        assertEquals(listOf<Int?>(0, 1, 2), seasons.map { it.first })
        assertEquals(listOf("s1e1", "s1e2"), seasons[1].second.map { it.id })
    }

    @Test
    fun aMovieHasNoSeasonSection() {
        val seasons = listOf(download("m1", "tt1", "Movie")).groupedBySeason()

        assertEquals(listOf<Int?>(null), seasons.map { it.first })
    }

    @Test
    fun rowsShowTheStillThenTheBackdropThenThePoster() {
        val all = download("e1", "tt2", "Show", poster = "poster.jpg", background = "backdrop.jpg", thumbnail = "still.jpg")

        assertEquals("still.jpg", all.rowImageUrl)
        assertEquals("backdrop.jpg", all.copy(episodeThumbnail = "").rowImageUrl)
        assertEquals("poster.jpg", all.copy(episodeThumbnail = null, background = null).rowImageUrl)
        assertNull(all.copy(episodeThumbnail = null, background = null, poster = null).rowImageUrl)
    }

    @Test
    fun savedArtworkIsShownFromItsLocalCopy() {
        val video = "file:/downloads/Show%20S01E01_e1.mkv"
        val item = download("e1", "tt2", "Show", poster = "https://img/poster.jpg", thumbnail = "https://img/still.jpg")
            .copy(localArtwork = mapOf("https://img/still.jpg" to "still.jpg"), localFileUri = video)

        assertEquals("$video.artwork/still.jpg", item.rowImageUrl)
        assertEquals("https://img/poster.jpg", item.artwork(item.poster))
        assertEquals("https://img/still.jpg", item.copy(localFileUri = null).rowImageUrl)
        assertFalse(DownloadArtwork.isSaved(item))
        assertTrue(DownloadArtwork.isSaved(item.copy(poster = " ")))
    }

    @Test
    fun theCardPrefersAnEpisodeThatHasThePosterSaved() {
        val video = "file:/downloads/e2.mkv"
        val group = listOf(
            download("e1", "tt2", "Show", season = 1, episode = 1, poster = "https://img/poster.jpg"),
            download("e2", "tt2", "Show", season = 1, episode = 2, poster = "https://img/poster.jpg")
                .copy(localArtwork = mapOf("https://img/poster.jpg" to "poster.jpg"), localFileUri = video),
        ).groupedByTitle().single()

        assertEquals("$video.artwork/poster.jpg", group.poster)
    }

    @Test
    fun aStartedDownloadIsReportedByThePromptAlone() {
        assertNull(DownloadEnqueueResult.Started.toastMessage())
    }

    private fun download(
        id: String,
        parentMetaId: String,
        title: String,
        season: Int? = null,
        episode: Int? = null,
        status: DownloadStatus = DownloadStatus.Completed,
        poster: String? = null,
        background: String? = null,
        thumbnail: String? = null,
    ) = DownloadItem(
        id = id,
        contentType = if (season != null) "series" else "movie",
        parentMetaId = parentMetaId,
        parentMetaType = if (season != null) "series" else "movie",
        videoId = id,
        title = title,
        poster = poster,
        background = background,
        seasonNumber = season,
        episodeNumber = episode,
        episodeThumbnail = thumbnail,
        streamTitle = "Stream",
        providerName = "Addon",
        sourceUrl = "https://example.com/$id.mkv",
        fileName = "$id.mkv",
        status = status,
        createdAtEpochMs = 0L,
        updatedAtEpochMs = 0L,
    )
}
