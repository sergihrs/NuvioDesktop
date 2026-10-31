package com.nuvio.app.features.search

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.History
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusManager
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Popup
import androidx.compose.ui.window.PopupProperties
import com.nuvio.app.core.ui.NuvioTokens
import com.nuvio.app.core.ui.SurfaceEdge
import com.nuvio.app.core.ui.nuvio
import nuvio.composeapp.generated.resources.Res
import nuvio.composeapp.generated.resources.compose_search_recent_searches
import nuvio.composeapp.generated.resources.compose_search_remove_recent_search
import org.jetbrains.compose.resources.stringResource

private const val MaxVisibleSuggestions = 8
private val SuggestionRowHeight = 44.dp
private val SuggestionHeaderHeight = 32.dp

internal const val SearchSuggestionsPopupTag = "search_suggestions_popup"

/** Recent searches offered under the search field: all of them while the field is blank, else those containing [query]. */
internal fun matchingRecentSearches(recentSearches: List<String>, query: String): List<String> {
    val needle = query.trim()
    if (needle.isEmpty()) return recentSearches
    return recentSearches.filter { it.contains(needle, ignoreCase = true) }
}

/** Tracks where the search field is so that a press anywhere else on the page clears its focus. */
internal class SearchFieldAnchor {
    private var field: LayoutCoordinates? = null
    private var page: LayoutCoordinates? = null

    fun fieldModifier(): Modifier = Modifier.onGloballyPositioned { field = it }

    fun pageModifier(focusManager: FocusManager): Modifier =
        Modifier
            .onGloballyPositioned { page = it }
            .pointerInput(this, focusManager) {
                awaitEachGesture {
                    val down = awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
                    if (!isOnField(down.position)) focusManager.clearFocus()
                }
            }

    private fun isOnField(pagePosition: Offset): Boolean {
        val field = field?.takeIf { it.isAttached } ?: return false
        val page = page?.takeIf { it.isAttached } ?: return false
        return page.localBoundingBoxOf(field).contains(pagePosition)
    }
}

/**
 * Desktop search field with a recent-searches popup anchored under it. The popup shows while
 * [expanded] (the field has focus) and filters as the user types; Up/Down move the highlight,
 * Enter submits the highlighted entry or the field text, Esc calls [onDismiss].
 */
@Composable
internal fun SearchFieldWithSuggestions(
    anchor: SearchFieldAnchor,
    query: String,
    recentSearches: List<String>,
    expanded: Boolean,
    onSubmit: (String) -> Unit,
    onRemoveSuggestion: (String) -> Unit,
    onDismiss: () -> Unit,
    field: @Composable (Modifier) -> Unit,
) {
    val suggestions = remember(recentSearches, query) { matchingRecentSearches(recentSearches, query) }
    var highlightedIndex by remember(suggestions) { mutableIntStateOf(-1) }
    // The query that was last submitted from the field; the popup stays closed until the text changes.
    var submittedText by remember(expanded) { mutableStateOf<String?>(null) }
    var fieldSize by remember { mutableStateOf(IntSize.Zero) }
    val showPopup = expanded && submittedText != query && suggestions.isNotEmpty()

    fun submit(text: String) {
        submittedText = text
        onSubmit(text)
    }

    Box(modifier = anchor.fieldModifier()) {
        field(
            Modifier
                .onSizeChanged { fieldSize = it }
                .onPreviewKeyEvent { event ->
                    if (event.type != KeyEventType.KeyDown) return@onPreviewKeyEvent false
                    when (event.key) {
                        Key.DirectionDown, Key.DirectionUp -> {
                            if (!showPopup) return@onPreviewKeyEvent false
                            highlightedIndex = if (event.key == Key.DirectionDown) {
                                (highlightedIndex + 1) % suggestions.size
                            } else {
                                (highlightedIndex - 1).coerceAtLeast(-1)
                            }
                            true
                        }
                        Key.Enter, Key.NumPadEnter -> {
                            val highlighted = suggestions.getOrNull(highlightedIndex)
                            submit(if (showPopup && highlighted != null) highlighted else query)
                            true
                        }
                        Key.Escape -> {
                            onDismiss()
                            true
                        }
                        else -> false
                    }
                },
        )
        if (showPopup) {
            val gap = with(LocalDensity.current) { NuvioTokens.Space.s6.roundToPx() }
            Popup(
                alignment = Alignment.TopStart,
                offset = IntOffset(0, fieldSize.height + gap),
                properties = PopupProperties(
                    focusable = false,
                    dismissOnBackPress = false,
                    dismissOnClickOutside = false,
                ),
            ) {
                SearchSuggestionsList(
                    suggestions = suggestions,
                    highlightedIndex = highlightedIndex,
                    modifier = Modifier.width(with(LocalDensity.current) { fieldSize.width.toDp() }),
                    onSuggestionClick = ::submit,
                    onRemoveSuggestion = onRemoveSuggestion,
                )
            }
        }
    }
}

@Composable
private fun SearchSuggestionsList(
    suggestions: List<String>,
    highlightedIndex: Int,
    onSuggestionClick: (String) -> Unit,
    onRemoveSuggestion: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    val tokens = MaterialTheme.nuvio
    Surface(
        modifier = modifier.testTag(SearchSuggestionsPopupTag),
        shape = tokens.shapes.compactCard,
        color = tokens.colors.surfacePopover,
        tonalElevation = tokens.elevation.flat,
        shadowElevation = tokens.elevation.overlay,
        border = BorderStroke(tokens.borders.thin, SurfaceEdge),
    ) {
        Column(
            modifier = Modifier
                .heightIn(
                    max = SuggestionHeaderHeight + SuggestionRowHeight * MaxVisibleSuggestions + NuvioTokens.Space.s6 * 2,
                )
                .verticalScroll(rememberScrollState())
                .padding(vertical = NuvioTokens.Space.s6),
        ) {
            Box(
                modifier = Modifier
                    .height(SuggestionHeaderHeight)
                    .padding(horizontal = NuvioTokens.Space.s16),
                contentAlignment = Alignment.CenterStart,
            ) {
                Text(
                    text = stringResource(Res.string.compose_search_recent_searches),
                    style = MaterialTheme.typography.labelMedium,
                    color = tokens.colors.textMuted,
                )
            }
            suggestions.forEachIndexed { index, suggestion ->
                SearchSuggestionRow(
                    text = suggestion,
                    highlighted = index == highlightedIndex,
                    onClick = { onSuggestionClick(suggestion) },
                    onRemove = { onRemoveSuggestion(suggestion) },
                )
            }
        }
    }
}

@Composable
private fun SearchSuggestionRow(
    text: String,
    highlighted: Boolean,
    onClick: () -> Unit,
    onRemove: () -> Unit,
) {
    val tokens = MaterialTheme.nuvio
    val bringIntoViewRequester = remember { BringIntoViewRequester() }
    if (highlighted) {
        LaunchedEffect(Unit) { bringIntoViewRequester.bringIntoView() }
    }
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .height(SuggestionRowHeight)
            .bringIntoViewRequester(bringIntoViewRequester)
            .padding(horizontal = NuvioTokens.Space.s6)
            .clip(tokens.shapes.compactCard)
            .background(if (highlighted) tokens.colors.accent.copy(alpha = tokens.opacity.hover) else Color.Transparent)
            .clickable(onClick = onClick)
            .padding(start = NuvioTokens.Space.s10),
        horizontalArrangement = Arrangement.spacedBy(NuvioTokens.Space.s12),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(
            imageVector = Icons.Rounded.History,
            contentDescription = null,
            modifier = Modifier.size(tokens.icons.md),
            tint = tokens.colors.textMuted,
        )
        Text(
            text = text,
            modifier = Modifier.weight(1f),
            style = MaterialTheme.typography.bodyLarge,
            color = tokens.colors.textPrimary,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        IconButton(onClick = onRemove) {
            Icon(
                imageVector = Icons.Rounded.Close,
                contentDescription = stringResource(Res.string.compose_search_remove_recent_search),
                modifier = Modifier.size(tokens.icons.sm),
                tint = tokens.colors.textMuted,
            )
        }
    }
}
