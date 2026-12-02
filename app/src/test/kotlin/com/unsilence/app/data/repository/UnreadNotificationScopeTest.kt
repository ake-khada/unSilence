package com.unsilence.app.data.repository

import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import com.unsilence.app.data.auth.MuteKeyProvider
import com.unsilence.app.data.memory.MemoryEventStore
import com.unsilence.app.data.memory.NotificationRow
import com.unsilence.app.data.memory.WotAssertionEntity
import com.unsilence.app.data.memory.WotScoreSnapshot
import com.unsilence.app.data.relay.EventDto
import com.unsilence.app.data.relay.RelayPreferencesStore
import com.unsilence.app.data.relay.stubTimelineServiceProvider
import com.unsilence.app.data.relay.toNostrEvent
import com.unsilence.app.data.zap.OwnZapServiceAuthority
import com.unsilence.app.data.zap.ZapCryptoTestFixture
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class UnreadNotificationScopeTest {
    @get:Rule val tmp = TemporaryFolder()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val store = MemoryEventStore(object : MuteKeyProvider {}, stubTimelineServiceProvider())
    private val prefs by lazy {
        RelayPreferencesStore(PreferenceDataStoreFactory.create(scope = scope) {
            tmp.root.resolve("relay.preferences_pb")
        }, scope)
    }
    private val repo by lazy { NotificationRepository(store, prefs) }
    private val owner = "22".repeat(32)
    private val high = "55".repeat(32)
    private val low = "66".repeat(32)

    @After fun close() { scope.cancel() }

    private fun event(time: Long, actor: String, kind: Int, tags: List<List<String>>, text: String = "+") =
        EventDto(id = (time.toString(16) + kind.toString(16) + actor.take(4)).padStart(64, '0'),
            pubkey = actor, kind = kind, createdAt = time, tags = tags, content = text,
            sig = "").toNostrEvent("wss://example.test")

    @Test fun readHistoryIsNeverOpenedToLightTheBell() = runBlocking {
        val tags = listOf(listOf("p", owner), listOf("e", "01".repeat(32)))
        var historicalTagReads = 0
        val watched = object : AbstractList<List<String>>() {
            override val size get() = tags.size
            override fun get(index: Int): List<String> {
                historicalTagReads++
                return tags[index]
            }
        }
        store.insert(event(10, high, 7, tags).copy(tags = watched))
        store.insert(event(11, low, 7, tags))
        prefs.ensureWotPrefsOwner(owner)
        for (cutoff in listOf(10L, 11L)) {
            prefs.setLastSeenTimestamp(owner, cutoff)
            historicalTagReads = 0
            assertEquals(cutoff == 10L, repo.unread(owner) {}.first())
            assertEquals("Seen reaction tags were read at cutoff $cutoff", 0, historicalTagReads)
        }
    }

    @Test fun badgeAndHydrationMatchTheFullInboxAcrossCutoffsAndPolicyChanges() = runBlocking {
        val keys = ZapCryptoTestFixture()
        val account = keys.recipient.pubkey
        val base = 1_675_000_000L
        store.ownPubkey = account
        prefs.ensureWotPrefsOwner(account)
        store.updateOwnZapServiceAuthority(account, OwnZapServiceAuthority.Trusted(keys.zapper.pubkey))
        val provider = store.activeWotProvider().providerPubkey
        store.restoreWotScores(WotScoreSnapshot(account, provider, listOf(high to 80, low to 10).map {
            WotAssertionEntity(it.first, provider, it.second, confirmedAt = System.currentTimeMillis())
        }))
        val group = listOf(listOf("p", account), listOf("e", keys.defaultTarget))
        store.insert(event(base - 2, high, 7, group))
        store.insert(event(base + 2, low, 7, group))
        val poll = event(base - 3, account, 1068, listOf(listOf("option", "a", "One")))
        store.insert(poll)
        val vote = listOf(listOf("e", poll.id), listOf("response", "a"))
        store.insert(event(base - 1, high, 1018, vote))
        store.insert(event(base + 1, high, 1018, vote))
        store.insert(keys.receipt(request = keys.request(anonCiphertext = "")))
        val actors = listOf(high, low, "99".repeat(32))
        val mentions = (3..11).map { offset ->
            event(base + offset, actors[offset % 3], 1, listOf(listOf("p", account),
                listOf("t", "hidden")), if (offset % 2 == 0) "blocked phrase" else "mention")
        }
        store.insertBatch(mentions)

        var sessionSeen = 0L
        suspend fun verify(stored: Long) {
            prefs.setLastSeenTimestamp(account, stored)
            val cutoff = maxOf(stored, sessionSeen)
            // Reference the pre-optimization order: build and mute the full inbox, then apply seen time.
            val rows = repo.rows(account, includeProfiles = false).first().takeWhile { it.mostRecentAt > cutoff }
            val filter = checkNotNull(prefs.wotScoreFilter.value)
            val authors = if (filter.enabled) buildSet {
                for (row in rows) when (row) {
                    is NotificationRow.Single -> add(row.actorPubkey)
                    is NotificationRow.Grouped -> row.actors.filter { it.createdAt > cutoff }
                        .mapNotNullTo(this) { it.pubkey }
                }
            } else emptySet()
            val accepted = projectScoredNotifications(rows, filter, store::wotFor)
            val actualAuthors = mutableSetOf<String>()
            val actual = repo.unread(account) { actualAuthors.addAll(it) }.first()
            assertEquals("badge at $cutoff", hasUnreadNotifications(accepted.firstOrNull()?.mostRecentAt, stored, sessionSeen), actual)
            assertEquals("hydration at $cutoff", authors, actualAuthors)
        }
        for (privateMutes in listOf(false, true)) {
            if (privateMutes) store.updateMuteListPrivateTags(account, setOf(high), setOf("hidden"),
                setOf("blocked phrase"), setOf(mentions.last().id))
            for (minimum in listOf(0, 50)) {
                prefs.setMinimumWotScore(account, minimum)
                for (offset in -4..12) verify(base + offset)
            }
        }
        sessionSeen = base + 10
        repo.markSeen(account, sessionSeen)
        verify(base - 1)
    }

    @Test fun laterUnreadActivityCanRetryAPendingScoreForTheSameAuthor() = runBlocking {
        store.ownPubkey = owner
        prefs.ensureWotPrefsOwner(owner)
        prefs.setMinimumWotScore(owner, 50)
        val tags = listOf(listOf("p", owner))
        store.insert(event(40, high, 1, tags))
        val requests = Channel<Set<String>>(Channel.UNLIMITED)
        val badge = Channel<Boolean>(Channel.UNLIMITED)
        val collector = launch {
            repo.unread(owner) { requests.trySend(it.toSet()) }.collect(badge::send)
        }
        try {
            withTimeout(5_000) {
                assertEquals(false, badge.receive())
                assertEquals(setOf(high), requests.receive())
                store.insert(event(41, high, 1, tags))
                assertEquals(setOf(high), requests.receive())
                val provider = store.activeWotProvider().providerPubkey
                store.restoreWotScores(WotScoreSnapshot(owner, provider, listOf(
                    WotAssertionEntity(high, provider, 80, confirmedAt = System.currentTimeMillis()),
                )))
                assertEquals(true, badge.receive())
            }
        } finally {
            collector.cancelAndJoin()
        }
    }
}
