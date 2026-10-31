package com.nuvio.app

import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.performMouseInput
import com.nuvio.app.core.ui.NuvioTheme
import org.junit.Rule
import kotlin.test.Test

@OptIn(ExperimentalTestApi::class)
class DesktopSidebarTest {
    @get:Rule
    val compose = createComposeRule()

    @Test
    fun collapsedIconNamesItsTabOnlyAfterAHoverDelay() {
        setContent(expanded = false)
        hoverSearch()

        compose.mainClock.advanceTimeBy(500)
        searchLabels().assertCountEquals(0)

        compose.mainClock.advanceTimeBy(700)
        searchLabels().assertCountEquals(1)

        compose.onNodeWithContentDescription("Search").performMouseInput { exit() }
        compose.mainClock.advanceTimeBy(500)
        searchLabels().assertCountEquals(0)
    }

    @Test
    fun expandedRowsShowTheirLabelWithoutTooltip() {
        setContent(expanded = true)
        hoverSearch()

        compose.mainClock.advanceTimeBy(1_500)
        searchLabels().assertCountEquals(1)
    }

    private fun setContent(expanded: Boolean) {
        compose.setContent {
            NuvioTheme(darkTheme = true) {
                DesktopHoverSidebar(
                    selectedTab = AppScreenTab.Home,
                    onTabSelected = {},
                    onProfileSelected = {},
                    onAddProfileRequested = {},
                    sidebarExpanded = expanded,
                    sidebarWidth = if (expanded) DesktopSidebarExpandedWidth else DesktopSidebarCollapsedWidth,
                )
            }
        }
        compose.mainClock.autoAdvance = false
    }

    private fun hoverSearch() {
        compose.onNodeWithContentDescription("Search").performMouseInput { moveTo(center) }
    }

    private fun searchLabels() = compose.onAllNodesWithText("Search")
}
