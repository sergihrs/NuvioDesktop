package com.nuvio.app.features.streams

/**
 * What a stream list is for, as far as a release's name can tell it apart: the title (and the original-language one,
 * when known), its year and the episode.
 */
internal data class ExpectedRelease(
    val title: String,
    val originalTitle: String? = null,
    // A movie's release year, or a show's first year for its first season; left out for the later seasons, since their
    // releases name the year of their own season or none.
    val year: Int? = null,
    val season: Int? = null,
    val episode: Int? = null,
)

/**
 * What a doubtful name points at: the same title named with another year (a remake, or a catalogue's year off by more
 * than one), or something else (another title, episode or language, or an extra).
 */
internal enum class Doubt { YEAR, OTHER }

/**
 * Tells streams whose names point at something else than [expected]: a file named for another title (a wrong file
 * inside the right pack, as "One.Piece.(2023).S02E01" listed for Arcane S02E01), a movie named with another year (a
 * remake or a sequel), a file named for another episode, an extra (a creditless ending, a music video), or a title in
 * another language than the original's: a dubbed release. A name that can't tell (no title in it, another script) is
 * no doubt; neither is a romanised original title the list names next to [expected]'s when the original is in
 * another script ("Kimi no Na wa" for "君の名は。"). A doubt ranks a stream down in the list; see [bestLinkQueue] for the
 * links played without a pick.
 */
internal class ReleaseTitleCheck(private val expected: ExpectedRelease, streams: List<StreamItem>) {
    // The whole title, and for one with a subtitle ("Dune: Part Two") also its main title, which a movie's year then
    // tells apart from the sequels sharing it; the original title when it is written in Latin letters; each with and
    // without a leading article.
    private val titles = listOfNotNull(
        expected.title,
        expected.title.split(subtitleRegex).first(),
        expected.originalTitle?.takeIf { title -> nameTokens(title).all(::isLatin) },
    )
        .map { title -> nameTokens(title.replace(parenthesisedRegex, " ")) }
        .flatMap { tokens -> listOf(tokens, tokens.drop(if (tokens.size > 1 && tokens.first() in articles) 1 else 0)) }
        .filter { it.isNotEmpty() }
        .distinct()

    // For an original title in another script, the titles in names that also name the expected one, as in
    // "Attack on Titan/Shingeki no Kyojin": the list's own romanisations of it.
    private val aliases = streams
        .takeIf { expected.originalTitle?.let { original -> !nameTokens(original).all(::isLatin) } == true }
        .orEmpty()
        .flatMap { it.releaseNames() }
        .filter { name -> matchAt(nameTokens(name)) != null }
        .map(::titlePart)
        .filter { it.isNotEmpty() }
    private val aliasWords = aliases.flatten().toSet()
    private val aliasCompacts = aliases.map { it.joinToString("") }

    /** Why [stream]'s name points at something else than [expected], or null when it doesn't. */
    fun doubt(stream: StreamItem): Doubt? {
        val filename = stream.behaviorHints.filename
        if (filename != null && (namesAnotherEpisode(filename) || extrasRegex.containsMatchIn(filename))) {
            return Doubt.OTHER
        }
        // The file is what plays: a file named for another title is doubtful whatever its torrent is called.
        when (filename?.let(::verdict)) {
            Verdict.SAME -> return null
            Verdict.ANOTHER_YEAR -> return Doubt.YEAR
            Verdict.OTHER -> return Doubt.OTHER
            Verdict.UNKNOWN, null -> Unit
        }
        val verdicts = stream.releaseNames().filter { it != filename }.map(::verdict)
        return when {
            Verdict.SAME in verdicts -> null
            Verdict.OTHER in verdicts -> Doubt.OTHER
            Verdict.ANOTHER_YEAR in verdicts -> Doubt.YEAR
            else -> null
        }
    }

    private enum class Verdict { SAME, ANOTHER_YEAR, OTHER, UNKNOWN }

    private fun verdict(name: String): Verdict {
        val tokens = nameTokens(name)
        val at = matchAt(tokens)
        if (at != null) return if (namesAnotherYear(tokens, at)) Verdict.ANOTHER_YEAR else Verdict.SAME
        val part = titlePart(name)
        return when {
            part.isEmpty() || !part.all(::isLatin) -> Verdict.UNKNOWN
            part.joinToString(" ") in genericNames || sceneFileRegex.matches(name) -> Verdict.UNKNOWN
            isAlias(part) || titles.any { title -> resembles(part.joinToString(""), title) } -> Verdict.SAME
            else -> Verdict.OTHER
        }
    }

    /** A title part the list's own names give as the expected title's: inside one of them, or all of its words. */
    private fun isAlias(part: List<String>): Boolean {
        val compact = part.joinToString("")
        return (compact.length >= MinCompactTitle && aliasCompacts.any { compact in it }) || aliasWords.containsAll(part)
    }

    /**
     * A title written another way: its initials ("GOT"), or a slip of one letter in a longer one ("Interstelar",
     * "ShÅgun" read as "Shagun"). Two letters off is already another language's title ("Interestelar").
     */
    private fun resembles(compactPart: String, title: List<String>): Boolean {
        if (title.size >= 2 && compactPart == title.joinToString("") { it.take(1) }) return true
        val compactTitle = title.joinToString("")
        return compactTitle.length >= MinSlipTitle && editDistance(compactPart, compactTitle) <= 1
    }

    /** Where a title starts in [tokens], word for word or with words run together ("Spiderman"); null if nowhere. */
    private fun matchAt(tokens: List<String>): Int? {
        if (titles.isEmpty()) return 0
        return titles.firstNotNullOfOrNull { title -> matchAt(tokens, title) }
    }

    private fun matchAt(tokens: List<String>, title: List<String>): Int? {
        for (start in 0..tokens.size - title.size) {
            if (title.indices.all { tokens[start + it] == title[it] }) return start
        }
        val compactTitle = title.joinToString("")
        if (compactTitle.length < MinCompactTitle) return null
        for (start in tokens.indices) {
            val joined = StringBuilder()
            for (index in start until tokens.size) {
                joined.append(tokens[index])
                if (joined.length >= compactTitle.length) {
                    // Also glued to what follows, as in "InterstellarM1080".
                    if (joined.startsWith(compactTitle)) return start
                    break
                }
                if (!compactTitle.startsWith(joined)) break
            }
        }
        return null
    }

    /** A name whose first year after the title is another one than [ExpectedRelease.year], a year either side. */
    private fun namesAnotherYear(tokens: List<String>, titleAt: Int): Boolean {
        val year = expected.year ?: return false
        val named = tokens.drop(titleAt).firstNotNullOfOrNull { token -> token.takeIf(::isYear)?.toInt() } ?: return false
        return named !in year - 1..year + 1
    }

    /** A file named with a season and episode that is not the expected one. */
    private fun namesAnotherEpisode(filename: String): Boolean {
        val season = expected.season ?: return false
        val episode = expected.episode ?: return false
        val (namedSeason, namedEpisode) = FilenameEpisodeMatcher.extractSeasonEpisode(filename) ?: return false
        return namedSeason != null && (namedSeason != season || namedEpisode != episode)
    }
}

// Below this, a title run together could hide inside other words.
private const val MinCompactTitle = 5

// Below this, one letter changes a short title into another word.
private const val MinSlipTitle = 6

/** The file name, then each line of the title and description; the name only tells the addon and resolution. */
private fun StreamItem.releaseNames(): List<String> =
    listOfNotNull(behaviorHints.filename) +
        listOfNotNull(title, description).flatMap { it.lines() }.map { it.trim() }.filter { line ->
            line.isNotEmpty() && statsMarkers.none { it in line }
        }

// The seeders, size and source line of torrent addons.
internal val statsMarkers = listOf("👤", "💾", "⚙")

private val parenthesisedRegex = Regex("""\([^)]*\)""")
private val subtitleRegex = Regex(""":| [-–—] """)
private val articles = setOf("the", "a", "an")

/** The words of a name: lower case, accents dropped, apostrophes joined, "&" as "and", Roman numerals as digits. */
private fun nameTokens(name: String): List<String> {
    val folded = StringBuilder(name.length)
    name.lowercase().forEach { char ->
        when {
            char in apostrophes -> Unit
            char == '&' -> folded.append(" and ")
            else -> folded.append(foldedLetters[char] ?: char.toString())
        }
    }
    return folded.split(nonWordRegex).filter { it.isNotEmpty() }.map { romanNumerals[it] ?: it }
}

private val apostrophes = setOf('\'', '’', '`')
private val nonWordRegex = Regex("""[^\p{L}\p{N}]+""")
private val romanNumerals = mapOf("ii" to "2", "iii" to "3", "iv" to "4", "vi" to "6", "vii" to "7", "viii" to "8", "ix" to "9")

private val foldedLetters: Map<Char, String> = buildMap {
    fun fold(chars: String, to: String) = chars.forEach { put(it, to) }
    fold("àáâãäåāăą", "a")
    fold("çćĉċč", "c")
    fold("ďđð", "d")
    fold("èéêëēĕėęě", "e")
    fold("ĝğġģ", "g")
    fold("ĥħ", "h")
    fold("ìíîïĩīĭįı", "i")
    fold("ĵ", "j")
    fold("ķ", "k")
    fold("ĺļľŀł", "l")
    fold("ñńņňŉ", "n")
    fold("òóôõöøōŏő", "o")
    fold("ŕŗř", "r")
    fold("śŝşš", "s")
    fold("ţťŧ", "t")
    fold("ùúûüũūŭůűų", "u")
    fold("ŵ", "w")
    fold("ýÿŷ", "y")
    fold("źżž", "z")
    put('ß', "ss")
    put('æ', "ae")
    put('œ', "oe")
    put('þ', "th")
}

/**
 * The words a name starts with before what describes the release (a year, a season or episode, a resolution, a
 * codec, an episode number, anything in brackets), after any bracketed group tag in front.
 */
private fun titlePart(name: String): List<String> =
    nameTokens(name.replace(leadingTagsRegex, "").replace(extensionRegex, "").substringBefore('[').substringBefore('('))
        .takeWhile { !isReleaseMarker(it) }

private val leadingTagsRegex = Regex("""^(\s*[\[(【][^\])】]*[\])】])+""")
private val extensionRegex = Regex("""\.(mkv|mp4|avi|m4v|ts|webm)$""", RegexOption.IGNORE_CASE)

private fun isReleaseMarker(token: String): Boolean =
    isYear(token) || releaseMarkerRegex.matches(token) || token in releaseWords

/** Latin letters and digits only, once accents are dropped. */
private fun isLatin(word: String): Boolean = word.all { it in 'a'..'z' || it.isDigit() }

private fun isYear(token: String): Boolean = token.length == 4 && (token.startsWith("19") || token.startsWith("20")) &&
    token.all { it.isDigit() }

private val releaseMarkerRegex = Regex("""s\d{1,3}(e\d{1,4}.*)?|e\d{1,4}.*|ep\d{1,4}.*|\d{1,2}x\d{1,4}|\d{3,4}[pi]|\d{1,3}|[248]k""")
private val releaseWords = setOf(
    "season", "seasons", "saison", "temporada", "stagione", "staffel", "sezon", "complete", "completa", "batch", "uhd",
    "web", "webrip", "bluray", "bdrip", "bd", "hdtv", "remux", "hevc", "avc", "x264", "x265", "h264", "h265", "10bit",
    "dual", "multi", "imax", "extended", "remastered", "proper", "repack", "ep", "episode", "cap",
)

// Extras a pack holds next to the episodes or the movie.
private val extrasRegex = Regex(
    """^(nc)?(ed|op)\s?\d|\b(nced|ncop|creditless|featurette|storyboard|filmography|music video|making of|deleted scenes?)\b|""" +
        """\b(cm|pv|mv)\s?\d*\b""",
    RegexOption.IGNORE_CASE,
)

// File names that name no title at all.
private val genericNames = setOf("video", "movie", "film", "sample")

// A scene file named by its group and an abbreviation, all lower case, as in "fsi-tloo1080.mkv".
private val sceneFileRegex = Regex("""[a-z0-9]{2,12}-[a-z0-9][^A-Z\s]*""")

/** Edits (a letter added, dropped, changed, or two swapped) that turn one word into the other. */
private fun editDistance(a: String, b: String): Int {
    val distance = Array(a.length + 1) { IntArray(b.length + 1) }
    for (i in 0..a.length) distance[i][0] = i
    for (j in 0..b.length) distance[0][j] = j
    for (i in 1..a.length) {
        for (j in 1..b.length) {
            val cost = if (a[i - 1] == b[j - 1]) 0 else 1
            var best = minOf(distance[i - 1][j] + 1, distance[i][j - 1] + 1, distance[i - 1][j - 1] + cost)
            if (i > 1 && j > 1 && a[i - 1] == b[j - 2] && a[i - 2] == b[j - 1]) {
                best = minOf(best, distance[i - 2][j - 2] + 1)
            }
            distance[i][j] = best
        }
    }
    return distance[a.length][b.length]
}
