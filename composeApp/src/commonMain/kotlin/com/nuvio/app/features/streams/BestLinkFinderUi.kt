package com.nuvio.app.features.streams

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlin.math.roundToLong
import nuvio.composeapp.generated.resources.*
import org.jetbrains.compose.resources.stringResource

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
        val share = progress.share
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

@Composable
private fun bufferedText(progress: BufferProgress): String = stringResource(
    Res.string.streams_best_link_buffered,
    progress.heldBytes.megabytes(),
    progress.neededBytes.megabytes(),
    (progress.share * 100).toInt(),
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

/** One line for the player's loading screen: a link buffering for no stall, how far, and how long it has left. */
@Composable
internal fun linkBufferingStatus(progress: BufferProgress): String = listOf(
    stringResource(Res.string.streams_best_link_slow),
    stringResource(
        Res.string.streams_best_link_buffered,
        progress.heldBytes.megabytes(),
        progress.neededBytes.megabytes(),
        (progress.share * 100).toInt(),
        progress.etaSeconds?.let { stringResource(Res.string.streams_best_link_left, it.minutesSeconds()) }
            ?: progress.bitsPerSecond.megabits(),
    ),
).joinToString(" · ")

/** The next episode's link is still being found; it plays once found. */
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

private fun Double.megabits(): String = "${(this / 1_000_000).oneDecimal()} Mb/s"

private fun Long.megabytes(): String = (this shr 20).toString()

/** The file name, else the torrent's name, else the addon's label. */
private fun LinkProbeTarget.releaseName(): String =
    stream.behaviorHints.filename ?: stream.title?.lineSequence()?.firstOrNull() ?: stream.streamLabel

private fun Double.oneDecimal(): String {
    val tenths = (this * 10).roundToLong()
    return if (tenths >= 100) (tenths / 10).toString() else "${tenths / 10}.${tenths % 10}"
}
