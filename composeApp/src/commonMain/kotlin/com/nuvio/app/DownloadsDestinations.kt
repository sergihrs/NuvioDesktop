package com.nuvio.app

import androidx.compose.runtime.Composable
import com.nuvio.app.features.downloads.DownloadItem
import com.nuvio.app.features.downloads.DownloadShowScreen
import com.nuvio.app.navigation.DownloadShowRoute
import com.nuvio.app.navigation.NuvioNavigator

@Composable
internal fun DownloadShowDestination(
    route: DownloadShowRoute,
    navController: NuvioNavigator,
    onOpenDownload: (DownloadItem) -> Unit,
) {
    val onBack = rememberGuardedPopBackStack(navController, route)
    DownloadShowScreen(
        showId = route.showId,
        title = route.title,
        onBack = onBack,
        onOpenDownload = onOpenDownload,
    )
}
