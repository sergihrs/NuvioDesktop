package com.nuvio.app.navigation

import androidx.navigation3.runtime.NavBackStack
import androidx.navigation3.runtime.NavKey
import kotlin.test.Test
import kotlin.test.assertEquals

class NuvioNavigatorTest {
    @Test
    fun popToRootLeavesOnlyTheTabs() {
        val backStack = NavBackStack<NavKey>(TabsRoute, DetailRoute(type = "series", id = "tt1"), DownloadShowRoute("tt1", "Show"))

        NuvioNavigator(backStack).popToRoot()

        assertEquals(listOf<NavKey>(TabsRoute), backStack.toList())
    }
}
