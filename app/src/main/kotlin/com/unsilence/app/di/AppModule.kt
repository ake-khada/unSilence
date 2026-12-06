package com.unsilence.app.di

import com.unsilence.app.data.network.transport.ForNetwork
import com.unsilence.app.data.network.transport.Purpose
import okhttp3.Call
import android.content.ContentResolver
import android.content.Context
import androidx.core.util.AtomicFile
import androidx.media3.database.StandaloneDatabaseProvider
import androidx.media3.datasource.cache.CacheDataSource
import androidx.media3.datasource.cache.LeastRecentlyUsedCacheEvictor
import androidx.media3.datasource.cache.SimpleCache
import androidx.media3.datasource.okhttp.OkHttpDataSource
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import java.io.File
import javax.inject.Singleton

private const val VIDEO_CACHE_DIRECTORY = "video-cache"
private const val VIDEO_CACHE_MAX_BYTES = 200L * 1024L * 1024L

@Module
@InstallIn(SingletonComponent::class)
@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
object AppModule {

    @Provides
    @Singleton
    fun provideVideoCache(@ApplicationContext context: Context): SimpleCache =
        SimpleCache(
            File(context.cacheDir, VIDEO_CACHE_DIRECTORY),
            LeastRecentlyUsedCacheEvictor(VIDEO_CACHE_MAX_BYTES),
            StandaloneDatabaseProvider(context),
        )

    @Provides
    @Singleton
    fun provideMediaDataSourceFactory(
        videoCache: SimpleCache,
        @ForNetwork(Purpose.Media) mediaClient: Call.Factory,
    ): CacheDataSource.Factory = CacheDataSource.Factory()
        .setCache(videoCache)
        .setUpstreamDataSourceFactory(OkHttpDataSource.Factory(mediaClient))
        .setFlags(CacheDataSource.FLAG_IGNORE_CACHE_ON_ERROR)

    @Provides
    @Singleton
    fun provideContentResolver(@ApplicationContext context: Context): ContentResolver =
        context.contentResolver

    @Provides
    @Singleton
    fun provideSnapshotFile(@ApplicationContext context: Context): AtomicFile {
        val dir = File(context.filesDir, "snapshots")
        dir.mkdirs()
        return AtomicFile(File(dir, "memory_events.snapshot"))
    }
}
