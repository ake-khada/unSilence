package com.unsilence.app.ui.feed

import com.unsilence.app.ui.theme.OnMedia
import com.unsilence.app.ui.theme.MediaScrim
import com.unsilence.app.ui.theme.AppTextStyles
import androidx.activity.compose.BackHandler
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.gestures.waitForUpOrCancellation
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.pager.PagerDefaults
import androidx.compose.foundation.pager.PagerSnapDistance
import androidx.compose.foundation.pager.VerticalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.VolumeOff
import androidx.compose.material.icons.automirrored.filled.VolumeUp
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.ui.AspectRatioFrameLayout
import androidx.media3.ui.PlayerView
import com.unsilence.app.data.memory.WotLookup
import com.unsilence.app.data.memory.toEventModel
import com.unsilence.app.data.model.EventModel
import com.unsilence.app.ui.shared.EngagementSnapshot
import com.unsilence.app.ui.shared.NavigationPlaybackGate
import com.unsilence.app.ui.shared.ResumedEffect
import com.unsilence.app.ui.shared.SensitiveContentHiddenCard
import com.unsilence.app.ui.shared.SensitiveContentRevealCard
import com.unsilence.app.ui.shared.SensitiveContentVisibility
import com.unsilence.app.ui.shared.sensitiveContentVisibility
import com.unsilence.app.ui.shared.WotInlineLabel
import com.unsilence.app.ui.common.rememberPowerSaveMode
import com.unsilence.app.ui.theme.Spacing
import com.unsilence.app.ui.theme.DarkPalette
import com.unsilence.app.ui.thread.ThreadViewModel
import kotlinx.coroutines.delay

private const val IMMERSIVE_OWNER_ID = "feed-immersive"
private const val LOAD_MORE_DISTANCE = 3
private const val PROGRESS_POLL_MS = 250L
private const val SOUNDWAVE_FIRST_BASE_DP = 8f
private const val SOUNDWAVE_CENTER_BASE_DP = 14f
private const val SOUNDWAVE_LAST_BASE_DP = 6f
private const val SOUNDWAVE_FIRST_DURATION_MS = 900
private const val SOUNDWAVE_CENTER_DURATION_MS = 1_100
private const val SOUNDWAVE_LAST_DURATION_MS = 1_300
private val VIDEO_CORNER_RADIUS = 6.dp

@OptIn(ExperimentalFoundationApi::class)
@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
@Composable
internal fun ImmersiveVideoFeed(
    items: List<ImmersiveVideoItem>,
    holder: SharedPlayerHolder,
    host: EventCardHost,
    engagement: EngagementSnapshot,
    threadViewModel: ThreadViewModel,
    isLoadingMore: Boolean,
    onLoadMore: () -> Unit,
    onPageSettled: (com.unsilence.app.data.memory.FeedRow) -> Unit,
    onExit: () -> Unit,
) {
    val thumbnailCache = requireNotNull(host.services.thumbnailCache) {
        "Immersive video requires a thumbnail cache"
    }
    val eventModelProvider: (String) -> EventModel? = { id ->
        host.services.lookupModel(id)
    }
    val sensitiveMode = host.surface.sensitiveMode
    var sessionItems by remember {
        mutableStateOf(mergeImmersiveItems(emptyList(), items))
    }
    LaunchedEffect(items) {
        sessionItems = mergeImmersiveItems(sessionItems, items)
    }

    if (sessionItems.isEmpty()) {
        BackHandler(onBack = onExit)
        Box(modifier = Modifier.fillMaxSize().background(MediaScrim).consumeUnclaimedTaps()) {
            Text(
                text = "No playable videos match",
                color = DarkPalette.textSecondary,
                style = AppTextStyles.body,
                modifier = Modifier.align(Alignment.Center),
            )
            Row(
                modifier = Modifier
                    .align(Alignment.TopEnd)
                    .statusBarsPadding()
                    .padding(end = Spacing.medium)
                    .offset(y = (-6).dp),
                horizontalArrangement = Arrangement.End,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                ImmersiveIconButton(onClick = onExit, contentDescription = "Exit videos") {
                    Icon(Icons.Filled.Close, contentDescription = null, tint = OnMedia)
                }
            }
        }
        return
    }

    val player = holder.player
    val autoplayBlocked by holder.autoplayBlocked.collectAsStateWithLifecycle()
    var explicitVideoId by remember { mutableStateOf<String?>(null) }
    val pagerState = rememberPagerState(pageCount = { sessionItems.size })
    val flingBehavior = PagerDefaults.flingBehavior(
        state = pagerState,
        pagerSnapDistance = PagerSnapDistance.atMost(1),
    )
    var muted by remember { mutableStateOf(false) }
    var paused by remember { mutableStateOf(false) }
    var renderedVideoUrl by remember { mutableStateOf<String?>(null) }
    var startupReadyEventId by remember { mutableStateOf<String?>(null) }
    var sheetEventId by remember { mutableStateOf<String?>(null) }
    var anchoredContentId by remember { mutableStateOf(sessionItems.first().contentId) }
    var revealedSensitiveIds by remember(sensitiveMode) { mutableStateOf(emptySet<String>()) }
    val isPowerSaveMode = rememberPowerSaveMode()

    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val navigationGate = remember(holder, lifecycle) {
        NavigationPlaybackGate(lifecycle) { resumed ->
            if (!resumed && holder.isOwner(IMMERSIVE_OWNER_ID)) {
                holder.releaseOwnership(IMMERSIVE_OWNER_ID)
                holder.clearImmersivePreloads()
                player.volume = 0f
                player.repeatMode = Player.REPEAT_MODE_ALL
            }
        }
    }
    DisposableEffect(navigationGate) {
        navigationGate.attach()
        onDispose { navigationGate.dispose() }
    }

    BackHandler(enabled = sheetEventId == null && navigationGate.canPlay, onBack = onExit)

    DisposableEffect(player) {
        val listener = object : Player.Listener {
            override fun onRenderedFirstFrame() {
                renderedVideoUrl = player.currentMediaItem?.localConfiguration?.uri?.toString()
            }

            override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
                if (shouldClearRenderedFrame(reason)) renderedVideoUrl = null
            }
        }
        player.addListener(listener)
        onDispose { player.removeListener(listener) }
    }

    val settledItem = sessionItems.getOrNull(pagerState.settledPage)
    val blockedByMetered = !allowVideoPlayback(
        autoplayBlocked, settledItem?.contentId == explicitVideoId && explicitVideoId != null,
    )
    val settledItemBlocked = settledItem?.let { item ->
        sensitiveContentVisibility(
            mode = sensitiveMode,
            sensitive = item.row.hasContentWarning,
            revealed = item.contentId in revealedSensitiveIds,
        ) != SensitiveContentVisibility.VISIBLE
    } == true
    LaunchedEffect(navigationGate.canPlay, muted, player) {
        if (navigationGate.canPlay && holder.isOwner(IMMERSIVE_OWNER_ID)) {
            player.volume = if (muted) 0f else 1f
        }
    }

    LaunchedEffect(
        navigationGate.canPlay,
        settledItem?.contentId,
        settledItem?.video?.videoUrl,
        settledItemBlocked,
        autoplayBlocked,
        explicitVideoId,
    ) {
        if (!navigationGate.canPlay) return@LaunchedEffect
        val item = settledItem ?: return@LaunchedEffect
        if (anchoredContentId != item.contentId) {
            paused = false
            explicitVideoId = null
        }
        anchoredContentId = item.contentId
        onPageSettled(item.row)
        host.surface.onWotSubjectsVisible(setOf(item.authorPubkey))
        if (settledItemBlocked) {
            holder.releaseOwnership(IMMERSIVE_OWNER_ID)
            paused = true
            startupReadyEventId = null
            return@LaunchedEffect
        }
        if (!allowVideoPlayback(autoplayBlocked, explicitVideoId == item.contentId)) {
            holder.releaseOwnership(IMMERSIVE_OWNER_ID)
            startupReadyEventId = null
            return@LaunchedEffect
        }
        holder.claim(IMMERSIVE_OWNER_ID, explicitlyRequested = explicitVideoId == item.contentId)
        player.repeatMode = Player.REPEAT_MODE_ONE
        player.volume = if (muted) 0f else 1f
        val currentUrl = player.currentMediaItem?.localConfiguration?.uri?.toString()
        val currentEventId = player.currentMediaItem?.mediaId
        if (
            currentUrl != item.video.videoUrl ||
            currentEventId != item.contentId ||
            player.mediaItemCount == 0
        ) {
            renderedVideoUrl = null
            startupReadyEventId = null
            player.playWhenReady = false
            holder.clearPolicyStop()
            player.stop()
            player.clearMediaItems()
            holder.setImmersiveMediaItem(item.contentId, item.video)
        } else if (holder.recoverPolicyStop()) {
            startupReadyEventId = null
        }
        if (startupReadyEventId != item.contentId) {
            // Returning after an interrupted buffer wait still owes that wait,
            // even when the retained player is already bound to the same URL.
            val stillCurrent = awaitStartupBuffer(
                player = player,
                expectedEventId = item.contentId,
                targetBufferMs = resilientStartupBufferMs(item.video),
            )
            if (!stillCurrent) return@LaunchedEffect
        }
        // Awaiting the startup buffer may span a navigation/lifecycle change.
        if (!navigationGate.canPlay || !holder.isOwner(IMMERSIVE_OWNER_ID)) return@LaunchedEffect
        startupReadyEventId = item.contentId
        player.playWhenReady = !paused
    }

    // Preserve the viewed event when live inserts prepend rows to the filtered feed.
    LaunchedEffect(sessionItems.map { it.contentId }) {
        if (pagerState.isScrollInProgress) return@LaunchedEffect
        val anchoredIndex = sessionItems.indexOfFirst { it.contentId == anchoredContentId }
        if (anchoredIndex >= 0 && anchoredIndex != pagerState.currentPage) {
            pagerState.scrollToPage(anchoredIndex)
        }
    }

    val preloadIndex = immersivePreloadIndex(
        currentIndex = pagerState.settledPage,
        itemCount = sessionItems.size,
        isPowerSaveMode = isPowerSaveMode,
    )
    val preloadItem = preloadIndex?.let(sessionItems::getOrNull)
    ResumedEffect(
        navigationGate.canPlay,
        settledItem?.contentId,
        startupReadyEventId,
        preloadIndex,
        preloadItem?.contentId,
        isPowerSaveMode,
        autoplayBlocked,
    ) {
        val current = settledItem ?: return@ResumedEffect
        if (startupReadyEventId != current.contentId) return@ResumedEffect
        if (
            !isPowerSaveMode && holder.canAutoplay &&
            preloadItem != null &&
            shouldDeferImmersivePreload(current.video)
        ) {
            // A high-bitrate current item gets the connection exclusively until
            // it is complete. Starting the next request sooner can starve the
            // playing stream on constrained single-origin video hosts.
            while (player.currentMediaItem?.mediaId == current.contentId && player.playerError == null) {
                val durationMs = player.duration
                if (durationMs > 0L && player.bufferedPosition >= durationMs - PROGRESS_POLL_MS) break
                delay(PROGRESS_POLL_MS)
            }
            if (player.currentMediaItem?.mediaId != current.contentId) return@ResumedEffect
        }
        if (!navigationGate.canPlay || !holder.isOwner(IMMERSIVE_OWNER_ID)) return@ResumedEffect
        holder.updateImmersivePreload(
            currentIndex = pagerState.settledPage,
            currentEventId = current.contentId,
            currentVideo = current.video,
            nextIndex = preloadIndex,
            nextEventId = preloadItem?.contentId,
            nextVideo = preloadItem?.video,
            enabled = !isPowerSaveMode && holder.canAutoplay,
        )
    }

    ResumedEffect(pagerState.settledPage, sessionItems.size, isLoadingMore) {
        if (!isLoadingMore && pagerState.settledPage >= sessionItems.size - 1 - LOAD_MORE_DISTANCE) {
            onLoadMore()
        }
    }

    Box(modifier = Modifier.fillMaxSize().background(MediaScrim).consumeUnclaimedTaps()) {
        VerticalPager(
            state = pagerState,
            flingBehavior = flingBehavior,
            beyondViewportPageCount = 0,
            userScrollEnabled = sheetEventId == null,
            modifier = Modifier.fillMaxSize(),
        ) { page ->
            val item = sessionItems[page]
            val active = page == pagerState.settledPage && navigationGate.canPlay
            val visibility = sensitiveContentVisibility(
                mode = sensitiveMode,
                sensitive = item.row.hasContentWarning,
                revealed = item.contentId in revealedSensitiveIds,
            )
            val blocked = visibility != SensitiveContentVisibility.VISIBLE
            ImmersiveVideoPage(
                item = item,
                player = player,
                active = active,
                paused = (paused || blockedByMetered) && active && !blocked,
                frameReady = renderedVideoUrl == item.video.videoUrl,
                sensitiveVisibility = visibility,
                thumbnailCache = thumbnailCache,
                onTogglePlayback = {
                    if (active && navigationGate.canPlay) {
                        when (visibility) {
                            SensitiveContentVisibility.REVEALABLE -> {
                                explicitVideoId = item.contentId
                                paused = false
                                revealedSensitiveIds = revealedSensitiveIds + item.contentId
                            }
                            SensitiveContentVisibility.HIDDEN -> Unit
                            SensitiveContentVisibility.VISIBLE -> {
                                if (blockedByMetered) {
                                    explicitVideoId = item.contentId
                                    paused = false
                                } else {
                                    if (!holder.isOwner(IMMERSIVE_OWNER_ID)) return@ImmersiveVideoPage
                                    if (paused) {
                                        explicitVideoId = item.contentId
                                        holder.claim(IMMERSIVE_OWNER_ID, explicitlyRequested = true)
                                    }
                                    paused = !paused
                                    player.playWhenReady = !paused
                                }
                            }
                        }
                    }
                },
                onLongPress = { host.actions.onLongPress?.invoke(item.row) },
            )
        }

        Row(
            modifier = Modifier
                .align(Alignment.TopEnd)
                .statusBarsPadding()
                .padding(end = Spacing.medium)
                .offset(y = (-6).dp),
            horizontalArrangement = Arrangement.End,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            ImmersiveIconButton(
                onClick = { muted = !muted },
                contentDescription = if (muted) "Unmute" else "Mute",
            ) {
                Icon(
                    imageVector = if (muted) Icons.AutoMirrored.Filled.VolumeOff
                    else Icons.AutoMirrored.Filled.VolumeUp,
                    contentDescription = null,
                    tint = OnMedia,
                )
            }
            Spacer(Modifier.width(Spacing.micro))
            ImmersiveIconButton(onClick = onExit, contentDescription = "Exit videos") {
                Icon(Icons.Filled.Close, contentDescription = null, tint = OnMedia)
            }
        }

        // The author bar includes the post's caption: it is protected content too.
        settledItem?.takeUnless { settledItemBlocked }?.let { item ->
            ImmersiveAuthorBar(
                item = item,
                host = host,
                eventModelProvider = eventModelProvider,
                playing = !paused && !settledItemBlocked && !blockedByMetered,
                onOpenSheet = { sheetEventId = item.contentId },
                modifier = Modifier.align(Alignment.BottomCenter),
            )
            PlaybackProgressComet(
                player = player,
                eventId = item.contentId,
                videoUrl = item.video.videoUrl,
                modifier = Modifier.align(Alignment.BottomCenter),
            )
        }
    }

    val sheetItem = sheetEventId?.let { id -> sessionItems.firstOrNull { it.contentId == id } }
    if (sheetItem != null) {
        val sheetModel = eventModelProvider(sheetItem.contentId) ?: sheetItem.row.toEventModel()
        val dismissSheet = remember { { sheetEventId = null } }
        ImmersiveEngagementSheet(
            item = sheetItem,
            model = sheetModel,
            host = host,
            engagement = engagement,
            threadViewModel = threadViewModel,
            onDismiss = dismissSheet,
        )
    }
}

private suspend fun awaitStartupBuffer(
    player: ExoPlayer,
    expectedEventId: String,
    targetBufferMs: Long,
): Boolean {
    if (targetBufferMs <= 0L) return player.currentMediaItem?.mediaId == expectedEventId
    while (player.currentMediaItem?.mediaId == expectedEventId && player.playerError == null) {
        val bufferedAheadMs = (player.bufferedPosition - player.currentPosition).coerceAtLeast(0L)
        val durationMs = player.duration
        val fullyBuffered = durationMs > 0L && player.bufferedPosition >= durationMs
        if (bufferedAheadMs >= targetBufferMs || fullyBuffered) return true
        delay(50L)
    }
    return false
}

private fun Modifier.consumeUnclaimedTaps(): Modifier = pointerInput(Unit) {
    awaitEachGesture {
        awaitFirstDown(requireUnconsumed = true)
        waitForUpOrCancellation()?.consume()
    }
}

@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
@Composable
private fun ImmersiveVideoPage(
    item: ImmersiveVideoItem,
    player: ExoPlayer,
    active: Boolean,
    paused: Boolean,
    frameReady: Boolean,
    sensitiveVisibility: SensitiveContentVisibility,
    thumbnailCache: VideoThumbnailCache,
    onTogglePlayback: () -> Unit,
    onLongPress: () -> Unit,
) {
    if (sensitiveVisibility != SensitiveContentVisibility.VISIBLE) {
        // No poster request, player surface or caption behind the placeholder.
        Box(modifier = Modifier.fillMaxSize().background(MediaScrim), contentAlignment = Alignment.Center) {
            val placeholderModifier = Modifier.padding(Spacing.medium)
            when (sensitiveVisibility) {
                SensitiveContentVisibility.HIDDEN -> SensitiveContentHiddenCard(
                    reason = item.row.contentWarningReason,
                    modifier = placeholderModifier,
                )
                SensitiveContentVisibility.REVEALABLE -> SensitiveContentRevealCard(
                    reason = item.row.contentWarningReason,
                    onReveal = onTogglePlayback,
                    modifier = Modifier.fillMaxSize().padding(Spacing.medium),
                )
                SensitiveContentVisibility.VISIBLE -> Unit
            }
        }
        return
    }

    var renderedAspect by remember(item.video.videoUrl) {
        mutableFloatStateOf(
            thumbnailCache.resolvedAspectRatios[item.video.videoUrl] ?: item.video.aspectRatio,
        )
    }

    // Imeta dimensions are advisory. Once this item's first frame is on screen,
    // use Media3's actual display ratio so the corner mask matches PlayerView's FIT bounds.
    LaunchedEffect(active, frameReady, player, item.video.videoUrl) {
        val currentUrl = player.currentMediaItem?.localConfiguration?.uri?.toString()
        if (!active || !frameReady || currentUrl != item.video.videoUrl) return@LaunchedEffect
        val size = player.videoSize
        val decodedAspect = decodedVideoAspectRatio(
            size.width,
            size.height,
            size.pixelWidthHeightRatio,
        ) ?: return@LaunchedEffect
        thumbnailCache.resolvedAspectRatios[item.video.videoUrl] = decodedAspect
        if (shouldCorrectVideoAspectRatio(renderedAspect, decodedAspect)) {
            renderedAspect = decodedAspect
        }
    }

    Box(modifier = Modifier.fillMaxSize().background(MediaScrim), contentAlignment = Alignment.Center) {
        VideoThumbnailImage(
            model = item.video,
            thumbnailCache = thumbnailCache,
            contentScale = ContentScale.Fit,
            modifier = Modifier.fillMaxSize(),
        )
        if (active) {
            AndroidView(
                factory = { context ->
                    PlayerView(context).apply {
                        useController = false
                        setKeepContentOnPlayerReset(true)
                        setShutterBackgroundColor(android.graphics.Color.TRANSPARENT)
                        resizeMode = AspectRatioFrameLayout.RESIZE_MODE_FIT
                    }
                },
                update = { view ->
                    view.player = player
                    view.resizeMode = AspectRatioFrameLayout.RESIZE_MODE_FIT
                },
                onReset = { it.player = null },
                onRelease = { it.player = null },
                modifier = Modifier
                    .fillMaxSize()
                    .alpha(if (frameReady) 1f else 0f),
            )
            if (!frameReady) {
                // SurfaceView retains the previous stream's aspect until the next
                // first frame. Keep the destination poster above that stale surface
                // so its temporary black rectangle is never user-visible.
                VideoThumbnailImage(
                    model = item.video,
                    thumbnailCache = thumbnailCache,
                    contentScale = ContentScale.Fit,
                    modifier = Modifier.fillMaxSize(),
                )
            }
        }
        VideoCornerMasks(
            aspectRatio = renderedAspect,
            modifier = Modifier.fillMaxSize(),
        )
        Box(
            modifier = Modifier
                .fillMaxSize()
                .pointerInput(item.contentId) {
                    detectTapGestures(
                        onTap = { onTogglePlayback() },
                        onLongPress = { onLongPress() },
                    )
                },
        )
        if (paused) {
            Box(
                modifier = Modifier
                    .size(64.dp)
                    .background(MediaScrim.copy(alpha = 0.52f), CircleShape),
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    Icons.Filled.PlayArrow,
                    contentDescription = "Paused",
                    tint = OnMedia,
                    modifier = Modifier.size(42.dp),
                )
            }
        }
    }
}

@Composable
private fun VideoCornerMasks(
    aspectRatio: Float,
    modifier: Modifier = Modifier,
) {
    Canvas(modifier = modifier) {
        val videoAspect = aspectRatio.coerceAtLeast(0.01f)
        val viewportAspect = size.width / size.height
        val videoWidth: Float
        val videoHeight: Float
        if (videoAspect >= viewportAspect) {
            videoWidth = size.width
            videoHeight = size.width / videoAspect
        } else {
            videoHeight = size.height
            videoWidth = size.height * videoAspect
        }
        val left = (size.width - videoWidth) / 2f
        val top = (size.height - videoHeight) / 2f
        val right = left + videoWidth
        val bottom = top + videoHeight
        val radius = VIDEO_CORNER_RADIUS.toPx().coerceAtMost(minOf(videoWidth, videoHeight) / 2f)

        val masks = listOf(
            Path().apply {
                moveTo(left, top)
                lineTo(left + radius, top)
                quadraticTo(left, top, left, top + radius)
                close()
            },
            Path().apply {
                moveTo(right, top)
                lineTo(right - radius, top)
                quadraticTo(right, top, right, top + radius)
                close()
            },
            Path().apply {
                moveTo(right, bottom)
                lineTo(right - radius, bottom)
                quadraticTo(right, bottom, right, bottom - radius)
                close()
            },
            Path().apply {
                moveTo(left, bottom)
                lineTo(left + radius, bottom)
                quadraticTo(left, bottom, left, bottom - radius)
                close()
            },
        )
        masks.forEach { drawPath(it, MediaScrim) }
    }
}

@Composable
private fun ImmersiveAuthorBar(
    item: ImmersiveVideoItem,
    host: EventCardHost,
    eventModelProvider: (String) -> EventModel?,
    playing: Boolean,
    onOpenSheet: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val row = item.row
    // Immersive is a content surface: repost attribution remains on the card,
    // while the player author bar always represents the original target author.
    val authorPubkey = item.authorPubkey
    val rowDescribesAuthor = row.pubkey == authorPubkey
    val lookupProfile: suspend (String) -> com.unsilence.app.data.memory.UserEntity? =
        { pubkey -> host.lookupProfile(pubkey) }
    val profile = collectProfileAsState(authorPubkey, host.surface.profileFlow)
    val displayName = profile?.displayName?.takeIf { it.isNotBlank() }
        ?: profile?.name?.takeIf { it.isNotBlank() && !looksLikeHexPubkey(it) }
        ?: row.displayName.takeIf { rowDescribesAuthor }
        ?: "${authorPubkey.take(6)}…${authorPubkey.takeLast(4)}"
    val caption = remember(item.contentId, row.id, item.video.videoUrl) {
        val displayModel = eventModelProvider(item.contentId) ?: eventModelProvider(row.id)
        displayModel?.displayContent
            ?.replace(item.video.videoUrl, "")
            ?.trim()
            ?.replace('\n', ' ')
            .orEmpty()
    }
    var dragAmount by remember(item.contentId) { mutableFloatStateOf(0f) }

    Column(
        modifier = modifier
            .fillMaxWidth()
            .background(
                Brush.verticalGradient(
                    listOf(Color.Transparent, MediaScrim.copy(alpha = 0.86f)),
                ),
            )
            .clickable(onClick = onOpenSheet)
            .pointerInput(item.contentId) {
                detectVerticalDragGestures(
                    onDragStart = { dragAmount = 0f },
                    onVerticalDrag = { change, amount ->
                        dragAmount += amount
                        change.consume()
                    },
                    onDragEnd = {
                        if (dragAmount < -24.dp.toPx()) onOpenSheet()
                        dragAmount = 0f
                    },
                    onDragCancel = { dragAmount = 0f },
                )
            }
            .navigationBarsPadding()
            .padding(horizontal = Spacing.medium, vertical = Spacing.medium),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            AvatarImage(
                pubkey = authorPubkey,
                picture = profile?.picture ?: row.authorPicture.takeIf { rowDescribesAuthor },
                sizeDp = 34.dp,
                lookupProfile = lookupProfile,
                modifier = Modifier
                    .size(34.dp)
                    .clickable { host.actions.onAuthorClick(authorPubkey) },
            )
            Spacer(Modifier.width(Spacing.small))
            Row(
                modifier = Modifier.weight(1f),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = displayName,
                    color = OnMedia,
                    style = AppTextStyles.body,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f, fill = false),
                )
                val lookup = host.surface.wotLookup?.invoke(authorPubkey)
                if (lookup is WotLookup.Scored) {
                    Spacer(Modifier.width(Spacing.small))
                    WotInlineLabel(assertion = lookup.assertion, prefix = "")
                }
            }
            SoundwaveGlyph(
                playing = playing,
                modifier = Modifier.size(34.dp),
            )
        }
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .padding(top = Spacing.small)
                .height(20.dp),
            contentAlignment = Alignment.CenterStart,
        ) {
            if (caption.isNotBlank()) {
                Text(
                    text = caption,
                    color = OnMedia.copy(alpha = 0.86f),
                    style = AppTextStyles.bodySmall,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}

@Composable
private fun SoundwaveGlyph(
    playing: Boolean,
    modifier: Modifier = Modifier,
) {
    Box(
        modifier = modifier.semantics { contentDescription = "Show engagement" },
        contentAlignment = Alignment.Center,
    ) {
        if (playing) AnimatedSoundwaveBars() else SoundwaveBars()
    }
}

@Composable
private fun AnimatedSoundwaveBars() {
    val transition = rememberInfiniteTransition(label = "soundwave")
    val firstHeight = transition.animateFloat(
        initialValue = SOUNDWAVE_FIRST_BASE_DP - 3f,
        targetValue = SOUNDWAVE_FIRST_BASE_DP + 3f,
        animationSpec = infiniteRepeatable(
            animation = tween(SOUNDWAVE_FIRST_DURATION_MS, easing = FastOutSlowInEasing),
            repeatMode = RepeatMode.Reverse,
        ),
        label = "soundwave-first",
    )
    val centerHeight = transition.animateFloat(
        initialValue = SOUNDWAVE_CENTER_BASE_DP - 3f,
        targetValue = SOUNDWAVE_CENTER_BASE_DP + 3f,
        animationSpec = infiniteRepeatable(
            animation = tween(SOUNDWAVE_CENTER_DURATION_MS, easing = FastOutSlowInEasing),
            repeatMode = RepeatMode.Reverse,
        ),
        label = "soundwave-center",
    )
    val lastHeight = transition.animateFloat(
        initialValue = SOUNDWAVE_LAST_BASE_DP - 3f,
        targetValue = SOUNDWAVE_LAST_BASE_DP + 3f,
        animationSpec = infiniteRepeatable(
            animation = tween(SOUNDWAVE_LAST_DURATION_MS, easing = FastOutSlowInEasing),
            repeatMode = RepeatMode.Reverse,
        ),
        label = "soundwave-last",
    )
    SoundwaveBars(firstHeight, centerHeight, lastHeight)
}

@Composable
private fun SoundwaveBars(
    firstHeightState: State<Float>? = null,
    centerHeightState: State<Float>? = null,
    lastHeightState: State<Float>? = null,
) {
    Canvas(modifier = Modifier.width(12.5.dp).height(20.dp)) {
        val barWidth = 2.5.dp.toPx()
        val stride = 5.dp.toPx()

        fun drawBar(index: Int, heightDp: Float, alpha: Float) {
            val heightPx = heightDp.dp.toPx()
            drawRoundRect(
                color = OnMedia.copy(alpha = alpha),
                topLeft = Offset(index * stride, size.height - heightPx),
                size = Size(barWidth, heightPx),
                cornerRadius = CornerRadius(barWidth / 2f),
            )
        }

        drawBar(0, firstHeightState?.value ?: SOUNDWAVE_FIRST_BASE_DP, 0.7f)
        drawBar(1, centerHeightState?.value ?: SOUNDWAVE_CENTER_BASE_DP, 0.85f)
        drawBar(2, lastHeightState?.value ?: SOUNDWAVE_LAST_BASE_DP, 0.65f)
    }
}

@Composable
private fun ImmersiveIconButton(
    onClick: () -> Unit,
    contentDescription: String,
    content: @Composable () -> Unit,
) {
    IconButton(
        onClick = onClick,
        modifier = Modifier
            .size(36.dp)
            .background(MediaScrim.copy(alpha = 0.58f), CircleShape),
    ) {
        Box(
            modifier = Modifier.semantics { this.contentDescription = contentDescription },
            contentAlignment = Alignment.Center,
        ) { content() }
    }
}

@Composable
private fun PlaybackProgressComet(
    player: ExoPlayer,
    eventId: String,
    videoUrl: String,
    modifier: Modifier = Modifier,
) {
    var progress by remember(eventId) { mutableFloatStateOf(0f) }
    var durationKnown by remember(eventId) { mutableStateOf(false) }
    val animatedProgress by animateFloatAsState(
        targetValue = progress,
        animationSpec = tween(PROGRESS_POLL_MS.toInt(), easing = LinearEasing),
        label = "video-progress",
    )
    LaunchedEffect(player, eventId, videoUrl) {
        while (true) {
            val currentUrl = player.currentMediaItem?.localConfiguration?.uri?.toString()
            val duration = player.duration.takeIf { currentUrl == videoUrl && it > 0 }
            durationKnown = duration != null
            progress = if (duration != null) {
                (player.currentPosition.toFloat() / duration).coerceIn(0f, 1f)
            } else 0f
            delay(PROGRESS_POLL_MS)
        }
    }
    Canvas(
        modifier = modifier
            .fillMaxWidth()
            .navigationBarsPadding()
            .padding(horizontal = 12.dp, vertical = 6.dp)
            .height(4.dp),
    ) {
        if (!durationKnown) return@Canvas
        val radius = 2.dp.toPx()
        val tailHeight = 2.dp.toPx()
        val dotX = radius + animatedProgress * (size.width - radius * 2f)
        val tailStart = (dotX - 24.dp.toPx()).coerceAtLeast(0f)
        val tailWidth = dotX - tailStart
        if (tailWidth > 0f) {
            drawRoundRect(
                brush = Brush.horizontalGradient(
                    colorStops = arrayOf(
                        0f to Color.Transparent,
                        0.7f to OnMedia.copy(alpha = 0.12f),
                        1f to OnMedia.copy(alpha = 0.3f),
                    ),
                    startX = tailStart,
                    endX = dotX,
                ),
                topLeft = Offset(tailStart, (size.height - tailHeight) / 2f),
                size = Size(tailWidth, tailHeight),
                cornerRadius = CornerRadius(tailHeight / 2f),
            )
        }
        drawCircle(
            color = OnMedia.copy(alpha = 0.9f),
            radius = radius,
            center = Offset(dotX, size.height / 2f),
        )
    }
}
