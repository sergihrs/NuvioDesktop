package com.nuvio.app.features.p2p

import com.nuvio.app.features.streams.SwarmCount
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetSocketAddress
import java.net.SocketTimeoutException
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.ByteBuffer
import java.time.Duration
import kotlin.random.Random
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

private const val TIMEOUT_MS = 4_000
// A UDP scrape answer must fit one packet; 74 hashes is what BEP 15 trackers commonly take.
private const val UDP_HASHES_PER_REQUEST = 74
private const val HTTP_HASHES_PER_REQUEST = 40

/**
 * Asks trackers how many seeders and leechers they know of now (BEP 15 over UDP, the scrape convention over HTTP).
 * Counts per torrent are the largest any tracker reports: trackers mostly see the same swarm, so adding them up
 * would count peers twice. A tracker's count is still not how many peers are reachable from here.
 */
internal object TrackerScrape {
    private val httpClient: HttpClient = HttpClient.newBuilder()
        .connectTimeout(Duration.ofMillis(TIMEOUT_MS.toLong()))
        .followRedirects(HttpClient.Redirect.NORMAL)
        .build()

    suspend fun scrape(infoHashes: Collection<String>, trackers: Collection<String>): Map<String, SwarmCount> {
        val hashes = infoHashes.map(::canonicalP2pInfoHash).filter { it.length == 40 }.distinct()
        if (hashes.isEmpty()) return emptyMap()
        val replies = coroutineScope {
            trackers.distinct().map { tracker ->
                async(Dispatchers.IO) {
                    withTimeoutOrNull(TIMEOUT_MS * 2L) { runCatching { scrapeTracker(tracker, hashes) }.getOrNull() }
                }
            }.awaitAll()
        }
        return buildMap {
            replies.filterNotNull().forEach { reply ->
                reply.forEach { (hash, count) ->
                    val known = get(hash)
                    put(hash, SwarmCount(maxOf(count.seeders, known?.seeders ?: 0), maxOf(count.leechers, known?.leechers ?: 0)))
                }
            }
        }
    }

    private suspend fun scrapeTracker(tracker: String, hashes: List<String>): Map<String, SwarmCount> {
        val uri = URI(tracker)
        return when (uri.scheme) {
            "udp" -> hashes.chunked(UDP_HASHES_PER_REQUEST).flatMap { scrapeUdp(uri, it).entries }.associate { it.toPair() }
            "http", "https" -> {
                val scrapeUri = scrapeUri(uri) ?: return emptyMap()
                hashes.chunked(HTTP_HASHES_PER_REQUEST).flatMap { scrapeHttp(scrapeUri, it).entries }.associate { it.toPair() }
            }
            else -> emptyMap()
        }
    }

    private suspend fun scrapeUdp(tracker: URI, hashes: List<String>): Map<String, SwarmCount> = withContext(Dispatchers.IO) {
        DatagramSocket().use { socket ->
            socket.soTimeout = TIMEOUT_MS
            socket.connect(InetSocketAddress(tracker.host, tracker.port))
            val connect = ByteBuffer.allocate(16).putLong(UDP_PROTOCOL_ID).putInt(ACTION_CONNECT).putInt(Random.nextInt())
            val connected = exchange(socket, connect, minimumReply = 16) ?: return@withContext emptyMap()
            val connectionId = connected.getLong(8)

            val scrape = ByteBuffer.allocate(16 + 20 * hashes.size).putLong(connectionId).putInt(ACTION_SCRAPE)
                .putInt(Random.nextInt())
            hashes.forEach { scrape.put(it.hexToBytes()) }
            val reply = exchange(socket, scrape, minimumReply = 8 + 12 * hashes.size) ?: return@withContext emptyMap()
            hashes.mapIndexed { index, hash ->
                val offset = 8 + 12 * index
                // seeders, completed, leechers
                hash to SwarmCount(seeders = reply.getInt(offset), leechers = reply.getInt(offset + 8))
            }.toMap()
        }
    }

    /** Sends [request] and returns the reply with the same action and transaction id, or null on a timeout. */
    private fun exchange(socket: DatagramSocket, request: ByteBuffer, minimumReply: Int): ByteBuffer? {
        val sent = request.array()
        val action = ByteBuffer.wrap(sent).getInt(8)
        val transaction = ByteBuffer.wrap(sent).getInt(12)
        socket.send(DatagramPacket(sent, sent.size))
        val buffer = ByteArray(maxOf(minimumReply, 16) + 64)
        val packet = DatagramPacket(buffer, buffer.size)
        while (true) {
            try {
                socket.receive(packet)
            } catch (_: SocketTimeoutException) {
                return null
            }
            val reply = ByteBuffer.wrap(buffer, 0, packet.length)
            if (packet.length >= minimumReply && reply.getInt(0) == action && reply.getInt(4) == transaction) {
                return reply
            }
        }
    }

    private suspend fun scrapeHttp(scrapeUri: String, hashes: List<String>): Map<String, SwarmCount> {
        val separator = if ('?' in scrapeUri) '&' else '?'
        val query = hashes.joinToString("&") { "info_hash=" + it.hexToBytes().percentEncoded() }
        val request = HttpRequest.newBuilder(URI("$scrapeUri$separator$query"))
            .timeout(Duration.ofMillis(TIMEOUT_MS.toLong()))
            .GET()
            .build()
        val body = withContext(Dispatchers.IO) { httpClient.send(request, HttpResponse.BodyHandlers.ofByteArray()) }
            .takeIf { it.statusCode() == 200 }
            ?.body()
            ?: return emptyMap()
        val files = (Bencode(body).read() as? Map<*, *>)?.get("files") as? Map<*, *> ?: return emptyMap()
        return files.entries.mapNotNull { (key, value) ->
            val hash = (key as? String)?.toByteArray(Charsets.ISO_8859_1)?.toHex() ?: return@mapNotNull null
            val counts = value as? Map<*, *> ?: return@mapNotNull null
            val seeders = (counts["complete"] as? Long)?.toInt() ?: return@mapNotNull null
            hash to SwarmCount(seeders = seeders, leechers = (counts["incomplete"] as? Long)?.toInt() ?: 0)
        }.toMap()
    }

    /** The scrape address of an announce address: its last path segment "announce…" becomes "scrape…". */
    private fun scrapeUri(announce: URI): String? {
        val text = announce.toString()
        val slash = text.lastIndexOf('/')
        if (slash < 0 || !text.startsWith("/announce", slash)) return null
        return text.substring(0, slash) + "/scrape" + text.substring(slash + "/announce".length)
    }

    /** Reads bencoded data: strings as ISO-8859-1 text, so binary keys such as info hashes keep their bytes. */
    private class Bencode(private val data: ByteArray) {
        private var position = 0

        fun read(): Any = when (val marker = data[position].toInt().toChar()) {
            'i' -> {
                val end = indexOf('e')
                String(data, position + 1, end - position - 1, Charsets.US_ASCII).toLong().also { position = end + 1 }
            }
            'l' -> {
                position++
                buildList { while (data[position].toInt().toChar() != 'e') add(read()) }.also { position++ }
            }
            'd' -> {
                position++
                buildMap { while (data[position].toInt().toChar() != 'e') put(read(), read()) }.also { position++ }
            }
            in '0'..'9' -> {
                val colon = indexOf(':')
                val length = String(data, position, colon - position, Charsets.US_ASCII).toInt()
                String(data, colon + 1, length, Charsets.ISO_8859_1).also { position = colon + 1 + length }
            }
            else -> error("Bad bencode marker $marker")
        }

        private fun indexOf(char: Char): Int {
            var index = position
            while (data[index].toInt().toChar() != char) index++
            return index
        }
    }

    private fun String.hexToBytes(): ByteArray = chunked(2).map { it.toInt(16).toByte() }.toByteArray()

    private fun ByteArray.toHex(): String = joinToString("") { "%02x".format(it) }

    private fun ByteArray.percentEncoded(): String = joinToString("") { "%%%02X".format(it) }

    private const val UDP_PROTOCOL_ID = 0x41727101980L
    private const val ACTION_CONNECT = 0
    private const val ACTION_SCRAPE = 2
}
