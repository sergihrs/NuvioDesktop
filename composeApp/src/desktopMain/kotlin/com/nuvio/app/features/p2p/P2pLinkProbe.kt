package com.nuvio.app.features.p2p

import co.touchlab.kermit.Logger
import com.nuvio.app.core.storage.DesktopStorage
import com.nuvio.app.features.streams.LinkProbeSample
import com.nuvio.app.features.streams.LinkProbeTarget
import com.nuvio.app.features.streams.LinkReading
import com.nuvio.app.features.streams.probeBudgetBytes
import com.nuvio.app.features.streams.readLinkProbe
import com.nuvio.engine.NuvioEngine
import com.nuvio.engine.NuvioStream
import java.io.File
import java.io.IOException
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

private const val PROBE_WINDOW_MS = 20_000L
private const val SAMPLE_INTERVAL_MS = 1_000L
// No tracker or DHT answer by then on any engine: no network, so no link can be found.
private const val OFFLINE_AFTER_MS = 8_000L

/**
 * Probes torrents side by side, each on an engine of its own (an engine reports its peers for all its torrents
 * together), with upload disabled. Each probe reads its file from the start through the engine's loopback URL, as
 * playback does, so the engine fetches the head pieces first. All probes end as soon as one link is proven; else a
 * probe ends at [PROBE_WINDOW_MS] or once it has read its budget, after which a faster swarm would score no better;
 * ending it also frees the line for the others.
 */
internal object P2pLinkProbe {
    private val log = Logger.withTag("P2pLinkProbe")
    private val httpClient: HttpClient = HttpClient.newHttpClient()
    private val probeDirectory = DesktopStorage.cacheDir.resolve("nuvio-engine-probe").toFile()

    suspend fun probe(
        targets: List<LinkProbeTarget>,
        onReadings: (List<LinkReading>) -> Unit,
        keep: (List<LinkReading>) -> LinkReading?,
    ): List<LinkReading> = withContext(Dispatchers.IO) {
        // An interrupted probe's pieces.
        probeDirectory.deleteRecursively()
        P2pSettingsRepository.ensureLoaded()
        val probes = targets.mapIndexed { index, target -> Probe(target, File(probeDirectory, index.toString())) }
        try {
            coroutineScope {
                val runs = probes.map { probe -> launch { probe.run() } }
                val startedAtMs = nowMs()
                while (isActive && runs.any(Job::isActive)) {
                    delay(SAMPLE_INTERVAL_MS)
                    val elapsedMs = nowMs() - startedAtMs
                    probes.forEach { it.sample(elapsedMs) }
                    val readings = probes.map { it.reading(finished = false) }
                    onReadings(readings)
                    val offline = elapsedMs >= OFFLINE_AFTER_MS && probes.none { it.reachedNetwork() }
                    if (offline || readings.any(LinkReading::proven)) {
                        // The readers end once their engine goes.
                        runs.forEach(Job::cancel)
                        probes.forEach { it.shutdown() }
                    }
                }
            }
            val readings = probes.map { it.reading(finished = true) }
            keep(readings)?.let { kept ->
                probes.first { it.target === kept.target }.handOver()
            }
            readings
        } finally {
            withContext(NonCancellable) {
                probes.forEach { it.shutdown() }
                probeDirectory.deleteRecursively()
            }
        }
    }

    private class Probe(val target: LinkProbeTarget, val directory: File) {
        private val samples = mutableListOf<LinkProbeSample>()
        private val receivedBytes = AtomicLong()
        private val budgetBytes = target.probeBudgetBytes(PROBE_WINDOW_MS)

        @Volatile
        private var engine: NuvioEngine? = null

        @Volatile
        private var stream: NuvioStream? = null

        @Volatile
        private var torrentId: String? = null
        private var pieceBytes: Long? = null

        suspend fun run() = coroutineScope {
            val reader = launch {
                try {
                    val activeEngine = createEngine().also { engine = it }
                    val request = target.stream
                    val trackers = (P2pStreamingEngine.DEFAULT_TRACKERS + request.p2pTrackers).distinct()
                    val id = activeEngine.addMagnet(buildP2pMagnetUri(target.infoHash, trackers))
                    torrentId = id
                    val activeStream = activeEngine.prepareStream(id, request.p2pFileIdx, request.behaviorHints.filename)
                    stream = activeStream
                    read(activeStream)
                } catch (cancellation: CancellationException) {
                    throw cancellation
                } catch (error: Exception) {
                    log.w(error) { "Probe of ${target.infoHash.take(12)} failed" }
                }
            }
            withTimeoutOrNull(PROBE_WINDOW_MS) { reader.join() }
            // A read blocked on a slow piece only ends when the engine goes; without a reader the engine would go on
            // fetching the whole file.
            reader.cancel()
            withContext(NonCancellable) { shutdown() }
            reader.join()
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
            readLinkProbe(target, synchronized(samples) { samples.toList() }, pieceBytes, finished)

        /** Leaves the pieces read for the stream that starts next. */
        suspend fun handOver() {
            val id = torrentId ?: return
            val payload = File(directory, "cache/payload/$id")
            if (!P2pStreamingEngine.adoptPayload(id, payload)) {
                log.i { "Probe pieces of ${id.take(12)} not kept: the stream cache already has the torrent" }
            }
        }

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

    private fun nowMs(): Long = System.nanoTime() / 1_000_000L
}
