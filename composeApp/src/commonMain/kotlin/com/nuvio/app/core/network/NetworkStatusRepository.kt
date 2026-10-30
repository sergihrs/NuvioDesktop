package com.nuvio.app.core.network

import androidx.compose.runtime.Composable
import com.nuvio.app.features.addons.httpRequestRaw
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.flow.firstOrNull
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import nuvio.composeapp.generated.resources.Res
import nuvio.composeapp.generated.resources.details_check_connection
import nuvio.composeapp.generated.resources.details_servers_unreachable
import nuvio.composeapp.generated.resources.network_cannot_reach_servers
import nuvio.composeapp.generated.resources.network_connection_issue
import nuvio.composeapp.generated.resources.network_no_internet_connection
import nuvio.composeapp.generated.resources.network_please_check_connection
import org.jetbrains.compose.resources.stringResource

enum class NetworkCondition {
    Unknown,
    Checking,
    Online,
    NoInternet,
    ServersUnreachable,
}

data class NetworkStatusUiState(
    val condition: NetworkCondition = NetworkCondition.Unknown,
) {
    val isOnline: Boolean
        get() = condition == NetworkCondition.Online

    val isOfflineLike: Boolean
        get() = condition == NetworkCondition.NoInternet || condition == NetworkCondition.ServersUnreachable
}

@Composable
fun NetworkCondition.titleForEmptyState(): String =
    when (this) {
        NetworkCondition.ServersUnreachable -> stringResource(Res.string.network_cannot_reach_servers)
        NetworkCondition.NoInternet -> stringResource(Res.string.network_no_internet_connection)
        else -> stringResource(Res.string.network_connection_issue)
    }

@Composable
fun NetworkCondition.messageForEmptyState(): String =
    when (this) {
        NetworkCondition.ServersUnreachable -> stringResource(Res.string.details_servers_unreachable)
        NetworkCondition.NoInternet -> stringResource(Res.string.details_check_connection)
        else -> stringResource(Res.string.network_please_check_connection)
    }

/**
 * NoInternet when the public probes fail, else ServersUnreachable when Nuvio servers are configured and
 * none answers, else Online. A build or setup without servers has none to be unreachable.
 */
internal suspend fun resolveNetworkCondition(
    probeInternet: suspend () -> Boolean,
    serverUrls: List<String>,
    probeServer: suspend (String) -> Boolean,
): NetworkCondition =
    when {
        !probeInternet() -> NetworkCondition.NoInternet
        serverUrls.isNotEmpty() && !serverUrls.anyAnswers(probeServer) -> NetworkCondition.ServersUnreachable
        else -> NetworkCondition.Online
    }

/**
 * What to show while the probes run. Without a network link they can only time out (a VPN tunnel left up
 * swallows them until then), so that is NoInternet at once; an answering probe still overrides it.
 */
internal fun conditionWhileProbing(current: NetworkCondition, linkDown: Boolean): NetworkCondition =
    when {
        linkDown -> NetworkCondition.NoInternet
        current == NetworkCondition.Unknown -> NetworkCondition.Checking
        else -> current
    }

/** True as soon as one probe answers; they run at once, so a hanging probe cannot delay the others. */
internal suspend fun <T> List<T>.anyAnswers(probe: suspend (T) -> Boolean): Boolean =
    channelFlow { forEach { item -> launch { send(probe(item)) } } }.firstOrNull { answered -> answered } == true

/**
 * The probe's answer, or false after [timeoutMs]. It runs in this scope, not the caller's: a blocking HTTP call
 * ignores cancellation until its own timeouts (a minute on desktop), and the caller would wait for it.
 */
internal suspend fun CoroutineScope.answersWithin(timeoutMs: Long, probe: suspend () -> Boolean): Boolean {
    val answer = async { runCatching { probe() }.getOrDefault(false) }
    return try {
        withTimeoutOrNull(timeoutMs) { answer.await() } ?: false
    } finally {
        answer.cancel()
    }
}

object NetworkStatusRepository {
    private const val REQUEST_TIMEOUT_MS = 4_500L
    private const val FOREGROUND_REFRESH_DELAY_MS = 6_000L
    private const val FOREGROUND_FAILURE_CONFIRM_DELAY_MS = 2_000L
    private val PUBLIC_PROBES = listOf(
        "https://www.gstatic.com/generate_204",
        "https://cloudflare.com/cdn-cgi/trace",
    )

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val _uiState = MutableStateFlow(NetworkStatusUiState())
    val uiState: StateFlow<NetworkStatusUiState> = _uiState.asStateFlow()

    private var started = false
    private var probeInFlight = false
    private var pendingProbeAfterCurrent = false
    private var pendingProbeConfirmFailures = false
    private var foregroundRefreshJob: Job? = null

    fun ensureStarted() {
        if (started) return
        started = true
        requestRefresh(force = true)
    }

    fun requestForegroundRefresh() {
        ensureStarted()
        foregroundRefreshJob?.cancel()
        foregroundRefreshJob = scope.launch {
            delay(FOREGROUND_REFRESH_DELAY_MS)
            requestRefresh(force = true, confirmFailures = true)
        }
    }

    fun requestRefresh(force: Boolean = false, confirmFailures: Boolean = false) {
        if (!started) started = true
        if (probeInFlight) {
            if (force) {
                pendingProbeAfterCurrent = true
                pendingProbeConfirmFailures = pendingProbeConfirmFailures || confirmFailures
            }
            return
        }

        scope.launch {
            var nextConfirmFailures = confirmFailures
            do {
                val runConfirmFailures = nextConfirmFailures || pendingProbeConfirmFailures
                nextConfirmFailures = false
                pendingProbeAfterCurrent = false
                pendingProbeConfirmFailures = false
                probeInFlight = true
                runProbe(confirmFailures = runConfirmFailures)
                probeInFlight = false
            } while (pendingProbeAfterCurrent)
        }
    }

    private suspend fun runProbe(confirmFailures: Boolean) {
        val previousCondition = _uiState.value.condition
        val linkDown = isNetworkLinkDown()
        _uiState.value = NetworkStatusUiState(condition = conditionWhileProbing(previousCondition, linkDown))

        var nextCondition = probeCondition()
        if (
            confirmFailures &&
            !linkDown &&
            previousCondition == NetworkCondition.Online &&
            nextCondition.isOfflineLike()
        ) {
            delay(FOREGROUND_FAILURE_CONFIRM_DELAY_MS)
            nextCondition = probeCondition()
        }

        _uiState.value = NetworkStatusUiState(condition = nextCondition)
    }

    private suspend fun probeCondition(): NetworkCondition =
        resolveNetworkCondition(
            probeInternet = ::probePublicInternet,
            serverUrls = SupabaseEndpointConfig.restEndpointUrls(),
            probeServer = { url ->
                probeReachable(
                    url = url,
                    headers = mapOf("apikey" to ServerConfigurationRepository.active.value.publishableKey),
                )
            },
        )

    private suspend fun probePublicInternet(): Boolean =
        PUBLIC_PROBES.anyAnswers { url -> probeReachable(url) }

    private suspend fun probeReachable(
        url: String,
        headers: Map<String, String> = emptyMap(),
    ): Boolean =
        scope.answersWithin(REQUEST_TIMEOUT_MS) {
            httpRequestRaw(
                method = "GET",
                url = url,
                headers = headers,
                body = "",
            ).status in 100..599
        }

    private fun NetworkCondition.isOfflineLike(): Boolean =
        this == NetworkCondition.NoInternet || this == NetworkCondition.ServersUnreachable
}
