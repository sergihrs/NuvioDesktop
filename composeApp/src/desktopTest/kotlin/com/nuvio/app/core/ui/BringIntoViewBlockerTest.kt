package com.nuvio.app.core.ui

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Text
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.click
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performMouseInput
import androidx.compose.ui.unit.dp
import org.junit.Rule
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class BringIntoViewBlockerTest {
    @get:Rule
    val compose = createComposeRule()

    @Test
    fun focusingFieldInStickyHeaderKeepsScrollPosition() {
        assertEquals(100, firstVisibleItemAfterFocusingHeaderField(blockBringIntoView = true))
    }

    @Test
    fun focusingFieldInStickyHeaderWithoutBlockerScrollsTowardsTop() {
        // Documents the Compose behaviour the blocker exists for: the list crawls back to the header's own item.
        assertTrue(firstVisibleItemAfterFocusingHeaderField(blockBringIntoView = false) < 100)
    }

    private fun firstVisibleItemAfterFocusingHeaderField(blockBringIntoView: Boolean): Int {
        val listState = LazyListState(firstVisibleItemIndex = 100)
        compose.setContent {
            Box(Modifier.size(800.dp, 600.dp)) {
                NuvioScreen(listState = listState, topPadding = 0.dp, horizontalPadding = 0.dp) {
                    stickyHeader {
                        Box(if (blockBringIntoView) Modifier.nuvioBlockBringIntoView() else Modifier) {
                            NuvioInputField(
                                value = "",
                                onValueChange = {},
                                placeholder = "Search",
                                modifier = Modifier.testTag("field"),
                            )
                        }
                    }
                    items((0 until 300).toList()) { Text("row $it", Modifier.fillMaxWidth().height(80.dp)) }
                }
            }
        }
        compose.waitForIdle()
        compose.mainClock.autoAdvance = false
        compose.onNodeWithTag("field").performMouseInput { click() }
        compose.mainClock.advanceTimeBy(1_000)
        return listState.firstVisibleItemIndex
    }
}
