package com.nuvio.app.features.p2p

import co.touchlab.kermit.Logger
import com.nuvio.app.core.storage.DesktopStorage
import com.nuvio.app.features.streams.EpisodeFile
import com.nuvio.app.features.streams.EpisodeKey
import com.nuvio.app.features.streams.FilenameEpisodeMatcher
import com.nuvio.app.features.streams.LinkProbeSample
import com.nuvio.app.features.streams.LinkProbeTarget
import com.nuvio.app.features.streams.LinkReading
import com.nuvio.app.features.streams.ProbeWindowMs
import com.nuvio.app.features.streams.probeBudgetBytes
import com.nuvio.app.features.streams.readLinkProbe
import com.nuvio.app.features.streams.videoBytes
import com.nuvio.engine.NuvioEngine
import com.nuvio.engine.NuvioStream
import java.io.File
import java.io.IOException
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

private const val SAMPLE_INTERVAL_MS = 1_000L
// No tracker or DHT answer by then on any engine: no network, so no link can be found.
private const val OFFLINE_AFTER_MS = 8_000L
// How long a kept link may take to read its pre-buffer after the race.
private const val PREBUFFER_TIMEOUT_MS = 120_000L

/**
 * Probes torrents side by side, each on an engine of its own (an engine reports its peers for all its torrents
 * together), with upload disabled. Each probe reads its file from the start through the engine's loopback URL, as
 * playback does, so the engine fetches the head pieces first. Every probe runs for [ProbeWindowMs], or until it has
 * read its budget, after which a faster swarm would score no better; ending it also frees the line for the others.
 * All probes end early only when no tracker or peer answers at all.
 *
 * Probes live in a folder of the cache that is emptied at startup and on exit, so nothing they fetched outlives the
 * app unless playback took it over.
 */
internal object P2pLinkProbe {
    private val log = Logger.withTag("P2pLinkProbe")
    private val httpClient: HttpClient = HttpClient.newHttpClient()
    private val probeRoot = DesktopStorage.cacheDir.resolve("nuvio-link-probe").toFile()
    private val races = AtomicInteger()

    // Pre-buffered pieces waiting for their playback, by info hash.
    private val prepared = ConcurrentHashMap<String, PreparedPayload>()

    init {
        Runtime.getRuntime().addShutdownHook(Thread({ probeRoot.deleteRecursively() }, "nuvio-link-probe-cleanup"))
    }

    /** Deletes what an earlier run left behind; called at startup. */
    fun clearLeftovers() {
        Thread({ probeRoot.deleteRecursively() }, "nuvio-link-probe-cleanup").start()
    }

    suspend fun probe(
        targets: List<LinkProbeTarget>,
        onReadings: (List<LinkReading>) -> Unit,
        keep: (List<LinkReading>) -> LinkReading?,
        prebufferSeconds: Int,
    ): List<LinkReading> = withContext(Dispatchers.IO) {
        P2pSettingsRepository.ensureLoaded()
        val raceDirectory = File(probeRoot, "race-${races.incrementAndGet()}")
        val probes = targets.mapIndexed { index, target -> Probe(target, File(raceDirectory, index.toString())) }
        try {
            coroutineScope {
                val runs = probes.map { probe -> launch { probe.run() } }
                val sampler = launch {
                    val startedAtMs = nowMs()
                    while (isActive) {
                        delay(SAMPLE_INTERVAL_MS)
                        val elapsedMs = nowMs() - startedAtMs
                        probes.forEach { it.sample(elapsedMs) }
                        onReadings(probes.map { it.reading(finished = false) })
                        if (elapsedMs >= OFFLINE_AFTER_MS && probes.none { it.reachedNetwork() }) {
                            runs.forEach { it.cancel() }
                        }
                    }
                }
                runs.joinAll()
                sampler.cancel()
            }
            val readings = probes.map { it.reading(finished = true) }
            keep(readings)?.let { kept ->
                val probe = probes.first { it.target === kept.target }
                if (prebufferSeconds > 0) probe.prebuffer(prebufferSeconds) else probe.handOver()
            }
            readings
        } finally {
            withContext(NonCancellable) {
                probes.forEach { it.shutdown() }
                raceDirectory.listFiles()?.filter { dir -> prepared.values.none { it.directory == dir } }
                    ?.forEach { it.deleteRecursively() }
                // Only once empty.
                raceDirectory.delete()
            }
        }
    }

    /** Moves pre-buffered pieces of a torrent into the stream cache, for the playback that starts it now. */
    suspend fun adoptPrepared(infoHash: String): Boolean {
        val payload = prepared.remove(infoHash.lowercase()) ?: return false
        return P2pStreamingEngine.adoptPayload(payload.torrentId, payload.payload).also { adopted ->
            if (!adopted) log.i { "Pre-buffered pieces of ${infoHash.take(12)} not kept: the stream cache has the torrent" }
            payload.directory.deleteRecursively()
            // Its race's folder, once nothing else is in it.
            payload.directory.parentFile.delete()
        }
    }

    private class PreparedPayload(val torrentId: String, val directory: File, val payload: File)

    private class Probe(val target: LinkProbeTarget, val directory: File) {
        private val samples = mutableListOf<LinkProbeSample>()
        private val receivedBytes = AtomicLong()

        @Volatile
        private var budgetBytes = target.probeBudgetBytes(ProbeWindowMs)

        @Volatile
        private var engine: NuvioEngine? = null

        @Volatile
        private var stream: NuvioStream? = null

        @Volatile
        private var torrentId: String? = null
        private var pieceBytes: Long? = null

        @Volatile
        private var episodeFiles: Map<EpisodeKey, EpisodeFile> = emptyMap()

        suspend fun run() = coroutineScope {
            val reader = launch {
                try {
                    val activeEngine = createEngine().also { engine = it }
                    val id = activeEngine.addMagnet(magnet())
                    torrentId = id
                    val activeStream = activeEngine.prepareStream(id, target.stream.p2pFileIdx, target.stream.behaviorHints.filename)
                    stream = activeStream
                    episodeFiles = runCatching { episodeFiles(activeEngine.files(id).map { it.index to it.path }) }
                        .getOrDefault(emptyMap())
                    read(activeStream)
                } catch (cancellation: CancellationException) {
                    throw cancellation
                } catch (error: Exception) {
                    log.w(error) { "Probe of ${target.infoHash.take(12)} failed" }
                }
            }
            try {
                withTimeoutOrNull(ProbeWindowMs) { reader.join() }
            } finally {
                // A read blocked on a slow piece only ends when the engine goes; without a reader the engine would go
                // on fetching the whole file.
                reader.cancel()
                withContext(NonCancellable) {
                    shutdown()
                    reader.join()
                }
            }
        }

        /** Reads the file from its start until the budget is read; the engine ends a response on a slow piece. */
        private suspend fun read(activeStream: NuvioStream) {
            while (currentCoroutineContext().isActive && receivedBytes.get() < budgetBytes) {
                val request = HttpRequest.newBuilder(URI(activeStream.url))
                    .header("Range", "bytes=${receivedBytes.get()}-")
                    .GET()
                    .build()
                try {
                    httpClient.send(request, HttpResponse.BodyHandlers.ofInputStream()).body().use { input ->
                        val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
                        while (currentCoroutineContext().isActive && receivedBytes.get() < budgetBytes) {
                            val count = input.read(buffer)
                            if (count < 0) return
                            receivedBytes.addAndGet(count.toLong())
                        }
                    }
                } catch (error: IOException) {
                    log.d { "Probe read of ${target.infoHash.take(12)} ended early: ${error.message}" }
                }
            }
        }

        suspend fun sample(elapsedMs: Long) {
            val activeEngine = engine ?: return
            val stats = activeEngine.stats.value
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
            synchronized(samples) {
                samples += LinkProbeSample(
                    elapsedMs = elapsedMs,
                    receivedBytes = receivedBytes.get(),
                    deliveringPeers = stats.downloadingPeers,
                    connectedSeeds = stats.connectedSeeds,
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

        /**
         * Reads on from where the race left off, on a fresh engine that checks the pieces already here, until
         * [seconds] of video are in, then keeps the pieces aside for [adoptPrepared].
         */
        suspend fun prebuffer(seconds: Int) {
            val id = torrentId ?: return
            budgetBytes = maxOf(budgetBytes, target.videoBytes(seconds))
            try {
                withTimeoutOrNull(PREBUFFER_TIMEOUT_MS) {
                    val activeEngine = createEngine().also { engine = it }
                    activeEngine.addMagnet(magnet())
                    read(activeEngine.prepareStream(id, target.stream.p2pFileIdx, target.stream.behaviorHints.filename))
                }
            } catch (cancellation: CancellationException) {
                throw cancellation
            } catch (error: Exception) {
                log.w(error) { "Pre-buffer of ${id.take(12)} failed" }
            } finally {
                withContext(NonCancellable) { shutdown() }
            }
            // One pre-buffer at a time: the one before was for an episode that did not follow.
            prepared.values.forEach { it.directory.deleteRecursively() }
            prepared.clear()
            prepared[target.infoHash.lowercase()] = PreparedPayload(id, directory, payload(id))
        }

        private fun magnet(): String =
            buildP2pMagnetUri(target.infoHash, (P2pStreamingEngine.DEFAULT_TRACKERS + target.stream.p2pTrackers).distinct())

        private fun payload(id: String) = File(directory, "cache/payload/$id")

        suspend fun shutdown() {
            val activeEngine = engine ?: return
            engine = null
            try {
                activeEngine.shutdown()
            } catch (error: Exception) {
                log.w(error) { "Error shutting down a probe engine" }
            }
        }

        private fun createEngine(): NuvioEngine {
            val stateDirectory = File(directory, "state")
            val cacheDirectory = File(directory, "cache")
            check(
                (stateDirectory.mkdirs() || stateDirectory.isDirectory) &&
                    (cacheDirectory.mkdirs() || cacheDirectory.isDirectory),
            ) { "Could not create the probe directories" }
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
