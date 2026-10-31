package com.nuvio.app.features.p2p

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * Runs downloads one at a time, in the order they asked for the slot. A download can leave something open for the
 * next download of the same key (the same torrent), which then owns it. What no download takes is [close]d: by the
 * next download of another key, or once no download waits any more.
 */
internal class DownloadSlot<T : Any>(
    private val scope: CoroutineScope,
    private val close: suspend (T) -> Unit,
) {
    private val mutex = Mutex()

    // The keys of the downloads waiting for the slot, in the order they get it.
    private val waiting = ArrayList<String>()

    // What the last download left open, and its key; only used while holding the slot.
    private var left: Pair<String, T>? = null

    suspend fun <R> withSlot(key: String, block: suspend (Turn) -> R): R {
        synchronized(waiting) { waiting += key }
        try {
            mutex.lock()
        } catch (cancelled: CancellationException) {
            synchronized(waiting) { waiting -= key }
            // What was left for this download is closed, unless another download still waits to take or close it.
            scope.launch { mutex.withLock { if (synchronized(waiting) { waiting.isEmpty() }) takeLeft(null) } }
            throw cancelled
        }
        try {
            synchronized(waiting) { waiting -= key }
            return block(Turn(key, takeLeft(key)))
        } finally {
            mutex.unlock()
        }
    }

    /** Takes what was left open: returns it if it is for [key], else closes it. */
    private suspend fun takeLeft(key: String?): T? {
        val (leftKey, resource) = left ?: return null
        left = null
        if (leftKey == key) return resource
        withContext(NonCancellable) { close(resource) }
        return null
    }

    inner class Turn internal constructor(
        private val key: String,
        /** What the download before left open for this one; this download now owns it. */
        val left: T?,
    ) {
        /** Whether the download that gets the slot next is waiting already and has the same key. */
        fun nextHasSameKey(): Boolean = synchronized(waiting) { waiting.firstOrNull() == key }

        /** Leaves [resource] open for the next download of the same key. */
        fun leave(resource: T) {
            this@DownloadSlot.left = key to resource
        }
    }
}
