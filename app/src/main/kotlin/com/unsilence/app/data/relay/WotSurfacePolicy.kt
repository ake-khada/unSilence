package com.unsilence.app.data.relay

import com.unsilence.app.data.memory.FeedRow
import com.unsilence.app.data.memory.MemoryEventStore
import com.unsilence.app.data.memory.UserEntity
import com.unsilence.app.data.memory.WotLookup
import com.unsilence.app.data.model.EventModel
import com.unsilence.app.data.model.Segment

private const val DISTANT_HOPS_THRESHOLD = 5
private const val IMPERSONATION_LOW_RANK_THRESHOLD = 10
private const val PROTECTED_PROFILE_RANK_THRESHOLD = 40
// Removal is deliberately much stricter than demotion: multiple trusted
// reporters plus explicit evidence that the account has almost no trusted reach.
internal const val SEARCH_ELEVATED_VERIFIED_REPORTERS = 3L
internal const val SEARCH_ELEVATED_VERIFIED_MUTERS = 3L
internal const val SEARCH_HEAVY_VERIFIED_REPORTERS = 10L
internal const val SEARCH_NEAR_ZERO_VERIFIED_FOLLOWERS = 1L

data class WotScoreFilter(val enabled: Boolean = false, val minimum: Int = 1) {
    init { require(minimum in 1..100) }

    fun admits(lookup: WotLookup?): Boolean = !enabled ||
        (lookup is WotLookup.Scored && !lookup.cached && lookup.assertion.rank >= minimum)
}

enum class FeedWotDisplayMode {
    NUMBERS,
    EXCEPTIONS_ONLY,
    OFF,
}

sealed interface FeedWotSignal {
    data class Rank(val rank: Int, val distrusted: Boolean = false) : FeedWotSignal
    data object Absent : FeedWotSignal
    data class Distant(val hops: Int) : FeedWotSignal
    data class Distrusted(val muters: Long, val reporters: Long) : FeedWotSignal
}

data class ProtectedProfile(
    val pubkey: String,
    val normalizedName: String,
    val displayLabel: String,
)

data class ImpersonationRisk(
    val protectedProfile: ProtectedProfile,
)

internal enum class SearchImpersonationDisposition {
    KEEP,
    DEMOTE,
    DROP,
}

internal fun wotFeedException(lookup: WotLookup): FeedWotSignal? = when (lookup) {
    WotLookup.Pending -> null
    WotLookup.Absent -> FeedWotSignal.Absent
    is WotLookup.Scored -> {
        val assertion = lookup.assertion
        val muters = assertion.verifiedMuters ?: 0L
        val reporters = assertion.verifiedReporters ?: 0L
        when {
            muters > 0L || reporters > 0L -> FeedWotSignal.Distrusted(muters, reporters)
            (assertion.hops ?: 0) >= DISTANT_HOPS_THRESHOLD -> FeedWotSignal.Distant(assertion.hops!!)
            else -> null
        }
    }
}

internal fun wotFeedSignal(lookup: WotLookup?, mode: FeedWotDisplayMode): FeedWotSignal? {
    val state = lookup ?: WotLookup.Pending
    return when (mode) {
        FeedWotDisplayMode.OFF -> null
        FeedWotDisplayMode.EXCEPTIONS_ONLY -> wotFeedException(state)
        FeedWotDisplayMode.NUMBERS -> when (state) {
            WotLookup.Pending -> null
            WotLookup.Absent -> FeedWotSignal.Absent
            is WotLookup.Scored -> {
                val assertion = state.assertion
                val distrusted = (assertion.verifiedMuters ?: 0L) > 0L ||
                    (assertion.verifiedReporters ?: 0L) > 0L
                FeedWotSignal.Rank(assertion.rank, distrusted)
            }
        }
    }
}

internal fun wotRank(lookup: WotLookup?): Int? =
    (lookup as? WotLookup.Scored)?.assertion?.rank

internal fun wotVerifiedFollowers(lookup: WotLookup?): Long? =
    (lookup as? WotLookup.Scored)?.assertion?.verifiedFollowers

private data class WotSortKeys(
    val rank: Int,
    val verifiedFollowers: Long,
    val impersonationDisposition: SearchImpersonationDisposition,
)

private fun snapshotWotSortKeys(
    users: List<UserEntity>,
    followedPubkeys: Set<String>?,
    lookup: (String) -> WotLookup?,
): Map<String, WotSortKeys> {
    val normalizedFollows = followedPubkeys?.mapNotNullTo(HashSet(), ::normalizeWotPubkey)
    return users.asSequence()
        .map(UserEntity::pubkey)
        .distinct()
        .associateWith { pubkey ->
            val snapshot = lookup(pubkey)
            val normalizedPubkey = normalizeWotPubkey(pubkey)
            WotSortKeys(
                rank = wotRank(snapshot) ?: Int.MIN_VALUE,
                verifiedFollowers = wotVerifiedFollowers(snapshot) ?: Long.MIN_VALUE,
                impersonationDisposition = searchImpersonationDisposition(
                    lookup = snapshot,
                    isFollowed = normalizedPubkey != null && normalizedPubkey in normalizedFollows.orEmpty(),
                    followsResolved = followedPubkeys != null,
                ),
            )
        }
}

internal fun searchImpersonationDisposition(
    lookup: WotLookup?,
    isFollowed: Boolean,
    followsResolved: Boolean = true,
): SearchImpersonationDisposition {
    if (isFollowed || lookup !is WotLookup.Scored || lookup.cached) return SearchImpersonationDisposition.KEEP
    val assertion = lookup.assertion
    val verifiedReporters = assertion.verifiedReporters?.coerceAtLeast(0L) ?: 0L
    val verifiedMuters = assertion.verifiedMuters?.coerceAtLeast(0L) ?: 0L
    val isElevated = verifiedReporters >= SEARCH_ELEVATED_VERIFIED_REPORTERS ||
        verifiedMuters >= SEARCH_ELEVATED_VERIFIED_MUTERS
    if (!isElevated) return SearchImpersonationDisposition.KEEP

    // Null follower data is unknown, not zero. Likewise, an unresolved own
    // follow list cannot prove this candidate is safe to remove.
    val verifiedFollowers = assertion.verifiedFollowers
    val shouldDrop = followsResolved &&
        verifiedReporters >= SEARCH_HEAVY_VERIFIED_REPORTERS &&
        verifiedFollowers != null &&
        verifiedFollowers <= SEARCH_NEAR_ZERO_VERIFIED_FOLLOWERS
    return if (shouldDrop) {
        SearchImpersonationDisposition.DROP
    } else {
        SearchImpersonationDisposition.DEMOTE
    }
}

internal fun sortPeopleForSearch(
    users: List<UserEntity>,
    query: String,
    followedPubkeys: Set<String>? = null,
    limit: Int = Int.MAX_VALUE,
    lookup: (String) -> WotLookup?,
): List<UserEntity> {
    val keys = snapshotWotSortKeys(users, followedPubkeys, lookup)
    return users.asSequence()
        .filter { keys.getValue(it.pubkey).impersonationDisposition != SearchImpersonationDisposition.DROP }
        .sortedWith(
            compareByDescending<UserEntity> { identitySearchMatchTier(it, query) }
                .thenBy { keys.getValue(it.pubkey).impersonationDisposition }
                .thenByDescending { keys.getValue(it.pubkey).rank }
                .thenByDescending { keys.getValue(it.pubkey).verifiedFollowers }
                .thenBy { it.displayName?.lowercase() ?: it.name?.lowercase() ?: it.pubkey },
        )
        .take(limit.coerceAtLeast(0))
        .toList()
}

internal fun boundedIdentitySearchCandidates(
    users: Sequence<UserEntity>,
    query: String,
    limit: Int,
): List<UserEntity> = users
    .filter { identitySearchMatchTier(it, query) >= 0 }
    .take(limit.coerceAtLeast(0))
    .toList()

internal fun sortPeopleByWotFollowers(
    users: List<UserEntity>,
    lookup: (String) -> WotLookup?,
): List<UserEntity> {
    val keys = snapshotWotSortKeys(users, emptySet(), lookup)
    return users.sortedWith(
        compareByDescending<UserEntity> { keys.getValue(it.pubkey).verifiedFollowers }
            .thenByDescending { keys.getValue(it.pubkey).rank }
            .thenBy { it.displayName?.lowercase() ?: it.name?.lowercase() ?: it.pubkey },
    )
}

internal fun sortMentionsByWotRank(
    users: List<UserEntity>,
    lookup: (String) -> WotLookup?,
): List<UserEntity> {
    val keys = snapshotWotSortKeys(users, emptySet(), lookup)
    return users.sortedWith(
        compareByDescending<UserEntity> { keys.getValue(it.pubkey).rank }
            .thenBy { it.displayName?.lowercase() ?: it.name?.lowercase() ?: it.pubkey },
    )
}

fun identitySearchMatchTier(user: UserEntity, query: String): Int {
    val q = query.trim().lowercase()
    if (q.isBlank()) return -1
    return user.identitySearchFields()
        .mapNotNull { field ->
            val lower = field.lowercase()
            when {
                lower == q -> 3
                lower.startsWith(q) || lower.wordBoundaryContains(q) -> 2
                lower.contains(q) -> 1
                else -> null
            }
        }
        .maxOrNull() ?: -1
}

fun protectedProfileFor(user: UserEntity): ProtectedProfile? {
    val label = user.displayName?.takeIf { it.isNotBlank() }
        ?: user.name?.takeIf { it.isNotBlank() }
        ?: user.nip05?.substringBefore('@')?.takeIf { it.isNotBlank() }
        ?: return null
    val normalizedName = normalizeImpersonationName(label)
    if (normalizedName.isBlank()) return null
    return ProtectedProfile(
        pubkey = user.pubkey,
        normalizedName = normalizedName,
        displayLabel = label,
    )
}

internal fun MemoryEventStore.protectedProfiles(followed: Set<String>?): List<ProtectedProfile> {
    val keys = LinkedHashSet(followed.orEmpty())
    for (assertion in getWotAssertions().values) {
        if (isProtectedWotLookup(WotLookup.Scored(assertion))) keys.add(assertion.subjectPubkey)
    }
    return keys.mapNotNull { getUserEntity(it)?.let(::protectedProfileFor) }
}

internal inline fun detectImpersonationRisk(
    candidate: UserEntity,
    lookup: WotLookup?,
    protectedProfiles: () -> List<ProtectedProfile>,
    viewer: String? = null,
    followed: Set<String>? = null,
): ImpersonationRisk? {
    if (lookup == null || lookup == WotLookup.Pending) return null
    val rank = (lookup as? WotLookup.Scored)?.assertion?.rank
    if (rank != null && rank >= IMPERSONATION_LOW_RANK_THRESHOLD) return null

    // A followed key stays exempt even if its display name cannot be a comparison label.
    val key = normalizeWotPubkey(candidate.pubkey) ?: return null
    if (key == viewer || key in followed.orEmpty()) return null
    val profiles = protectedProfiles()
    if (profiles.isEmpty() || profiles.any { normalizeWotPubkey(it.pubkey) == key }) return null

    val names = ArrayList<String>(3)
    var mixed: List<String> = emptyList()
    for (field in candidate.identitySearchFields()) {
        val ascii = normalizeImpersonationName(field)
        if (ascii.isNotEmpty()) names.add(ascii)
        else mixedLookalike(field)?.let { mixed = mixed + it }
    }
    if (names.isEmpty() && mixed.isEmpty()) return null

    return profiles.firstOrNull { protected ->
        protected.normalizedName in mixed || names.any { namesMatchForImpersonation(it, protected.normalizedName) }
    }?.let(::ImpersonationRisk)
}

fun isProtectedWotLookup(lookup: WotLookup?): Boolean =
    lookup is WotLookup.Scored && !lookup.cached && lookup.assertion.rank >= PROTECTED_PROFILE_RANK_THRESHOLD

private fun UserEntity.identitySearchFields(): List<String> =
    listOfNotNull(
        name?.takeIf { it.isNotBlank() },
        displayName?.takeIf { it.isNotBlank() },
        nip05?.substringBefore('@')?.takeIf { it.isNotBlank() },
    )

private fun String.wordBoundaryContains(query: String): Boolean {
    var index = indexOf(query)
    while (index >= 0) {
        if (index == 0 || !this[index - 1].isLetterOrDigit()) return true
        index = indexOf(query, startIndex = index + 1)
    }
    return false
}

/** Protected labels and the edit-distance comparison remain ASCII-only. */
internal fun normalizeImpersonationName(value: String): String {
    var hasNonAsciiAlphanumeric = false
    val normalized = buildString {
        value.lowercase().forEach { char ->
            when {
                char in 'a'..'z' || char in '0'..'9' -> append(char)
                char.isLetterOrDigit() -> hasNonAsciiAlphanumeric = true
            }
        }
    }
    return if (hasNonAsciiAlphanumeric) "" else normalized
}

/**
 * Warning only. Compare exact mixed spellings against the existing ASCII labels, never
 * transliterate whole scripts or combine a substitution with another edit. Conservative
 * subset of Unicode UTS #39 lookalikes, plus the single-letter full-width ASCII forms.
 */
private fun mixedLookalike(value: String): String? {
    if (value.length !in 4..64) return null
    var latin = false
    var substituted = false
    val name = StringBuilder(value.length)
    for (c in value) {
        when (c) {
            in 'A'..'Z', in 'a'..'z' -> {
                latin = true
                name.append(c.lowercaseChar())
            }
            in '0'..'9' -> name.append(c)
            in '\u0000'..'\u007F' -> continue
            else -> {
                val mapped = when (c) {
                    '\u0391', '\u0410', '\u03B1', '\u0430' -> 'a'
                    '\u0392', '\u0412' -> 'b'
                    '\u0421', '\u0441', '\u03F2' -> 'c'
                    '\u0395', '\u0415', '\u0435' -> 'e'
                    '\u0397', '\u041D', '\u04BB' -> 'h'
                    '\u03B9', '\u0456' -> 'i'
                    '\u0408', '\u0458' -> 'j'
                    '\u039A', '\u041A' -> 'k'
                    '\u0399', '\u0406', '\u04CF' -> 'l'
                    '\u039C', '\u041C' -> 'm'
                    '\u039D' -> 'n'
                    '\u039F', '\u041E', '\u03BF', '\u043E' -> 'o'
                    '\u03A1', '\u0420', '\u03C1', '\u0440' -> 'p'
                    '\u0405', '\u0455' -> 's'
                    '\u03A4', '\u0422' -> 't'
                    '\u03A7', '\u0425', '\u0445' -> 'x'
                    '\u03A5', '\u0423', '\u0443' -> 'y'
                    '\u0396' -> 'z'
                    in '\uFF10'..'\uFF19', in '\uFF21'..'\uFF3A', in '\uFF41'..'\uFF5A' ->
                        (c - 0xFEE0).lowercaseChar()
                    else -> return null
                }
                substituted = true
                name.append(mapped)
            }
        }
    }
    return if (latin && substituted && name.length >= 4) name.toString() else null
}

private fun namesMatchForImpersonation(candidate: String, protected: String): Boolean =
    candidate == protected || editDistanceAtMostOne(candidate, protected)

internal fun editDistanceAtMostOne(a: String, b: String): Boolean {
    if (a == b) return true
    val delta = a.length - b.length
    if (delta < -1 || delta > 1) return false

    var i = 0
    var j = 0
    var edits = 0
    while (i < a.length && j < b.length) {
        if (a[i] == b[j]) {
            i++
            j++
            continue
        }
        edits++
        if (edits > 1) return false
        when {
            a.length > b.length -> i++
            a.length < b.length -> j++
            else -> {
                i++
                j++
            }
        }
    }
    if (i < a.length || j < b.length) edits++
    return edits <= 1
}

internal fun wotLookupSnapshot(
    pubkeys: Collection<String>,
    lookup: (String) -> WotLookup,
): Map<String, WotLookup> =
    pubkeys.mapNotNull(::normalizeWotPubkey)
        .distinct()
        .associateWith(lookup)

/**
 * Trust discovery must never parse a body on a cache miss. Viewport warmers fill
 * the shared trusted-model cache off Main within their existing row budgets;
 * visible embedded-card callbacks supply subjects that resolve later.
 */
internal fun wotSubjectsForFeedRows(
    rows: Collection<FeedRow>,
    cachedModelProvider: (String) -> EventModel?,
): Set<String> {
    val subjects = LinkedHashSet<String>()
    fun addModelSubjects(model: EventModel) {
        normalizeWotPubkey(model.pubkey)?.let(subjects::add)
        normalizeWotPubkey(model.sourcePubkey)?.let(subjects::add)
        for (segment in model.segments) {
            when (segment) {
                is Segment.QuoteEvent -> {
                    normalizeWotPubkey(segment.author)?.let(subjects::add)
                    cachedModelProvider(segment.eventId)?.let { quoted ->
                        normalizeWotPubkey(quoted.pubkey)?.let(subjects::add)
                        normalizeWotPubkey(quoted.sourcePubkey)?.let(subjects::add)
                    }
                }
                is Segment.QuoteAddress -> normalizeWotPubkey(segment.author)?.let(subjects::add)
                else -> Unit
            }
        }
    }
    for (row in rows) {
        normalizeWotPubkey(row.pubkey)?.let(subjects::add)
        val replyToId = row.replyToId
        if (!replyToId.isNullOrBlank()) {
            cachedModelProvider(replyToId)?.let(::addModelSubjects)
        }
        val rootId = row.rootId
        if (!rootId.isNullOrBlank() && rootId != replyToId) {
            cachedModelProvider(rootId)?.let(::addModelSubjects)
        }
        cachedModelProvider(row.id)?.let(::addModelSubjects)
    }
    return subjects
}
