package com.unsilence.app.ui.profile

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.unsilence.app.data.auth.KeyManager
import com.unsilence.app.data.memory.MemoryEventStore
import com.unsilence.app.data.memory.UserEntity
import com.unsilence.app.data.memory.WotLookup
import com.unsilence.app.data.relay.FollowerCount
import com.unsilence.app.data.relay.FollowerPageAction
import com.unsilence.app.data.relay.ProfilePipeline
import com.unsilence.app.data.relay.RelayPool
import com.unsilence.app.data.relay.WotHydrationCoalescer
import com.unsilence.app.data.relay.followsViewer
import com.unsilence.app.data.relay.nextFollowerCursors
import com.unsilence.app.data.relay.reconciledFollowerCount
import com.unsilence.app.data.relay.shouldSurfaceFollowerLoadFailure
import com.unsilence.app.data.relay.wotRank
import com.unsilence.app.data.relay.wotVerifiedFollowers
import com.unsilence.app.data.repository.UserRepository
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.concurrent.ConcurrentHashMap
import javax.inject.Inject

@kotlinx.serialization.Serializable
enum class ConnectionsTab { Following, Followers }

data class ConnectionRow(
    val pubkey: String,
    val user: UserEntity,
    val wot: WotLookup,
    val followsViewer: Boolean,
)

internal data class ConnectionsUiState(
    val subjectPubkey: String = "",
    val selectedTab: ConnectionsTab = ConnectionsTab.Following,
    val rows: List<ConnectionRow> = emptyList(),
    val loading: Boolean = false,
    val loadingMore: Boolean = false,
    val followerAction: FollowerPageAction = FollowerPageAction.LoadMore,
    val loadFailed: Boolean = false,
    val followerCount: FollowerCount = FollowerCount.Unknown,
) {
    val hasMoreFollowers get() = followerAction == FollowerPageAction.LoadMore
}

private data class ConnectionMembership(
    val subject: String,
    val tab: ConnectionsTab,
    val following: Set<String>,
    val followers: Set<String>,
)

private data class ConnectionsLoading(
    val following: Boolean,
    val followers: Boolean,
    val moreFollowers: Boolean,
    val followerAction: FollowerPageAction,
    val indexedFollowerCount: Long?,
)

@HiltViewModel
class ConnectionsViewModel @Inject constructor(
    keyManager: KeyManager,
    private val memoryEventStore: MemoryEventStore,
    private val relayPool: RelayPool,
    private val profilePipeline: ProfilePipeline,
    private val userRepository: UserRepository,
    private val wotHydrationCoalescer: WotHydrationCoalescer,
) : ViewModel() {
    private val viewerPubkey = keyManager.getPublicKeyHex()
    private val subjectPubkey = MutableStateFlow("")
    private val selectedTab = MutableStateFlow(ConnectionsTab.Following)
    private val followingPubkeys = MutableStateFlow<Set<String>>(emptySet())
    private val followerPubkeys = MutableStateFlow<Set<String>>(emptySet())
    private val loadingFollowing = MutableStateFlow(false)
    private val loadingFollowers = MutableStateFlow(false)
    private val loadingMoreFollowers = MutableStateFlow(false)
    private val followerAction = MutableStateFlow<FollowerPageAction>(FollowerPageAction.LoadMore)
    private val followingFailed = MutableStateFlow(false)
    private val followersFailed = MutableStateFlow(false)
    private val indexedFollowerCount = MutableStateFlow<Long?>(null)
    private var followerCursors = emptyMap<String, Long>()
    private var initializedKey: Pair<String, ConnectionsTab>? = null
    private val followerVerificationMutex = Mutex()
    private val verifiedContactListVersions = mutableMapOf<String, Long>()
    @Volatile private var visibleRowPubkeys: Set<String> = emptySet()
    private val pendingRowContactLists = ConcurrentHashMap.newKeySet<String>()

    private val membership = combine(
        subjectPubkey,
        selectedTab,
        followingPubkeys,
        followerPubkeys,
    ) { subject, tab, following, followers ->
        ConnectionMembership(subject, tab, following, followers)
    }

    private val hydrationSignal = combine(
        memoryEventStore.profileSignalFlow,
        memoryEventStore.wotSignalFlow,
        memoryEventStore.followsSignalFlow,
    ) { profile, wot, follows -> profile + wot + follows }

    private val baseLoadingState = combine(
        loadingFollowing,
        loadingFollowers,
        loadingMoreFollowers,
        followerAction,
        indexedFollowerCount,
    ) { following, followers, moreFollowers, action, count ->
        ConnectionsLoading(
            following = following,
            followers = followers,
            moreFollowers = moreFollowers,
            followerAction = action,
            indexedFollowerCount = count,
        )
    }

    internal val uiState: StateFlow<ConnectionsUiState> = combine(
        membership,
        hydrationSignal,
        baseLoadingState,
        followingFailed,
        followersFailed,
    ) { membership, _, loading, followingFailure, followersFailure ->
        val pubkeys = if (membership.tab == ConnectionsTab.Following) {
            membership.following
        } else {
            membership.followers
        }
        val rows = pubkeys.map { pubkey ->
            val user = memoryEventStore.getUserEntity(pubkey) ?: UserEntity(pubkey = pubkey)
            val wot = memoryEventStore.displayWotFor(pubkey)
            ConnectionRow(
                pubkey = pubkey,
                user = user,
                wot = wot,
                followsViewer = followsViewer(memoryEventStore.getFollows(pubkey), viewerPubkey),
            )
        }.sortedWith(
            compareByDescending<ConnectionRow> { wotRank(it.wot) ?: Int.MIN_VALUE }
                .thenBy { it.user.displayName?.lowercase() ?: it.user.name?.lowercase() ?: it.pubkey },
        )
        ConnectionsUiState(
            subjectPubkey = membership.subject,
            selectedTab = membership.tab,
            rows = rows,
            loading = if (membership.tab == ConnectionsTab.Following) {
                loading.following
            } else {
                loading.followers
            },
            loadingMore = loading.moreFollowers,
            followerAction = loading.followerAction,
            // Rows are authenticated MES state; a freshness failure must never hide them.
            loadFailed = when (membership.tab) {
                ConnectionsTab.Following -> followingFailure
                ConnectionsTab.Followers -> followersFailure
            } && rows.isEmpty(),
            followerCount = reconciledFollowerCount(
                indexedCount = loading.indexedFollowerCount,
                knownFollowers = membership.followers.size,
                trustedFollowerEstimate = wotVerifiedFollowers(
                    memoryEventStore.wotFor(membership.subject),
                ),
            ),
        )
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), ConnectionsUiState())

    fun initialize(pubkey: String, initialTab: ConnectionsTab) {
        val key = pubkey to initialTab
        if (initializedKey == key) return
        initializedKey = key
        subjectPubkey.value = pubkey
        selectedTab.value = initialTab
        followerCursors = emptyMap()
        followerPubkeys.value = emptySet()
        indexedFollowerCount.value = null
        followerAction.value = FollowerPageAction.LoadMore
        followersFailed.value = false

        viewModelScope.launch(Dispatchers.IO) {
            indexedFollowerCount.value = profilePipeline.fetchFollowerCount(pubkey)
        }

        viewModelScope.launch {
            memoryEventStore.followsFlow(pubkey).collect { followingPubkeys.value = it }
        }
        viewModelScope.launch(Dispatchers.IO) {
            if (memoryEventStore.getFollows(pubkey) == null) {
                loadingFollowing.value = true
                try {
                    followingFailed.value = false
                    check(relayPool.fetchLatestFollowLists(listOf(pubkey)))
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    followingFailed.value = true
                } finally {
                    loadingFollowing.value = false
                }
                refreshVisibleRows(ConnectionsTab.Following)
            }
        }
        if (initialTab == ConnectionsTab.Followers) loadMoreFollowers(initial = true)
    }

    fun selectTab(tab: ConnectionsTab) {
        selectedTab.value = tab
        if (tab == ConnectionsTab.Followers &&
            followerPubkeys.value.isEmpty() &&
            followerAction.value == FollowerPageAction.LoadMore &&
            !loadingFollowers.value
        ) {
            loadMoreFollowers(initial = true)
        }
    }

    fun requestVisibleRows(pubkeys: Set<String>) {
        val previous = visibleRowPubkeys
        visibleRowPubkeys = pubkeys
        warmRows(pubkeys - previous)
    }

    private fun refreshVisibleRows(tab: ConnectionsTab) {
        if (selectedTab.value == tab) warmRows(visibleRowPubkeys)
    }

    private fun warmRows(pubkeys: Set<String>) {
        if (pubkeys.isEmpty()) return
        wotHydrationCoalescer.requestHydration(pubkeys)
        viewModelScope.launch { userRepository.fetchMissingProfiles(pubkeys.toList()) }
        val missingContactLists = pubkeys.filter { memoryEventStore.getFollows(it) == null && pendingRowContactLists.add(it) }
        if (missingContactLists.isNotEmpty()) {
            viewModelScope.launch(Dispatchers.IO) {
                relayPool.fetchLatestFollowLists(missingContactLists)
            }.invokeOnCompletion { missingContactLists.forEach(pendingRowContactLists::remove) }
        }
    }

    fun loadMoreFollowers(initial: Boolean = false) {
        val subject = subjectPubkey.value.takeIf { it.isNotBlank() } ?: return
        val action = followerAction.value
        if (loadingFollowers.value || loadingMoreFollowers.value || action == FollowerPageAction.End) return
        val retry = action as? FollowerPageAction.Retry
        if (initial) loadingFollowers.value = true else loadingMoreFollowers.value = true
        followersFailed.value = false
        viewModelScope.launch(Dispatchers.IO) {
            try {
                val page = coroutineScope {
                    // Each signal means the same thing: sample the current signed lists.
                    val pageSignals = Channel<Unit>(Channel.CONFLATED)
                    val fetch = async {
                        try {
                            relayPool.fetchFollowerPage(subject, followerCursors, retry?.indexes.orEmpty()) { _, _ ->
                                pageSignals.trySend(Unit)
                            }
                        } finally {
                            pageSignals.close()
                        }
                    }
                    for (ignored in pageSignals) followerPubkeys.value = memoryEventStore.followersOf(subject)
                    fetch.await()
                }
                followerAction.value = page.next
                // An unavailable retry must not trigger freshness or visible-row requests.
                if (retry != null && !page.requested) return@launch
                followerCursors = nextFollowerCursors(followerCursors, page.results)
                verifyAndPublishFollowers(subject)
                if (!page.completed && page.next == FollowerPageAction.LoadMore) {
                    followersFailed.value = followerPubkeys.value.isEmpty()
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                if (shouldSurfaceFollowerLoadFailure(
                        fetchCompleted = false,
                        hasFollowers = followerPubkeys.value.isNotEmpty(),
                    )
                ) {
                    followersFailed.value = true
                }
            } finally {
                loadingFollowers.value = false
                loadingMoreFollowers.value = false
            }
            refreshVisibleRows(ConnectionsTab.Followers)
        }
    }

    fun retry() {
        when (selectedTab.value) {
            ConnectionsTab.Following -> {
                val subject = subjectPubkey.value.takeIf { it.isNotBlank() } ?: return
                loadingFollowing.value = true
                followingFailed.value = false
                viewModelScope.launch(Dispatchers.IO) {
                    try {
                        check(relayPool.fetchLatestFollowLists(listOf(subject)))
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (_: Exception) {
                        followingFailed.value = true
                    } finally {
                        loadingFollowing.value = false
                    }
                    refreshVisibleRows(ConnectionsTab.Following)
                }
            }
            ConnectionsTab.Followers -> loadMoreFollowers(initial = followerPubkeys.value.isEmpty())
        }
    }

    private suspend fun verifyAndPublishFollowers(subject: String) {
        followerVerificationMutex.withLock {
            val candidates = memoryEventStore.followersOf(subject)
            if (candidates.isEmpty()) {
                followerPubkeys.value = emptySet()
                return
            }
            // Candidate contact lists have already passed EventProcessor verification.
            // Publish them before the relay freshness pass so partial indexes remain useful.
            followerPubkeys.value = candidates

            val changedCandidates = candidates.filter { author ->
                memoryEventStore.getFollowsCreatedAt(author) != verifiedContactListVersions[author]
            }
            val freshnessComplete = if (changedCandidates.isEmpty()) {
                true
            } else {
                try {
                    relayPool.fetchLatestFollowLists(changedCandidates)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    false
                }
            }
            if (freshnessComplete) {
                changedCandidates.forEach { author ->
                    memoryEventStore.getFollowsCreatedAt(author)?.let { createdAt ->
                        verifiedContactListVersions[author] = createdAt
                    }
                }
            }
            val confirmed = memoryEventStore.followersOf(subject)
            followerPubkeys.value = confirmed
            followersFailed.value = shouldSurfaceFollowerLoadFailure(
                fetchCompleted = freshnessComplete,
                hasFollowers = confirmed.isNotEmpty(),
            )
        }
    }
}
