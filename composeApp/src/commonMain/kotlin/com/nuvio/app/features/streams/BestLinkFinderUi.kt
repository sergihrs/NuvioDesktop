package com.nuvio.app.features.streams

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import coil3.compose.AsyncImage
import com.nuvio.app.core.ui.shimmer
import kotlin.math.roundToLong
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import nuvio.composeapp.generated.resources.*
import org.jetbrains.compose.resources.stringResource

/** How the stream screen shows the finder; a prototype switch until one design is chosen. */
internal enum class BestLinkStyle {
    // A card above the list, started by a button; plays the best link that keeps up.
    CARD,
    // Starts by itself over the title's artwork and plays the best link; the list is one tap away.
    COVER,
    // Starts by itself and shows the probed links with their measured rate at the top of the list; plays nothing.
    RANKED,
}

internal sealed interface FinderState {
    data object Idle : FinderState
    data class Probing(val readings: List<LinkReading>) : FinderState
    data class Found(val reading: LinkReading) : FinderState
    data class Done(val readings: List<LinkReading>) : FinderState
    data object Dismissed : FinderState
}

/**
 * The stream screen's finder: probes the rungs, highest resolution first, and plays the first that proves a link,
 * else the best link any rung found; the ranked design only lists them.
 */
internal class BestLinkFinder(
    private val scope: CoroutineScope,
    val style: BestLinkStyle,
    private val onPlay: (StreamItem) -> Unit,
) {
    var rungs by mutableStateOf<List<List<LinkProbeTarget>>>(emptyList())
    var state by mutableStateOf<FinderState>(FinderState.Idle)
        private set
    private var job: Job? = null

    fun find() {
        val probed = rungs
        if (probed.isEmpty() || state is FinderState.Probing) return
        job = scope.launch {
            val all = mutableListOf<LinkReading>()
            for (rung in probed) {
                state = FinderState.Probing(all.toList())
                val readings = LinkProbe.probe(
                    targets = rung,
                    onReadings = { state = FinderState.Probing(all + it) },
                    keep = { bestLink(it)?.takeIf { best -> best.verdict == LinkVerdict.SMOOTH } },
                )
                all += readings
                if (readings.all { it.verdict == LinkVerdict.OFFLINE }) break
                val best = bestLink(readings)
                if (style != BestLinkStyle.RANKED && best?.verdict == LinkVerdict.SMOOTH) {
                    play(best)
                    return@launch
                }
            }
            // No resolution proved a link: the best one that sent anything still played in each such case of the
            // overnight test, once it no longer shared the line with the other probes.
            val fallback = bestLink(all)
            if (style != BestLinkStyle.RANKED && fallback != null) play(fallback) else state = FinderState.Done(all)
        }
    }

    private fun play(reading: LinkReading) {
        state = FinderState.Found(reading)
        onPlay(reading.target.stream)
    }

    fun dismiss() {
        job?.cancel()
        state = FinderState.Dismissed
    }
}

internal val LocalBestLinkFinder = staticCompositionLocalOf<BestLinkFinder?> { null }

/** Seeders and leechers the trackers report now, by info hash. */
internal val LocalSwarmCounts = staticCompositionLocalOf<Map<String, SwarmCount>> { emptyMap() }

/** The style [BestLinkStyle.CARD]: a card at the top of the stream list. */
@Composable
internal fun BestLinkFinderCard(finder: BestLinkFinder, modifier: Modifier = Modifier) {
    Column(
        modifier = modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(12.dp))
            .background(MaterialTheme.colorScheme.primary.copy(alpha = 0.08f))
            .padding(horizontal = 14.dp, vertical = 10.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        val state = finder.state
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                text = headline(state),
                modifier = Modifier
                    .weight(1f)
                    .then(if (state is FinderState.Probing) Modifier.shimmer() else Modifier),
                style = MaterialTheme.typography.bodyMedium.copy(fontSize = 14.sp, fontWeight = FontWeight.Bold),
                color = MaterialTheme.colorScheme.onSurface,
            )
            when (state) {
                is FinderState.Probing -> TextButton(onClick = finder::dismiss) {
                    Text(stringResource(Res.string.streams_best_link_cancel))
                }
                is FinderState.Found -> Unit
                else -> TextButton(onClick = finder::find) { Text(stringResource(Res.string.streams_best_link_find)) }
            }
        }
        if (state is FinderState.Probing) {
            ProgressHint(state.readings)
            state.readings.forEach { ReadingLine(it) }
        }
    }
}

/** The style [BestLinkStyle.COVER]: over the whole stream screen, on the title's artwork. */
@Composable
internal fun BoxScope.BestLinkFinderCover(finder: BestLinkFinder, artwork: String?, logo: String?, title: String) {
    val state = finder.state
    if (state is FinderState.Dismissed || state is FinderState.Idle) return
    Box(
        modifier = Modifier
            .matchParentSize()
            .background(MaterialTheme.colorScheme.background)
            // Swallows clicks, so the list underneath can't be picked through the cover.
            .clickable(enabled = true, onClick = {}),
    ) {
        if (artwork != null) {
            AsyncImage(
                model = artwork,
                contentDescription = null,
                modifier = Modifier.fillMaxSize(),
                contentScale = ContentScale.Crop,
            )
        }
        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(
                    Brush.verticalGradient(
                        listOf(Color.Black.copy(alpha = 0.35f), Color.Black.copy(alpha = 0.85f)),
                    ),
                ),
        )
        Column(
            modifier = Modifier
                .align(Alignment.Center)
                .widthIn(max = 560.dp)
                .padding(24.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            if (logo != null) {
                AsyncImage(
                    model = logo,
                    contentDescription = title,
                    modifier = Modifier.height(72.dp).widthIn(max = 320.dp),
                    contentScale = ContentScale.Fit,
                )
            } else {
                Text(title, style = MaterialTheme.typography.headlineSmall, color = Color.White)
            }
            Spacer(Modifier.height(8.dp))
            Text(
                text = headline(state),
                modifier = if (state is FinderState.Probing) Modifier.shimmer() else Modifier,
                style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.Bold),
                color = Color.White,
                textAlign = TextAlign.Center,
            )
            if (state is FinderState.Probing) {
                ProgressHint(state.readings, color = Color.White.copy(alpha = 0.8f))
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    state.readings.forEach { RateBar(it) }
                }
            }
            if (state !is FinderState.Found) {
                OutlinedButton(onClick = finder::dismiss) { Text(stringResource(Res.string.streams_best_link_choose)) }
            }
        }
    }
}

/** The style [BestLinkStyle.RANKED]: the probed links with their measured rate, at the top of the list. */
@Composable
internal fun BestLinkFinderRanked(
    finder: BestLinkFinder,
    onPlay: (StreamItem) -> Unit,
    modifier: Modifier = Modifier,
) {
    val readings = when (val state = finder.state) {
        is FinderState.Probing -> state.readings
        is FinderState.Done -> state.readings
        else -> return
    }
    val best = bestLink(readings)
    Column(modifier = modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                text = headline(finder.state),
                modifier = Modifier
                    .weight(1f)
                    .padding(horizontal = 12.dp)
                    .then(if (finder.state is FinderState.Probing) Modifier.shimmer() else Modifier),
                style = MaterialTheme.typography.labelSmall.copy(fontSize = 12.sp),
                color = MaterialTheme.colorScheme.primary,
            )
        }
        readings.sortedWith(compareByDescending<LinkReading> { it === best }.thenByDescending { it.score }).forEach { reading ->
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(12.dp))
                    .background(Color.White.copy(alpha = 0.05f))
                    .clickable { onPlay(reading.target.stream) }
                    .padding(14.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        text = reading.target.stream.behaviorHints.filename ?: reading.target.stream.streamLabel,
                        modifier = Modifier.weight(1f, fill = false),
                        style = MaterialTheme.typography.bodyMedium.copy(fontSize = 14.sp, fontWeight = FontWeight.Bold),
                        color = MaterialTheme.colorScheme.onSurface,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    if (reading === best && reading.verdict >= LinkVerdict.TIGHT) {
                        Spacer(Modifier.width(8.dp))
                        Pill(stringResource(Res.string.streams_best_link_best))
                    }
                }
                RateBar(reading)
            }
        }
    }
}

@Composable
private fun headline(state: FinderState): String = when (state) {
    FinderState.Idle, FinderState.Dismissed -> stringResource(Res.string.streams_best_link_find)
    is FinderState.Probing -> stringResource(Res.string.streams_best_link_finding)
    is FinderState.Found -> stringResource(
        Res.string.streams_best_link_found,
        state.reading.sustainedBitsPerSecond.megabits(),
        state.reading.target.neededBitsPerSecond.megabits(),
    )
    is FinderState.Done -> bestLink(state.readings)?.let { best ->
        stringResource(
            if (best.verdict == LinkVerdict.SMOOTH) Res.string.streams_best_link_checked else Res.string.streams_best_link_none,
            best.sustainedBitsPerSecond.megabits(),
            best.target.neededBitsPerSecond.megabits(),
        )
    } ?: stringResource(
        if (state.readings.all { it.verdict == LinkVerdict.OFFLINE }) {
            Res.string.streams_best_link_offline
        } else {
            Res.string.streams_best_link_no_peers
        },
    )
}

@Composable
private fun ProgressHint(readings: List<LinkReading>, color: Color = MaterialTheme.colorScheme.primary) {
    val best = bestLink(readings)
    Text(
        text = if (best == null) {
            stringResource(Res.string.streams_best_link_connecting, readings.size)
        } else {
            stringResource(
                Res.string.streams_best_link_progress,
                readings.size,
                best.sustainedBitsPerSecond.megabits(),
                best.target.neededBitsPerSecond.megabits(),
            )
        },
        style = MaterialTheme.typography.bodySmall.copy(fontSize = 12.sp),
        color = color,
    )
}

@Composable
private fun ReadingLine(reading: LinkReading) {
    val target = reading.target
    Text(
        text = listOf(
            target.resolution.label,
            target.sizeBytes.gigabytes(),
            "${reading.sustainedBitsPerSecond.megabits()} / ${target.neededBitsPerSecond.megabits()}",
            stringResource(Res.string.streams_best_link_peers, reading.deliveringPeers),
            target.stream.behaviorHints.filename ?: target.stream.streamLabel,
        ).joinToString(" · "),
        style = MaterialTheme.typography.bodySmall.copy(fontSize = 11.sp),
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        maxLines = 1,
        overflow = TextOverflow.Ellipsis,
    )
}

/** The read rate against the bitrate: the bar fills at [MarginCap] times it, the tick marks what playback needs. */
@Composable
private fun RateBar(reading: LinkReading) {
    val target = reading.target
    val color = when (reading.verdict) {
        LinkVerdict.SMOOTH -> MaterialTheme.colorScheme.primary
        LinkVerdict.TIGHT -> MaterialTheme.colorScheme.tertiary
        LinkVerdict.TOO_SLOW, LinkVerdict.NO_PEERS, LinkVerdict.OFFLINE -> MaterialTheme.colorScheme.error
        LinkVerdict.WAITING -> MaterialTheme.colorScheme.outline
    }
    val fill = (reading.sustainedBitsPerSecond / target.neededBitsPerSecond / MarginCap).toFloat().coerceIn(0f, 1f)
    Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
        Text(
            text = listOf(
                target.resolution.label,
                target.sizeBytes.gigabytes(),
                "${reading.sustainedBitsPerSecond.megabits()} / ${target.neededBitsPerSecond.megabits()}",
                stringResource(Res.string.streams_best_link_peers, reading.deliveringPeers),
            ).joinToString(" · "),
            style = MaterialTheme.typography.bodySmall.copy(fontSize = 12.sp),
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(6.dp)
                .clip(RoundedCornerShape(3.dp))
                .background(Color.White.copy(alpha = 0.1f)),
        ) {
            Box(Modifier.fillMaxWidth(fill).fillMaxHeight().background(color))
            Box(
                Modifier
                    .fillMaxWidth(1f / MarginCap.toFloat())
                    .fillMaxHeight(),
                contentAlignment = Alignment.CenterEnd,
            ) {
                Box(Modifier.width(2.dp).fillMaxHeight().offset(x = 1.dp).background(Color.White.copy(alpha = 0.7f)))
            }
        }
    }
}

@Composable
private fun Pill(label: String) {
    Box(
        modifier = Modifier
            .clip(RoundedCornerShape(999.dp))
            .background(MaterialTheme.colorScheme.primary)
            .padding(horizontal = 8.dp, vertical = 3.dp),
    ) {
        Text(
            text = label,
            color = MaterialTheme.colorScheme.onPrimary,
            fontSize = 11.sp,
            fontWeight = FontWeight.SemiBold,
            maxLines = 1,
        )
    }
}

private fun Double.megabits(): String = "${(this / 1_000_000).oneDecimal()} Mb/s"

// Binary units, as the stream texts the sizes come from.
private fun Long.gigabytes(): String = "${(toDouble() / (1L shl 30)).oneDecimal()} GB"

private fun Double.oneDecimal(): String {
    val tenths = (this * 10).roundToLong()
    return if (tenths >= 100) (tenths / 10).toString() else "${tenths / 10}.${tenths % 10}"
}
