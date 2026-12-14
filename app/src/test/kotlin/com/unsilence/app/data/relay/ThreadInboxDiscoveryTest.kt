package com.unsilence.app.data.relay

import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import com.unsilence.app.data.network.transport.NetworkRoute
import com.unsilence.app.data.network.transport.NetworkRouteOwner
import com.unsilence.app.data.network.transport.TorRuntime
import com.unsilence.app.data.zap.ZapCryptoTestFixture
import dagger.Lazy
import kotlinx.coroutines.*
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class ThreadInboxDiscoveryTest {
    @get:Rule val folder = TemporaryFolder()
    private val shared = "wss://shared.test"
    private val mine = "wss://one.test"
    private val theirs = "wss://two.test"
    private val keys = ZapCryptoTestFixture()

    private fun withIndexer(
        test: suspend (EngagementCoverageSocketTest.Fixture, ThreadReplyRelays) -> Unit,
    ) = runBlocking {
        val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())
        val runtime = object : TorRuntime {
            override fun create(id: Long) = 0
            override fun bootstrap(id: Long) = 0
            override fun scopes(id: Long, content: Long, wallet: Long) = 0
            override fun stop(id: Long) = 0
        }
        try {
            val routes = NetworkRouteOwner(scope, { NetworkRoute.Direct }, {}, runtime) { error("unused") }
            val data = PreferenceDataStoreFactory.create(scope = scope) { folder.root.resolve("relay.preferences_pb") }
            val prefs = RelayPreferencesStore(data, scope)
            prefs.setIndexerUrls(listOf(shared))
            EngagementCoverageSocketTest.Fixture(preferences = Lazy { prefs }).use { f ->
                f.until { prefs.indexerRelayUrlsSnapshot() == listOf(shared) }
                f.store.ownPubkey = keys.sender.pubkey
                test(f, ThreadReplyRelays(routes, f.pool, f.processor, f.store, prefs))
            }
        } finally {
            scope.cancel()
        }
    }

    @Test fun oneColdIndexerFindsBothListsWithSeparateAuthorFilters() = withIndexer { f, inbox ->
        f.remote[shared] = listOf(
            keys.signedEvent(keys.sender, 10050, listOf(listOf("relay", mine)), ""),
            keys.signedEvent(keys.recipient, 10050, listOf(listOf("relay", theirs)), ""),
        )
        suspend fun checkBoth() = coroutineScope {
            val recipient = async { inbox.discover(keys.recipient.pubkey) { true } }
            assertEquals(listOf(mine), inbox.discover(keys.sender.pubkey) { true })
            assertEquals(listOf(theirs), recipient.await())
        }
        checkBoth()
        assertEquals(2, f.requests.size)
        f.pool.connect(listOf(shared))
        f.until { shared in f.pool.connectedRelayUrls() }
        checkBoth()
        assertEquals(4, f.requests.size)
        for ((url, req) in f.requests) {
            assertEquals(shared, url)
            assertEquals(3, req.size)
            val filter = req[2].jsonObject
            assertEquals(10050, filter.getValue("kinds").jsonArray.single().jsonPrimitive.int)
            assertEquals(1, filter.getValue("authors").jsonArray.size)
        }
    }

    @Test fun onlyCompletedLookupsCanReportAMissingInbox() = withIndexer { f, inbox ->
        f.pool.connect(listOf(shared))
        f.until { shared in f.pool.connectedRelayUrls() }
        suspend fun lookup() = inbox.discover(keys.recipient.pubkey) { true }
        assertEquals(emptyList<String>(), lookup())
        f.closed.add(shared)
        assertNull(lookup())
        val before = f.requests.size
        f.pool.suspendSocketsForBackground()
        assertNull(lookup())
        f.pool.resumeSocketsForForeground()
        f.pool.onBlockedRelaysChanged(setOf(shared))
        assertNull(lookup())
        assertEquals(before, f.requests.size)
    }
}
