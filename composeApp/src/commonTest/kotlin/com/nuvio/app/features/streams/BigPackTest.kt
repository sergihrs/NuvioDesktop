package com.nuvio.app.features.streams

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class BigPackTest {
    @Test
    fun aTorrentOfThreeOrMoreSeasonsOrAHundredEpisodesOrTheWholeShowIsABigPack() {
        listOf(
            "[Anime Time] One Piece (0001-1071+Movies+Specials) [BD+CR] [Dual Audio] [1080p][HEVC 10bit x265] [Batch]",
            "[Erai-raws] One Piece - 001~100 [1080p][Multiple Subtitle]",
            "One Piece English Dubbed.EP.0001-1073.AVC.AAC.1080p",
            "Breaking Bad (2008) Season 1-5 S01-S05 (1080p BluRay x265 HEVC 10bit AAC 5 1 Silence) [QxR]",
            "Breaking.Bad.S01-S02-S03-S04-S05.1080p.BluRay.10bit.HEVC-MkvCage",
            "Game of Thrones Seasons 1 to 8 The Complete Box Set [NVEnc H265 1080p][AAC 6Ch]",
            "[HorribleSubs] Shingeki no Kyojin S1 + S2 + S3 [1080p] (Unofficial Batch)",
            "[Anime Time] Attack on Titan (Shingeki no Kyojin) S01+02+03+04 (Part 1) +OVA [BD][Dual Audio][1080p]",
            "The.Bear.S01-03.MULTi.FRENCH.1080p.WEB.H264",
            "Attack on Titan/Shingeki no Kyojin ALL SEASONS 1080p WEBRip 10bits x265-Rapta",
            "Dark.Complete.Series.2017-2020.2160p",
            "Breaking.Bad.Complete.1080p.BluRay.10bit.x265-HazMatt",
            "Игра престолов / Game of Thrones / Сезоны: 1-8 из 8 / Серии: 1-73 из 73 [2011-2019 WEB-DL 1080p]",
        ).forEach { name -> assertTrue(stream(name).isBigPack(), name) }
    }

    @Test
    fun anEpisodeASeasonOrTwoSeasonsAreNoBigPack() {
        listOf(
            "[Anime Time] One Piece - Season 1 - East Blue (Fixed) [1080p][HEVC 10bit x265][AAC] [Dual Audio]",
            "[df68] One Piece Season 01 (East Blue) v2 (1-62) [1080p][x264][JPN][SUB]",
            "[SubsPlease] Dr. Stone S4 (25-37) (1080p) [Batch]",
            "Arcane.S02.COMPLETE.REPACK.1080p.NF.WEB-DL.DDP5.1.Atmos.H.264-FLUX[TGx]",
            "Arcane (2021) S01-S02 (1080p BluRay x265 10bit EAC3 Mixed Ghost) [QxR]",
            "Fleabag (2016) Season 1-2 S01-S02 (1080p BluRay x265 HEVC 10bit AAC 2.0 RZeroX) [QxR]",
            "Breaking Bad S03 1080p BluRay AV1 Opus [AV1D]",
            "Better Call Saul (2015-2022) S06E13 Saul Gone 1080p x265 10bit",
            "Arcane.S02E01-02-03.1080p.WEB-DL.DUAL.5.1",
            "BBC Planet Earth II COMPLETE E01-E06.1080p.BluRay.x264-lnw Adam",
            "Money Heist (2019-20) Season 3-4 1080p 10bit NF WEBRip x265 HEVC Hindi-Eng DDP 5.1 MSubs",
        ).forEach { name -> assertFalse(stream(name).isBigPack(), name) }
    }

    @Test
    fun onlyTheTorrentsOwnNameCountsNotItsFileLine() {
        val season = stream(
            "[SCY] Attack on Titan Season 3 (BD 1080p Hi10 FLAC) [Dual-Audio]",
            file = "[SCY] Attack on Titan Season 3 - 15 (BD 1080p Hi10 FLAC) [18428DA4].mkv",
        )
        val batch = stream(
            "[Anime Time] One Piece (0001-1071+Movies+Specials) [BD+CR] [Dual Audio] [1080p] [Batch]",
            file = "Season 01 - East Blue/[Anime Time] One Piece - 0001 - I'm Luffy!.mkv",
        )

        assertFalse(season.isBigPack())
        assertTrue(batch.isBigPack())
    }

    @Test
    fun aShowsBigPackRanksAfterItsOtherStreamsButAMovieCollectionKeepsItsPlace() {
        // "One Piece" S01E01, 2026-11-28: the 1071-episode batch had the most seeders and the smallest file.
        val batch = stream("[Anime Time] One Piece (0001-1071+Movies+Specials) [1080p][HEVC x265] [Batch]", 160, 0.45)
        val seasonPack = stream("[Anime Time] One Piece - Season 1 - East Blue (Fixed) [1080p][HEVC x265]", 45, 0.28)
        val episode = ExpectedRelease("One Piece", year = 1999, season = 1, episode = 1)

        val ranked = rankStreams(listOf(batch, seasonPack), 24, episode).values.single().map { it.stream }

        assertEquals(listOf(seasonPack, batch), ranked)

        val collection = stream(
            "Studio Ghibli Collection (1984 - 2020) and Lupin III BDRip 1080p x265",
            seeders = 161,
            gigabytes = 1.9,
            file = "The.Wind.Rises.2013.1080p.BDRip.x265.mkv",
        )
        val film = stream("The Wind Rises (2013) (1080p BluRay x265 HEVC 10bit EAC3 2.0 Japanese)", 230, 4.4)
        val movie = ExpectedRelease("The Wind Rises", year = 2013)

        assertEquals(
            listOf(collection, film),
            rankStreams(listOf(film, collection), 126, movie).values.single().map { it.stream },
        )
    }

    private fun stream(torrent: String, seeders: Int = 50, gigabytes: Double = 1.0, file: String? = null) =
        StreamItem(
            name = "Torrentio\n1080p",
            title = listOfNotNull(torrent, file, "👤 $seeders 💾 $gigabytes GB ⚙️ Tracker").joinToString("\n"),
            infoHash = torrent.hashCode().toUInt().toString(16).padStart(40, '0'),
            addonName = "Torrentio",
            addonId = "addon:torrentio",
            behaviorHints = StreamBehaviorHints(filename = file?.substringAfterLast('/') ?: "$torrent.mkv"),
        )
}
