package com.nuvio.app.core.network

import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class NetworkConditionTest {
    private val servers = listOf("https://primary/rest/v1/", "https://fallback/rest/v1/")

    @Test
    fun `no internet wins without probing servers`() = runBlocking {
        val probed = mutableListOf<String>()
        val condition = resolveNetworkCondition(
            probeInternet = { false },
            serverUrls = servers,
            probeServer = { url -> probed += url; true },
        )
        assertEquals(NetworkCondition.NoInternet, condition)
        assertTrue(probed.isEmpty())
    }

    @Test
    fun `configured servers that all fail are unreachable`() = runBlocking {
        val condition = resolveNetworkCondition(
            probeInternet = { true },
            serverUrls = servers,
            probeServer = { false },
        )
        assertEquals(NetworkCondition.ServersUnreachable, condition)
    }

    @Test
    fun `one answering server is enough`() = runBlocking {
        val condition = resolveNetworkCondition(
            probeInternet = { true },
            serverUrls = servers,
            probeServer = { url -> url == servers.last() },
        )
        assertEquals(NetworkCondition.Online, condition)
    }

    @Test
    fun `a build without servers is online once the internet answers`() = runBlocking {
        val condition = resolveNetworkCondition(
            probeInternet = { true },
            serverUrls = emptyList(),
            probeServer = { error("no server to probe") },
        )
        assertEquals(NetworkCondition.Online, condition)
    }
}
