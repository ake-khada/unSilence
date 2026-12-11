package com.unsilence.app.ui.relays

import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.remember
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.unsilence.app.data.network.transport.NetworkRoute
import com.unsilence.app.data.network.transport.isOnion
import com.unsilence.app.data.relay.Reachability
import com.unsilence.app.data.relay.RelayActivitySnapshot
import com.unsilence.app.data.relay.RelayRouteHistory
import java.net.URI

internal fun isOnionRelay(url: String): Boolean = runCatching { URI(url).host?.isOnion() == true }.getOrDefault(false)

internal val NetworkRoute?.readLabel: String
    get() = if (this == NetworkRoute.Tor) "Read through Tor" else "Read directly"

internal fun RelayActivitySnapshot.status(url: String, reachability: Reachability? = null): String {
    val result = entries[url]
    return when {
        route == null -> "Checking connection…"
        route == NetworkRoute.Direct && isOnionRelay(url) -> "Requires Tor"
        result?.readAt != null -> route.readLabel
        result?.publishedAt != null -> if (route == NetworkRoute.Tor) "Published through Tor" else "Published directly"
        route == NetworkRoute.Tor -> "Untested through Tor"
        reachability == Reachability.DEAD || reachability == Reachability.DNS_BLOCKED -> "Previous Direct connection failed"
        reachability == Reachability.TIMEOUT_PRONE -> "Previous Direct requests had problems"
        else -> "Untested on Direct"
    }
}

@Composable
internal fun RelayRouteHistory.collectActivity(): RelayActivitySnapshot = key(this) {
    val initial = remember { snapshot() }
    val activity by snapshots.collectAsStateWithLifecycle(initialValue = initial)
    activity
}

internal fun activityAge(now: Long, observed: Long): String {
    val minutes = (now - observed) / 60_000
    return when {
        minutes < 1 -> "just now"
        minutes < 60 -> "${minutes}m ago"
        else -> "${minutes / 60}h ago"
    }
}
