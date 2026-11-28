package com.nuvio.app.features.streams

/**
 * Whether a torrent's name says it holds a whole show or a big part of one: [BigPackSeasons] or more seasons
 * ("S01-S05", "Seasons 1 to 8", "S1 + S2 + S3"), a run of [BigPackEpisodes] or more episodes ("0001-1071"), or the
 * complete series ("Complete Series", "Integrale", "Breaking.Bad.Complete.1080p"). Only the torrent's own name counts,
 * the first line of its texts: the file line below it names one episode ("Season 3 - 15"). A single season, however
 * long, is no big pack.
 */
internal fun StreamItem.isBigPack(): Boolean = listOfNotNull(title, description)
    .mapNotNull { text -> text.lineSequence().firstOrNull()?.takeIf { line -> statsMarkers.none { it in line } } }
    .any { name ->
        val episodes = episodesNamed(name)
        wholeShowRegex.containsMatchIn(name) ||
            completeRegex.containsMatchIn(name) && !partRegex.containsMatchIn(name) && episodes == 0 ||
            seasonsNamed(name) >= BigPackSeasons ||
            episodes >= BigPackEpisodes
    }

private fun seasonsNamed(name: String): Int {
    val ranges = seasonRangeRegexes.flatMap { it.findAll(name) }.mapNotNull { match ->
        val (first, last) = match.destructured.toList().map(String::toInt)
        (last - first + 1).takeIf { first < last && last <= MaxSeason }
    }
    val lists = seasonListRegexes.flatMap { it.findAll(name) }.mapNotNull { match ->
        digitsRegex.findAll(match.value).map { it.value.toInt() }.toSet().takeIf { it.max() <= MaxSeason }?.size
    }
    return (ranges + lists).maxOrNull() ?: 0
}

private fun episodesNamed(name: String): Int = episodeRangeRegex.findAll(name).mapNotNull { match ->
    val (firstText, lastText) = match.destructured
    val first = firstText.toInt()
    val last = lastText.toInt()
    val years = listOf(firstText, lastText).any { it.length == 4 && it.toInt() in 1900..2099 }
    (last - first + 1).takeIf { !years && first < last }
}.maxOrNull() ?: 0

private const val BigPackSeasons = 3
private const val BigPackEpisodes = 100
private const val MaxSeason = 40

private const val SeasonWord =
    """(?:seasons?|series|sezon[y]?|stagion[ei]|temporadas?|saisons?|staffeln?|сезон[ыа]?:?)"""

// "S01-S05", "S01-05", "Season 1-5", "Seasons 1 to 8", "Сезон: 1-3".
private val seasonRangeRegexes = listOf(
    Regex("""\bS(\d{1,2})\s*(?:-|~|–|to)\s*S(\d{1,2})\b(?!\s*E\d)""", RegexOption.IGNORE_CASE),
    Regex("""\bS(\d{1,2})-(\d{1,2})\b(?!\s*E\d)""", RegexOption.IGNORE_CASE),
    Regex("""(?<![\p{L}\d])$SeasonWord[\s.]*0?(\d{1,2})\s*(?:-|~|–|to|a)\s*0?(\d{1,2})\b""", RegexOption.IGNORE_CASE),
)

// "S01+02+03", "S1 + S2 + S3", "S01.S02.S03", "Season 1 2 3", "Seasons 1 and 2". Without an "S" each, a number after a
// space or dot is an episode ("S03 07").
private val seasonListRegexes = listOf(
    Regex("""\bS\d{1,2}(?:(?:\s*[+,&/]\s*S?\d{1,2}|[\s.-]+S\d{1,2})\b(?!\s*E\d))+""", RegexOption.IGNORE_CASE),
    Regex("""(?<![\p{L}\d])$SeasonWord\s*\d{1,2}(?:\s*(?:[ /,+&]|and|e|y)\s*\d{1,2}\b)+""", RegexOption.IGNORE_CASE),
)

// "(0001-1071", "001~100", "EP.0001-1073"; not "x265-10bit" nor "5.1-2.0"'s decimals, and two years are no episodes.
private val episodeRangeRegex = Regex(
    """(?<!\w)(?:E|EP)?\.?(\d{1,4})\s*(?:-|~|–|to)\s*(?:E|EP)?(\d{1,4})(?!\w|\.\d)""",
    RegexOption.IGNORE_CASE,
)
private val wholeShowRegex = Regex(
    """complete[\s._-]*(?:series|collection|box[\s._-]*set|seasons)|\bintegrale\b|\ball[\s._-]*seasons\b|""" +
        """\bbox[\s._-]*set\b""",
    RegexOption.IGNORE_CASE,
)

// "Complete" alone is the whole show only when the name names no season, part or episode.
private val completeRegex = Regex("""\bcomplete\b""", RegexOption.IGNORE_CASE)
private val partRegex = Regex(
    """\bS\d{1,2}|\bE\d{1,4}\b|season|sezon|stagion|temporad|saison|staffel|сезон|\bpart\b|\bcour\b|\bvol""",
    RegexOption.IGNORE_CASE,
)
private val digitsRegex = Regex("""\d{1,2}""")
