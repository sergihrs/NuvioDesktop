package com.nuvio.app.core.ui

import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.node.ModifierNodeElement
import androidx.compose.ui.relocation.BringIntoViewModifierNode

/**
 * Stops bring-into-view requests from this content (e.g. a text field gaining focus) reaching the
 * scrollable parents. For content that is always on screen, such as a lazy list's sticky header:
 * the list would otherwise scroll all the way back to the header's own item, slowly.
 */
internal fun Modifier.nuvioBlockBringIntoView(): Modifier = this then BlockBringIntoViewElement

private data object BlockBringIntoViewElement : ModifierNodeElement<BlockBringIntoViewNode>() {
    override fun create() = BlockBringIntoViewNode()

    override fun update(node: BlockBringIntoViewNode) = Unit
}

private class BlockBringIntoViewNode : Modifier.Node(), BringIntoViewModifierNode {
    override suspend fun bringIntoView(childCoordinates: LayoutCoordinates, boundsProvider: () -> Rect?) = Unit
}
