package com.unsilence.app.ui.feed

import com.unsilence.app.ui.theme.TextPrimary
import com.unsilence.app.ui.theme.Background
import com.unsilence.app.ui.shared.LocalDisplayWindowActive
import com.unsilence.app.ui.shared.rememberWotReplyFilter
import com.unsilence.app.ui.shared.WotHiddenReply
import com.unsilence.app.ui.shared.AutomaticMediaGate
import com.unsilence.app.ui.theme.AppTextStyles
import com.unsilence.app.ui.shared.collectCardDataAsState

import com.unsilence.app.ui.shared.CardDataFlow

import com.unsilence.app.ui.shared.shareNostrLink
import android.icu.lang.UCharacter
import android.util.Log
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Share
import androidx.compose.material.icons.outlined.FormatQuote
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import com.unsilence.app.ui.shared.rememberCardWotLookup
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.sample
import kotlinx.coroutines.withContext
import androidx.hilt.navigation.compose.hiltViewModel
import coil3.compose.SubcomposeAsyncImage
import com.unsilence.app.ui.common.rememberFullWidthImageRequest
import com.unsilence.app.ui.compose.ArticleCommentTarget
import com.unsilence.app.ui.markdown.MarkdownContent
import com.unsilence.app.ui.shared.CardRole
import com.unsilence.app.ui.shared.ResumedEffect
import com.unsilence.app.ui.shared.EventEngagementSnapshot
import com.unsilence.app.ui.shared.FeedDivider
import com.unsilence.app.ui.shared.LikelySpamClusterCard
import com.unsilence.app.ui.shared.MutedContentHiddenCard
import com.unsilence.app.ui.shared.PostActionsHost
import com.unsilence.app.ui.shared.ReplyListItem
import com.unsilence.app.ui.shared.pollActionCallbacks
import com.unsilence.app.ui.shared.rememberVideoPlaybackScope
import com.unsilence.app.ui.shared.replyListItems
import com.unsilence.app.data.memory.FeedRow
import com.unsilence.app.data.memory.toEventModel
import com.unsilence.app.data.model.EventModel
import com.unsilence.app.data.relay.wotSubjectsForFeedRows
import com.unsilence.app.data.model.markdown.MarkdownDocument
import com.unsilence.app.data.model.markdown.MdBlock
import com.unsilence.app.data.model.markdown.MdInline
import com.unsilence.app.data.model.markdown.NativeMarkdownParser
import com.unsilence.app.ui.compose.LocalOpenHighlight
import com.unsilence.app.data.wallet.ZapRequest
import com.unsilence.app.ui.common.LocalAppSessionKey
import com.unsilence.app.ui.theme.BrandDeep
import com.unsilence.app.ui.theme.Sizing
import com.unsilence.app.ui.theme.Spacing
import com.unsilence.app.ui.theme.Surface2
import com.unsilence.app.ui.theme.TextSecondary
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonPrimitive

@OptIn(ExperimentalFoundationApi::class)
@Composable
fun ArticleReaderScreen(
    entryId: String,
    row: FeedRow,
    model: EventModel,
    focusedCommentId: String? = null,
    onDismiss: () -> Unit,
    onComment: (ArticleCommentTarget) -> Unit,
    onReply: (String) -> Unit,
    onNoteClick: (String) -> Unit = {},
    onReact: () -> Unit = {},
    onReactLongPress: () -> Unit = {},
    pinnedEmojis: List<com.unsilence.app.data.memory.CustomEmoji> = emptyList(),
    onReactWithEmoji: (com.unsilence.app.data.memory.CustomEmoji) -> Unit = {},
    onRepost: () -> Unit = {},
    onQuote: (String) -> Unit = {},
    onZap: (request: ZapRequest) -> Unit = {},
    onSaveNwcUri: (String) -> Unit = {},
    hasReacted: Boolean = false,
    reactions: EngagementActionState = EngagementActionState(),
    reposts: EngagementActionState = EngagementActionState(),
    hasZapped: Boolean = false,
    isNwcConfigured: Boolean = false,
    isZapLoading: Boolean = false,
    extraZapSats: Long = 0L,
    zapFlash: NoteActionsViewModel.ZapFlashState? = null,
    // Live chrome (mirrors EventCard): null → static row.* counts + no drawer (SearchScreen).
    onAuthorClick: (String) -> Unit = {},
    onHashtagClick: (String) -> Unit = {},
    lookupProfile: (suspend (String) -> com.unsilence.app.data.memory.UserEntity?)? = null,
    profileFlow: ((String) -> CardDataFlow<com.unsilence.app.data.memory.UserEntity?>)? = null,
    statsFlow: ((String) -> CardDataFlow<com.unsilence.app.data.memory.EventStats>)? = null,
    zapDetailsForEvent: ((String) -> List<com.unsilence.app.data.memory.ZapDetail>)? = null,
    repostPubkeysForEvent: ((String) -> List<String>)? = null,
    reactionsForEvent: ((String) -> List<com.unsilence.app.data.memory.ReactionInfo>)? = null,
    articleReaderVm: ArticleReaderViewModel = hiltViewModel(
        key = "article-reader-${LocalAppSessionKey.current}",
    ),
    commentActionsVm: NoteActionsViewModel = hiltViewModel(
        key = "note-actions-${LocalAppSessionKey.current}",
    ),
) {
    // [model] comes from MES's verified-ingest sidecar. A flattened FeedRow no
    // longer carries enough trust context to authenticate an embedded repost,
    // so reparsing row.content here would either expose wire JSON or lose a
    // legitimate verified article on open.
    val title = model.article?.title ?: articleTagValue(row.tags, "title")
    val image = model.article?.image ?: articleTagValue(row.tags, "image")
    val hashtags = model.article?.hashtags ?: emptyList()
    val context = LocalContext.current
    val openHighlight = LocalOpenHighlight.current
    var commentActionsRow by remember { mutableStateOf<FeedRow?>(null) }
    val pollActions = remember(commentActionsVm) { commentActionsVm.pollActionCallbacks() }

    // Navigation retains the reader beneath its child, including reading position.
    val onHashtagTap = onHashtagClick
    val onAuthorTap = onAuthorClick
    val onNoteTap = onNoteClick

    // ── Comments (NIP-22 kind-1111 + legacy kind-1 by a-coordinate) ──────────
    // Dedicated VM owns the comment machinery + display providers; comment ACTIONS
    // /lookups/caches come from a NoteActionsViewModel (same host owner).
    val articleCoord = remember(model.engagementId, model.article?.dTag, model.pubkey) {
        model.article?.dTag?.takeIf { it.isNotBlank() }?.let { "30023:${model.pubkey}:$it" }
    }
    val commentsFlow = remember(articleCoord, focusedCommentId) {
        articleReaderVm.commentsFlow(
            coord = articleCoord ?: "",
            protectedEventIds = setOfNotNull(focusedCommentId),
        )
    }
    val observedComments by commentsFlow.collectAsStateWithLifecycle<ArticleCommentsState?>(initialValue = null)
    val commentsState = observedComments ?: ArticleCommentsState()
    val comments = commentsState.rows
    val depthComments = commentsState.depthRows
    val scoreFilter = rememberWotReplyFilter(articleCoord ?: row.id, articleReaderVm.wotScoreFilter, commentsState.authorScores)
    val wotLookup = rememberCardWotLookup(articleReaderVm.wotLookups)
    val feedWotDisplayMode by articleReaderVm.feedWotDisplayMode.collectAsStateWithLifecycle()
    var revealedSpamClusters by rememberSaveable(articleCoord) { mutableStateOf(emptySet<String>()) }
    val commentItems = remember(depthComments, revealedSpamClusters) {
        replyListItems(depthComments, revealedSpamClusters)
    }
    val commentRows = remember(depthComments, scoreFilter) {
        depthComments
            .filterNot { it.muted || it.spamClusterId != null || scoreFilter.hides(it.row) }
            .map { it.row }
    }
    // Use the rendered projection for protection, preserving eager hydration/video selection.
    val displayedCommentRows = remember(commentItems, scoreFilter) {
        com.unsilence.app.ui.shared.displayedReplyRows(commentItems).filterNot(scoreFilter::hides)
    }
    ResumedEffect(articleCoord) {
        if (articleCoord != null) {
            articleReaderVm.fetchComments(articleCoord, model.engagementId, model.pubkey, row.relayUrl)
        }
    }
    ResumedEffect(comments, commentsState.mutedIds, commentRows) {
        articleReaderVm.hydrateEngagement(commentRows)
        if (articleCoord != null) {
            articleReaderVm.fetchCommentReplies(comments.map { it.id }, model.pubkey, model.engagementId, row.relayUrl)
        }
    }
    ResumedEffect(model.pubkey, comments, commentsState.mutedIds) {
        articleReaderVm.requestWotHydration(
            buildSet {
                add(model.pubkey)
                addAll(
                    wotSubjectsForFeedRows(
                        comments.filterNot { it.id in commentsState.mutedIds },
                        cachedModelProvider = commentActionsVm::getCachedEventModel,
                    )
                )
            }
        )
    }
    val articleRelayHint = row.relayUrl.takeIf { it.isNotBlank() }
    val openArticleComment: () -> Unit = {
        if (articleCoord != null) {
            onComment(ArticleCommentTarget(
                articleId = model.engagementId,
                articleCoord = articleCoord,
                articlePubkey = model.pubkey,
                articleRelayHint = articleRelayHint,
            ))
        } else onNoteTap(model.navigateId)
    }

    // Native markdown body (replaces the WebView). Parsed off the composition
    // thread (Dispatchers.Default) so a max-size article can't hitch the open;
    // bounded by ParseLimits (H-spam discipline). Results are memoized in a small
    // module LRU so reopening an article is instant (cache hit → no loader, no
    // re-parse). Key the document and its caption together when the reader changes articles.
    val articleKey = remember(model.navigateId, model.articleContent) {
        "${model.navigateId}:${(model.articleContent ?: "").hashCode()}"
    }
    val parsedArticle by key(articleKey) {
        produceState(initialValue = remember { cachedParsedArticle(articleKey) }) {
            if (value != null) return@produceState
            val body = model.articleContent.orEmpty()
            val parsed = withContext(Dispatchers.Default) {
                val document = try {
                    NativeMarkdownParser.parse(body)
                } catch (cancelled: kotlinx.coroutines.CancellationException) {
                    throw cancelled
                } catch (oom: OutOfMemoryError) {
                    // The process cannot safely recover from genuine heap exhaustion.
                    throw oom
                } catch (_: Throwable) {
                    markdownParseFailureDocument()
                }
                ParsedArticle(document, articleReadingMinutes(body))
            }
            cacheParsedArticle(articleKey, parsed)
            value = parsed
        }
    }
    val document = parsedArticle?.document
    val readingMinutes = parsedArticle?.readingMinutes
    // Draw-bound probe at the parse→render boundary (mirrors the note path's
    // PARSE-HEAVY signal). Log.w survives R8 in release.
    LaunchedEffect(document?.truncated, model.navigateId) {
        if (document?.truncated == true) {
            Log.w("ARTICLE-PARSE-HEAVY", "id=${model.navigateId} blocks=${document?.blocks?.size} (capped)")
        }
    }

    // Effective author (inner author on a reposted article — never the reposter),
    // mirroring EventCard.ArticleLayout's resolution.
    val isRepost = model.repost != null
    val authorProfile = collectProfileAsState(model.pubkey, profileFlow)
    val sourceProfile = if (isRepost) collectProfileAsState(model.sourcePubkey, profileFlow) else null
    val authorLabel = authorProfile?.displayName?.takeIf { it.isNotBlank() }
        ?: authorProfile?.name?.takeIf { it.isNotBlank() && !looksLikeHexPubkey(it) }
        ?: (if (isRepost) null else row.displayName)
        ?: "${model.pubkey.take(6)}…${model.pubkey.takeLast(4)}"

    // Live engagement counts keyed off the effective id. The host statsFlow (feed/
    // profile VM) when present, else the reader VM's own MES-backed statsFlow — NEVER
    // the static FeedRow snapshot, which would leak a stale count (e.g. quote-posts
    // removed from the comment list but the old reply count lingering).
    val articleStatsFlow = remember(model.engagementId) {
        statsFlow?.invoke(model.engagementId) ?: articleReaderVm.statsFlow(model.engagementId)
    }
    val articleStats by articleStatsFlow.collectCardDataAsState()
    val sensitiveMode by articleReaderVm.sensitiveContentMode.collectAsStateWithLifecycle()
    val replyCount    = articleStats.replyCount
    val repostCount   = articleStats.repostCount
    val reactionCount = articleStats.reactionCount
    val zapTotalSats  = articleStats.zapTotalSats

    var drawerOpen by rememberSaveable { mutableStateOf(false) }
    val listState = rememberLazyListState()
    var didScrollToFocusedComment by rememberSaveable(articleCoord, focusedCommentId) {
        mutableStateOf(false)
    }
    LaunchedEffect(focusedCommentId, commentItems) {
        val focusId = focusedCommentId ?: return@LaunchedEffect
        if (didScrollToFocusedComment) return@LaunchedEffect
        val commentIndex = commentItems.indexOfFirst { item ->
            item is ReplyListItem.Reply && item.depthRow.row.id == focusId
        }
        if (commentIndex >= 0) {
            // The article body and comments header precede commentItems.
            listState.scrollToItem(commentIndex + 2)
            didScrollToFocusedComment = true
        }
    }
    val cardWidthPx = LocalWindowInfo.current.containerSize.width
    val commentVideoScope = rememberVideoPlaybackScope(
        ownerId = "article-comments-$entryId",
        holder = commentActionsVm.sharedPlayerHolder,
        events = commentRows,
        listState = listState,
        videoModelProvider = commentActionsVm::getVideoRenderModels,
        cachedModelProvider = commentActionsVm::getCachedEventModel,
    )
    val commentCardHost = remember(
        articleReaderVm,
        commentActionsVm,
        pinnedEmojis,
        commentVideoScope,
        sensitiveMode,
        wotLookup,
        feedWotDisplayMode,
        onNoteTap,
        onAuthorTap,
        onHashtagTap,
        onQuote,
        onComment,
        onReply,
        articleCoord,
        articleRelayHint,
        model.engagementId,
        model.pubkey,
    ) {
        commentActionsVm.eventCardHost(
            actions = EventCardActions(
                onNoteClick = onNoteTap,
                onComment = { comment, _ ->
                    if (comment.kind == 1111 && articleCoord != null) {
                        onComment(ArticleCommentTarget(
                            articleId = model.engagementId,
                            articleCoord = articleCoord,
                            articlePubkey = model.pubkey,
                            articleRelayHint = articleRelayHint,
                            parentId = comment.id,
                            parentKind = comment.kind,
                            parentPubkey = comment.pubkey,
                            parentRelayHint = comment.relayUrl.takeIf { it.isNotBlank() },
                        ))
                    } else {
                        onReply(comment.id)
                    }
                },
                onAuthorClick = onAuthorTap,
                onHashtagClick = onHashtagTap,
                onQuote = onQuote,
                onArticleClick = { onNoteTap(it.id) },
                onReactLongPress = null,
                onLongPress = { commentActionsRow = it },
            ),
            profileFlow = articleReaderVm::profileFlow,
            statsFlow = articleReaderVm::statsFlow,
            zapDetailsForEvent = articleReaderVm::zapDetailsForEvent,
            repostPubkeysForEvent = articleReaderVm::repostPubkeysForEvent,
            reactionsForEvent = articleReaderVm::reactionsForEvent,
            pinnedEmojis = pinnedEmojis,
            videoScope = commentVideoScope,
            sensitiveMode = sensitiveMode,
            wotLookup = wotLookup,
            feedWotDisplayMode = feedWotDisplayMode,
            onWotSubjectsVisible = articleReaderVm::requestWotHydration,
            pollActions = pollActions,
        )
    }
    // Auto-reveal the engagement drawer when the chevron opens it: it sits at the
    // bottom of the article item, so without this it expands off-screen. Wait for the
    // expand to lay out, then scroll it into view (slides up under the bar).
    val drawerReveal = remember { BringIntoViewRequester() }
    LaunchedEffect(drawerOpen) {
        if (drawerOpen) {
            delay(220)
            runCatching { drawerReveal.bringIntoView() }
        }
    }

    com.unsilence.app.ui.shared.ObserveDisplayWindowLifecycle(articleReaderVm.displayWindowReporter)

    val engagementRetryRevision by commentActionsVm.engagementRetryRevision.collectAsStateWithLifecycle()
    ResumedEffect(engagementRetryRevision) {
        if (engagementRetryRevision == 0L) return@ResumedEffect
        val visibleIds = listState.layoutInfo.visibleItemsInfo.mapNotNullTo(HashSet()) { it.key as? String }
        articleReaderVm.hydrateEngagement(commentRows.filter { it.id in visibleIds })
    }

    @OptIn(FlowPreview::class)
    ResumedEffect(displayedCommentRows, cardWidthPx) {
        val rowIndexById = displayedCommentRows.withIndex().associate { it.value.id to it.index }
        commentActionsVm.warmCardWindow(
            displayWindowReporter = articleReaderVm.displayWindowReporter,
            contextRows = listOf(row),
            visibleIds = listState.layoutInfo.visibleItemsInfo.mapNotNull {
                (it.key as? String)?.let { key -> if (key == "article") row.id else key }
            }.toSet(),
            rows = displayedCommentRows,
            first = 0,
            last = displayedCommentRows.lastIndex.coerceAtMost(8),
            cardWidthPx = cardWidthPx,
            hydrateEngagement = false,
        )
        snapshotFlow {
            listState.layoutInfo.visibleItemsInfo.mapNotNull { it.key as? String }.toSet()
        }.sample(100).collect { visibleKeys ->
            val visibleRows = visibleKeys.mapNotNull(rowIndexById::get)
            val first = visibleRows.minOrNull() ?: 0
            val last = visibleRows.maxOrNull() ?: first
            commentActionsVm.warmCardWindow(
                displayWindowReporter = articleReaderVm.displayWindowReporter,
                contextRows = listOf(row),
                visibleIds = visibleKeys.mapTo(HashSet()) { if (it == "article") row.id else it },
                rows = displayedCommentRows,
                first = first,
                last = last,
                cardWidthPx = cardWidthPx,
                hydrateEngagement = false,
            )
        }
    }

    // Same edge-to-edge viewport as other navigation entries.
    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(Background),
    ) {
        Column(modifier = Modifier.fillMaxSize().statusBarsPadding()) {
            // ── Pinned top bar (Close / Share stay reachable) ──────────────
            Row(
                modifier          = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 4.dp, vertical = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                IconButton(onClick = onDismiss) {
                    Icon(
                        imageVector        = Icons.Filled.Close,
                        contentDescription = "Close",
                        tint               = TextPrimary,
                        modifier           = Modifier.size(22.dp),
                    )
                }
                Spacer(Modifier.weight(1f))
                if (openHighlight != null && document != null && !document.truncated) {
                    IconButton(onClick = { openHighlight(model.navigateId) }) {
                        Icon(Icons.Outlined.FormatQuote, "Highlight", tint = TextPrimary, modifier = Modifier.size(22.dp))
                    }
                }
                // Share lives here — EventActionBar (below) has no Share slot.
                IconButton(onClick = { shareNostrLink(context, model.navigateId) }) {
                    Icon(
                        imageVector        = Icons.Filled.Share,
                        contentDescription = "Share",
                        tint               = TextPrimary,
                        modifier           = Modifier.size(22.dp),
                    )
                }
            }
            HorizontalDivider(color = MaterialTheme.colorScheme.surfaceVariant)

            // ── Article + engagement in ONE LazyColumn: the action bar is now
            //    inline (non-sticky) and the drawer expands DOWNWARD in the scroll
            //    flow. Comments will append as further items below (phase 3b). ──
            ArticleViewport(
                ready = document != null && observedComments != null,
                modifier = Modifier.weight(1f).fillMaxWidth(),
            ) {
            LazyColumn(
                state    = listState,
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth()
                    .navigationBarsPadding(),
            ) {
                item(key = "article") {
                    Column(modifier = Modifier.fillMaxWidth()) {
                        // ── Author header (effective author, live profile) ──
                        // AuthorHeader applies its own padding — pass it bare.
                        AuthorHeader(
                            pubkey        = model.pubkey,
                            picture       = authorProfile?.picture?.takeIf { it.isNotBlank() }
                                ?: if (isRepost) null else row.authorPicture,
                            displayName   = authorLabel,
                            nip05         = authorProfile?.nip05 ?: if (isRepost) null else row.authorNip05,
                            createdAt     = model.createdAt,
                            onAuthorClick = onAuthorTap,
                            onNoteClick   = {},
                            lookupProfile = lookupProfile,
                            wotLookup = wotLookup,
                            feedWotDisplayMode = feedWotDisplayMode,
                            repostSourcePubkey = if (isRepost) model.sourcePubkey else null,
                            repostSourceProfile = sourceProfile,
                        )

                        // ── Banner image — full image at natural aspect (no crop) ──
                        if (!image.isNullOrBlank()) {
                            AutomaticMediaGate(contentKey = image) {
                                SubcomposeAsyncImage(
                                    model              = rememberFullWidthImageRequest(image, aspectRatio = 16f / 9f),
                                    contentDescription = null,
                                    contentScale       = ContentScale.FillWidth,
                                    modifier           = Modifier
                                        .fillMaxWidth()
                                        .clip(RoundedCornerShape(
                                            bottomStart = Sizing.mediaCornerRadius,
                                            bottomEnd   = Sizing.mediaCornerRadius,
                                        )),
                                )
                            }
                        }

                        // ── Title + reading time (centered; equal gap banner/body) ──
                        if (!title.isNullOrBlank()) {
                            Column(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(horizontal = Spacing.medium)
                                    .padding(vertical = Spacing.large),
                                horizontalAlignment = Alignment.CenterHorizontally,
                            ) {
                                Text(
                                    text       = title,
                                    color      = TextPrimary,
                                    fontWeight = FontWeight.Bold,
                                    style = AppTextStyles.title,
                                    textAlign  = TextAlign.Center,
                                    modifier   = Modifier.fillMaxWidth(),
                                )
                                if (readingMinutes != null) {
                                    Text(
                                        text     = "$readingMinutes min read",
                                        color    = TextSecondary,
                                        style = AppTextStyles.caption,
                                        modifier = Modifier.padding(top = Spacing.small),
                                    )
                                }
                            }
                        }

                        // ── Body (native markdown; selectable, tappable spans) ──
                        val doc = document
                        if (doc != null) {
                            // Drop the floating selection menu before navigation detaches its anchor.
                            val active = LocalDisplayWindowActive.current != false
                            SelectionContainer(
                                modifier = Modifier
                                    .focusProperties { canFocus = active }
                                    .fillMaxWidth()
                                    .padding(horizontal = Spacing.medium)
                                    .padding(bottom = Spacing.xl),
                            ) {
                                MarkdownContent(
                                    document             = doc,
                                    onHashtagClick       = onHashtagTap,
                                    suppressLeadingTitle = title,
                                )
                            }
                        } else {
                            // Off-main parse in flight (only the first open of a big,
                            // uncached article — usually sub-frame). Quiet spinner.
                            Box(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .heightIn(min = 160.dp)
                                    .padding(bottom = Spacing.xl),
                                contentAlignment = Alignment.Center,
                            ) {
                                CircularProgressIndicator(
                                    color       = MaterialTheme.colorScheme.primary,
                                    strokeWidth = 2.dp,
                                    modifier    = Modifier.size(28.dp),
                                )
                            }
                        }

                        // ── Topic hashtags (`t` tags) — one scrollable chip row
                        //    with edge fades (mirrors the relay category rail). ──
                        if (hashtags.isNotEmpty()) {
                            val tagListState = rememberLazyListState()
                            Box(modifier = Modifier.padding(bottom = Spacing.xl)) {
                                LazyRow(
                                    state                 = tagListState,
                                    contentPadding        = PaddingValues(horizontal = Spacing.medium),
                                    horizontalArrangement = Arrangement.spacedBy(Spacing.small),
                                ) {
                                    items(hashtags) { tag ->
                                        Text(
                                            text     = "#$tag",
                                            color    = BrandDeep,
                                            style = AppTextStyles.footnote,
                                            modifier = Modifier
                                                .clip(RoundedCornerShape(50))
                                                .background(Surface2)
                                                .clickable { onHashtagTap(tag) }
                                                .padding(horizontal = Spacing.medium, vertical = Spacing.small),
                                        )
                                    }
                                }
                                if (tagListState.canScrollBackward) {
                                    Box(
                                        modifier = Modifier
                                            .matchParentSize()
                                            .background(Brush.horizontalGradient(0f to Background, 0.14f to Color.Transparent)),
                                    )
                                }
                                if (tagListState.canScrollForward) {
                                    Box(
                                        modifier = Modifier
                                            .matchParentSize()
                                            .background(Brush.horizontalGradient(0.86f to Color.Transparent, 1f to Background)),
                                    )
                                }
                            }
                        }

                        // ── Inline engagement bar (non-sticky) + downward drawer ──
                        // Mirrors EventCard: bar, then the drawer expands BELOW it in
                        // the scroll flow (no height cap / inner scroll — the
                        // LazyColumn scrolls; comments will sit under this in 3b).
                        HorizontalDivider(color = MaterialTheme.colorScheme.surfaceVariant)
                        EventActionBar(
                            noteId           = model.navigateId,
                            zapTargetId      = model.engagementId,
                            replyCount       = replyCount,
                            repostCount      = repostCount,
                            reactionCount    = reactionCount,
                            zapTotalSats     = zapTotalSats,
                            hasReacted       = hasReacted,
                            reactionPending = model.engagementId in reactions.pending,
                            hasReposted      = model.engagementId in reposts.confirmed,
                            repostPending    = model.engagementId in reposts.pending,
                            hasZapped        = hasZapped,
                            isNwcConfigured  = isNwcConfigured,
                            isZapLoading     = isZapLoading,
                            extraZapSats     = extraZapSats,
                            zapFlash         = zapFlash,
                            drawerOpen       = drawerOpen,
                            onChevronTap     = { drawerOpen = !drawerOpen },
                            onNoteClick      = { onNoteTap(model.navigateId) },
                            onComment        = openArticleComment,
                            onReact          = onReact,
                            onReactLongPress = onReactLongPress,
                            pinnedEmojis     = pinnedEmojis,
                            onReactWithEmoji = onReactWithEmoji,
                            onRepost         = onRepost,
                            onQuote          = onQuote,
                            onZap            = onZap,
                            onSaveNwcUri     = onSaveNwcUri,
                            modifier         = Modifier.padding(top = Spacing.small),
                        )
                        androidx.compose.animation.AnimatedVisibility(
                            visible = drawerOpen,
                            enter   = androidx.compose.animation.expandVertically(),
                            exit    = androidx.compose.animation.shrinkVertically(),
                        ) {
                            Box(modifier = Modifier.bringIntoViewRequester(drawerReveal)) {
                                EngagementDrawer(
                                    eventId               = model.engagementId,
                                    statsFlow             = statsFlow,
                                    zapDetailsForEvent    = zapDetailsForEvent,
                                    repostPubkeysForEvent = repostPubkeysForEvent,
                                    reactionsForEvent     = reactionsForEvent,
                                    profileFlow           = profileFlow,
                                    lookupProfile         = lookupProfile,
                                    onProfileTap          = onAuthorTap,
                                )
                            }
                        }
                    }
                }

                // ── Comments (NIP-22 1111 + legacy kind-1, oldest-first) ──
                if (depthComments.isNotEmpty()) {
                    item(key = "comments-header") {
                        HorizontalDivider(color = MaterialTheme.colorScheme.surfaceVariant)
                        Text(
                            text     = "${comments.size} ${if (comments.size == 1) "comment" else "comments"}",
                            color    = TextSecondary,
                            style = AppTextStyles.footnote,
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = Spacing.medium, vertical = Spacing.small),
                        )
                    }
                    items(commentItems, key = { it.key }) { commentItem ->
                        val depth = when (commentItem) {
                            is ReplyListItem.Reply -> commentItem.depthRow.depth
                            is ReplyListItem.SpamCluster -> commentItem.depth
                        }
                        val guideColor = TextPrimary.copy(alpha = 0.10f)
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .drawBehind {
                                    for (d in 1..depth) {
                                        val x = (d * 12).dp.toPx()
                                        drawLine(guideColor, Offset(x, 0f), Offset(x, size.height), 1.dp.toPx())
                                    }
                                }
                                .padding(start = (depth * 12).dp),
                        ) {
                            when (commentItem) {
                                is ReplyListItem.SpamCluster -> LikelySpamClusterCard(
                                    replyCount = commentItem.replyCount,
                                    revealed = commentItem.revealed,
                                    onToggle = {
                                        revealedSpamClusters =
                                            if (commentItem.clusterId in revealedSpamClusters) {
                                                revealedSpamClusters - commentItem.clusterId
                                            } else {
                                                revealedSpamClusters + commentItem.clusterId
                                            }
                                    },
                                    modifier = Modifier.padding(
                                        horizontal = Spacing.medium,
                                        vertical = Spacing.small,
                                    ),
                                )

                                is ReplyListItem.Reply -> {
                                    val dc = commentItem.depthRow
                                    val comment = dc.row
                                    if (dc.muted) {
                                        MutedContentHiddenCard(
                                            modifier = Modifier.padding(
                                                horizontal = Spacing.medium,
                                                vertical = Spacing.small,
                                            ),
                                        )
                                    } else if (scoreFilter.hides(comment)) {
                                        WotHiddenReply(comment, scoreFilter)
                                    } else {
                                        val cModel = remember(comment.id) {
                                            commentActionsVm.getEventModel(comment.id) ?: comment.toEventModel()
                                        }
                                        EventCard(
                                            model = cModel,
                                            row = comment,
                                            role = CardRole.Reply,
                                            engagement = EventEngagementSnapshot(
                                                hasReacted = cModel.engagementId in reactions.confirmed,
                                                reactionPending = cModel.engagementId in reactions.pending,
                                                hasReposted = cModel.engagementId in reposts.confirmed,
                                                repostPending = cModel.engagementId in reposts.pending,
                                                isNwcConfigured = isNwcConfigured,
                                            ),
                                            host = commentCardHost.withRelayHints(
                                                listOf(comment.relayUrl) + comment.relaysSeen,
                                            ),
                                            presentation = EventCardPresentation(
                                                focused = comment.id == focusedCommentId,
                                            ),
                                        )
                                    }
                                }
                            }
                        }
                        FeedDivider()
                    }
                }
            }
            }
        }

    }

    if (commentVideoScope.showFullscreenVideo) {
        FullScreenVideoDialog(
            exoPlayer = commentVideoScope.exoPlayer,
            videoUrl  = commentVideoScope.activeVideoUrl,
            onDismiss = { commentVideoScope.dismissFullscreen() },
        )
    }

    PostActionsHost(
        row = commentActionsRow,
        profileFlow = articleReaderVm::profileFlow,
        canDelete = { activeRow -> commentActionsVm.isOwnPubkey(activeRow.pubkey) },
        onMuteUser = commentActionsVm::muteUser,
        onReport = { activeRow, type -> commentActionsVm.reportEvent(activeRow.id, activeRow.pubkey, type) },
        pendingDeletions = commentActionsVm.pendingDeletions,
        onDelete = { activeRow -> commentActionsVm.deleteEvent(activeRow.id, activeRow.pubkey) },
        eventModelProvider = commentActionsVm::getEventModel,
        relayProvenance = commentActionsVm::relayProvenance,
        onDismiss = { commentActionsRow = null },
    )
}

/** Estimate from the full article body, rounded up at 200 words per minute. */
internal fun articleReadingMinutes(body: String?): Int? {
    var words = 0
    var countedWord = false
    for (c in body.orEmpty()) {
        // Android regex uses Unicode White_Space for separators. Some other
        // Kotlin-blank characters can occur inside a word without ending it.
        val separator = if (c <= '\u007f') c == ' ' || c in '\t'..'\r' else UCharacter.isUWhiteSpace(c.code)
        if (separator) {
            countedWord = false
        } else if (!countedWord && !c.isWhitespace()) {
            words++
            countedWord = true
        }
    }
    return if (words == 0) null else (words + 199) / 200
}

private fun articleTagValue(tagsJson: String, key: String): String? = runCatching {
    Json.parseToJsonElement(tagsJson).jsonArray
        .firstOrNull { tag ->
            tag.jsonArray.getOrNull(0)?.jsonPrimitive?.content == key
        }
        ?.jsonArray?.getOrNull(1)?.jsonPrimitive?.content
        ?.takeIf { it.isNotBlank() }
}.getOrNull()

// ── Parsed-article LRU (off-main parse memoization) ──────────────────────────
// Reopening an article is instant (cache hit → no loader, no re-parse). Bounded
// so a long reading session can't grow unbounded. accessOrder=true → true LRU;
// synchronized for the Default-dispatcher writes vs Main-thread reads.
private const val ARTICLE_DOC_CACHE_CAP = 12
private data class ParsedArticle(val document: MarkdownDocument, val readingMinutes: Int?)

private val articleDocCache = object : LinkedHashMap<String, ParsedArticle>(16, 0.75f, true) {
    override fun removeEldestEntry(eldest: Map.Entry<String, ParsedArticle>): Boolean =
        size > ARTICLE_DOC_CACHE_CAP
}
private fun cachedParsedArticle(key: String): ParsedArticle? =
    synchronized(articleDocCache) { articleDocCache[key] }
internal fun articleForHighlight(id: String, body: String): MarkdownDocument =
    cachedParsedArticle("$id:${body.hashCode()}")?.document ?: NativeMarkdownParser.parse(body)

private fun cacheParsedArticle(key: String, article: ParsedArticle) {
    synchronized(articleDocCache) { articleDocCache[key] = article }
}

/** Safe, renderable fallback for malformed input or an unexpected parser failure. */
private fun markdownParseFailureDocument(): MarkdownDocument = MarkdownDocument(
    blocks = listOf(
        MdBlock.Paragraph(
            listOf(MdInline.Text("This article could not be rendered safely.")),
        ),
    ),
    truncated = true,
)
