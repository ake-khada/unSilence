package com.unsilence.app.ui.relays

import com.unsilence.app.data.memory.FeedRow
import com.unsilence.app.data.memory.MuteList
import com.unsilence.app.data.memory.NostrEvent
import com.unsilence.app.data.memory.UserEntity
import com.unsilence.app.data.memory.isMuted
import com.unsilence.app.data.memory.parseProfileJson
import com.unsilence.app.data.model.ContentWarnings
import com.unsilence.app.data.model.EventModel
import com.unsilence.app.data.model.MediaManifest
import com.unsilence.app.data.model.ParseLimits
import com.unsilence.app.data.model.Segment
import com.unsilence.app.data.model.ThreadRefs
import com.unsilence.app.data.model.cleanMediaUrl
import com.unsilence.app.data.network.transport.RoomMedia
import com.unsilence.app.data.relay.EventDto
import com.unsilence.app.data.relay.ImetaParser
import com.unsilence.app.data.relay.NostrJson
import com.unsilence.app.data.relay.RoomDraft
import com.unsilence.app.data.relay.RoomReference
import com.unsilence.app.data.relay.excludedFromTimeline
import com.unsilence.app.ui.compose.PublishBlock
import com.unsilence.app.ui.compose.PublishPayloadState
import com.unsilence.app.ui.compose.PublishQuote
import com.unsilence.app.ui.compose.PublishTarget
import com.unsilence.app.ui.compose.buildPublishPayload
import com.unsilence.app.ui.feed.LINK_URL_REGEX
import com.unsilence.app.ui.feed.buildDeletionRequestTags
import com.unsilence.app.ui.feed.buildReactionTags
import com.unsilence.app.ui.feed.buildRepostDescriptor
import com.vitorpamplona.quartz.nip01Core.core.Event
import com.vitorpamplona.quartz.nip01Core.signers.EventTemplate
import com.vitorpamplona.quartz.nip19Bech32.entities.NEvent

internal fun roomPhoto(url: String?) = url?.takeIf { it.length <= 4096 }
    ?.let { RoomMedia.parse(it, "image/*") }?.takeUnless { it.video }

internal data class RoomNote(
    val row: FeedRow,
    val model: EventModel,
    val media: List<RoomMedia>,
    val avatar: RoomMedia? = null,
    val reacted: Boolean = false,
    val boosted: Boolean = false,
    val context: String? = null,
)

/** One bounded window per open room. Only verified text notes become cards.
 * No global model cache, background enrichment, previews or hints. */
internal class PrivateRoomNotes(
    private val owner: String,
    private val knownProfile: (String) -> UserEntity?,
) {
    private val events = linkedMapOf<String, NostrEvent>()
    private val notes = mutableMapOf<String, RoomNote>()
    private val authors = mutableMapOf<String, Author?>()
    private var retained = 0

    // Keep only the presentation fields of a profile. Its URL must never reach the public card loader.
    private class Author(val name: String?, val display: String?, picture: String?, val createdAt: Long) {
        val avatar = roomPhoto(picture)
    }

    fun missingAuthors() = authors.asSequence().filter { it.value == null }.map { it.key }

    fun add(batch: List<NostrEvent>, mutes: MuteList?): Boolean {
        var changed = false
        for (event in batch) {
            if (event.id in events || event.excludedFromTimeline() || isMuted(event, mutes)) continue
            if (event.kind == 0) {
                if (event.pubkey !in authors || event.createdAt <= (authors[event.pubkey]?.createdAt ?: -1L)) continue
                val fields = parseProfileJson(event.content)
                if (fields.isEmpty()) continue
                authors[event.pubkey] = Author(fields["name"]?.take(128), fields["display_name"]?.take(128),
                    fields["picture"], event.createdAt)
                changed = true
                continue
            }
            events[event.id] = event
            if (event.kind == 1) notes[event.id] = event.card()
            retained += event.weight()
            changed = true
            while (events.size > 300 || retained > 2_000_000) {
                val oldest = events.values.minBy { it.createdAt }
                events.remove(oldest.id)
                notes.remove(oldest.id)
                retained -= oldest.weight()
            }
        }
        return changed
    }

    private fun NostrEvent.weight() = content.length + tags.sumOf { tag -> 24 + tag.sumOf { it.length + 16 } }

    fun cards(): List<RoomNote> {
        val deleted = mutableSetOf<String>()
        for (e in events.values) if (e.kind == 5) {
            for (tag in e.tags) if (tag.firstOrNull() == "e") {
                val target = events[tag.getOrNull(1)] ?: continue
                if (target.pubkey == e.pubkey) deleted += target.id
            }
        }
        for (id in deleted) {
            events.remove(id)?.let { retained -= it.weight() }
            notes.remove(id)
        }
        val active = notes.values.mapTo(mutableSetOf()) { it.row.pubkey }
        authors.keys.retainAll(active)
        for (key in active) if (key !in authors) {
            authors[key] = knownProfile(key)?.let { Author(it.name, it.displayName, it.picture, it.createdAt) }
        }
        val activity = events.values.groupBy { it.target() }
        return notes.values.map { note ->
            val row = note.row
            val author = authors[row.pubkey]
            val actions = activity[row.id].orEmpty()
            val parent = row.replyToId ?: events[row.id]?.tags?.firstOrNull { it.firstOrNull() == "q" }?.getOrNull(1)
            val context = parent?.let { id ->
                val focus = notes[id]?.row
                val prefix = if (row.replyToId == null) "Quoting" else "Replying to"
                val parentAuthor = focus?.let { authors[it.pubkey] }
                val who = parentAuthor?.display ?: parentAuthor?.name ?: focus?.pubkey?.take(8)
                if (focus == null) "$prefix another post"
                else if (focus.hasContentWarning) "$prefix $who"
                else "$prefix $who · ${focus.content.take(100)}"
            }
            note.copy(
                row = row.copy(
                    authorName = author?.name, authorDisplayName = author?.display,
                    reactionCount = actions.count { it.kind == 7 },
                    repostCount = actions.count { it.isBoost() },
                    replyCount = actions.count { it.kind == 1 },
                ),
                avatar = author?.avatar,
                reacted = actions.any { it.pubkey == owner && it.kind == 7 },
                boosted = actions.any { it.pubkey == owner && it.isBoost() },
                context = context,
            )
        }.sortedByDescending { it.row.createdAt }
    }

    fun action(id: String, boost: Boolean, now: Long): EventTemplate<Event>? {
        val note = events[id]?.takeIf { it.kind == 1 } ?: return null
        val previous = events.values.filter {
            it.pubkey == owner && (if (boost) it.isBoost() else it.kind == 7) && it.target() == id
        }
        if (previous.isNotEmpty()) return EventTemplate(now, 5, buildDeletionRequestTags(previous), "")
        if (!boost) return EventTemplate(now, 7, buildReactionTags(id, note.pubkey, 1, null), "+")
        val repost = buildRepostDescriptor(id, note.pubkey, 1, null, "")
        val original = EventDto(id, note.pubkey, 1, note.content, note.createdAt, note.tags, note.sig)
        return EventTemplate(now, repost.kind, repost.tags, NostrJson.encodeToString(original))
    }

    private fun NostrEvent.isBoost() = kind == 6 || kind == 16

    private fun NostrEvent.target() = when (kind) {
        1 -> replyToId
        6, 16, 7 -> tags.lastOrNull { it.firstOrNull() == "e" }?.getOrNull(1)
        else -> null
    }

    private fun NostrEvent.card(): RoomNote {
        val body = content.take(ParseLimits.MAX_NOTE_PARSE_CHARS)
        val row = FeedRow(
            id = id, pubkey = pubkey, kind = kind, content = body, createdAt = createdAt,
            tags = "[]", relayUrl = "", replyToId = replyToId, rootId = rootId,
            hasContentWarning = hasContentWarning, contentWarningReason = contentWarningReason,
            authorName = null, authorDisplayName = null,
            authorPicture = null, authorNip05 = null, zapTotalSats = 0,
            reactionCount = 0, replyCount = 0, repostCount = 0, zapCount = 0,
        )
        // Only a Text segment can reach ContentFlow, including for URLs and payments.
        val model = EventModel(
            id = id, pubkey = pubkey, sourcePubkey = pubkey, kind = kind, effectiveKind = kind,
            displayContent = body, articleContent = null, createdAt = createdAt, sourceCreatedAt = createdAt,
            relayUrl = "", engagementId = id, navigateId = id, segments = listOf(Segment.Text(body)),
            media = MediaManifest(emptyList(), emptyList(), null, emptyList()),
            thread = ThreadRefs(replyToId, rootId), repost = null, article = null,
            warnings = ContentWarnings(hasContentWarning, contentWarningReason),
            truncated = content.length > body.length,
        )
        // Consent buttons are separate from the feed's automatically admitted media.
        // Only a URL in this signed body can use the MIME type in its matching imeta.
        val metadata = ImetaParser.parseFromList(tags).associate { it.url to it.mimeType }
        val media = LINK_URL_REGEX.findAll(body)
            .map { cleanMediaUrl(it.value) }.distinct()
            .mapNotNull { RoomMedia.parse(it, metadata[it]) }
            .take(8).toList()
        return RoomNote(row, model, media)
    }
}

internal fun FeedRow.roomReference(quote: Boolean) = RoomReference(id, pubkey, rootId, quote)

internal fun RoomDraft.template(now: Long): EventTemplate<Event> {
    val ref = reference
    val target = when {
        ref == null -> PublishTarget.Note()
        ref.quote -> PublishTarget.Note(PublishQuote(
            ref.id, ref.author, "", "nostr:${NEvent.create(ref.id, ref.author, null, null)}",
        ))
        else -> PublishTarget.Reply(ref.root ?: ref.id, ref.id, ref.author)
    }
    return buildPublishPayload(PublishPayloadState(
        createdAt = now, blocks = listOf(PublishBlock.Text(text)), target = target,
        mentionPubkeys = emptySet(), activeNotifyPubkeys = setOfNotNull(ref?.author),
        customEmojis = emptyMap(), isSensitive = false,
    )).toEventTemplate()
}
