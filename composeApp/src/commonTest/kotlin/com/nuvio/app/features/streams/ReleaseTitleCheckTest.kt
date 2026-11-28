package com.nuvio.app.features.streams

import kotlin.test.Test
import kotlin.test.assertEquals

class ReleaseTitleCheckTest {
    @Test
    fun aWrongFileInsideTheRightPackIsDoubtful() {
        val wrongFile = stream("Arcane.2021.S02.2160p.NF.WEBRip.x265-AAA", "One.Piece.(2023).S02E01.2160p.NF.WEB-DL.mkv")
        val right = stream("Arcane.S02.1080p.NF.WEB-DL-BBB", "Arcane.S02E01.Heavy.Is.the.Crown.1080p.mkv")

        assertEquals(listOf(true, false), doubts(ExpectedRelease("Arcane", season = 2, episode = 1), wrongFile, right))
    }

    @Test
    fun anotherScriptAndAnUntitledFileAreNoDoubt() {
        val cyrillic = stream("Бумажный дом [S03] (2019) WEB-DL 1080p", "Бумажный.дом.S03E02.mkv")
        val untitled = stream("Money.Heist.S03.1080p.WEB-DL-DDD", "S03E02 Aikido.mkv")

        assertEquals(listOf(false, false), doubts(ExpectedRelease("Money Heist", season = 3, episode = 2), cyrillic, untitled))
    }

    @Test
    fun aLocalTitleMatchesOnlyAsTheOriginalOne() {
        val original = stream("La.casa.de.papel.S03.1080p.NF.WEB-DL-CCC", "La.casa.de.papel.S03E02.mkv")
        val italian = stream("La.Casa.Di.Carta.S03.1080p.NF.WEB-DL-DDD", "La.casa.di.carta.S03E02.mkv")
        val moneyHeist = ExpectedRelease("Money Heist", originalTitle = "La casa de papel", season = 3, episode = 2)

        assertEquals(listOf(false, true), doubts(moneyHeist, original, italian))
        assertEquals(
            listOf(false),
            doubts(ExpectedRelease("Pan's Labyrinth", originalTitle = "El laberinto del fauno", year = 2006), stream("El.Laberinto.del.Fauno.2006.1080p.BluRay")),
        )
        // Dubbed releases of English-language works stay doubtful.
        assertEquals(
            listOf(true),
            doubts(ExpectedRelease("Sinners", originalTitle = "Sinners", year = 2025), stream("Pecadores.2025.1080p.WEB-DL.DUAL")),
        )
        assertEquals(
            listOf(true),
            doubts(ExpectedRelease("Interstellar", originalTitle = "Interstellar", year = 2014), stream("Interestelar.2014.1080p.Dublado")),
        )
        assertEquals(
            listOf(true),
            doubts(
                ExpectedRelease("Game of Thrones", originalTitle = "Game of Thrones", season = 6, episode = 9),
                stream("Juego de tronos Temporada 6 [BluRay 1080p]", "Juego de tronos 6x09 BDR1080.mkv"),
            ),
        )
        // Without the original title, a local title is a dub as far as anyone can tell.
        assertEquals(listOf(true), doubts(ExpectedRelease("Money Heist", season = 3, episode = 2), original))
    }

    @Test
    fun anOriginalInAnotherScriptTakesTheRomanisationsTheListGivesNextToTheTitle() {
        val expected = ExpectedRelease("Attack on Titan", originalTitle = "進撃の巨人", season = 3, episode = 15)
        val coNamed = stream("Attack on Titan/Shingeki no Kyojin ALL SEASONS 1080p", "Shingeki no Kyojin - S03E15 - Descent.mkv")
        val romaji = stream("[Group] Shingeki no Kyojin S3 - 52 [1080p]", "[Group] Shingeki no Kyojin S03E15 [1080p].mkv")
        val french = stream("L'attaque des Titans Saison 3 MULTI 1080p HDTV", "L.attaque.des.Titans.S03E15.mkv")

        assertEquals(listOf(false, false, true), doubts(expected, coNamed, romaji, french))
    }

    @Test
    fun aSequelOrRemakeIsToldByItsYear() {
        val expected = ExpectedRelease("Dune: Part Two", year = 2024)
        val first = stream("Dune.2021.2160p.WEB-DL.x265-AAA")
        val sequel = stream("Dune.Part.Two.2024.2160p.WEB-DL.x265-BBB")
        val oneYearOff = stream("Dune.Part.Two.2023.1080p.WEB-DL.x265-CCC")

        assertEquals(listOf(true, false, false), doubts(expected, first, sequel, oneYearOff))
        assertEquals(Doubt.YEAR, ReleaseTitleCheck(expected, emptyList()).doubt(first))
    }

    @Test
    fun onlyTheSameTitleWithAnotherYearIsAYearDoubt() {
        val check = ReleaseTitleCheck(ExpectedRelease("Pulse", year = 2005), emptyList())

        assertEquals(Doubt.YEAR, check.doubt(stream("Pulse.2001.1080p.BluRay.x264-AAA")))
        assertEquals(Doubt.OTHER, check.doubt(stream("Kairo.2001.1080p.BluRay.x264-BBB")))
        assertEquals(null, check.doubt(stream("Pulse.2005.1080p.BluRay.x264-CCC")))
    }

    @Test
    fun aFirstSeasonEpisodeNamedWithAnotherYearThanTheShowsIsAYearDoubt() {
        // "One Piece" (1999) S01E01, 2026-11-28: the live-action remake's first episode is listed for it.
        val check = ReleaseTitleCheck(ExpectedRelease("One Piece", year = 1999, season = 1, episode = 1), emptyList())

        assertEquals(Doubt.YEAR, check.doubt(stream("ONE PIECE 2023 S01E01 ROMANCE DAWN 1080p NF WEB-DL H 264-FLUX")))
        val season = stream("One Piece (1999-2000) s01e01-15 [1080p]", "One Piece (1999) s01e01.mkv")
        assertEquals(null, check.doubt(season))
        assertEquals(null, check.doubt(stream("[Anime Time] One Piece (0001-1071) [1080p]", "One Piece - 0001.mkv")))
    }

    @Test
    fun aFileNamedForAnotherEpisodeOrAnExtraIsDoubtful() {
        val expected = ExpectedRelease("Chainsaw Man", season = 1, episode = 6)
        val other = stream("Chainsaw.Man.S01.1080p.BluRay-AAA", "Chainsaw.Man.S01E07.1080p.mkv")
        val ending = stream("[Group] Chainsaw Man (Season 1) [BD 1080p]", "ED 06.mkv")
        val absolute = stream("[Group] Chainsaw Man - 06 (1080p)", "[Group] Chainsaw Man - 06 (1080p).mkv")

        assertEquals(listOf(true, true, false), doubts(expected, other, ending, absolute))
    }

    @Test
    fun spellingsOfTheSameTitleMatch() {
        assertEquals(listOf(false), doubts(ExpectedRelease("Game of Thrones", season = 6, episode = 9), stream("Game.of.Thrones.S06.1080p", "GOT.S06E09.1080p.mkv")))
        assertEquals(listOf(false), doubts(ExpectedRelease("Interstellar", year = 2014), stream("Interstelar.2014.1080p.BluRay.x264")))
        assertEquals(listOf(false), doubts(ExpectedRelease("Shōgun", season = 1, episode = 4), stream("Shogun.2024.S01E04.1080p.DSNP.WEB-DL")))
        assertEquals(listOf(false), doubts(ExpectedRelease("Spider-Man: Brand New Day", year = 2026), stream("Spiderman.Brand.New.Day.2026.1080p")))
        assertEquals(listOf(false), doubts(ExpectedRelease("The Wire", season = 4, episode = 5), stream("The Wire Season 4", "TheWireS04E05-1080p.mkv")))
        assertEquals(listOf(false), doubts(ExpectedRelease("The Lives of Others", year = 2006), stream("The.Lives.of.Others.2006.1080p.BluRay-FSiHD", "fsi-tloo1080.mkv")))
    }

    private fun doubts(expected: ExpectedRelease, vararg streams: StreamItem): List<Boolean> {
        val check = ReleaseTitleCheck(expected, streams.toList())
        return streams.map { check.doubt(it) != null }
    }

    private fun stream(torrent: String, file: String = "$torrent.mkv") = StreamItem(
        name = "Torrentio\n1080p",
        title = "$torrent\n$file\n👤 10 💾 1.0 GB ⚙️ Tracker",
        addonName = "Torrentio",
        addonId = "addon:torrentio",
        behaviorHints = StreamBehaviorHints(filename = file),
    )
}
