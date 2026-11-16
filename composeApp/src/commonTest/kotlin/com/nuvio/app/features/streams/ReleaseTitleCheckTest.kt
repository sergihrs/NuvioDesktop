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
    fun anotherScriptAnAliasTheListNamesAndAnUntitledFileAreNoDoubt() {
        val cyrillic = stream("Бумажный дом [S03] (2019) WEB-DL 1080p", "Бумажный.дом.S03E02.mkv")
        val alias = stream("Бумажный дом / Money Heist / La Casa de Papel [S01-05] WEB-DL 1080p", "La.Casa.de.Papel.S03E02.mkv")
        val aliasOnly = stream("La.casa.de.papel.S03.1080p.NF.WEB-DL-CCC", "La.casa.de.papel.S03E02.mkv")
        val untitled = stream("Money.Heist.S03.1080p.WEB-DL-DDD", "S03E02 Aikido.mkv")

        assertEquals(
            listOf(false, false, false, false),
            doubts(ExpectedRelease("Money Heist", season = 3, episode = 2), cyrillic, alias, aliasOnly, untitled),
        )
    }

    @Test
    fun aSequelOrRemakeIsToldByItsYear() {
        val expected = ExpectedRelease("Dune: Part Two", year = 2024)
        val first = stream("Dune.2021.2160p.WEB-DL.x265-AAA")
        val sequel = stream("Dune.Part.Two.2024.2160p.WEB-DL.x265-BBB")
        val oneYearOff = stream("Dune.Part.Two.2023.1080p.WEB-DL.x265-CCC")

        assertEquals(listOf(true, false, false), doubts(expected, first, sequel, oneYearOff))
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
        return streams.map(check::isDoubtful)
    }

    private fun stream(torrent: String, file: String = "$torrent.mkv") = StreamItem(
        name = "Torrentio\n1080p",
        title = "$torrent\n$file\n👤 10 💾 1.0 GB ⚙️ Tracker",
        addonName = "Torrentio",
        addonId = "addon:torrentio",
        behaviorHints = StreamBehaviorHints(filename = file),
    )
}
