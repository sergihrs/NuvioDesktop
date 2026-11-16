package com.nuvio.app.features.streams

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.nuvio.app.core.ui.shimmer
import kotlin.math.roundToLong
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import nuvio.composeapp.generated.resources.*
import org.jetbrains.compose.resources.stringResource

private sealed interface FinderState {
    data object Idle : FinderState
    data class Probing(val readings: List<LinkReading>) : FinderState
    data class Found(val reading: LinkReading) : FinderState
    data class NoneKeepsUp(val best: LinkReading?) : FinderState
}

/**
 * Probes the best-ranked torrents of the highest resolution and plays the best one that keeps up with its bitrate;
 * when none does, the next resolution's. The list below stays for picking by hand.
 */
@Composable
internal fun BestLinkFinderCard(
    rungs: List<List<LinkProbeTarget>>,
    onPlay: (StreamItem) -> Unit,
    modifier: Modifier = Modifier,
) {
    // Not keyed on the rungs: a probe goes on with the ones it started with while more addons answer.
    var state by remember { mutableStateOf<FinderState>(FinderState.Idle) }
    var job by remember { mutableStateOf<Job?>(null) }
    val scope = rememberCoroutineScope()
    val find = {
        job = scope.launch {
            val all = mutableListOf<LinkReading>()
            for (rung in rungs) {
                state = FinderState.Probing(emptyList())
                val readings = LinkProbe.probe(
                    targets = rung,
                    onReadings = { state = FinderState.Probing(it) },
                    keep = { bestLink(it)?.takeIf { best -> best.verdict == LinkVerdict.SMOOTH } },
                )
                all += readings
                val best = bestLink(readings)
                if (best?.verdict == LinkVerdict.SMOOTH) {
                    state = FinderState.Found(best)
                    onPlay(best.target.stream)
                    return@launch
                }
            }
            state = FinderState.NoneKeepsUp(bestLink(all))
        }
    }

    Column(
        modifier = modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(12.dp))
            .background(MaterialTheme.colorScheme.primary.copy(alpha = 0.08f))
            .padding(horizontal = 14.dp, vertical = 10.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            val current = state
            Text(
                text = when (current) {
                    FinderState.Idle -> stringResource(Res.string.streams_best_link_find)
                    is FinderState.Probing -> stringResource(Res.string.streams_best_link_finding)
                    is FinderState.Found -> stringResource(
                        Res.string.streams_best_link_found,
                        current.reading.sustainedBitsPerSecond.megabits(),
                        current.reading.target.neededBitsPerSecond.megabits(),
                    )
                    is FinderState.NoneKeepsUp -> current.best?.let { best ->
                        stringResource(
                            Res.string.streams_best_link_none,
                            best.sustainedBitsPerSecond.megabits(),
                            best.target.neededBitsPerSecond.megabits(),
                        )
                    } ?: stringResource(Res.string.streams_best_link_no_peers)
                },
                modifier = Modifier
                    .weight(1f)
                    .then(if (current is FinderState.Probing) Modifier.shimmer() else Modifier),
                style = MaterialTheme.typography.bodyMedium.copy(fontSize = 14.sp, fontWeight = FontWeight.Bold),
                color = MaterialTheme.colorScheme.onSurface,
            )
            if (current is FinderState.Probing) {
                TextButton(onClick = { job?.cancel(); state = FinderState.Idle }) {
                    Text(stringResource(Res.string.streams_best_link_cancel))
                }
            } else if (current !is FinderState.Found) {
                TextButton(onClick = find) { Text(stringResource(Res.string.streams_best_link_find)) }
            }
        }
        (state as? FinderState.Probing)?.let { probing -> ProbeProgress(probing.readings) }
    }
}

@Composable
private fun ProbeProgress(readings: List<LinkReading>) {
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
        color = MaterialTheme.colorScheme.primary,
    )
    readings.forEach { reading ->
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
}

private fun Double.megabits(): String = "${(this / 1_000_000).oneDecimal()} Mb/s"

// Binary units, as the stream texts the sizes come from.
private fun Long.gigabytes(): String = "${(toDouble() / (1L shl 30)).oneDecimal()} GB"

private fun Double.oneDecimal(): String {
    val tenths = (this * 10).roundToLong()
    return if (tenths >= 100) (tenths / 10).toString() else "${tenths / 10}.${tenths % 10}"
}
