package com.unsilence.app.data.relay

/**
 * Pure subscription routing rules extracted from RelayPool.
 * This is the canonical source of truth for EOSE close behavior
 * and home-sub routing eligibility.
 *
 * RelayPool delegates to these functions. Tests verify the rules
 * without needing WebSocket infrastructure.
 */
object SubscriptionRules {

    /**
     * One-shot subscription prefixes: relay sends CLOSE after EOSE.
     *
     * One-shot fetches must be listed here for EOSE callback coverage and
     * slot cleanup to run.
     */
    private val oneShotPrefixes = listOf(
        "account-metadata-",
        "kind3-",
        "kind10002-",
        "profiles-",
        "prof-fb-",
        "bridge-profiles-",
        "profile-relays-",
        "bridge-profile-relays-",
        "prof-eng-",
        "prof-own-eng-",
        "hint-profiles-",
        "src-profiles-",
        "hint-event-",
        "hint-batch-",
        "search-",
        "older-",
        "relay-ecosystem-",
        "following-history-",
        FOLLOW_PACK_SUB_PREFIX,
        INBOX_SUB_PREFIX,
        "thread-event-",
        "thread-replies-",
        "thread-reactions-",
        "thread-zaps-",
        "user-posts-",
        "user-longform-",
        "user-engagement-",
        "engagement-",
        "batch-events-",
        "prefetch-",
        "mute-",
        "own-eng-",
        "eng-",
        "article-comments-",
        "article-addr-",
        "poll-responses-",
        "comment-replies-",
        "comment-parents-",
        "emoji-list-",
        "emoji-set-",
        "emoji-discover-",
        "setref-",
        "wot-10040-",
        WOT_ASSERTION_SUB_PREFIX,
        WOT_DISCOVERY_SUB_PREFIX,
    )

    fun isOneShotSubscription(subId: String): Boolean =
        oneShotPrefixes.any { subId.startsWith(it) }

    /**
     * Only PERSISTENT-purpose relays receive home feed subscriptions.
     * BROWSE relays must not receive these.
     */
    fun shouldReceiveHomeSubs(purpose: ConnectionPurpose): Boolean =
        purpose == ConnectionPurpose.PERSISTENT
}
