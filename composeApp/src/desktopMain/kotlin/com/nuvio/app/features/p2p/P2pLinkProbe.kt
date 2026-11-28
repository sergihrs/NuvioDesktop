package com.nuvio.app.features.p2p

import co.touchlab.kermit.Logger
import com.nuvio.app.core.storage.DesktopStorage
import com.nuvio.app.features.streams.EpisodeFile
import com.nuvio.app.features.streams.EpisodeKey
import com.nuvio.app.features.streams.FilenameEpisodeMatcher
import com.nuvio.app.features.streams.Keep
import com.nuvio.app.features.streams.LinkProbeSample
import com.nuvio.app.features.streams.LinkProbeTarget
import com.nuvio.app.features.streams.LinkReading
import com.nuvio.app.features.streams.noPeerYet
import com.nuvio.app.features.streams.rateSinceFirstByte
import com.nuvio.app.features.streams.readLinkProbe
import com.nuvio.app.features.streams.triesOn
import com.nuvio.engine.NuvioEngine
import com.nuvio.engine.NuvioStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private const val SAMPLE_INTERVAL_MS = 1_000L
// No tracker or DHT answer by then: no network, so no link can be found.
private const val OFFLINE_AFTER_MS = 8_000L

/**
 * Tries a torrent on an engine of its own (an engine reports its peers for all its torrents together), with upload
 * disabled. It reads its file from the start through the engine's loopback URL, as playback does, so the engine
 * fetches the head pieces first, until the link passes or its try ends; it ends early when no tracker or peer
 * answers at all. A kept link's engine stays and reads on.
 *
 * Probes live in a folder of the cache that is emptied at startup and on exit, so nothing they fetched outlives the
 * app unless playback took it over.
 */
internal object P2pLinkProbe {
    private val log = Logger.withTag("P2pLinkProbe")
    private val probeRoot = DesktopStorage.cacheDir.resolve("nuvio-link-probe").toFile()
    private val probes = AtomicInteger()

    // Parked pieces waiting for their playback, by info hash.
    private val prepared = ConcurrentHashMap<String, PreparedPayload>()

    init {
        Runtime.getRuntime().addShutdownHook(Thread({ probeRoot.deleteRecursively() }, "nuvio-link-probe-cleanup"))
    }

    /** Deletes what an earlier run left behind; called at startup. */
    fun clearLeftovers() {
        Thread({ probeRoot.deleteRecursively() }, "nuvio-link-probe-cleanup").start()
    }

    suspend fun probe(target: LinkProbeTarget, trying: Boolean, keep: (LinkReading) -> Keep?): LinkReading =
        withContext(Dispatchers.IO) {
            P2pSettingsRepository.ensureLoaded()
            val probe = Probe(target, File(probeRoot, "probe-${probes.incrementAndGet()}"))
            try {
                coroutineScope {
                    probe.start(this)
                    val startedAtMs = nowMs()
                    while (trying && probe.isReading) {
                        delay(SAMPLE_INTERVAL_MS)
                        val elapsedMs = nowMs() - startedAtMs
                        probe.sample(elapsedMs)
                        val reading = probe.reading(finished = false)
                        if (reading.passes || !reading.triesOn(elapsedMs)) break
                        if (noPeerYet(reading.heldBytes, probe.peers, elapsedMs)) break
                        if (elapsedMs >= OFFLINE_AFTER_MS && !probe.reachedNetwork()) break
                    }
                    val reading = probe.reading(finished = true)
                    keep(reading)?.let { kept ->
                        probe.readOn(startedAtMs, kept.readOn)
                        probe.stop()
                        if (kept.park) probe.park() else probe.handOver()
                    }
                    reading
                }
            } finally {
                withContext(NonCancellable) {
                    probe.stop()
                    if (prepared.values.none { it.directory == probe.directory }) probe.directory.deleteRecursively()
                }
            }
        }

    /** Moves parked pieces of a torrent into the stream cache, for the playback that starts it now. */
    suspend fun adoptPrepared(infoHash: String): Boolean {
        val payload = prepared.remove(infoHash.lowercase()) ?: return false
        return P2pStreamingEngine.adoptPayload(payload.torrentId, payload.payload).also { adopted ->
            if (!adopted) log.i { "Pre-buffered pieces of ${infoHash.take(12)} not kept: the stream cache has the torrent" }
            payload.directory.deleteRecursively()
        }
    }

    /**
     * Reads the playing stream at [url] from [fromByte] while [keepReading] says so, asked every second. The read is
     * not waited for once it ends: a read blocked on a piece of the playing engine ends only when the piece comes.
     */
    suspend fun readAhead(url: String, fromByte: Long, keepReading: (Long, Double) -> Boolean) {
        val reader = RangeReader(url, fromByte)
        val reading = readerScope.launch { reader.read() }
        val samples = mutableListOf<LinkProbeSample>()
        val startedAtMs = nowMs()
        try {
            do {
                delay(SAMPLE_INTERVAL_MS)
                samples += LinkProbeSample(nowMs() - startedAtMs, reader.receivedBytes, 0)
            } while (keepReading(reader.receivedBytes, rateSinceFirstByte(samples)))
        } finally {
            reader.close()
            reading.cancel()
        }
    }

    private class PreparedPayload(val torrentId: String, val directory: File, val payload: File)

    private class Probe(val target: LinkProbeTarget, val directory: File) {
        private val samples = mutableListOf<LinkProbeSample>()

        @Volatile
        private var engine: NuvioEngine? = null

        @Volatile
        private var reader: RangeReader? = null

        @Volatile
        private var torrentId: String? = null

        @Volatile
        private var stream: NuvioStream? = null
        private var pieceBytes: Long? = null

        @Volatile
        var peers = 0
            private set

        @Volatile
        private var episodeFiles: Map<EpisodeKey, EpisodeFile> = emptyMap()
        private var job: Job? = null

        val isReading: Boolean get() = job?.isActive == true

        /** Joins the swarm and reads the file from its start. */
        fun start(scope: CoroutineScope) {
            job = scope.launch {
                try {
                    val activeEngine = createEngine().also { engine = it }
                    val id = activeEngine.addMagnet(
                        buildP2pMagnetUri(target.infoHash, (P2pStreamingEngine.DEFAULT_TRACKERS + target.stream.p2pTrackers).distinct()),
                    )
                    torrentId = id
                    val activeStream = activeEngine.prepareListedFile(id, target.stream.p2pFileIdx, target.stream.behaviorHints.filename)
                    stream = activeStream
                    episodeFiles = runCatching { episodeFiles(activeEngine.files(id).map { it.index to it.path }) }
                        .getOrDefault(emptyMap())
                    RangeReader(activeStream.url, 0).also { reader = it }.read()
                } catch (cancellation: CancellationException) {
                    throw cancellation
                } catch (error: Exception) {
                    log.w(error) { "Probe of ${target.infoHash.take(12)} failed" }
                }
            }
        }

        /** Reads on while [keepReading] says so, asked every second with the bytes held and the rate. */
        suspend fun readOn(startedAtMs: Long, keepReading: (Long, Double) -> Boolean) {
            while (keepReading(reader?.receivedBytes ?: 0L, reading(finished = false).bitsPerSecond)) {
                delay(SAMPLE_INTERVAL_MS)
                sample(nowMs() - startedAtMs)
            }
        }

        suspend fun sample(elapsedMs: Long) {
            val activeEngine = engine ?: return
            stream?.let { activeStream ->
                runCatching { activeEngine.currentStreamStats(activeStream.id) }.getOrNull()
                    ?.takeIf { it.activeDemands > 0 && it.primaryDemandEnd > it.primaryDemandStart }
                    ?.let { route ->
                        // The piece being waited for, cut where the file starts or ends inside it: piece sizes are
                        // powers of two, so the next one up.
                        val span = route.primaryDemandEnd - route.primaryDemandStart + 1
                        val piece = span.takeHighestOneBit().let { if (it == span) it else it * 2 }
                        pieceBytes = maxOf(pieceBytes ?: 0L, piece)
                    }
            }
            val stats = activeEngine.stats.value
            peers = stats.connectedPeers
            synchronized(samples) {
                samples += LinkProbeSample(
                    elapsedMs = elapsedMs,
                    receivedBytes = reader?.receivedBytes ?: 0L,
                    networkReplies = stats.trackerReplyEvents + stats.dhtReplyEvents,
                )
            }
        }

        fun reachedNetwork(): Boolean = synchronized(samples) { samples.any { it.networkReplies > 0 } }

        fun reading(finished: Boolean): LinkReading =
            readLinkProbe(target, synchronized(samples) { samples.toList() }, pieceBytes, episodeFiles, finished)

        /** Leaves the pieces read for the stream that starts next. */
        suspend fun handOver() {
            val id = torrentId ?: return
            if (!P2pStreamingEngine.adoptPayload(id, payload(id))) {
                log.i { "Probe pieces of ${id.take(12)} not kept: the stream cache already has the torrent" }
            }
        }

        /** Keeps the pieces aside for [adoptPrepared]; one parked torrent at a time, the one before never followed. */
        fun park() {
            val id = torrentId ?: return
            prepared.values.forEach { it.directory.deleteRecursively() }
            prepared.clear()
            prepared[target.infoHash.lowercase()] = PreparedPayload(id, directory, payload(id))
        }

        private fun payload(id: String) = File(directory, "cache/payload/$id")

        /** Ends the read and the engine; a read blocked on a slow piece only ends when the engine goes. */
        suspend fun stop() = withContext(NonCancellable) {
            job?.cancel()
            reader?.close()
            val activeEngine = engine
            engine = null
            try {
                activeEngine?.shutdown()
            } catch (error: Exception) {
                log.w(error) { "Error shutting down a probe engine" }
            }
            job?.join()
        }

        private fun createEngine(): NuvioEngine {
            val stateDirectory = File(directory, "state")
            val cacheDirectory = File(directory, "cache")
            check(stateDirectory.mkdirs() && cacheDirectory.mkdirs()) { "Could not create the probe directories" }
            return DesktopEngineLibrary.runtime.create(
                buildNuvioEngineConfig(
                    stateDirectory = stateDirectory,
                    cacheDirectory = cacheDirectory,
                    uploadEnabled = false,
                    torrentProfile = P2pSettingsRepository.uiState.value.torrentProfile,
                    diskCacheCapacityBytes = Long.MAX_VALUE,
                ),
            )
        }
    }

    /**
     * Reads an engine stream's file from [fromByte] on, as a player does; the engine ends a response on a slow piece,
     * so it asks again from where it stands. Closing it ends a read blocked on a piece.
     */
    private class RangeReader(private val url: String, private val fromByte: Long) {
        private val received = AtomicLong()

        @Volatile
        private var input: InputStream? = null

        @Volatile
        private var closed = false

        val receivedBytes: Long get() = received.get()

        suspend fun read() {
            while (currentCoroutineContext().isActive && !closed) {
                val request = HttpRequest.newBuilder(URI(url))
                    .header("Range", "bytes=${fromByte + received.get()}-")
                    .GET()
                    .build()
                try {
                    httpClient.send(request, HttpResponse.BodyHandlers.ofInputStream()).body().use { body ->
                        input = body
                        val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
                        while (currentCoroutineContext().isActive && !closed) {
                            val count = body.read(buffer)
                            if (count < 0) return
                            received.addAndGet(count.toLong())
                        }
                    }
                } catch (error: IOException) {
                    log.d { "Read of $url ended early: ${error.message}" }
                }
            }
        }

        fun close() {
            closed = true
            runCatching { input?.close() }
        }
    }

    private val httpClient: HttpClient = HttpClient.newHttpClient()
    private val readerScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private fun nowMs(): Long = System.nanoTime() / 1_000_000L
}

/** The video files of a torrent that name a season and episode, by episode. */
internal fun episodeFiles(files: List<Pair<Int, String>>): Map<EpisodeKey, EpisodeFile> =
    files
        .filter { (_, path) -> videoExtensionRegex.containsMatchIn(path) }
        .mapNotNull { (index, path) ->
            val name = path.substringAfterLast('/')
            val (season, episode) = FilenameEpisodeMatcher.extractSeasonEpisode(name) ?: return@mapNotNull null
            season?.let { EpisodeKey(it, episode) to EpisodeFile(index, name) }
        }
        .toMap()

private val videoExtensionRegex = Regex("""\.(mkv|mp4|avi|m4v|webm)$""", RegexOption.IGNORE_CASE)
