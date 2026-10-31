package com.nuvio.app.features.search

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.click
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.performMouseInput
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import com.nuvio.app.core.ui.NuvioInputField
import com.nuvio.app.core.ui.NuvioTheme
import com.nuvio.app.core.ui.nuvio
import org.junit.Rule
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

@OptIn(ExperimentalTestApi::class)
class SearchSuggestionsTest {
    @get:Rule
    val compose = createComposeRule()

    private val submitted = mutableListOf<String>()
    private val history = mutableStateListOf("The Batman", "Dune", "Batman Begins", "Severance")
    private var fieldFocused = false

    @Test
    fun matchingKeepsRecencyOrderAndIgnoresCase() {
        val recent = listOf("The Batman", "Dune", "Batman Begins")
        assertEquals(recent, matchingRecentSearches(recent, "  "))
        assertEquals(listOf("The Batman", "Batman Begins"), matchingRecentSearches(recent, " batman "))
        assertEquals(emptyList(), matchingRecentSearches(recent, "alien"))
    }

    @Test
    fun focusOpensPopupWithAllRecentSearches() {
        setContent()
        focusField()

        popup().assertCountEquals(1)
        history.forEach { compose.onNodeWithText(it).assertExists() }
    }

    @Test
    fun typingFiltersInstantlyWithoutSubmitting() {
        setContent()
        focusField()
        field().performTextInput("bat")

        compose.onNodeWithText("The Batman").assertExists()
        compose.onNodeWithText("Batman Begins").assertExists()
        compose.onNodeWithText("Dune").assertDoesNotExist()
        assertEquals(emptyList(), submitted)
    }

    @Test
    fun enterSubmitsFieldTextAndClosesPopup() {
        setContent()
        focusField()
        field().performTextInput("bat")
        field().performKeyInput { pressKey(Key.Enter) }

        assertEquals(listOf("bat"), submitted)
        popup().assertCountEquals(0)
        assertTrue(fieldFocused)
    }

    @Test
    fun arrowKeysPickTheEntryEnterSubmits() {
        setContent()
        focusField()
        field().performTextInput("bat")
        field().performKeyInput {
            pressKey(Key.DirectionDown)
            pressKey(Key.DirectionDown)
            pressKey(Key.Enter)
        }

        assertEquals(listOf("Batman Begins"), submitted)
    }

    @Test
    fun clickingEntrySubmitsIt() {
        setContent()
        focusField()
        compose.onNodeWithText("Dune").performClick()

        assertEquals(listOf("Dune"), submitted)
        popup().assertCountEquals(0)
    }

    @Test
    fun pickedEntryPutsTheCursorAtItsEnd() {
        setContent()
        focusField()
        field().performTextInput("bat")
        compose.onNodeWithText("Batman Begins").performClick()

        field().assert(SemanticsMatcher.expectValue(SemanticsProperties.TextSelectionRange, TextRange(13)))
    }

    @Test
    fun removeButtonDropsEntryWithoutSubmitting() {
        setContent()
        focusField()
        compose.onAllNodesWithContentDescription(REMOVE_DESCRIPTION)[1].performClick()

        assertFalse("Dune" in history)
        assertEquals(emptyList(), submitted)
    }

    @Test
    fun escapeClearsFocusAndClosesPopup() {
        setContent()
        focusField()
        field().performKeyInput { pressKey(Key.Escape) }

        assertFalse(fieldFocused)
        popup().assertCountEquals(0)
    }

    @Test
    fun pressOutsideClearsFocusAndClosesPopup() {
        setContent()
        focusField()
        compose.onNodeWithTag(OutsideTag).performMouseInput { click() }

        assertFalse(fieldFocused)
        popup().assertCountEquals(0)
    }

    @Test
    fun pressOnFieldKeepsFocus() {
        setContent()
        focusField()
        field().performMouseInput { click() }

        assertTrue(fieldFocused)
        popup().assertCountEquals(1)
    }

    @Test
    fun rendersPopupPreview() {
        // The popup is its own scene layer, so render the whole scene rather than capturing a semantics root.
        val scene = ImageComposeScene(width = 960, height = 680, density = Density(1.5f)) {
            NuvioTheme(darkTheme = true) {
                val focusRequester = remember { FocusRequester() }
                var focused by remember { mutableStateOf(false) }
                LaunchedEffect(Unit) { focusRequester.requestFocus() }
                Column(Modifier.fillMaxSize().background(MaterialTheme.nuvio.colors.background).padding(24.dp)) {
                    Text("Search", style = MaterialTheme.typography.headlineMedium, color = MaterialTheme.nuvio.colors.textPrimary)
                    Spacer(Modifier.height(16.dp))
                    SearchFieldWithSuggestions(
                        anchor = remember { SearchFieldAnchor() },
                        query = "",
                        recentSearches = history,
                        expanded = focused,
                        onSubmit = {},
                        onRemoveSuggestion = {},
                        onDismiss = {},
                    ) { fieldModifier ->
                        NuvioInputField(
                            value = "",
                            onValueChange = {},
                            placeholder = "Search movies & shows",
                            modifier = fieldModifier
                                .focusRequester(focusRequester)
                                .onFocusChanged { focused = it.isFocused },
                        )
                    }
                    Spacer(Modifier.height(16.dp))
                    Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        repeat(6) {
                            Box(Modifier.size(width = 90.dp, height = 135.dp).background(MaterialTheme.nuvio.colors.surfaceCard))
                        }
                    }
                }
            }
        }
        try {
            repeat(3) { frame -> scene.render(frame * 16_000_000L) }
            val directory = File("build/reports/search-suggestions").apply { mkdirs() }
            val image = scene.render(64_000_000L)
            File(directory, "search-popup.png").writeBytes(image.encodeToData()!!.bytes)
        } finally {
            scene.close()
        }
    }

    private fun field() = compose.onNodeWithTag(FieldTag)

    private fun popup() = compose.onAllNodesWithTag(SearchSuggestionsPopupTag)

    private fun focusField() {
        field().performMouseInput { click() }
        compose.waitForIdle()
    }

    private fun setContent() {
        compose.setContent {
            NuvioTheme(darkTheme = true) {
                val focusManager = LocalFocusManager.current
                val anchor = remember { SearchFieldAnchor() }
                var query by remember { mutableStateOf("") }
                var focused by remember { mutableStateOf(false) }
                Box(
                    Modifier
                        .size(900.dp, 600.dp)
                        .then(anchor.pageModifier(focusManager)),
                ) {
                    Column(Modifier.padding(24.dp).width(560.dp)) {
                        SearchFieldWithSuggestions(
                            anchor = anchor,
                            query = query,
                            recentSearches = history,
                            expanded = focused,
                            onSubmit = { text ->
                                query = text
                                submitted += text
                            },
                            onRemoveSuggestion = { history.remove(it) },
                            onDismiss = focusManager::clearFocus,
                        ) { fieldModifier ->
                            NuvioInputField(
                                value = query,
                                onValueChange = { query = it },
                                placeholder = "Search movies & shows",
                                modifier = fieldModifier
                                    .testTag(FieldTag)
                                    .onFocusChanged {
                                        focused = it.isFocused
                                        fieldFocused = it.isFocused
                                    },
                            )
                        }
                    }
                    Box(Modifier.padding(top = 500.dp).size(100.dp).testTag(OutsideTag))
                }
            }
        }
    }

    private companion object {
        const val FieldTag = "field"
        const val OutsideTag = "outside"
        const val REMOVE_DESCRIPTION = "Remove recent search"
    }
}
