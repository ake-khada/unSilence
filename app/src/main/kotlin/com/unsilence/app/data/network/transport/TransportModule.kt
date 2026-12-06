package com.unsilence.app.data.network.transport

import android.content.Context
import com.unsilence.app.data.relay.NetworkMonitor
import com.unsilence.app.data.relay.NetworkState
import com.unsilence.app.data.relay.RelayPreferencesStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import okhttp3.Cache
import java.io.File
import javax.inject.Qualifier
import javax.inject.Singleton

internal enum class Purpose {
    Relay, Media, Image, Avatar, Dimensions, Preview, Nip05, Nip11,
    Primal, Trending, Blossom, Lnurl, Payment, Balance,
}

@Qualifier
@Retention(AnnotationRetention.BINARY)
internal annotation class ForNetwork(val value: Purpose)

@Module
@InstallIn(SingletonComponent::class)
internal object TransportModule {
    @Provides @Singleton
    fun owner(@ApplicationContext context: Context, prefs: RelayPreferencesStore, monitor: NetworkMonitor): NetworkRouteOwner {
        val cache by lazy { Cache(File(context.cacheDir, "og_http"), 8L * 1024 * 1024) }
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val initial = monitor.currentConditions
        val routes = NetworkRouteOwner(
            scope, prefs::readNetworkRoute, prefs::saveNetworkRoute,
            EmbeddedTor(context.filesDir, context.cacheDir), initiallyOnline = initial.state != NetworkState.OFFLINE,
        ) { cache }
        scope.launch {
            var previous = initial
            monitor.conditions.collect { current ->
                if (current.networkGeneration != previous.networkGeneration) {
                    routes.defaultNetworkChanged(current.state != NetworkState.OFFLINE)
                } else if (current.state == NetworkState.ONLINE && previous.state != NetworkState.ONLINE) {
                    routes.networkAvailable()
                }
                previous = current
            }
        }
        return routes
    }

    @Provides @Singleton fun transport(owner: NetworkRouteOwner) = owner.transport

    @Provides @ForNetwork(Purpose.Relay) fun relay(t: AppTransport) = t.sockets { relay }
    @Provides @ForNetwork(Purpose.Media) fun media(t: AppTransport) = t.calls { media }
    @Provides @ForNetwork(Purpose.Image) fun image(t: AppTransport) = t.calls { image }
    @Provides @ForNetwork(Purpose.Avatar) fun avatar(t: AppTransport) = t.calls { avatar }
    @Provides @ForNetwork(Purpose.Dimensions) fun dimensions(t: AppTransport) = t.calls { dimensions }
    @Provides @ForNetwork(Purpose.Preview) fun preview(t: AppTransport) = t.calls { preview }
    @Provides @ForNetwork(Purpose.Nip05) fun nip05(t: AppTransport) = t.calls { nip05 }
    @Provides @ForNetwork(Purpose.Nip11) fun nip11(t: AppTransport) = t.calls { nip11 }
    @Provides @ForNetwork(Purpose.Primal) fun primal(t: AppTransport) = t.sockets { primal }
    @Provides @ForNetwork(Purpose.Trending) fun trending(t: AppTransport) = t.sockets { trending }
    @Provides @ForNetwork(Purpose.Blossom) fun blossom(t: AppTransport) = t.calls { blossom }
    @Provides @ForNetwork(Purpose.Lnurl) fun lnurl(t: AppTransport) = t.calls(funds = true) { lnurl }
    @Provides @ForNetwork(Purpose.Payment) fun payment(t: AppTransport) = t.sockets(funds = true) { base }
    @Provides @ForNetwork(Purpose.Balance) fun balance(t: AppTransport) = t.sockets(funds = true) { balance }
}
