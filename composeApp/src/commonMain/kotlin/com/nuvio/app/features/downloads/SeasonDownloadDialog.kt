package com.nuvio.app.features.downloads

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.nuvio.app.core.ui.DialogButton
import com.nuvio.app.core.ui.DialogButtonStyle
import com.nuvio.app.core.ui.DialogButtons
import com.nuvio.app.core.ui.DialogOption
import com.nuvio.app.core.ui.DialogSurface
import com.nuvio.app.core.ui.NuvioLoadingIndicator
import com.nuvio.app.core.ui.NuvioTokens
import com.nuvio.app.core.ui.nuvio
import com.nuvio.app.features.debrid.DebridSettingsRepository
import com.nuvio.app.features.details.MetaDetails
import com.nuvio.app.features.details.MetaVideo
import com.nuvio.app.features.details.runtimeMinutes
import com.nuvio.app.features.streams.AddonStreamGroup
import com.nuvio.app.features.streams.LocalStreamRuntimeMinutes
import com.nuvio.app.features.streams.StreamBadgeSettingsRepository
import com.nuvio.app.features.streams.StreamCard
import com.nuvio.app.features.streams.StreamItem
import com.nuvio.app.features.streams.StreamRecommendation
import com.nuvio.app.features.streams.fetchInstalledAddonStreams
import com.nuvio.app.features.streams.recommendStreams
import com.nuvio.app.features.streams.runCatchingUnlessCancelled
import com.nuvio.app.features.watched.episodePlaybackId
import com.nuvio.app.features.watched.releasedEpisodesForSeason
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import nuvio.composeapp.generated.resources.*
import org.jetbrains.compose.resources.pluralStringResource
import org.jetbrains.compose.resources.stringResource

/** One episode a download dialog can download, with what its download saves. */
internal data class DownloadableEpisode(
    val episode: SeasonEpisode,
    val target: DownloadTarget,
)

/** A season's episodes with their numbers, whether they are out and whether they are downloaded already. */
internal fun MetaDetails.downloadableEpisodes(season: Int, todayIsoDate: String): List<DownloadableEpisode> {
    val releasedIds = releasedEpisodesForSeason(season, todayIsoDate).mapTo(mutableSetOf()) { it.id }
    return videos
        .filter { it.season == season }
        .mapNotNull { video ->
            val episode = video.episode ?: return@mapNotNull null
            DownloadableEpisode(
                episode = SeasonEpisode(
                    season = season,
                    episode = episode,
                    isReleased = video.id in releasedIds,
                    isDownloaded = DownloadsRepository.hasDownload(id, season, episode),
                ),
                target = downloadTarget(video),
            )
        }
}

private fun MetaDetails.downloadTarget(video: MetaVideo): DownloadTarget = DownloadTarget(
    contentType = type,
    videoId = video.id.ifBlank { episodePlaybackId(video) },
    parentMetaId = id,
    parentMetaType = type,
    title = name,
    logo = logo,
    poster = poster,
    background = background,
    seasonNumber = video.season,
    episodeNumber = video.episode,
    episodeTitle = video.title,
    episodeThumbnail = video.thumbnail,
)

/**
 * Downloads a season, or with [episode] just that episode, of [meta]: the user picks a source for the first
 * episode still to download, sees how the other episodes follow from it and confirms.
 */
@Composable
fun SeasonDownloadDialog(
    meta: MetaDetails,
    season: Int,
    episode: MetaVideo?,
    todayIsoDate: String,
    onDismiss: () -> Unit,
) {
    val scope = rememberCoroutineScope()
    // Keyed on the ids: the details refresh their meta while the dialog is open, which must not start it over.
    val state = remember(meta.id, season, episode?.id) {
        SeasonDownloadState(
            episodes = if (episode == null) {
                meta.downloadableEpisodes(season, todayIsoDate)
            } else {
                // One episode is downloaded when asked for, whether it is out or downloaded already.
                listOf(
                    DownloadableEpisode(
                        episode = SeasonEpisode(season, episode.episode ?: 0, isReleased = true, isDownloaded = false),
                        target = meta.downloadTarget(episode),
                    ),
                )
            },
            singleEpisode = episode != null,
            scope = scope,
            fetchStreams = { target -> fetchInstalledAddonStreams(target.contentType, target.videoId) },
            isDownloadable = DownloadsRepository::canDownload,
            onDownload = if (episode == null) {
                DownloadsRepository::downloadBatch
            } else {
                { requests -> requests.forEach(DownloadsRepository::download) }
            },
        )
    }
    CompositionLocalProvider(LocalStreamRuntimeMinutes provides meta.runtimeMinutes(season, state.firstEpisode)) {
        SeasonDownloadDialog(state = state, onDismiss = onDismiss)
    }
}

/** Where a download dialog is: picking a source for one episode, or showing what the season download does. */
internal sealed interface SeasonDownloadStep {
    // [fromSummary]: the user picks this one episode's source from the summary.
    data class Pick(val episode: Int, val fromSummary: Boolean = false) : SeasonDownloadStep

    data object Summary : SeasonDownloadStep
}

/** One episode's downloadable streams, as far as they are fetched. */
internal sealed interface EpisodeSources {
    data object Loading : EpisodeSources

    data object Failed : EpisodeSources

    data class Loaded(val streams: List<StreamItem>) : EpisodeSources
}

/**
 * The state and logic of a download dialog. A season dialog fetches the streams of the first episode to download
 * first and of the other ones behind it, a few at a time in [scope]; once all are in, it tells how much of the
 * season each first-episode stream covers and plans the season for the stream the user picks.
 */
internal class SeasonDownloadState(
    private val episodes: List<DownloadableEpisode>,
    val singleEpisode: Boolean,
    private val scope: CoroutineScope,
    private val fetchStreams: suspend (DownloadTarget) -> List<AddonStreamGroup>,
    private val isDownloadable: (StreamItem) -> Boolean,
    private val onDownload: (List<DownloadRequest>) -> Unit,
) {
    private val planner = SeasonDownloadPlanner(episodes.map { it.episode })

    // The planner keeps a cache, so it only ever runs on this one thread at a time.
    private val planning = Dispatchers.Default.limitedParallelism(1)
    private val fetchPermits = Semaphore(MaxParallelEpisodeFetches)
    private var coverageJob: Job? = null
    private var planJob: Job? = null

    /** The episodes whose streams the dialog fetches: just the one asked for, or the season's still to download. */
    val targets: List<SeasonEpisode> = if (singleEpisode) episodes.map { it.episode } else planner.targets

    val season: Int = episodes.first().episode.season

    /** The episode the user picks the season's source for. */
    val firstEpisode: Int? = targets.firstOrNull()?.episode

    private val firstPick = SeasonDownloadStep.Pick(firstEpisode ?: 0)

    var step: SeasonDownloadStep by mutableStateOf(firstPick)
        private set

    val sources = mutableStateMapOf<Int, EpisodeSources>()

    var wholeSeasonOnly by mutableStateOf(false)

    /** How many [targets] each stream of the first episode covers, once every episode's streams are in. */
    var coverage: Map<StreamItem, Int>? by mutableStateOf(null)
        private set

    /** What the season download does with each episode, once a source is picked and every episode's streams are in. */
    var plan: List<EpisodePlan>? by mutableStateOf(null)
        private set

    private var picked: StreamItem? = null
    private val picks = mutableMapOf<Int, StreamItem>()

    val fetchedCount: Int
        get() = targets.count { target -> sources[target.episode].let { it != null && it != EpisodeSources.Loading } }

    private val allFetched: Boolean
        get() = fetchedCount == targets.size

    fun start() {
        val first = firstEpisode ?: return
        scope.launch { fetch(first) }
        targets.filter { it.episode != first }.forEach { target ->
            scope.launch { fetchPermits.withPermit { fetch(target.episode) } }
        }
    }

    fun retry(episode: Int) {
        scope.launch { fetch(episode) }
    }

    fun episodeTitle(episode: Int): String? = targetOf(episode)?.episodeTitle

    /**
     * The user picked [stream] on the current step. Returns true when that was all: a single episode then
     * starts downloading right away.
     */
    fun select(stream: StreamItem): Boolean {
        val pick = step as? SeasonDownloadStep.Pick ?: return false
        if (singleEpisode) {
            download(listOf(pick.episode to stream))
            return true
        }
        if (pick.fromSummary) {
            picks[pick.episode] = stream
        } else {
            picked = stream
            picks.clear()
            plan = null
        }
        step = SeasonDownloadStep.Summary
        updatePlan()
        return false
    }

    fun pickFor(episode: Int) {
        step = SeasonDownloadStep.Pick(episode, fromSummary = true)
    }

    /** Back from a step: to the summary from one episode's pick, to the first episode's sources from the summary. */
    fun back() {
        val current = step
        step = if (current is SeasonDownloadStep.Pick && current.fromSummary) {
            SeasonDownloadStep.Summary
        } else {
            firstPick
        }
    }

    val canGoBack: Boolean
        get() = step != firstPick

    fun confirm() {
        download(plan.orEmpty().filterIsInstance<EpisodePlan.Download>().map { it.episode.episode to it.stream })
    }

    private fun download(streams: List<Pair<Int, StreamItem>>) {
        onDownload(
            streams.mapNotNull { (episode, stream) ->
                targetOf(episode)?.let { DownloadRequest(target = it, stream = stream) }
            },
        )
    }

    private fun targetOf(episode: Int): DownloadTarget? = episodes.firstOrNull { it.episode.episode == episode }?.target

    private suspend fun fetch(episode: Int) {
        val target = targetOf(episode) ?: return
        sources[episode] = EpisodeSources.Loading
        val groups = runCatchingUnlessCancelled { fetchStreams(target) }.getOrNull()
        sources[episode] = if (groups == null || (groups.isNotEmpty() && groups.all { !it.error.isNullOrBlank() })) {
            EpisodeSources.Failed
        } else {
            EpisodeSources.Loaded(groups.flatMap { it.streams }.filter(isDownloadable))
        }
        if (allFetched && !singleEpisode) {
            updateCoverage()
            updatePlan()
        }
    }

    private fun loadedStreams(): Map<Int, List<StreamItem>> =
        sources.mapNotNull { (episode, loaded) -> (loaded as? EpisodeSources.Loaded)?.let { episode to it.streams } }
            .toMap()

    private fun updateCoverage() {
        val first = firstEpisode ?: return
        val streams = loadedStreams()
        coverageJob?.cancel()
        coverageJob = scope.launch {
            coverage = withContext(planning) {
                streams[first].orEmpty().associateWith { planner.coverage(it, first, streams) }
            }
        }
    }

    private fun updatePlan() {
        val first = firstEpisode ?: return
        val stream = picked ?: return
        if (!allFetched) return
        val streams = loadedStreams()
        val picks = picks.toMap()
        planJob?.cancel()
        planJob = scope.launch {
            plan = withContext(planning) { planner.plan(stream, first, streams, picks) }
        }
    }

    private companion object {
        const val MaxParallelEpisodeFetches = 3
    }
}

@Composable
internal fun SeasonDownloadDialog(
    state: SeasonDownloadState,
    onDismiss: () -> Unit,
) {
    LaunchedEffect(state) { state.start() }
    val step = state.step
    val title = if (state.singleEpisode) {
        stringResource(
            Res.string.downloads_dialog_title,
            stringResource(Res.string.compose_player_episode_code_full, state.season, state.firstEpisode ?: 0),
        )
    } else {
        stringResource(Res.string.downloads_dialog_title, stringResource(Res.string.episodes_season, state.season))
    }

    DialogSurface(onDismissRequest = onDismiss, title = title) {
        when (step) {
            is SeasonDownloadStep.Pick -> SourcePicker(state = state, step = step, onDone = onDismiss)
            SeasonDownloadStep.Summary -> PlanSummary(state = state)
        }
        DialogButtons {
            DialogButton(
                text = stringResource(if (state.canGoBack) Res.string.action_back else Res.string.action_cancel),
                onClick = if (state.canGoBack) state::back else onDismiss,
            )
            if (step == SeasonDownloadStep.Summary) {
                val count = state.plan.orEmpty().count { it is EpisodePlan.Download }
                DialogButton(
                    text = pluralStringResource(Res.plurals.downloads_confirm_episodes, count, count),
                    onClick = {
                        state.confirm()
                        onDismiss()
                    },
                    style = DialogButtonStyle.Primary,
                    enabled = count > 0,
                )
            }
        }
    }
}

@Composable
private fun SourcePicker(
    state: SeasonDownloadState,
    step: SeasonDownloadStep.Pick,
    onDone: () -> Unit,
) {
    val tokens = MaterialTheme.nuvio
    val episodeCode = stringResource(Res.string.compose_player_episode_code_full, state.season, step.episode)
    val forWholeSeason = !state.singleEpisode && !step.fromSummary
    Text(
        text = stringResource(
            if (step.fromSummary) Res.string.downloads_pick_source_for else Res.string.downloads_sources_for,
            episodeCode,
        ),
        style = MaterialTheme.typography.bodyMedium,
        color = tokens.colors.textMuted,
    )

    val coverage = state.coverage
    val total = state.targets.size
    if (forWholeSeason && total > 1) {
        DialogOption(
            text = stringResource(Res.string.downloads_whole_season_only),
            description = if (coverage == null) {
                stringResource(Res.string.downloads_checking_episodes, state.fetchedCount, total)
            } else {
                null
            },
            selected = state.wholeSeasonOnly,
            enabled = coverage != null,
            role = Role.Checkbox,
            onClick = { state.wholeSeasonOnly = !state.wholeSeasonOnly },
        )
    }

    when (val sources = state.sources[step.episode] ?: EpisodeSources.Loading) {
        EpisodeSources.Loading -> LoadingBox()
        EpisodeSources.Failed -> MessageBox(
            message = stringResource(Res.string.downloads_sources_failed),
            actionLabel = stringResource(Res.string.action_retry),
            onAction = { state.retry(step.episode) },
        )
        is EpisodeSources.Loaded -> {
            val streams = if (forWholeSeason && state.wholeSeasonOnly && coverage != null) {
                sources.streams.filter { coverage[it] == total }
            } else {
                sources.streams
            }
            if (streams.isEmpty()) {
                MessageBox(
                    message = stringResource(
                        if (sources.streams.isEmpty()) {
                            Res.string.downloads_sources_empty
                        } else {
                            Res.string.downloads_sources_none_whole_season
                        },
                    ),
                )
            } else {
                // A season download is best served by a stream that covers the most episodes.
                val mostCovered = coverage?.takeIf { forWholeSeason }?.let { covered ->
                    streams.maxOf { covered[it] ?: 0 }
                }
                val runtimeMinutes = LocalStreamRuntimeMinutes.current
                // Off the UI thread, as in the stream list.
                val recommendation by produceState(
                    initialValue = StreamRecommendation(streams, emptySet()),
                    streams,
                    runtimeMinutes,
                    mostCovered,
                ) {
                    value = withContext(Dispatchers.Default) {
                        recommendStreams(streams, runtimeMinutes) { stream ->
                            mostCovered == null || coverage?.get(stream) == mostCovered
                        }
                    }
                }
                val recommendedText = stringResource(Res.string.streams_recommended)
                StreamList(
                    streams = recommendation.streams,
                    tagOf = { stream ->
                        listOfNotNull(
                            recommendedText.takeIf { stream in recommendation.recommended },
                            coverage?.get(stream)?.takeIf { forWholeSeason && total > 1 }?.let { covered ->
                                coverageLabel(covered, total)
                            },
                        ).joinToString(" · ").ifEmpty { null }
                    },
                    onClick = { stream -> if (state.select(stream)) onDone() },
                )
            }
        }
    }
}

@Composable
private fun coverageLabel(covered: Int, total: Int): String =
    if (covered == total) {
        stringResource(Res.string.downloads_coverage_whole_season)
    } else {
        stringResource(Res.string.downloads_coverage_count, covered, total)
    }

@Composable
private fun StreamList(
    streams: List<StreamItem>,
    tagOf: @Composable (StreamItem) -> String?,
    onClick: (StreamItem) -> Unit,
) {
    val badgeSettings by remember {
        StreamBadgeSettingsRepository.ensureLoaded()
        StreamBadgeSettingsRepository.uiState
    }.collectAsStateWithLifecycle()
    val debridSettings by remember {
        DebridSettingsRepository.ensureLoaded()
        DebridSettingsRepository.uiState
    }.collectAsStateWithLifecycle()
    LazyColumn(
        modifier = Modifier.fillMaxWidth().heightIn(max = ListMaxHeight),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        items(streams) { stream ->
            StreamCard(
                stream = stream,
                enabled = true,
                appendInstantServiceToDefaultName = debridSettings.canResolvePlayableLinks &&
                    !debridSettings.hasCustomStreamFormatting,
                showFileSizeBadges = badgeSettings.showFileSizeBadges,
                showAddonLogo = badgeSettings.showAddonLogo,
                badgePlacement = badgeSettings.badgePlacement,
                onClick = { onClick(stream) },
                tag = tagOf(stream),
            )
        }
    }
}

@Composable
private fun PlanSummary(state: SeasonDownloadState) {
    val tokens = MaterialTheme.nuvio
    val plan = state.plan
    if (plan == null) {
        LoadingBox(
            message = stringResource(Res.string.downloads_matching_episodes, state.fetchedCount, state.targets.size),
        )
        return
    }
    Text(
        text = planCounts(plan),
        style = MaterialTheme.typography.bodyMedium,
        color = tokens.colors.textMuted,
    )
    LazyColumn(
        modifier = Modifier.fillMaxWidth().heightIn(max = ListMaxHeight),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        items(plan, key = { it.episode.episode }) { episodePlan ->
            PlanRow(state = state, episodePlan = episodePlan)
        }
    }
}

/** "8 will download · 2 from a similar release · 1 already downloaded · 1 not aired · 1 needs a pick" */
@Composable
private fun planCounts(plan: List<EpisodePlan>): String {
    val downloads = plan.filterIsInstance<EpisodePlan.Download>()
    val similar = downloads.count { it.match == EpisodeMatch.SimilarRelease }
    val downloaded = plan.count { it is EpisodePlan.AlreadyDownloaded }
    val notAired = plan.count { it is EpisodePlan.NotAired }
    val needsPick = plan.count { it is EpisodePlan.NeedsPick }
    return listOfNotNull(
        pluralStringResource(Res.plurals.downloads_plan_will_download, downloads.size, downloads.size),
        similar.takeIf { it > 0 }?.let { pluralStringResource(Res.plurals.downloads_plan_similar, it, it) },
        downloaded.takeIf { it > 0 }?.let { pluralStringResource(Res.plurals.downloads_plan_downloaded, it, it) },
        notAired.takeIf { it > 0 }?.let { pluralStringResource(Res.plurals.downloads_plan_not_aired, it, it) },
        needsPick.takeIf { it > 0 }?.let { pluralStringResource(Res.plurals.downloads_plan_needs_pick, it, it) },
    ).joinToString(" · ")
}

@Composable
private fun PlanRow(state: SeasonDownloadState, episodePlan: EpisodePlan) {
    val tokens = MaterialTheme.nuvio
    val number = episodePlan.episode.episode
    val canPick = episodePlan is EpisodePlan.Download || episodePlan is EpisodePlan.NeedsPick
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .then(if (canPick) Modifier.clickable { state.pickFor(number) } else Modifier)
            .padding(vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = listOfNotNull(
                    stringResource(Res.string.compose_player_episode_code_full, state.season, number),
                    state.episodeTitle(number)?.takeIf { it.isNotBlank() },
                ).joinToString(" • "),
                style = MaterialTheme.typography.bodyMedium,
                fontWeight = FontWeight.SemiBold,
                color = if (canPick) tokens.colors.textPrimary else tokens.colors.textMuted,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                text = when (episodePlan) {
                    is EpisodePlan.Download -> listOfNotNull(
                        stringResource(Res.string.downloads_episode_similar_release)
                            .takeIf { episodePlan.match == EpisodeMatch.SimilarRelease },
                        episodePlan.stream.behaviorHints.filename ?: episodePlan.stream.streamLabel.lines().first(),
                    ).joinToString(" · ")
                    is EpisodePlan.AlreadyDownloaded -> stringResource(Res.string.downloads_episode_downloaded)
                    is EpisodePlan.NotAired -> stringResource(Res.string.downloads_episode_not_aired)
                    is EpisodePlan.NeedsPick -> stringResource(Res.string.downloads_episode_needs_pick)
                },
                style = MaterialTheme.typography.bodySmall,
                color = if (episodePlan is EpisodePlan.NeedsPick) tokens.colors.danger else tokens.colors.textMuted,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        if (canPick) {
            Text(
                text = stringResource(
                    if (episodePlan is EpisodePlan.NeedsPick) Res.string.downloads_action_pick else Res.string.downloads_action_change,
                ),
                style = MaterialTheme.typography.labelLarge,
                color = tokens.colors.accent,
            )
        }
    }
}

@Composable
private fun LoadingBox(message: String? = null) {
    val tokens = MaterialTheme.nuvio
    Box(
        modifier = Modifier.fillMaxWidth().padding(vertical = NuvioTokens.Space.s40),
        contentAlignment = Alignment.Center,
    ) {
        Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(tokens.spacing.listGap),
        ) {
            NuvioLoadingIndicator(modifier = Modifier.size(tokens.icons.lg))
            if (message != null) {
                Text(text = message, style = MaterialTheme.typography.bodyMedium, color = tokens.colors.textMuted)
            }
        }
    }
}

@Composable
private fun MessageBox(message: String, actionLabel: String? = null, onAction: () -> Unit = {}) {
    val tokens = MaterialTheme.nuvio
    Column(
        modifier = Modifier.fillMaxWidth().padding(vertical = NuvioTokens.Space.s24),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(tokens.spacing.listGap),
    ) {
        Text(text = message, style = MaterialTheme.typography.bodyMedium, color = tokens.colors.textMuted)
        if (actionLabel != null) {
            DialogButton(text = actionLabel, onClick = onAction)
        }
    }
}

private val ListMaxHeight = 420.dp
