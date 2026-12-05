package com.unsilence.app.ui.feed

import com.unsilence.app.ui.theme.OnMedia
import com.unsilence.app.ui.theme.MediaScrim
import com.unsilence.app.ui.theme.MediaPlaceholderColor
import com.unsilence.app.ui.shared.LocalMediaLoadPermissions

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.VolumeOff
import androidx.compose.material.icons.automirrored.filled.VolumeUp
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.media3.common.Player
import androidx.media3.common.VideoSize
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.ui.AspectRatioFrameLayout
import androidx.media3.ui.PlayerView
import coil3.compose.AsyncImage
import com.unsilence.app.ui.common.rememberFullWidthImageRequest
import com.unsilence.app.data.model.VideoRenderModel
import com.unsilence.app.ui.shared.rememberMediaAdmission
import com.unsilence.app.ui.theme.Sizing


private fun Modifier.videoTapTarget(
    onOpenFullscreen: () -> Unit,
    pagerGestureModifier: Modifier?,
): Modifier = if (pagerGestureModifier == null) clickable(onClick = onOpenFullscreen) else this

@Composable
private fun BoxScope.VideoPagerInputOverlay(
    onOpenFullscreen: () -> Unit,
    pagerGestureModifier: Modifier?,
) {
    if (pagerGestureModifier == null) return
    Box(
        modifier = Modifier
            .matchParentSize()
            .clickable(onClick = onOpenFullscreen)
            .then(pagerGestureModifier),
    )
}

internal val VideoRenderModel.imetaAspectRatio: Float?
    get() {
        val width = widthPx ?: return null
        val height = heightPx ?: return null
        if (height <= 0) return null
        return width.toFloat() / height
    }

/**
 * Composable that shows a video thumbnail: imeta poster if available,
 * otherwise fetches the first frame via [VideoThumbnailCache] (MediaMetadataRetriever
 * with HTTP range requests — lightweight). Shows dark placeholder at correct
 * aspect ratio while loading.
 *
 * When a thumbnail bitmap is fetched, its native aspect ratio is reported
 * via [onAspectRatioResolved] so the parent container can resize.
 */
@Composable
internal fun VideoThumbnailImage(
    model: VideoRenderModel,
    thumbnailCache: VideoThumbnailCache?,
    modifier: Modifier = Modifier,
    onAspectRatioResolved: ((Float) -> Unit)? = null,
    requestAspectRatio: Float = model.aspectRatio,
    contentScale: ContentScale = ContentScale.Fit,
) {
    if (!rememberMediaAdmission(model.videoUrl, LocalMediaLoadPermissions.current.images)) return
    val currentOnAspectRatioResolved by rememberUpdatedState(onAspectRatioResolved)
    var thumbnail by remember(model.videoUrl, thumbnailCache) {
        mutableStateOf(thumbnailCache?.getCached(model.videoUrl))
    }

    var measuredSize by remember { mutableStateOf(IntSize.Zero) }
    if (thumbnailCache != null) {
        // Track visibility for LRU eviction protection, including videos that
        // also have a poster. The first-frame cache is the reliable fallback
        // when the poster is cold or unavailable at first paint.
        DisposableEffect(model.videoUrl, thumbnailCache) {
            thumbnailCache.markVisible(model.videoUrl)
            onDispose { thumbnailCache.markNotVisible(model.videoUrl) }
        }
        LaunchedEffect(model.videoUrl, thumbnailCache, measuredSize, contentScale) {
            if (measuredSize.width <= 0 || measuredSize.height <= 0) return@LaunchedEffect
            val target = ThumbnailTarget(measuredSize, crop = contentScale == ContentScale.Crop)
            val resolved = thumbnailCache.getThumbnail(model.videoUrl, target)
            if (resolved != null) {
                thumbnail = resolved
                currentOnAspectRatioResolved?.invoke(resolved.aspectRatio)
            }
        }
    }

    Box(modifier.onSizeChanged { measuredSize = it }) {
        if (thumbnail != null) {
            Image(
                bitmap = thumbnail!!.bitmap.asImageBitmap(),
                contentDescription = null,
                contentScale = contentScale,
                modifier = Modifier.matchParentSize(),
            )
        }

        if (!model.posterUrl.isNullOrBlank()) {
            AsyncImage(
                model = rememberFullWidthImageRequest(model.posterUrl, aspectRatio = requestAspectRatio),
                contentDescription = null,
                contentScale = contentScale,
                modifier = Modifier.matchParentSize(),
                onSuccess = { state ->
                    val w = state.result.image.width
                    val h = state.result.image.height
                    if (w > 0 && h > 0) {
                        onAspectRatioResolved?.invoke(w.toFloat() / h)
                    }
                },
            )
        }
    }
    // While loading (thumbnail == null and poster not ready): dark placeholder shows through from parent Box
}

/**
 * Pure Compose video preview — poster image or first-frame thumbnail at the
 * correct aspect ratio with a centered play icon. No AndroidView, no
 * SurfaceView, no player. Used for ALL inactive video cards.
 *
 * Poster fallback chain: imeta thumb → MediaMetadataRetriever first-frame → dark placeholder.
 * When the thumbnail bitmap arrives, its native aspect ratio overrides the container.
 */
@Composable
fun VideoPreviewCard(
    model: VideoRenderModel,
    onOpenFullscreen: () -> Unit,
    modifier: Modifier = Modifier,
    forceSquare: Boolean = false,
    thumbnailCache: VideoThumbnailCache? = null,
    pagerGestureModifier: Modifier? = null,
) {
    // A cached decoded ratio is stronger evidence than publisher-supplied imeta.
    val imetaAspect = model.imetaAspectRatio
    val cachedRatio = thumbnailCache?.resolvedAspectRatios?.get(model.videoUrl)
    val initialAspect = when {
        !forceSquare && cachedRatio != null -> feedVideoAspectRatio(cachedRatio)
        imetaAspect != null -> feedVideoAspectRatio(imetaAspect, forceSquare)
        else -> feedVideoAspectRatio(model.aspectRatio, forceSquare)
    }
    var displayAspect by remember(model.videoUrl, forceSquare) { mutableStateOf(initialAspect) }
    // Decoded cache data is already authoritative. Imeta/default ratios get one
    // material correction from the thumbnail decoder, then lock to avoid jitter.
    var hasBeenResolved by remember(model.videoUrl, forceSquare) {
        mutableStateOf(forceSquare || cachedRatio != null)
    }

    Box(
        modifier = modifier
            .fillMaxWidth()
            .aspectRatio(displayAspect)
            .clip(RoundedCornerShape(Sizing.mediaCornerRadius))
            .background(MediaPlaceholderColor)
            .videoTapTarget(onOpenFullscreen, pagerGestureModifier),
        contentAlignment = Alignment.Center,
    ) {
        VideoThumbnailImage(
            model = model,
            thumbnailCache = thumbnailCache,
            modifier = Modifier.matchParentSize(),
            requestAspectRatio = displayAspect,
            contentScale = if (forceSquare) ContentScale.Crop else ContentScale.Fit,
            onAspectRatioResolved = if (!hasBeenResolved && !forceSquare) {
                { ratio ->
                    if (!hasBeenResolved) {
                        val resolvedAspect = feedVideoAspectRatio(ratio)
                        if (shouldCorrectVideoAspectRatio(displayAspect, resolvedAspect)) {
                            displayAspect = resolvedAspect
                        }
                        hasBeenResolved = true
                    }
                }
            } else null,
        )

        VideoPagerInputOverlay(onOpenFullscreen, pagerGestureModifier)

        // Play icon overlay
        Box(
            modifier = Modifier
                .size(52.dp)
                .background(MediaScrim.copy(alpha = 0.4f), CircleShape),
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                Icons.Filled.PlayArrow,
                contentDescription = "Play",
                tint = OnMedia.copy(alpha = 0.85f),
                modifier = Modifier.size(36.dp),
            )
        }
    }
}

/**
 * Live video playback composable — rendered ONLY for the ONE active video
 * in the feed. Contains a single AndroidView(PlayerView) that is reused
 * across video activations via media source swaps (no SurfaceView churn).
 *
 * Poster is shown underneath until the first video frame renders, then
 * the player covers it — zero black flash, zero resize.
 *
 * Reads [VideoThumbnailCache.resolvedAspectRatios] so its container matches
 * the preview card's container exactly — zero jump on activation.
 */
@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
@Composable
fun InlineVideoPlayer(
    model: VideoRenderModel,
    exoPlayer: ExoPlayer,
    isMuted: Boolean,
    onToggleMute: () -> Unit,
    onOpenFullscreen: () -> Unit,
    modifier: Modifier = Modifier,
    forceSquare: Boolean = false,
    thumbnailCache: VideoThumbnailCache? = null,
    isFullscreen: Boolean = false,
    pagerGestureModifier: Modifier? = null,
) {
    // A cached decoded ratio is stronger evidence than publisher-supplied imeta.
    val imetaAspect = model.imetaAspectRatio
    val resolvedRatio = thumbnailCache?.resolvedAspectRatios?.get(model.videoUrl)
    val baseAspect = when {
        !forceSquare && resolvedRatio != null -> feedVideoAspectRatio(resolvedRatio)
        imetaAspect != null -> feedVideoAspectRatio(imetaAspect, forceSquare)
        else -> feedVideoAspectRatio(model.aspectRatio, forceSquare)
    }
    var displayAspect by remember(model.videoUrl, forceSquare) { mutableStateOf(baseAspect) }
    // Player dimensions may correct imeta/default once when the mismatch is visible.
    var hasBeenResolved by remember(model.videoUrl, forceSquare) {
        mutableStateOf(forceSquare || resolvedRatio != null)
    }

    var isFirstFrameRendered by remember(model.videoUrl) {
        mutableStateOf(exoPlayer.hasRenderableFrameFor(model.videoUrl))
    }

    // Reset first-frame flag when the video URL changes
    LaunchedEffect(model.videoUrl, exoPlayer) {
        isFirstFrameRendered = exoPlayer.hasRenderableFrameFor(model.videoUrl)
    }

    // Listen for first rendered frame + actual video dimensions
    DisposableEffect(exoPlayer, model.videoUrl, forceSquare) {
        val listener = object : Player.Listener {
            override fun onRenderedFirstFrame() {
                isFirstFrameRendered = true
            }
            override fun onPlaybackStateChanged(playbackState: Int) {
                if (playbackState == Player.STATE_READY && exoPlayer.hasRenderableFrameFor(model.videoUrl)) {
                    isFirstFrameRendered = true
                }
            }
            override fun onVideoSizeChanged(videoSize: VideoSize) {
                decodedVideoAspectRatio(
                    videoSize.width,
                    videoSize.height,
                    videoSize.pixelWidthHeightRatio,
                )?.let { ratio ->
                    thumbnailCache?.resolvedAspectRatios?.put(model.videoUrl, ratio)
                    if (exoPlayer.hasRenderableFrameFor(model.videoUrl)) {
                        isFirstFrameRendered = true
                    }
                    // Allow one material correction, then lock to avoid layout jitter.
                    if (!hasBeenResolved && !forceSquare) {
                        val resolvedAspect = feedVideoAspectRatio(ratio)
                        if (shouldCorrectVideoAspectRatio(displayAspect, resolvedAspect)) {
                            displayAspect = resolvedAspect
                        }
                        hasBeenResolved = true
                    }
                }
            }
        }
        exoPlayer.addListener(listener)
        onDispose { exoPlayer.removeListener(listener) }
    }

    Box(
        modifier = modifier
            .fillMaxWidth()
            .aspectRatio(displayAspect)
            .clip(RoundedCornerShape(Sizing.mediaCornerRadius))
            .background(MediaPlaceholderColor)
            .videoTapTarget(onOpenFullscreen, pagerGestureModifier),
        contentAlignment = Alignment.Center,
    ) {
        // Poster underneath — visible until first frame renders
        if (!isFirstFrameRendered) {
            VideoThumbnailImage(
                model = model,
                thumbnailCache = thumbnailCache,
                modifier = Modifier.matchParentSize(),
                requestAspectRatio = displayAspect,
                contentScale = if (forceSquare) ContentScale.Crop else ContentScale.Fit,
                // Layout locked — no resize after first compose
                onAspectRatioResolved = null,
            )
        }

        // Stateless factory — player attached via update lambda.
        // When fullscreen is open, player detaches from inline surface so
        // fullscreen dialog's PlayerView has exclusive surface ownership.
        AndroidView(
            factory = { ctx ->
                PlayerView(ctx).apply {
                    useController = false
                    setKeepContentOnPlayerReset(true)
                    setShutterBackgroundColor(android.graphics.Color.TRANSPARENT)
                    resizeMode = AspectRatioFrameLayout.RESIZE_MODE_FIT
                }
            },
            onReset = { view ->
                view.player = null
                view.setOnClickListener(null)
            },
            onRelease = { view ->
                view.player = null
                view.setOnClickListener(null)
            },
            update = { view ->
                view.player = if (!isFullscreen) exoPlayer else null
                if (pagerGestureModifier == null) {
                    view.setOnClickListener { onOpenFullscreen() }
                } else {
                    view.setOnClickListener(null)
                }
                view.resizeMode = AspectRatioFrameLayout.RESIZE_MODE_FIT
                view.setShutterBackgroundColor(android.graphics.Color.TRANSPARENT)
            },
            modifier = Modifier
                .fillMaxSize()
                .alpha(if (isFirstFrameRendered) 1f else 0f),
        )

        VideoPagerInputOverlay(onOpenFullscreen, pagerGestureModifier)

        // Mute toggle
        IconButton(
            onClick = onToggleMute,
            modifier = Modifier
                .align(Alignment.TopEnd)
                .padding(8.dp)
                .size(36.dp)
                .background(MediaScrim.copy(alpha = 0.5f), CircleShape),
        ) {
            Icon(
                imageVector = if (isMuted) Icons.AutoMirrored.Filled.VolumeOff
                    else Icons.AutoMirrored.Filled.VolumeUp,
                contentDescription = if (isMuted) "Unmute" else "Mute",
                tint = OnMedia,
                modifier = Modifier.size(20.dp),
            )
        }
    }
}

private fun Player.hasRenderableFrameFor(videoUrl: String): Boolean {
    val currentUrl = currentMediaItem?.localConfiguration?.uri?.toString()
    val size = videoSize
    return currentUrl == videoUrl &&
        playbackState == Player.STATE_READY &&
        size.width > 0 &&
        size.height > 0
}
