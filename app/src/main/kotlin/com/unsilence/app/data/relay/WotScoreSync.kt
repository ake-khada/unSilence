package com.unsilence.app.data.relay

import com.unsilence.app.data.DEFAULT_WOT_MIRROR
import com.unsilence.app.data.memory.MemoryEventStore
import com.unsilence.app.data.memory.WotProviderDescriptor
import kotlinx.coroutines.CompletableDeferred

internal enum class WotSyncIssue { Incomplete, NoRelay, NoRelayOverTor, Unconfirmed }

internal class WotSyncAttempt(
    val owner: String,
    val provider: WotProviderDescriptor,
    val issue: WotSyncIssue? = null,
) {
    val incomplete get() = issue != null
    val result = CompletableDeferred<Boolean?>()

    fun matches(pubkey: String?, declared: WotProviderDescriptor) =
        owner == pubkey && provider.providerPubkey == declared.providerPubkey && provider.relayHint == declared.relayHint
}

/** A cold process starts on the hint. Only the built-in service's own mirror shares its refresh stamp. */
internal fun MemoryEventStore.wotSyncHash(provider: WotProviderDescriptor, targets: Collection<String>): String {
    val relay = wotQueryRelay
    val mirror = relay == DEFAULT_WOT_MIRROR &&
        wotProviderSource.isBuiltInProvider(provider.providerPubkey, provider.relayHint)
    return wotTargetsHash(provider.providerPubkey, targets, if (mirror) provider.relayHint else relay)
}

internal suspend fun refreshFollowScores(
    owner: String,
    provider: WotProviderDescriptor,
    targets: Set<String>,
    preferences: RelayPreferencesStore,
    store: MemoryEventStore,
    relays: RelayPool,
    retry: Boolean = false,
): Boolean {
    fun isCurrentProvider(): Boolean {
        val active = store.activeWotProvider()
        return store.ownPubkey == owner && active.providerPubkey == provider.providerPubkey &&
            active.relayHint == provider.relayHint
    }
    val previous = preferences.wotSync.value
    val refresh = when {
        !retry -> WotRefresh.Automatic
        previous?.issue == WotSyncIssue.Unconfirmed && previous.matches(owner, provider) -> WotRefresh.Rediscover
        else -> WotRefresh.Manual
    }
    return preferences.syncWotScores(owner, provider, ::isCurrentProvider) { reportIssue ->
        val complete = relays.fetchWotAssertions(
            provider.providerPubkey, provider.relayHint, targets, listOf(owner), refresh, reportIssue = reportIssue,
        )
        if (complete) {
            store.wotSyncHash(provider, targets)
        } else null
    }
}
