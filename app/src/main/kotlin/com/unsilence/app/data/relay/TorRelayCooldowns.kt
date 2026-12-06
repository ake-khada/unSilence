package com.unsilence.app.data.relay

import android.os.SystemClock
import com.unsilence.app.data.network.transport.ArtiSocketFactory
import com.unsilence.app.data.network.transport.TorSocketFailure
import com.unsilence.app.data.network.transport.routeInterruption
import okhttp3.Response

/** Transient evidence about reaching destinations over Tor, shared across network handovers. */
internal class TorRelayCooldowns(private val elapsedMs: () -> Long = SystemClock::elapsedRealtime) {
    private companion object { const val MAX_RELAYS = 256 }

    private data class Failures(val strikes: Int, val streak: Int, val reason: SkipReason?, val time: Long)
    private val failures = LinkedHashMap<String, Failures>()

    fun record(url: String, error: Throwable, response: Response?) {
        val reason = when (val cause = error.routeInterruption()) {
            is TorSocketFailure -> when (response?.code) {
                in 400..499 -> SkipReason.HTTP_UPGRADE_4XX
                in 500..599 -> SkipReason.HTTP_UPGRADE_5XX
                else -> null // A broken stream alone cannot identify a bad destination.
            }
            is ArtiSocketFactory.RouteException -> when (cause.reason) {
                ArtiSocketFactory.RouteException.RESOLUTION -> SkipReason.DNS_RESOLUTION // The exit could not resolve the destination.
                ArtiSocketFactory.RouteException.TIMEOUT, ArtiSocketFactory.RouteException.REFUSED,
                ArtiSocketFactory.RouteException.CIRCUIT -> null
                else -> return // Runtime unavailable or local failure.
            }
            else -> return
        }
        addFailure(url, reason)
    }

    fun recordHandshakeTimeout(url: String) = addFailure(url, null)

    @Synchronized private fun addFailure(url: String, reason: SkipReason?) {
        // Keep recently failed relays. Reading eligibility never extends a cooldown.
        val now = elapsedMs()
        val old = failures.remove(url)?.takeIf { now - it.time < STRIKE_TTL_MS }
        val previousStrikes = old?.strikes ?: 0
        val strikes = if (reason == null) previousStrikes else incrementSaturated(previousStrikes)
        failures[url] = Failures(strikes, incrementSaturated(old?.streak ?: 0), reason ?: old?.reason, now)
        if (failures.size > MAX_RELAYS) failures.remove(failures.keys.first())
    }

    @Synchronized fun clear(url: String) { failures.remove(url) }

    @Synchronized fun shouldSkip(url: String, integral: Boolean): Boolean {
        val entry = failures[url] ?: return false
        if (entry.strikes < MAX_CAPABILITY_STRIKES && entry.streak < INTEGRAL_ESCALATION_THRESHOLD) return false
        val cooldown = RelayCapabilitiesStore.computeRetryCooldownMs(integral, entry.reason?.name, entry.strikes, entry.streak)
        return elapsedMs() - entry.time < cooldown
    }
}
