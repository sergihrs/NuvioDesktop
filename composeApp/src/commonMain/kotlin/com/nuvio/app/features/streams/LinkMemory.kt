package com.nuvio.app.features.streams

import kotlin.concurrent.Volatile
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/**
 * What probes and playback learned about torrents, so a later list (the next episode, the same title again) skips
 * links found dead, plays proven ones without a probe, and ranks down torrents with big pieces. A verdict holds for a
 * while only: swarms change. Per show, it also keeps the proven torrent that holds more episodes (a pack) with its
 * file for each episode, so the next one plays from it at once.
 */
internal class LinkMemory(
    private val load: () -> String?,
    private val save: (String) -> Unit,
    private val now: () -> Long,
) {
    // Replaced whole on every change, so readers on other threads see one state or the next.
    @Volatile
    private var state: LinkMemoryState? = null

    fun isProven(infoHash: String): Boolean =
        link(infoHash)?.provenAtMs?.let { now() - it < ProvenForMs } == true

    fun isDead(infoHash: String): Boolean =
        link(infoHash)?.deadAtMs?.let { now() - it < DeadForMs } == true

    /** The piece size, once known: it never changes for a torrent. */
    fun pieceBytes(infoHash: String): Long? = link(infoHash)?.pieceBytes

    /** Remembers a race: the links that passed are proven, those that sent nothing while the network answered dead. */
    fun remember(readings: List<LinkReading>) = update { links, packs ->
        val at = now()
        val updated = links.toMutableMap()
        readings.forEach { reading ->
            val hash = reading.target.infoHash
            val known = updated[hash] ?: RememberedLink()
            updated[hash] = known.copy(
                provenAtMs = if (reading.passes) at else known.provenAtMs,
                deadAtMs = if (reading.verdict == LinkVerdict.NO_PEERS) at else known.deadAtMs,
                pieceBytes = reading.pieceBytes ?: known.pieceBytes,
            )
        }
        updated to packs
    }

    /** Marks a link proven again: it just played, or pre-buffered, as fast as it needs. */
    fun prove(infoHash: String) = update { links, packs ->
        val known = links[infoHash] ?: RememberedLink()
        links + (infoHash to known.copy(provenAtMs = now(), deadAtMs = null)) to packs
    }

    /**
     * Remembers the link [found] as the pack [showId] plays from, with its file for each episode: when it holds more
     * than one, and its name fits the show.
     */
    fun rememberPack(showId: String, found: LinkReading) {
        val stream = found.target.stream
        val episodeFiles = found.episodeFiles
        val infoHash = stream.p2pInfoHash ?: return
        if (episodeFiles.size < 2 || found.target.doubtful) return
        update { links, packs ->
            val pack = RememberedPack(
                infoHash = infoHash,
                name = stream.name,
                // The torrent's name: the file line under it names the episode it was found for.
                title = stream.title?.lineSequence()?.firstOrNull(),
                sources = stream.sources,
                addonName = stream.addonName,
                addonId = stream.addonId,
                bingeGroup = stream.behaviorHints.bingeGroup,
                episodes = episodeFiles.mapKeys { (key, _) -> key.id },
            )
            links + (infoHash to (links[infoHash] ?: RememberedLink())) to packs + (showId to pack)
        }
    }

    /** The stream of [showId]'s proven pack for an episode, while the pack is proven and holds it. */
    fun packStream(showId: String, episode: EpisodeKey): StreamItem? {
        val pack = current().packs[showId] ?: return null
        if (!isProven(pack.infoHash)) return null
        val file = pack.episodes[episode.id] ?: return null
        return StreamItem(
            name = pack.name,
            title = pack.title,
            infoHash = pack.infoHash,
            fileIdx = file.index,
            sources = pack.sources,
            addonName = pack.addonName,
            addonId = pack.addonId,
            behaviorHints = StreamBehaviorHints(filename = file.name, bingeGroup = pack.bingeGroup),
        )
    }

    private fun link(infoHash: String): RememberedLink? = current().links[infoHash]

    private fun current(): LinkMemoryState = state ?: (
        load()?.let { runCatching { json.decodeFromString(LinkMemoryState.serializer(), it) }.getOrNull() }
            ?: LinkMemoryState()
        ).also { state = it }

    private fun update(
        change: (Map<String, RememberedLink>, Map<String, RememberedPack>) ->
        Pair<Map<String, RememberedLink>, Map<String, RememberedPack>>,
    ) {
        val (links, packs) = change(current().links, current().packs)
        // The links most recently heard of, up to a bound; a piece size alone is kept as long as it fits.
        val kept = links.entries
            .sortedByDescending { (_, link) -> maxOf(link.provenAtMs ?: 0L, link.deadAtMs ?: 0L) }
            .take(MaxLinks)
            .associate { it.key to it.value }
        val updated = LinkMemoryState(kept, packs.filterValues { it.infoHash in kept })
        state = updated
        save(json.encodeToString(LinkMemoryState.serializer(), updated))
    }

    companion object {
        // Proven for 3 hours: an evening's episodes, re-checked by the next episode's pre-buffer each time. Longer
        // would play links whose seeders have left without a probe; a stale "proven" costs a stall, a stale "dead"
        // only a probe, so dead is forgotten sooner.
        const val ProvenForMs = 3 * 60 * 60 * 1000L
        const val DeadForMs = 30 * 60 * 1000L
        private const val MaxLinks = 500
        private val json = Json { ignoreUnknownKeys = true }
    }
}

/** A season and episode, as a pack's files name them. */
internal data class EpisodeKey(val season: Int, val episode: Int) : Comparable<EpisodeKey> {
    val id: String get() = "$season:$episode"

    override fun compareTo(other: EpisodeKey): Int = compareValuesBy(this, other, { it.season }, { it.episode })
}

@Serializable
internal data class EpisodeFile(val index: Int, val name: String)

@Serializable
internal data class LinkMemoryState(
    val links: Map<String, RememberedLink> = emptyMap(),
    // By show.
    val packs: Map<String, RememberedPack> = emptyMap(),
)

@Serializable
internal data class RememberedLink(
    val provenAtMs: Long? = null,
    val deadAtMs: Long? = null,
    val pieceBytes: Long? = null,
)

@Serializable
internal data class RememberedPack(
    val infoHash: String,
    val name: String?,
    val title: String?,
    val sources: List<String>,
    val addonName: String,
    val addonId: String,
    val bingeGroup: String?,
    // By EpisodeKey.id.
    val episodes: Map<String, EpisodeFile>,
)

/** The app's memory of links, kept where the platform's link probe keeps it. */
internal val linkMemory = LinkMemory(LinkProbe::loadMemory, LinkProbe::saveMemory, ::epochMs)
