package com.nuvio.app.core.ui

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.lazy.LazyListPrefetchStrategy
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.layout.PrefetchRequest
import androidx.compose.foundation.lazy.layout.PrefetchRequestScope
import androidx.compose.foundation.lazy.layout.PrefetchScheduler
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.listSaver
import androidx.compose.runtime.saveable.rememberSaveable
import com.nuvio.app.isDesktop
import kotlinx.coroutines.Dispatchers
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.TimeSource

// Posters a shelf row prefetches with it on desktop: about what a wide window shows at once.
private const val DesktopShelfPrefetchedPosters = 12

/**
 * `rememberLazyListState()` whose list also prefetches on desktop. Compose Multiplatform's desktop windows give
 * lazy lists a no-op prefetch scheduler, so each row (and each poster in it) that scrolls into view is composed
 * inside the frame that first shows it: one long frame per home row. There the list runs its prefetch
 * requests through [BetweenFramesPrefetchScheduler], ahead of the scroll; other platforms keep Compose's own.
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
internal fun rememberPrefetchingLazyListState(nestedPrefetchItemCount: Int = 2): LazyListState {
    val strategy = remember(nestedPrefetchItemCount) {
        LazyListPrefetchStrategy(nestedPrefetchItemCount).let { if (isDesktop) BetweenFramesPrefetchStrategy(it) else it }
    }
    return rememberSaveable(
        saver = listSaver(
            save = { listOf(it.firstVisibleItemIndex, it.firstVisibleItemScrollOffset) },
            restore = { LazyListState(it[0], it[1], strategy) },
        ),
    ) {
        LazyListState(prefetchStrategy = strategy)
    }
}

/** For a horizontal shelf of posters: when the page's list prefetches the shelf, the posters it opens on come too. */
@Composable
internal fun rememberShelfLazyListState(): LazyListState =
    rememberPrefetchingLazyListState(nestedPrefetchItemCount = if (isDesktop) DesktopShelfPrefetchedPosters else 2)

@OptIn(ExperimentalFoundationApi::class)
private class BetweenFramesPrefetchStrategy(
    strategy: LazyListPrefetchStrategy,
) : LazyListPrefetchStrategy by strategy {
    // Deprecated upstream in favour of the platform's own scheduler, which desktop doesn't have yet.
    @Suppress("OVERRIDE_DEPRECATION")
    override val prefetchScheduler: PrefetchScheduler
        get() = BetweenFramesPrefetchScheduler
}

/**
 * Runs prefetch requests on the UI thread in slices, each queued behind whatever the thread already has to do
 * (frames included), until none are left. A request only starts a step (composing or measuring one item) that
 * Compose expects to fit the time left, so a slice no step fits in grows until one does: on a slow CPU one
 * poster can take longer than the usual slice.
 */
@OptIn(ExperimentalFoundationApi::class)
private object BetweenFramesPrefetchScheduler : PrefetchScheduler, PrefetchRequestScope, Runnable {
    private val MinSlice = 4.milliseconds
    private val MaxSlice = 64.milliseconds
    private val IdleStep = 0.2.milliseconds

    private val requests = ArrayDeque<PrefetchRequest>()
    private var posted = false
    private var slice = MinSlice
    private var deadline = TimeSource.Monotonic.markNow()

    override fun schedulePrefetch(prefetchRequest: PrefetchRequest) {
        requests.addLast(prefetchRequest)
        post()
    }

    override fun availableTimeNanos(): Long =
        (-deadline.elapsedNow()).inWholeNanoseconds.coerceAtLeast(0L)

    override fun run() {
        posted = false
        deadline = TimeSource.Monotonic.markNow() + slice
        while (requests.isNotEmpty() && availableTimeNanos() > 0L) {
            val stepStart = TimeSource.Monotonic.markNow()
            val more = with(requests.first()) { execute() }
            if (!more) {
                requests.removeFirst()
            } else {
                // Still has work: the slice ran out, or nothing ran because the next step doesn't fit in it.
                if (stepStart.elapsedNow() < IdleStep) slice = (slice * 2).coerceAtMost(MaxSlice)
                break
            }
        }
        if (requests.isEmpty()) slice = MinSlice else post()
    }

    private fun post() {
        if (posted) return
        posted = true
        Dispatchers.Main.dispatch(EmptyCoroutineContext, this)
    }
}
