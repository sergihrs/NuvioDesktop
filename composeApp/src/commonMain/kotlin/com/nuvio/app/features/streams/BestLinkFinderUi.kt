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
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import coil3.compose.AsyncImage
import kotlin.math.roundToLong
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import nuvio.composeapp.generated.resources.*
import org.jetbrains.compose.resources.stringResource

internal sealed interface FinderState {
    data object Idle : FinderState
    // The running race's readings.
    data class Racing(val race: List<LinkReading>) : FinderState
    data class Buffering(val progress: BufferProgress) : FinderState
    data class NoLink(val reason: NoLinkReason) : FinderState
    data object Dismissed : FinderState
}

internal enum class NoLinkReason { OFFLINE, NOTHING_SENT, TOO_SLOW }

/**
 * The stream screen's finder, over the title's artwork: races the links, then plays the one found, after buffering
 * what it needs for no stall when none was fast enough. Of a show's episode, a found link that holds later episodes
 * is remembered as the show's pack, which the next episode plays from without a race.
 */
internal class BestLinkFinder(
    private val scope: CoroutineScope,
    private val onPlay: (StreamItem) -> Unit,
) {
    var rungs by mutableStateOf<List<List<LinkProbeTarget>>>(emptyList())
    var episode: EpisodeKey? = null
    var showId: String? = null
    var state by mutableStateOf<FinderState>(FinderState.Idle)
        private set
    private var job: Job? = null
    private var playNowAsked = false

    fun find() {
        val raced = rungs
        if (raced.isEmpty() || state !is FinderState.Idle) return
        state = FinderState.Racing(emptyList())
        job = scope.launch {
            val outcome = findBestLink(
                rungs = raced,
                memory = linkMemory,
                episode = episode,
                onReadings = { race -> state = FinderState.Racing(race) },
                onBuffering = { progress -> state = FinderState.Buffering(progress) },
                playNow = { playNowAsked },
            )
            when (outcome) {
                is FinderOutcome.Found -> {
                    showId?.let { show -> linkMemory.rememberPack(show, outcome.reading) }
                    onPlay(outcome.reading.target.stream)
                }
                is FinderOutcome.Remembered -> onPlay(outcome.target.stream)
                FinderOutcome.Offline -> state = FinderState.NoLink(NoLinkReason.OFFLINE)
                FinderOutcome.NothingSent -> state = FinderState.NoLink(NoLinkReason.NOTHING_SENT)
                FinderOutcome.TooSlow -> state = FinderState.NoLink(NoLinkReason.TOO_SLOW)
            }
        }
    }

    /** Plays the buffering link now, stalls and all. */
    fun playNow() {
        playNowAsked = true
    }

    fun dismiss() {
        job?.cancel()
        state = FinderState.Dismissed
    }
}

/**
 * Over the whole stream screen, on the title's artwork: the race, one row per link with its release name (a wrong
 * title shows), the best first and marked, then the outcome when no link could be found.
 */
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
                    Brush.verticalGradient(listOf(Color.Black.copy(alpha = 0.45f), Color.Black.copy(alpha = 0.9f))),
                ),
        )
        Column(
            modifier = Modifier
                .align(Alignment.Center)
                .widthIn(max = 640.dp)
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
            when (state) {
                is FinderState.Racing -> {
                    Headline(
                        secondsLeft(state.race).let { left ->
                            if (left > 0) {
                                stringResource(Res.string.streams_best_link_racing, state.race.size, left)
                            } else {
                                stringResource(Res.string.streams_best_link_picking)
                            }
                        },
                    )
                    if (state.race.isNotEmpty()) {
                        Note(stringResource(Res.string.streams_best_link_shared))
                        Race(state.race, finder.episode)
                    }
                    OutlinedButton(onClick = finder::dismiss) { Text(stringResource(Res.string.streams_best_link_choose)) }
                }
                is FinderState.Buffering -> LinkBuffering(state.progress, onPlayNow = finder::playNow, onChoose = finder::dismiss)
                is FinderState.NoLink -> {
                    Headline(
                        stringResource(
                            when (state.reason) {
                                NoLinkReason.OFFLINE -> Res.string.streams_best_link_offline
                                NoLinkReason.NOTHING_SENT -> Res.string.streams_best_link_no_peers
                                NoLinkReason.TOO_SLOW -> Res.string.streams_best_link_too_slow
                            },
                        ),
                    )
                    OutlinedButton(onClick = finder::dismiss) { Text(stringResource(Res.string.streams_best_link_choose)) }
                }
                FinderState.Idle, FinderState.Dismissed -> Unit
            }
        }
    }
}

/**
 * A link buffering so it plays without stalls: how much it holds of what it needs, how long that takes at its rate,
 * and the ways out, playing now or choosing another link. It starts by itself once the bytes are in.
 */
@Composable
internal fun LinkBuffering(progress: BufferProgress, onPlayNow: () -> Unit, onChoose: () -> Unit) {
    Column(
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Headline(stringResource(Res.string.streams_best_link_slow))
        Note(stringResource(Res.string.streams_best_link_buffering))
        Text(
            text = progress.target.releaseName(),
            style = MaterialTheme.typography.bodyMedium.copy(fontSize = 13.sp, fontWeight = FontWeight.SemiBold),
            color = Color.White,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        val share = progress.share()
        Box(
            modifier = Modifier
                .widthIn(max = 480.dp)
                .fillMaxWidth()
                .height(6.dp)
                .clip(RoundedCornerShape(3.dp))
                .background(Color.White.copy(alpha = 0.15f)),
        ) {
            Box(Modifier.fillMaxWidth(share.toFloat()).fillMaxHeight().background(MaterialTheme.colorScheme.primary))
        }
        Text(text = bufferedText(progress), style = MaterialTheme.typography.bodyMedium, color = Color.White)
        etaText(progress)?.let { Note(it) }
        Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            Button(onClick = onPlayNow) { Text(stringResource(Res.string.streams_best_link_play_now)) }
            OutlinedButton(onClick = onChoose) { Text(stringResource(Res.string.streams_best_link_choose)) }
        }
    }
}

private fun BufferProgress.share(): Double =
    if (neededBytes > 0) (heldBytes.toDouble() / neededBytes).coerceIn(0.0, 1.0) else 1.0

@Composable
private fun bufferedText(progress: BufferProgress): String = stringResource(
    Res.string.streams_best_link_buffered,
    progress.heldBytes.megabytes(),
    progress.neededBytes.megabytes(),
    (progress.share() * 100).toInt(),
    progress.bitsPerSecond.megabits(),
)

private fun Int.minutesSeconds(): String = "${this / 60}:${(this % 60).toString().padStart(2, '0')}"

@Composable
private fun etaText(progress: BufferProgress): String? =
    progress.etaSeconds?.let { stringResource(Res.string.streams_best_link_eta, it.minutesSeconds()) }

/**
 * One short line for a player whose own controls show the next episode, in a card about 30 characters wide: what
 * its link is doing while it is awaited.
 */
@Composable
internal fun linkWaitStatus(progress: BufferProgress?): String = when {
    progress == null -> stringResource(Res.string.streams_best_link_preparing)
    else -> stringResource(
        Res.string.streams_best_link_buffered_short,
        progress.heldBytes.megabytes(),
        progress.neededBytes.megabytes(),
        progress.etaSeconds?.let { stringResource(Res.string.streams_best_link_left, it.minutesSeconds()) }
            ?: progress.bitsPerSecond.megabits(),
    )
}

/** The next episode's link is still being raced; it plays once found. */
@Composable
internal fun LinkPreparing(onChoose: () -> Unit) {
    Column(
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Headline(stringResource(Res.string.streams_best_link_preparing))
        OutlinedButton(onClick = onChoose) { Text(stringResource(Res.string.streams_best_link_choose)) }
    }
}

@Composable
private fun Headline(text: String) {
    Text(
        text = text,
        style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.Bold),
        color = Color.White,
        textAlign = TextAlign.Center,
    )
}

@Composable
private fun Note(text: String) {
    Text(
        text = text,
        style = MaterialTheme.typography.bodySmall.copy(fontSize = 12.sp),
        color = Color.White.copy(alpha = 0.7f),
        textAlign = TextAlign.Center,
    )
}

/**
 * The links in race order (passing first, then by the rate shown), reordering as the race goes, and a dot on the one
 * the race would pick now.
 */
@Composable
private fun Race(readings: List<LinkReading>, episode: EpisodeKey?) {
    val leader = pickPassing(readings, episode) ?: bestLink(readings)
    LazyColumn(
        modifier = Modifier.fillMaxWidth().heightIn(max = 480.dp),
        userScrollEnabled = false,
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        items(raceOrder(readings), key = { it.target.infoHash }) { reading ->
            RaceRow(reading, leading = reading === leader, modifier = Modifier.animateItem())
        }
    }
}

/**
 * A link's release name, cut at the same width as the others', above its resolution, size, race rate against what
 * it needs, and sending peers in columns, then a bar that fills at [MarginCap] times the bitrate, its tick at 1×.
 */
@Composable
private fun RaceRow(reading: LinkReading, leading: Boolean, modifier: Modifier = Modifier) {
    val target = reading.target
    val statsStyle = MaterialTheme.typography.bodySmall.copy(fontSize = 12.sp)
    val statsColor = Color.White.copy(alpha = 0.75f)
    Row(
        modifier = modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(10.dp))
            .background(Color.White.copy(alpha = if (leading) 0.12f else 0.06f))
            .padding(horizontal = 12.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(Modifier.width(16.dp)) {
            if (leading) Box(Modifier.size(8.dp).clip(CircleShape).background(MaterialTheme.colorScheme.primary))
        }
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
            Text(
                text = target.releaseName(),
                style = MaterialTheme.typography.bodyMedium.copy(fontSize = 13.sp, fontWeight = FontWeight.SemiBold),
                color = Color.White,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Row {
                StatCell(target.resolution.label, 52.dp, statsStyle, statsColor)
                StatCell(target.sizeBytes.gigabytes(), 64.dp, statsStyle, statsColor)
                StatCell(
                    stringResource(
                        Res.string.streams_best_link_rate,
                        reading.bitsPerSecond.megabits(),
                        target.neededBitsPerSecond.megabits(),
                    ),
                    150.dp,
                    statsStyle,
                    statsColor,
                )
                StatCell(stringResource(Res.string.streams_best_link_peers, reading.deliveringPeers), 80.dp, statsStyle, statsColor)
            }
            RateBar(reading)
        }
    }
}

@Composable
private fun StatCell(text: String, width: Dp, style: TextStyle, color: Color) {
    Text(text, modifier = Modifier.width(width), style = style, color = color, maxLines = 1)
}

@Composable
private fun RateBar(reading: LinkReading) {
    val color = when (reading.verdict) {
        LinkVerdict.SMOOTH -> MaterialTheme.colorScheme.primary
        LinkVerdict.TIGHT -> MaterialTheme.colorScheme.tertiary
        LinkVerdict.TOO_SLOW, LinkVerdict.NO_PEERS, LinkVerdict.OFFLINE -> MaterialTheme.colorScheme.error
        LinkVerdict.WAITING -> MaterialTheme.colorScheme.outline
    }
    val fill = (reading.bitsPerSecond / reading.target.neededBitsPerSecond / MarginCap).toFloat().coerceIn(0f, 1f)
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .height(4.dp)
            .clip(RoundedCornerShape(2.dp))
            .background(Color.White.copy(alpha = 0.1f)),
    ) {
        Box(Modifier.fillMaxWidth(fill).fillMaxHeight().background(color))
        Box(Modifier.fillMaxWidth(1f / MarginCap.toFloat()).fillMaxHeight(), contentAlignment = Alignment.CenterEnd) {
            Box(Modifier.width(2.dp).fillMaxHeight().offset(x = 1.dp).background(Color.White.copy(alpha = 0.7f)))
        }
    }
}

/**
 * Whole seconds left in the race; none in its last second, since its last reading comes then and picking and handing
 * the winner over to playback takes another half second or so.
 */
private fun secondsLeft(race: List<LinkReading>): Int {
    val elapsedMs = race.maxOfOrNull { it.elapsedMs } ?: 0L
    return ((ProbeWindowMs - elapsedMs) / 1000).toInt().coerceAtLeast(0)
}

private fun Double.megabits(): String = "${(this / 1_000_000).oneDecimal()} Mb/s"

// Binary units, as the stream texts the sizes come from.
private fun Long.gigabytes(): String = "${(toDouble() / (1L shl 30)).oneDecimal()} GB"

private fun Long.megabytes(): String = (this shr 20).toString()

/** The file name, else the torrent's name, else the addon's label. */
private fun LinkProbeTarget.releaseName(): String =
    stream.behaviorHints.filename ?: stream.title?.lineSequence()?.firstOrNull() ?: stream.streamLabel

private fun Double.oneDecimal(): String {
    val tenths = (this * 10).roundToLong()
    return if (tenths >= 100) (tenths / 10).toString() else "${tenths / 10}.${tenths % 10}"
}
