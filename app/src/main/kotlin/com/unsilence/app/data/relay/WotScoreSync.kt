package com.unsilence.app.data.relay

import com.unsilence.app.data.memory.MemoryEventStore
import com.unsilence.app.data.memory.WotProviderDescriptor
import kotlinx.coroutines.CompletableDeferred

internal class WotSyncAttempt(
    val owner: String,
    val provider: WotProviderDescriptor,
    val incomplete: Boolean = false,
) {
    val result = CompletableDeferred<Boolean?>()

    fun matches(pubkey: String?, declared: WotProviderDescriptor) =
        owner == pubkey && provider.providerPubkey == declared.providerPubkey && provider.relayHint == declared.relayHint
}

internal suspend fun refreshFollowScores(
    owner: String,
    provider: WotProviderDescriptor,
    targets: Set<String>,
    preferences: RelayPreferencesStore,
    store: MemoryEventStore,
    relays: RelayPool,
): Boolean {
    fun isCurrentProvider(): Boolean {
        val active = store.activeWotProvider()
        return store.ownPubkey == owner && active.providerPubkey == provider.providerPubkey &&
            active.relayHint == provider.relayHint
    }
    return preferences.syncWotScores(owner, provider, ::isCurrentProvider) {
        if (relays.fetchWotAssertions(provider.providerPubkey, provider.relayHint, targets, listOf(owner))) {
            wotTargetsHash(provider.providerPubkey, targets, store.wotQueryRelay)
        } else null
    }
}
