package com.unsilence.app

import com.unsilence.app.data.network.transport.ForNetwork
import com.unsilence.app.data.network.transport.NetworkRouteOwner
import com.unsilence.app.data.network.transport.Purpose
import okhttp3.Call
import android.app.Application
import android.content.ComponentCallbacks2
import android.content.pm.ApplicationInfo
import android.content.res.Configuration
import android.os.Build
import android.os.StrictMode
import androidx.hilt.work.HiltWorkerFactory
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import com.unsilence.app.data.network.transport.RoutePhase
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.ProcessLifecycleOwner
import coil3.ImageLoader
import coil3.SingletonImageLoader
import coil3.memory.MemoryCache
import coil3.network.NetworkFetcher
import com.unsilence.app.data.media.asImageNetworkClient
import com.unsilence.app.data.blossom.FeedAvatarFailures
import com.unsilence.app.data.blossom.AvatarRecovery
import com.unsilence.app.data.blossom.AvatarNetworkClient
import coil3.gif.GifDecoder
import coil3.video.VideoFrameDecoder
import coil3.bitmapFactoryMaxParallelism
import coil3.request.allowHardware
import coil3.request.allowRgb565
import coil3.request.crossfade
import com.unsilence.app.data.memory.MesMetricsLogger
import com.unsilence.app.data.memory.SnapshotScheduler
import com.unsilence.app.data.media.DirectBufferAnimatedImageDecoderFactory
import com.unsilence.app.data.media.FeedImageInterceptor
import com.unsilence.app.data.relay.FeedRelayWarmer
import com.unsilence.app.data.relay.RelayPool
import com.unsilence.app.data.relay.Subscription
import com.unsilence.app.data.repository.PrivateZapRepository
import com.unsilence.app.data.wallet.NwcManager
import com.unsilence.app.ui.feed.SharedPlayerHolder
import dagger.hilt.EntryPoint
import dagger.hilt.InstallIn
import dagger.hilt.android.EntryPointAccessors
import dagger.hilt.android.HiltAndroidApp
import dagger.hilt.components.SingletonComponent
import javax.inject.Inject

@HiltAndroidApp
class UnsilenceApp : Application(), SingletonImageLoader.Factory, androidx.work.Configuration.Provider {

    @EntryPoint
    @InstallIn(SingletonComponent::class)
    interface ImageClientEntryPoint {
        @ForNetwork(Purpose.Image) fun imageClient(): Call.Factory
        fun feedAvatarFailures(): FeedAvatarFailures
        fun avatarRecovery(): AvatarRecovery
    }

    @Inject internal lateinit var routes: NetworkRouteOwner
    @Inject lateinit var workerFactory: HiltWorkerFactory
    @Inject lateinit var snapshotScheduler: SnapshotScheduler
    @Inject lateinit var mesMetricsLogger: MesMetricsLogger
    @Inject lateinit var nwcManager: NwcManager
    @Inject lateinit var privateZapRepository: PrivateZapRepository
    @Inject lateinit var relayPool: RelayPool
    @Inject lateinit var feedRelayWarmer: FeedRelayWarmer
    @Inject lateinit var sharedPlayerHolder: SharedPlayerHolder
    @Inject lateinit var subscription: Subscription

    override fun onCreate() {
        super.onCreate()

        // Closeable-leak diagnostic in debug builds. Field logs show sustained
        // 'A resource failed to call close' bursts from the FinalizerDaemon
        // after every ~30-60s GC, but without stack traces it's impossible to
        // pinpoint which OkHttp Response / FileInputStream / etc. wasn't closed.
        // detectLeakedClosableObjects + penaltyLog gives us a stack trace at
        // the point of leak in Android's StrictMode log channel. Debug-only:
        // production builds keep the original quieter behaviour. Detected via
        // FLAG_DEBUGGABLE on the application — works without a buildConfig step.
        val isDebuggable = (applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE) != 0
        if (isDebuggable) {
            StrictMode.setVmPolicy(
                StrictMode.VmPolicy.Builder()
                    .detectLeakedClosableObjects()
                    .penaltyLog()
                    .build()
            )
        }

        snapshotScheduler.attach()
        mesMetricsLogger.attach()

        // Lifecycle-driven codec teardown — replaces the 15s retention timer.
        // Codec stays alive for the entire foreground session; torn down only on
        // app background or memory pressure.
        ProcessLifecycleOwner.get().lifecycle.addObserver(object : DefaultLifecycleObserver {
            private var foregroundNetwork: Job? = null

            override fun onStop(owner: LifecycleOwner) {
                routes.background()
                foregroundNetwork?.cancel()
                subscription.pauseAll()
                feedRelayWarmer.onBackground()
                relayPool.suspendSocketsForBackground()
                nwcManager.suspendForBackground()
                sharedPlayerHolder.releaseForLifecycle("app backgrounded")
            }
            override fun onStart(owner: LifecycleOwner) {
                routes.foreground()
                foregroundNetwork = owner.lifecycleScope.launch {
                    var running: Long? = null
                    routes.state.map { state -> state.generation.takeIf { state.phase == RoutePhase.Ready } }
                        .distinctUntilChanged().collect { ready ->
                            if (running != null || ready == null) {
                                subscription.pauseAll()
                                feedRelayWarmer.onBackground()
                                relayPool.suspendSocketsForBackground()
                            }
                            running = ready
                            if (ready != null) {
                                relayPool.resumeSocketsForForeground()
                                subscription.resumeAll()
                                feedRelayWarmer.onForeground()
                                privateZapRepository.retryPendingOnForeground()
                            }
                        }
                }
            }
        })
        registerComponentCallbacks(object : ComponentCallbacks2 {
            override fun onTrimMemory(level: Int) {
                when {
                    level >= ComponentCallbacks2.TRIM_MEMORY_COMPLETE ->
                        sharedPlayerHolder.release()
                    level >= ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN ->
                        sharedPlayerHolder.releaseForLifecycle("memory pressure level=$level")
                }
            }
            override fun onConfigurationChanged(newConfig: Configuration) {}
            override fun onLowMemory() {
                sharedPlayerHolder.release()
            }
        })
    }

    override val workManagerConfiguration: androidx.work.Configuration
        get() = androidx.work.Configuration.Builder()
            .setWorkerFactory(workerFactory)
            .build()
    @OptIn(coil3.annotation.ExperimentalCoilApi::class)
    override fun newImageLoader(context: coil3.PlatformContext): ImageLoader {
        val entryPoint = EntryPointAccessors
            .fromApplication(this, ImageClientEntryPoint::class.java)
        val imageClient = entryPoint.imageClient()
        return ImageLoader.Builder(context)
            .memoryCache {
                MemoryCache.Builder()
                    // Keep back-scroll reuse without letting decoded feed images
                    // dominate the normal application heap.
                    .maxSizePercent(context, 0.08)
                    .build()
            }
            .bitmapFactoryMaxParallelism(3)
            .allowHardware(true)
            // Viewers and unconstrained images keep full color precision. Sized
            // feed requests may opt into RGB565 independently.
            .allowRgb565(false)
            .crossfade(120)
            .components {
                add(FeedImageInterceptor())
                add(NetworkFetcher.Factory(networkClient = {
                    AvatarNetworkClient(imageClient.asImageNetworkClient(), entryPoint.feedAvatarFailures(), entryPoint.avatarRecovery()::recover)
                }))
                if (Build.VERSION.SDK_INT >= 28) {
                    add(DirectBufferAnimatedImageDecoderFactory())
                } else {
                    add(GifDecoder.Factory())
                }
                add(VideoFrameDecoder.Factory())
            }
            .build()
    }
}
