package com.unsilence.app.data.relay

import android.os.SystemClock
import com.unsilence.app.data.network.transport.NetworkRoute
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flow

internal data class RelayActivity(val readAt: Long? = null, val publishedAt: Long? = null, val readViaOnion: Boolean = false)

internal data class RelayActivitySnapshot(
    val route: NetworkRoute?,
    val entries: Map<String, RelayActivity>,
    val now: Long,
)

/** Recent outcomes for one account and selected route, retained only in this process. */
internal class RelayRouteHistory(
    val route: NetworkRoute?,
    private val clock: () -> Long = SystemClock::elapsedRealtime,
) {
    private val byUrl = LinkedHashMap<String, RelayActivity>()
    // A competing socket may have read the same relay by a different path inside the throttle window.
    @Volatile var readPathVersion = 0L
        private set
    private val changes = MutableStateFlow(0L)

    @Synchronized
    fun record(url: String, publish: Boolean, viaOnion: Boolean = false): Long {
        val now = clock()
        val previous = byUrl[url] ?: RelayActivity()
        val last = if (publish) previous.publishedAt else previous.readAt
        if (last != null && now - last < UPDATE_MS && (publish || previous.readViaOnion == viaOnion)) return readPathVersion
        if (!publish && previous.readViaOnion != viaOnion) readPathVersion++
        byUrl.remove(url)
        byUrl[url] = if (publish) previous.copy(publishedAt = now) else previous.copy(readAt = now, readViaOnion = viaOnion)
        if (byUrl.size > 256) byUrl.remove(byUrl.keys.first())
        changes.value++
        return readPathVersion
    }

    @Synchronized
    fun snapshot(): RelayActivitySnapshot {
        val now = clock()
        val fresh = buildMap {
            for ((url, activity) in byUrl) {
                val read = activity.readAt?.takeIf { now - it < MAX_AGE_MS }
                val write = activity.publishedAt?.takeIf { now - it < MAX_AGE_MS }
                if (read != null || write != null) put(url, activity.copy(readAt = read, publishedAt = write, readViaOnion = read != null && activity.readViaOnion))
            }
        }
        return RelayActivitySnapshot(route, fresh, now)
    }

    // Only the visible Discovery screens collect. Age and expire even when traffic is quiet.
    val snapshots = combine(changes, flow {
        while (true) {
            emit(Unit)
            delay(UPDATE_MS)
        }
    }) { _, _ -> snapshot() }

    companion object {
        const val UPDATE_MS = 60_000L
        const val MAX_AGE_MS = 24 * 60 * UPDATE_MS
    }
}
