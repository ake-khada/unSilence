package com.unsilence.app.data.relay

import com.unsilence.app.data.network.isAllowedUntrustedHttpUrl
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.Dispatchers
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import okhttp3.Call
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.Request
import java.io.IOException
import java.net.URI

private const val DAY_MS = 86_400_000L

internal fun discoveryOrigin(relay: String): HttpUrl? {
    if (!relay.startsWith("wss://") || relay.length > 2048) return null
    val uri = runCatching { URI(relay) }.getOrNull() ?: return null
    if (uri.host == null || uri.rawQuery != null || uri.rawFragment != null || uri.rawUserInfo != null ||
        isOnionRelay(relay) || uri.rawPath != uri.normalize().rawPath
    ) return null
    return ("https" + relay.substring(3)).toHttpUrlOrNull()?.takeIf {
        isAllowedUntrustedHttpUrl(it) && it.encodedPath == uri.rawPath.ifEmpty { "/" }
    }
}

internal fun advertisedOnion(origin: HttpUrl, header: String): String? {
    if (header.length > 2048) return null
    val uri = runCatching { URI(header) }.getOrNull() ?: return null
    val scheme = when (uri.scheme) {
        "http" -> "ws"
        "https" -> "wss"
        else -> return null
    }
    if (!V3_ONION_HOST.matches(uri.host ?: return null) || uri.rawUserInfo != null ||
        uri.rawQuery != null || uri.rawFragment != null || uri.rawPath.ifEmpty { "/" } != origin.encodedPath ||
        uri.rawAuthority.endsWith(':') || (uri.port != -1 && uri.port !in 1..65535)
    ) return null
    return normalizeRelayEndpoint("$scheme://${uri.rawAuthority.lowercase()}${uri.rawPath}")
}

/** Demand-driven, bounded discovery. The caller supplies a client pinned to the original Tor lane. */
internal class RelayOnionDiscovery(
    private val scope: CoroutineScope,
    private val changed: () -> Unit,
    private val now: () -> Long = System::currentTimeMillis,
) {
    @Serializable
    private data class Entry(val endpoint: String?, val expires: Long, val verified: Boolean = false, val retryAt: Long = 0)
    private val entries = LinkedHashMap<String, Entry>()
    private val inFlight = HashMap<String, ((String) -> Unit)?>()

    @Synchronized
    fun restore(data: String?, onlyAds: Boolean = false) {
        if (data == null) return
        val saved = runCatching { Json.decodeFromString<Map<String, Entry>>(data) }.getOrNull() ?: return
        for ((key, value) in saved) {
            if (entries.size >= 256) break
            if (onlyAds && value.endpoint == null) continue
            if (key !in entries && value.expires - now() in 1..7 * DAY_MS &&
                (value.endpoint == null || discoveryOrigin(key)?.let {
                    advertisedOnion(it, "http" + value.endpoint.substringAfter("ws")) == value.endpoint
                } == true)
            ) entries[key] = value
        }
    }

    @Synchronized fun verified(relay: String): String? =
        entries[relay]?.takeIf { it.verified && now() in it.retryAt until it.expires }?.endpoint

    @Synchronized fun confirm(relay: String, alias: String) {
        val cached = entries[relay] ?: return
        if (!cached.verified && cached.endpoint == alias && cached.expires > now()) {
            entries[relay] = cached.copy(verified = true)
            changed()
        }
    }

    private val lookupDispatcher = Dispatchers.IO.limitedParallelism(2)

    @Synchronized fun encode(): String = Json.encodeToString(entries.toMap())

    @Synchronized
    fun endpoint(
        relay: String,
        http: Call.Factory,
        learned: ((String) -> Unit)? = null,
        eligible: () -> Boolean = { true },
        active: () -> Boolean,
    ): String? {
        val existing = entries[relay]
        if (existing != null && existing.expires > now()) return existing.endpoint?.takeIf { now() >= existing.retryAt }
        if (relay in inFlight) {
            if (learned != null) inFlight[relay] = learned
            return null
        }
        if (inFlight.size >= 16) return null
        val origin = discoveryOrigin(relay) ?: return null
        inFlight[relay] = learned
        scope.launch(lookupDispatcher) {
            try {
                if (!active() || !eligible()) return@launch
                val request = Request.Builder().url(origin).head().header("Accept", "text/html").build()
                val entry = try {
                    http.newCall(request).execute().use { response ->
                        if (!response.isSuccessful || response.request.url != origin || response.priorResponse != null) {
                            Entry(null, now() + DAY_MS)
                        } else {
                            val alias = response.headers.values("Onion-Location").singleOrNull()?.let { advertisedOnion(origin, it) }
                            Entry(alias, now() + if (alias == null) 7 * DAY_MS else DAY_MS)
                        }
                    }
                } catch (_: IOException) {
                    Entry(null, now() + 60 * 60_000L)
                }
                val notify = synchronized(this@RelayOnionDiscovery) {
                    // A valid advertisement belongs to the origin even if the user left its feed.
                    if (active() && (entry.endpoint != null || eligible())) {
                        entries.remove(relay)
                        entries[relay] = entry
                        if (entries.size > 256) entries.remove(entries.keys.first())
                        changed()
                    }
                    inFlight[relay]
                }
                if (entry.endpoint != null && active() && eligible()) notify?.invoke(entry.endpoint)
            } finally {
                synchronized(this@RelayOnionDiscovery) { inFlight.remove(relay) }
            }
        }
        return null
    }

    @Synchronized
    fun failed(relay: String, endpoint: String, transient: Boolean = false) {
        val entry = entries[relay] ?: return
        if (entry.endpoint == endpoint) {
            entries[relay] = if (transient) entry.copy(retryAt = now() + 3_600_000L)
                else entry.copy(endpoint = null, verified = false)
            changed()
        }
    }
}
