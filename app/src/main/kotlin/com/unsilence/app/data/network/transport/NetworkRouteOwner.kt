package com.unsilence.app.data.network.transport

import android.util.Log
import com.unsilence.app.data.relay.RelayConnection
import com.unsilence.app.data.relay.RelayRouteHistory
import com.unsilence.app.data.relay.TorRelayCooldowns
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import okhttp3.Cache
import okhttp3.Call
import okhttp3.Dns
import java.io.File
import java.io.IOException
import java.net.Socket

internal enum class NetworkRoute { Direct, Tor }
internal enum class RoutePhase { Restoring, Switching, Idle, Connecting, Reconnecting, Ready, Blocked }
internal data class RouteState(
    val route: NetworkRoute?,
    val phase: RoutePhase,
    val generation: Long = 1,
    val canRetry: Boolean = false,
)

internal interface TorRuntime {
    fun create(id: Long): Int
    fun bootstrap(id: Long): Int
    fun scopes(id: Long, content: Long, wallet: Long): Int
    fun stop(id: Long): Int
}

internal class EmbeddedTor(private val files: File, private val cache: File) : TorRuntime {
    override fun create(id: Long) = ArtiNative.create(id, File(files, "tor").path, File(cache, "tor").path)
    override fun bootstrap(id: Long) = ArtiNative.bootstrap(id)
    override fun scopes(id: Long, content: Long, wallet: Long) = ArtiNative.selectScopes(id, content, wallet)
    override fun stop(id: Long) = ArtiNative.stop(id)
}

/** The state lock closes admission at the selection tap. Disk access, socket
 * shutdown and native lifecycle transitions are serialized on the IO scope.
 * Bootstrap can block on the network and runs separately so stop can interrupt it. */
internal class NetworkRouteOwner(
    private val io: CoroutineScope,
    private val read: suspend () -> NetworkRoute,
    private val save: suspend (NetworkRoute) -> Unit,
    private val runtime: TorRuntime,
    private val resolver: Dns = Dns.SYSTEM,
    initiallyOnline: Boolean = true,
    private val cache: () -> Cache,
) {
    private val commands = Channel<suspend () -> Unit>(Channel.UNLIMITED)
    private val status = MutableStateFlow(RouteState(null, RoutePhase.Restoring))
    val state = status.asStateFlow()
    @Volatile var torRelayCooldowns: TorRelayCooldowns? = null
        private set
    private val history = MutableStateFlow(RelayRouteHistory(null))
    val relayHistory = history.asStateFlow()
    private val restored = CompletableDeferred<Unit>()
    suspend fun awaitPolicy() = restored.await()

    // Only the serialized lifecycle commands access the native runtime ID.
    private var liveRuntime: Long? = null
    @Volatile private var hasNetwork = initiallyOnline
    private var inForeground = false
    private var owner: String? = null
    private var session = Session(1, null)
    val transport = AppTransport(wallet = { clients(true) }) { clients(false) }

    private class Traffic(val epoch: Long, val lane: RouteLane) {
        var clients: TransportClients? = null
        var torTimeouts = false
    }

    private inner class Session(val id: Long, var route: NetworkRoute?, val recovering: Boolean = false) {
        var content = traffic(0, false)
        var wallet = traffic(0, true)
        var demanded = false
        var bootstrapping = false
        var wakeups = 0L
        var booted = false
        var stored = false
        var pendingDrains = 0

        fun traffic(epoch: Long, funds: Boolean, rotatingWallet: Boolean = false) =
            Traffic(epoch, RouteLane(id, epoch, funds, { demand(this) }, resolver, rotatingWallet = rotatingWallet))
        fun invalidate() {
            content.lane.invalidate()
            wallet.lane.invalidate()
        }
    }

    init {
        post {
            val first = synchronized(this) { session.takeIf { it.id == 1L } } ?: return@post
            try {
                val selection = read()
                synchronized(this) {
                    if (session !== first) return@post
                    if (selection == NetworkRoute.Tor) torRelayCooldowns = TorRelayCooldowns()
                    history.value = RelayRouteHistory(selection)
                    first.route = selection
                    first.stored = true
                    restored.complete(Unit)
                }
                activate(first)
            } catch (_: IOException) { block(first) }
        }
        io.launch {
            for (command in commands) {
                try {
                    command()
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (error: Exception) {
                    // An unexpected storage or platform failure must leave the chooser usable.
                    Log.w("NetworkRoute", "Route command failed (" + error.javaClass.simpleName + ")")
                    synchronized(this@NetworkRouteOwner) { block(session) }
                }
            }
        }
    }

    private fun post(command: suspend () -> Unit) { commands.trySend(command).getOrThrow() }

    @Synchronized private fun clients(funds: Boolean): TransportClients {
        val traffic = if (funds) session.wallet else session.content
        val tor = session.route == NetworkRoute.Tor
        val existing = traffic.clients
        if (existing != null && tor == traffic.torTimeouts) return existing
        traffic.torTimeouts = tor
        return traffic.lane.clients(tor, cache).also { traffic.clients = it }
    }

    @Synchronized fun readyTorContent(): TransportClients? =
        if (session.content.lane.activeRoute == NetworkRoute.Tor) clients(false) else null

    @Synchronized fun privateRelayLane(account: String, route: NetworkRoute = NetworkRoute.Direct): RouteLane? =
        session.content.lane.takeIf { owner == account && it.activeRoute == route }

    @Synchronized fun inboxConnection(account: String, url: String, active: () -> Boolean): RelayConnection? {
        val lane = session.content.lane
        val route = lane.activeRoute ?: return null
        if (owner != account) return null
        return lane.privateConnection(clients(false).inbox, url) { lane.activeRoute == route && active() }
    }

    @Synchronized fun privateMedia(
        account: String, route: NetworkRoute, item: RoomMedia, active: () -> Boolean,
    ): Call.Factory? {
        val lane = privateRelayLane(account, route) ?: return null
        return clients(false).roomMediaCalls(item) { lane.activeRoute == route && active() }
    }

    /** Give the writer a short chance to flush CLOSE. Lane retirement still closes immediately. */
    fun finishPrivateClose(socket: Socket) {
        io.launch { delay(250) }.invokeOnCompletion { runCatching { socket.close() } }
    }

    @Synchronized fun torContentFor(lane: RouteLane?): TransportClients? =
        if (lane === session.content.lane && lane.activeRoute == NetworkRoute.Tor) clients(false) else null

    @Synchronized fun historyFor(lane: RouteLane?): RelayRouteHistory? {
        if (lane !== session.content.lane || lane.activeRoute == null) return null
        return history.value
    }

    @Synchronized fun foreground() {
        inForeground = true
        demand(session)
    }

    @Synchronized fun background() { inForeground = false }

    @Synchronized private fun demand(target: Session) {
        if (session !== target || target.demanded || target.route == NetworkRoute.Direct) return
        target.demanded = true
        post { activate(target) }
    }

    @Synchronized fun select(route: NetworkRoute) {
        val old = session
        if (old.route == route && status.value.phase != RoutePhase.Blocked) {
            if (route == NetworkRoute.Tor && awaitingChannel()) networkAvailable()
            else demand(old)
            return
        }
        replace(route, persist = true, demanded = true)
    }

    /** Retire an old path synchronously. A handover reuses the saved policy and guard state. */
    private fun replace(route: NetworkRoute, persist: Boolean, demanded: Boolean, recovering: Boolean = false) {
        val old = session
        old.invalidate()
        if (route != old.route) {
            torRelayCooldowns = if (route == NetworkRoute.Tor) TorRelayCooldowns() else null
            history.value = RelayRouteHistory(route)
        }
        val next = Session(old.id + 1, route, recovering)
        next.demanded = demanded
        session = next
        val phase = if (recovering) RoutePhase.Reconnecting else RoutePhase.Switching
        status.value = RouteState(route, phase, next.id)
        post {
            old.content.lane.drain()
            old.wallet.lane.drain()
            val saved = current(next) && try {
                if (persist) save(route)
                true
            } catch (_: IOException) {
                false
            }
            val stopped = stopRuntime()
            val prepared = current(next) && saved && stopped
            if (prepared) {
                next.stored = true
                restored.complete(Unit)
                // Tor can bootstrap while Android finishes a previous DNS lookup.
                // Its admission callback is serialized behind this drain.
                if (route == NetworkRoute.Tor) activate(next)
            }
            old.content.lane.awaitLookups()
            old.wallet.lane.awaitLookups()
            if (!current(next)) return@post
            if (!prepared) block(next)
            else if (route == NetworkRoute.Direct) activate(next)
        }
    }

    /** Runs only on the command consumer, except bootstrap's blocking call. */
    private fun activate(target: Session) {
        if (!current(target) || !target.stored || status.value.phase == RoutePhase.Blocked) return
        if (target.route == NetworkRoute.Direct) {
            admit(target)
            return
        }
        if (!synchronized(this) { target.demanded }) {
            publish(target, RoutePhase.Idle)
            return
        }
        if (target.booted || target.bootstrapping) return
        publish(target, if (target.recovering) RoutePhase.Reconnecting else RoutePhase.Connecting)
        if (!hasNetwork) return
        if (liveRuntime != target.id) {
            if (!native { runtime.create(target.id) }) {
                block(target)
                return
            }
            liveRuntime = target.id
        }
        target.bootstrapping = true
        val wakeup = synchronized(this) { target.wakeups }
        io.launch {
            val result = try {
                runtime.bootstrap(target.id)
            } catch (_: LinkageError) {
                INTERNAL_ERROR
            } catch (_: Exception) {
                INTERNAL_ERROR
            }
            post {
                target.bootstrapping = false
                if (!current(target) || status.value.phase == RoutePhase.Blocked) return@post
                when (result) {
                    0 -> {
                        target.booted = true
                        admit(target)
                    }
                    INTERNAL_ERROR -> block(target)
                    // Stay on Tor. Coalesce connectivity changes while Arti was busy.
                    else -> {
                        if (synchronized(this) { target.wakeups != wakeup }) activate(target)
                        else publish(target, if (target.recovering) RoutePhase.Reconnecting else RoutePhase.Connecting, canRetry = true)
                    }
                }
            }
        }
    }

    /** Called once per real Android default-network change, including loss. */
    @Synchronized fun defaultNetworkChanged(available: Boolean) {
        val hadNetwork = hasNetwork
        hasNetwork = available
        if (session.route != NetworkRoute.Tor) return
        val wasReady = status.value.phase == RoutePhase.Ready
        if (hadNetwork && (wasReady || awaitingChannel())) {
            replace(NetworkRoute.Tor, persist = false, demanded = inForeground, recovering = wasReady || session.recovering)
        } else if (available) {
            networkAvailable()
        }
    }

    private fun awaitingChannel() = status.value.phase == RoutePhase.Connecting || status.value.phase == RoutePhase.Reconnecting

    @Synchronized fun networkAvailable() {
        if (!hasNetwork || !awaitingChannel()) return
        val target = session
        target.wakeups++
        post { activate(target) }
    }

    @Synchronized fun selectAccount(pubkey: String?) {
        if (owner == pubkey) return
        owner = pubkey
        rotate(account = true)
        history.value = RelayRouteHistory(session.route)
        if (session.route == NetworkRoute.Tor) torRelayCooldowns = TorRelayCooldowns()
    }

    @Synchronized fun walletChanged() = rotate(account = false)

    private fun rotate(account: Boolean) {
        val target = session
        if (status.value.phase == RoutePhase.Blocked) return
        target.pendingDrains++
        val priorContent = target.content.takeIf { account }
        val priorWallet = target.wallet
        priorContent?.let {
            it.lane.invalidate()
            target.content = target.traffic(it.epoch + 1, false)
        }
        priorWallet.lane.invalidate()
        target.wallet = target.traffic(priorWallet.epoch + 1, true, rotatingWallet = status.value.phase == RoutePhase.Ready)
        post {
            priorContent?.lane?.drain()
            priorWallet.lane.drain()
            priorContent?.lane?.awaitLookups()
            priorWallet.lane.awaitLookups()
            synchronized(this) { target.pendingDrains-- }
            if (current(target) && target.stored && status.value.phase != RoutePhase.Blocked) admit(target)
        }
    }

    private fun admit(target: Session) {
        val (content, wallet) = synchronized(this) {
            if (target.pendingDrains != 0 || !current(target) || status.value.phase == RoutePhase.Blocked) return
            target.content to target.wallet
        }
        val route = target.route ?: return
        if (route == NetworkRoute.Tor) {
            if (!target.booted) return
            if (!native { runtime.scopes(target.id, content.epoch, wallet.epoch) }) {
                block(target)
                return
            }
        }
        synchronized(this) {
            if (session !== target || target.content !== content || target.wallet !== wallet) return
            content.lane.open(route)
            wallet.lane.open(route)
            publish(target, RoutePhase.Ready)
        }
    }

    @Synchronized private fun block(target: Session) {
        if (!current(target) || status.value.phase == RoutePhase.Blocked) return
        target.invalidate()
        restored.complete(Unit)
        publish(target, RoutePhase.Blocked, canRetry = target.route != null)
        post {
            target.content.lane.drain()
            target.wallet.lane.drain()
            if (liveRuntime == target.id) stopRuntime()
        }
    }

    private fun stopRuntime(): Boolean {
        val id = liveRuntime ?: return true
        if (!native { runtime.stop(id) }) return false
        liveRuntime = null
        return true
    }

    @Synchronized private fun current(target: Session) = session === target
    @Synchronized private fun publish(target: Session, phase: RoutePhase, canRetry: Boolean = false) {
        if (session === target) status.value = RouteState(target.route, phase, target.id, canRetry)
    }

    private companion object {
        // Matches INTERNAL in the JNI status codes.
        const val INTERNAL_ERROR = 6
    }

    private inline fun native(action: () -> Int) = try { action() == 0 } catch (_: LinkageError) { false }
}
