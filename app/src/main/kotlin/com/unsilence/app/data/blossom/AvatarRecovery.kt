package com.unsilence.app.data.blossom

import com.unsilence.app.data.network.transport.RouteUnavailableException
import com.unsilence.app.data.network.transport.ForNetwork
import com.unsilence.app.data.network.transport.Purpose
import okhttp3.Call
import com.unsilence.app.data.init.InitSession
import com.unsilence.app.data.init.InitGate
import com.unsilence.app.data.memory.MemoryEventStore
import dagger.Lazy
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withTimeoutOrNull
import javax.inject.Inject
import javax.inject.Singleton

/** Bounded failure metadata and in-flight work only. Verified bytes belong to Coil's existing cache. */
@Singleton
class AvatarRecovery @Inject constructor(
    private val mes: Lazy<MemoryEventStore>,
    private val gate: InitGate,
    @ForNetwork(Purpose.Avatar) avatarCalls: Call.Factory,
) {
    internal val transport = AvatarTransport(avatarCalls)
    private val lock = Any()
    private val failed = AvatarFailureBackoff()
    private val active = mutableSetOf<Job>()
    private val pending = mutableMapOf<String, CompletableDeferred<VerifiedAvatar?>>()
    private val permits = Semaphore(2)

    fun clear() = synchronized(lock) {
        failed.clear()
        active.toList().forEach { it.cancel() }
        active.clear()
        pending.values.forEach { it.cancel() }
        pending.clear()
    }

    internal suspend fun recover(author: String, original: String, blob: AvatarBlob): VerifiedAvatar? {
        val session = gate.currentSession
        repeat(2) {
            try {
                return recoverOnce(session, author, original, blob)
            } catch (cancelled: CancellationException) {
                currentCoroutineContext().ensureActive()
                if (!gate.isCurrent(session)) throw cancelled
                // Another card owned the cancelled attempt. A still-visible caller can retry once.
            }
        }
        return null
    }

    private suspend fun recoverOnce(session: InitSession, author: String, original: String, blob: AvatarBlob): VerifiedAvatar? = coroutineScope {
        val store = mes.get()
        val candidates = AvatarFallbackPolicy.candidates(blob, original, store.getProfile(author), store.blossomServersFor(author))
        if (candidates.isEmpty()) return@coroutineScope null
        val key = "$session|$author|$original\n${candidates.joinToString("\n")}"
        val deferred: CompletableDeferred<VerifiedAvatar?>
        val leader: Boolean
        synchronized(lock) {
            if (failed.contains(key)) return@coroutineScope null
            val existing = pending[key]
            if (existing == null && pending.size >= 16) return@coroutineScope null
            leader = existing == null
            deferred = existing ?: CompletableDeferred<VerifiedAvatar?>().also { pending[key] = it }
        }
        if (!leader) return@coroutineScope deferred.await()
        val job = currentCoroutineContext()[Job]!!
        synchronized(lock) { active.add(job) }
        try {
            val result = withAvatarAttemptBudget(permits) attempt@ {
                for (url in candidates) {
                    if (!gate.isCurrent(session)) return@attempt null
                    val attemptKey = "attempt:$session:${blob.hash}:$url"
                    if (failed.contains(attemptKey)) continue
                    val image = transport.fetch(url, blob.hash,
                        hostBlocked = { failed.contains("host:$session:$it") },
                        onTransportFailure = { if (gate.isCurrent(session)) failed.record("host:$session:$it") })
                    if (image == null && gate.isCurrent(session)) failed.record(attemptKey)
                    if (image != null && gate.isCurrent(session)) return@attempt image
                }
                null
            }
            if (result == null && gate.isCurrent(session)) failed.record(key)
            deferred.complete(result)
            result
        } catch (cancelled: CancellationException) {
            synchronized(lock) {
                if (pending[key] === deferred) pending.remove(key)
                deferred.cancel(cancelled)
            }
            throw cancelled
        } catch (_: RouteUnavailableException) {
            deferred.complete(null)
            null
        } catch (error: Exception) {
            deferred.completeExceptionally(error)
            throw error
        } finally {
            synchronized(lock) {
                active.remove(job)
                if (pending[key] === deferred) pending.remove(key)
            }
        }
    }
}

/** Budget the actual recovery separately from waiting for one of the bounded slots. */
internal suspend fun <T> withAvatarAttemptBudget(permits: Semaphore, block: suspend () -> T): T? =
    permits.withPermit { withTimeoutOrNull(15_000) { block() } }
