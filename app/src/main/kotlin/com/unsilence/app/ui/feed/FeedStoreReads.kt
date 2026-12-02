package com.unsilence.app.ui.feed

import androidx.collection.MutableScatterMap
import com.unsilence.app.data.memory.MemoryEventStore
import com.unsilence.app.domain.model.FeedFilter
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.flow.onSubscription

/**
 * Live store inputs read by one projection. Timeline events and settings are fixed for the
 * collection. Retain only IDs and predicate results, including unsuccessful target lookups.
 */
internal class FeedStoreReads(private val store: MemoryEventStore, private val filter: FeedFilter) {
    private val targets = MutableScatterMap<String, Boolean>(0)
    private val models = MutableScatterMap<String, Boolean>(0)
    private val activity = MutableScatterMap<String, Boolean>(0)
    private var revision = -1L
    private var referencePolicy: FeedModerationCache.Verdicts? = null
    private var referenceRevision = 0L
    private var incomplete = false
    private var sinceCheckedAt = 0L
    private var nextExpiry = Long.MAX_VALUE

    fun beginIfChanged(now: Long): Boolean {
        val current = store.feedPolicyRevision
        if (!incomplete && revision == current && (referencePolicy?.referenceRevision ?: 0L) == referenceRevision &&
            (filter.sinceHours == null || (now >= sinceCheckedAt && now < nextExpiry)) &&
            targets.all { id, present -> (store.getNostrEvent(id) != null) == present } &&
            models.all { id, present -> (store.getEventModel(id) != null || store.getNostrEvent(id) != null) == present } &&
            activity.all { id, passed -> activityPasses(id) == passed }
        ) {
            // Compare backwards clock changes to the last observed time.
            sinceCheckedAt = now
            return false
        }
        incomplete = false
        referencePolicy = null
        referenceRevision = 0L
        revision = current
        sinceCheckedAt = now
        nextExpiry = Long.MAX_VALUE
        targets.clear()
        models.clear()
        activity.clear()
        return true
    }

    fun observeReferenceExclusions(policy: FeedModerationCache.Verdicts) {
        referencePolicy = policy
        referenceRevision = policy.referenceRevision
    }

    // Deep reference chains can outgrow the timeline itself. Fall back to the full pass
    // for this observation rather than retaining unbounded IDs or overlooking a change.
    private fun record(values: MutableScatterMap<String, Boolean>, id: String, result: Boolean) {
        if (values.size >= FeedPagingWindow.MAX_RAW_LIMIT && id !in values) {
            incomplete = true
            return
        }
        val previous = values.put(id, result)
        if (previous != null && previous != result) incomplete = true
    }

    fun watches(change: MemoryEventStore.StatsInvalidation): Boolean = when (change) {
        MemoryEventStore.StatsInvalidation.Broadcast -> true
        is MemoryEventStore.StatsInvalidation.Targeted -> incomplete || change.ids.any { it in activity }
    }

    fun target(id: String) = store.getNostrEvent(id).also { record(targets, id, it != null) }

    fun model(id: String) = store.getOrParseEventModel(id).also { record(models, id, it != null) }

    private fun activityPasses(id: String) = activityThresholdsPass(filter,
        replies = { store.replyCount(id) }, reposts = { store.repostCount(id) },
        reactions = { store.reactionCount(id) }, zapSats = { store.zapStats(id).totalSats })

    fun matchesActivity(id: String) = activityPasses(id).also { record(activity, id, it) }

    fun matchesSince(createdAt: Long): Boolean {
        val hours = filter.sinceHours ?: return true
        val window = hours * 3600L
        if (createdAt < sinceCheckedAt - window) return false
        nextExpiry = minOf(nextExpiry, createdAt + window + 1)
        return true
    }
}

internal fun <T> MemoryEventStore.projectFeedOnChange(
    filter: FeedFilter,
    project: (FeedStoreReads) -> T,
): Flow<T> = flow {
    val reads = FeedStoreReads(this@projectFeedOnChange, filter)
    if (filter.hasActivityThresholds()) {
        // Keep dependency inspection in one collector; both the feed and the stats stream
        // can publish while it projects. Reconcile from current state on every feed revision.
        val stats = statsInvalidations.onSubscription { emit(MemoryEventStore.StatsInvalidation.Broadcast) }
        merge(feedSignalFlow.map { null }, stats).collect { change ->
            if ((change == null || reads.watches(change)) && reads.beginIfChanged(System.currentTimeMillis() / 1000L)) {
                emit(project(reads))
            }
        }
    } else {
        feedSignalFlow.collect {
            if (reads.beginIfChanged(System.currentTimeMillis() / 1000L)) emit(project(reads))
        }
    }
}
