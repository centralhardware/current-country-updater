import dev.inmo.kslog.common.KSLog
import dev.inmo.kslog.common.error
import dev.inmo.kslog.common.info
import dev.inmo.kslog.common.warning
import dev.inmo.tgbotapi.extensions.api.chat.get.getChat
import dev.inmo.tgbotapi.extensions.api.chat.modify.setChatTitle
import dev.inmo.tgbotapi.extensions.api.edit.caption.editMessageCaption
import dev.inmo.tgbotapi.extensions.api.edit.text.editMessageText
import dev.inmo.tgbotapi.extensions.api.files.downloadFile
import dev.inmo.tgbotapi.extensions.behaviour_builder.BehaviourContext
import dev.inmo.tgbotapi.extensions.behaviour_builder.triggers_handling.onContentMessage
import dev.inmo.tgbotapi.extensions.behaviour_builder.triggers_handling.onEditedContentMessage
import dev.inmo.tgbotapi.extensions.utils.asChannelChat
import dev.inmo.tgbotapi.requests.edit.text.EditChatMessageRichText
import dev.inmo.tgbotapi.types.IdChatIdentifier
import dev.inmo.tgbotapi.types.LinkPreviewOptions
import dev.inmo.tgbotapi.types.MessageId
import dev.inmo.tgbotapi.types.message.content.MediaGroupContent
import dev.inmo.tgbotapi.types.message.content.MessageContent
import dev.inmo.tgbotapi.types.message.content.PhotoContent
import dev.inmo.tgbotapi.types.message.content.RichMessageContent
import dev.inmo.tgbotapi.types.message.content.TextContent
import dev.inmo.tgbotapi.types.message.content.TextedContent
import dev.inmo.tgbotapi.types.message.content.TextedMediaContent
import dev.inmo.tgbotapi.types.message.textsources.MultilevelTextSource
import dev.inmo.tgbotapi.types.message.textsources.RegularTextSource
import dev.inmo.tgbotapi.types.message.textsources.TextLinkTextSource
import dev.inmo.tgbotapi.types.message.textsources.TextSource
import dev.inmo.tgbotapi.types.message.textsources.URLTextSource
import dev.inmo.tgbotapi.types.rich.InputRichMessageHTML
import dev.inmo.tgbotapi.types.rich.html
import dev.inmo.tgbotapi.types.toChatId
import dev.inmo.tgbotapi.utils.buildEntities
import dev.inmo.tgbotapi.utils.link
import dev.inmo.tgbotapi.utils.regular
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.withLock
import java.net.URLEncoder
import java.time.Duration
import java.time.Instant

object ChannelManager {

    private var cachedCountry: String? = null

    // Telegram's limits for a caption and a message text.
    private const val CAPTION_LIMIT = 1024
    private const val TEXT_LIMIT = 4096

    // Past this the last ping no longer says where the post was written.
    private val STALE_AFTER: Duration = Duration.ofHours(24)

    // The place line needs a ping this fresh: it names a spot, not a city.
    private val PLACE_FRESH_FOR: Duration = Duration.ofMinutes(15)

    // Anything this close to where he sleeps is home, whatever OpenCage calls the cell.
    private const val HOME_RADIUS_METERS = 300.0

    // The last posts that got a place, a hint for the next one. In memory only: a restart just loses the hint.
    private const val RECENT_POSTS = 2
    private val RECENT_FOR: Duration = Duration.ofHours(3)
    private val recentPosts = ArrayDeque<PlacedPost>()

    private data class PlacedPost(val at: Instant, val lat: Double, val lon: Double, val text: String, val place: String)

    fun BehaviourContext.registerHashtagHandler(channelId: Long) {
        val posts = PostStates()

        onContentMessage {
            if (it.chat.id.chatId.long != channelId) return@onContentMessage

            // The post's own words help pick the place among several nearby ones.
            val postText = ((it.content as? MediaGroupContent<*>)?.group
                ?.firstNotNullOfOrNull { part -> part.content.text?.ifBlank { null } }
                ?: (it.content as? TextedContent)?.text).orEmpty()
            // So do its photos: a cinema screen or a plate of food says which venue it is.
            val photos = postPhotos(it.content)

            // In an album the hashtags go to the item that shows the caption: Telegram lays
            // per-item captions over the album, so tagging the first photo hides them when
            // another photo carries the text.
            val target = (it.content as? MediaGroupContent<*>)?.group?.let { group ->
                group.lastOrNull { part -> !part.content.text.isNullOrEmpty() } ?: group.first()
            }
            val targetId = target?.sourceMessage?.messageId ?: it.messageId
            val original: MessageContent = target?.content ?: it.content
            val state = posts.get(targetId)

            val (tags, mentions) = runCatching { lookUp(postText, photos) }
                .onFailure { e -> KSLog.error("Failed to build hashtags for message ${it.messageId}", e) }
                .getOrNull() ?: return@onContentMessage

            // Decided by what the author wrote, before any link of ours is in the text.
            val linkPreview = (original as? TextContent)?.let { content ->
                content.linkPreviewOptions
                    ?: LinkPreviewOptions.Disabled.takeIf { _ -> !content.textSources.hasLink() }
            }
            val chatId = it.chat.id
            val edit: suspend (MessageContent) -> Boolean = { content ->
                applyTags(chatId, targetId, content, tags, mentions, linkPreview)
            }
            // The post may have been edited during the lookup (a typo fix): build on the newest text.
            state.mutex.withLock {
                val content = state.latest ?: original
                // Rich posts are not re-applied: their edits can't be told from a plain-text overwrite.
                if (edit(content) && content !is RichMessageContent) {
                    state.applied = PostStates.Applied(tags.hashtags, edit)
                }
            }
        }

        // Someone else (the proofreader) edits posts too, and may do it around our own edit.
        onEditedContentMessage {
            if (it.chat.id.chatId.long != channelId) return@onEditedContentMessage

            val state = posts.get(it.messageId)
            state.mutex.withLock {
                state.latest = it.content
                val applied = state.applied ?: return@withLock
                val content = it.content as? TextedContent ?: return@withLock
                val age = Duration.between(state.seenAt, Instant.now())
                if (!shouldReapply(content.text.orEmpty(), applied.hashtags, age, state.reapplies)) return@withLock
                state.reapplies++
                KSLog.info("Message ${it.messageId} was edited without the hashtags, adding them again")
                applied.edit(it.content)
            }
        }
    }

    /** The hashtags with the place line, and the places the text names; null when the location is unknown. */
    private suspend fun lookUp(
        postText: String,
        photos: (suspend () -> List<ByteArray>)?,
    ): Pair<LocationTags, List<PlaceService.Mention>>? {
        val location = DatabaseService.getLastLocation() ?: return null
        return coroutineScope {
            // Needs no fresh ping: a post written at home may still name places.
            val mentions = async { PlaceService.mentions(postText, location.locality, location.country) }
            buildLocationHashtags(location, postText, photos) to mentions.await()
        }
    }

    /** Adds the tags and links to [content], the current content of the message; true when it was edited. */
    private suspend fun BehaviourContext.applyTags(
        chatId: IdChatIdentifier,
        messageId: MessageId,
        content: MessageContent,
        tags: LocationTags,
        mentions: List<PlaceService.Mention>,
        linkPreview: LinkPreviewOptions?,
    ): Boolean {
        val limit = when (content) {
            is TextedMediaContent -> CAPTION_LIMIT
            is TextContent -> TEXT_LIMIT
            else -> null
        }
        val length = (content as? TextedContent)?.text?.length ?: 0
        // A post without a caption gets the tags alone: a caption that starts with blank lines
        // is what Telegram trims, and the edit came back empty.
        val separator = if (length == 0) "" else "\n\n"
        // A link's address is not counted, only the text it shows.
        val total = length + separator.length + tags.text.length
        if (limit != null && total > limit) {
            KSLog.warning("Skipping hashtags: $total chars would exceed the $limit limit")
            return false
        }
        fun sources(content: TextedContent) = linkMentions(content.textSources, mentions) + tags.entities(separator)

        return runCatching {
            when (content) {
                // Photo, video, GIF, document, audio, voice, album item -- anything that carries a caption
                is TextedMediaContent -> {
                    editMessageCaption(chatId = chatId, messageId = messageId, entities = sources(content))
                    true
                }
                is TextContent -> {
                    editMessageText(
                        chatId = chatId,
                        messageId = messageId,
                        entities = sources(content),
                        // The map links must not grow a preview card; the post's own links keep theirs.
                        linkPreviewOptions = linkPreview
                    )
                    true
                }
                // Rich (Bot API 10.1) posts have no entities: re-send their blocks as rich HTML
                // with the hashtags as one more paragraph; Telegram links the #tags itself.
                is RichMessageContent -> {
                    val rich = content.richMessage
                    bot.execute(
                        EditChatMessageRichText(
                            chatId = chatId,
                            messageId = messageId,
                            richMessage = InputRichMessageHTML(
                                rich.html + "<p>${tags.html}</p>",
                                isRtl = rich.isRtl
                            )
                        )
                    )
                    true
                }
                // Stickers, video notes, polls, locations, dice: no text to append to
                else -> {
                    KSLog.info("Skipping hashtags for ${content::class.simpleName}")
                    false
                }
            }
        }.onSuccess { edited -> if (edited) KSLog.info("Hashtags added to message $messageId") }
            .onFailure { e -> KSLog.error("Failed to add hashtags to message $messageId", e) }
            .getOrDefault(false)
    }

    /** The post's photos (up to three, ~1280 px JPEG), downloaded only when asked for; null without photos. */
    private fun BehaviourContext.postPhotos(content: MessageContent): (suspend () -> List<ByteArray>)? {
        val parts = (content as? MediaGroupContent<*>)?.group?.map { part -> part.content } ?: listOf(content)
        val photos = parts.filterIsInstance<PhotoContent>().take(3).ifEmpty { return null }
        return { photos.mapNotNull { photo ->
            val size = photo.mediaCollection.lastOrNull { s -> s.width <= 1280 && s.height <= 1280 } ?: photo.media
            runCatching { downloadFile(size) }
                .onFailure { e -> KSLog.warning("Photo download failed: ${e.message}") }
                .getOrNull()
        } }
    }

    private fun List<TextSource>.hasLink(): Boolean = any {
        it is URLTextSource || it is TextLinkTextSource || (it is MultilevelTextSource && it.subsources.hasLink())
    }

    suspend fun BehaviourContext.updateChannelTitle(channelId: Long, channelTitlePattern: String) {
        val currentCountry = getCurrentCountry()
        if (currentCountry == null) {
            KSLog.info("Current country is not available")
            return
        }

        if (cachedCountry.equals(currentCountry, ignoreCase = true)) {
            KSLog.info("Channel title is already up to date (cached): $currentCountry")
            return
        }

        if (cachedCountry == null) {
            val channelChat = bot.getChat(channelId.toChatId()).asChannelChat()
            if (channelChat == null) {
                KSLog.info("Failed to get channel chat")
                return
            }
            val channelCountry = extractCountryCode(channelChat.title)
            KSLog.info("Current: $currentCountry. Channel: $channelCountry")
            if (channelCountry.equals(currentCountry, ignoreCase = true)) {
                KSLog.info("Channel title is already up to date")
                cachedCountry = currentCountry
                return
            }
        }

        bot.setChatTitle(
            channelId.toChatId(),
            channelTitlePattern.format(countryCodeToEmoji(currentCountry))
        )
        cachedCountry = currentCountry
        KSLog.info("Changed country to $currentCountry")
    }


    private fun getCurrentCountry(): String? {
        val location = DatabaseService.getLastLocation()
        return location?.country?.ifEmpty { null }
    }

    private suspend fun buildLocationHashtags(
        location: DatabaseService.Location,
        postText: String,
        photos: (suspend () -> List<ByteArray>)?,
    ): LocationTags {
        val age = Duration.between(location.ts, Instant.now())
        if (age > STALE_AFTER) {
            KSLog.warning("Last ping is ${age.toHours()}h old; hashtags may name the wrong place")
        }
        val country = TagManager.sanitizeForHashtag(location.country)
        val city = if (location.locality.isNotEmpty()) {
            "#${TagManager.sanitizeForHashtag(location.locality)}"
        } else {
            ""
        }
        val extraTags = TagManager.getActiveTags()
        val extra = if (extraTags.isNotEmpty()) " ${extraTags.joinToString(" ")}" else ""
        val place = currentPlace(location, postText, photos)
        return LocationTags(
            hashtags = "#$country $city$extra",
            place = place?.name,
            mapUrl = place?.let {
                if (it.street) googleMapsPointUrl(location.latitude.toDouble(), location.longitude.toDouble())
                else googleMapsUrl(it.name, location.locality, location.country)
            },
        )
    }

    /** The public place he is at right now, or null: stale ping, no named place, near home or home unknown. */
    private suspend fun currentPlace(
        location: DatabaseService.Location,
        postText: String,
        photos: (suspend () -> List<ByteArray>)?,
    ): PlaceService.Place? {
        if (location.ghash.isEmpty() || Duration.between(location.ts, Instant.now()) > PLACE_FRESH_FOR) return null
        val homes = runCatching { DatabaseService.getSleepPlaces() }
            .onFailure { KSLog.warning("Home lookup failed, leaving the place out: ${it.message}") }
            .getOrElse { return null }
        // Not knowing where home is means not knowing it isn't here: say nothing.
        if (homes.isEmpty()) return null
        val lat = location.latitude.toDouble()
        val lon = location.longitude.toDouble()
        if (homes.any { (hLat, hLon) -> distanceMeters(hLat, hLon, lat, lon) < HOME_RADIUS_METERS }) return null
        val now = Instant.now()
        val recent = synchronized(recentPosts) { recentPosts.toList() }
            .filter { Duration.between(it.at, now) <= RECENT_FOR }
            .map {
                PlaceService.RecentPost(
                    text = it.text,
                    place = it.place,
                    minutesAgo = Duration.between(it.at, now).toMinutes(),
                    distanceM = distanceMeters(it.lat, it.lon, lat, lon).toInt(),
                )
            }
        val place = PlaceService.describe(location.ghash, lat, lon, location.acc, postText, photos, recent) ?: return null
        synchronized(recentPosts) {
            recentPosts.addLast(PlacedPost(now, lat, lon, postText.take(300), place.name))
            while (recentPosts.size > RECENT_POSTS) recentPosts.removeFirst()
        }
        return place
    }
}

/** What goes under a post: the place, linked to Google Maps, on its own line, then the hashtags. */
internal data class LocationTags(val hashtags: String, val place: String? = null, val mapUrl: String? = null) {
    /** As the reader sees it. */
    val text: String get() = place?.let { "$PIN$it\n" }.orEmpty() + hashtags

    val html: String
        get() = if (place == null || mapUrl == null) escapeHtml(text)
        else "$PIN<a href=\"${escapeHtml(mapUrl)}\">${escapeHtml(place)}</a>\n${escapeHtml(hashtags)}"

    fun entities(separator: String): List<TextSource> = buildEntities {
        if (place == null || mapUrl == null) {
            regular(separator + text)
        } else {
            regular(separator + PIN)
            link(place, mapUrl)
            regular("\n$hashtags")
        }
    }

    private companion object {
        const val PIN = "📍 "
    }
}

/**
 * A Google Maps search for the place by name (no API key needed). The city and country tell branches of a chain
 * apart; the ping's coordinates would only open a bare pin. A street gets that pin: see [googleMapsPointUrl].
 */
internal fun googleMapsUrl(place: String, locality: String, country: String): String =
    googleMapsSearchUrl(listOf(place, locality, country).filter { it.isNotBlank() }.joinToString(", "))

/** A Google Maps pin at the spot, for a street: a search by name opens some other point along it. */
internal fun googleMapsPointUrl(lat: Double, lon: Double): String = googleMapsSearchUrl("$lat,$lon")

/** A Google Maps search for a ready query. */
internal fun googleMapsSearchUrl(query: String): String =
    "https://www.google.com/maps/search/?api=1&query=" + URLEncoder.encode(query, Charsets.UTF_8)

/**
 * The same text with the first occurrence of each mentioned place turned into a map link. Only plain text is
 * split: links, bold, hashtags and the rest stay as they are. Names match whole words, longer names first.
 */
internal fun linkMentions(sources: List<TextSource>, mentions: List<PlaceService.Mention>): List<TextSource> {
    val text = sources.joinToString("") { it.source }
    val starts = sources.runningFold(0) { offset, source -> offset + source.source.length }
    val plain = sources.indices.filter { sources[it] is RegularTextSource }.map { starts[it] until starts[it + 1] }

    // Where each link goes in the whole text, and the query it searches for.
    val links = mutableListOf<Pair<IntRange, String>>()
    for (mention in mentions.filter { it.text.isNotBlank() }.sortedByDescending { it.text.length }) {
        val range = generateSequence(text.indexOf(mention.text)) { at ->
            text.indexOf(mention.text, at + 1).takeIf { at >= 0 }
        }
            .takeWhile { it >= 0 }
            .map { it until it + mention.text.length }
            .firstOrNull { range ->
                plain.any { range.first >= it.first && range.last <= it.last } &&
                    links.none { (taken, _) -> range.first <= taken.last && taken.first <= range.last } &&
                    isWholeWord(text, range)
            } ?: continue
        links += range to mention.query
    }
    if (links.isEmpty()) return sources
    links.sortBy { it.first.first }

    return sources.flatMapIndexed { i, source ->
        val inside = links.filter { it.first.first >= starts[i] && it.first.last < starts[i + 1] }
        if (inside.isEmpty()) return@flatMapIndexed listOf(source)
        buildEntities {
            var done = starts[i]
            for ((range, query) in inside) {
                if (range.first > done) regular(text.substring(done, range.first))
                link(text.substring(range.first, range.last + 1), googleMapsSearchUrl(query))
                done = range.last + 1
            }
            if (done < starts[i + 1]) regular(text.substring(done, starts[i + 1]))
        }
    }
}

/** No letter or digit runs on past either end: "Zus" is not found inside "Zusammen". */
private fun isWholeWord(text: String, range: IntRange): Boolean {
    fun joins(at: Int) = at > 0 && at < text.length &&
        Character.isLetterOrDigit(text.codePointBefore(at)) && Character.isLetterOrDigit(text.codePointAt(at))
    return !joins(range.first) && !joins(range.last + 1)
}

private fun escapeHtml(text: String) =
    text.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;")

/** Great-circle distance, haversine. */
internal fun distanceMeters(lat1: Double, lon1: Double, lat2: Double, lon2: Double): Double {
    val r = 6_371_000.0
    val dLat = Math.toRadians(lat2 - lat1)
    val dLon = Math.toRadians(lon2 - lon1)
    val a = Math.sin(dLat / 2).let { it * it } +
        Math.cos(Math.toRadians(lat1)) * Math.cos(Math.toRadians(lat2)) * Math.sin(dLon / 2).let { it * it }
    return 2 * r * Math.asin(Math.sqrt(a))
}
