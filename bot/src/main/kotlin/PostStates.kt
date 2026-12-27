import dev.inmo.tgbotapi.types.MessageId
import dev.inmo.tgbotapi.types.message.content.MessageContent
import kotlinx.coroutines.sync.Mutex
import java.time.Duration
import java.time.Instant
import java.util.concurrent.ConcurrentHashMap

// How long after a post an edit that drops our tags is answered, and how often: no edit loop.
private val REAPPLY_WINDOW: Duration = Duration.ofMinutes(2)
private const val MAX_REAPPLIES = 2

// Longer than any lookup, so the newest text is still there when it ends.
private val KEEP_FOR: Duration = Duration.ofMinutes(10)

/** What is known about the channel's recent posts, by the id of the message that carries the text. */
internal class PostStates {
    /** Our edit of a post: the hashtags it put there, and how to make it again on newer content. */
    class Applied(val hashtags: String, val edit: suspend (MessageContent) -> Boolean)

    class State(val seenAt: Instant) {
        /** Held around our edits and around taking in someone else's; guards the fields below. */
        val mutex = Mutex()
        var latest: MessageContent? = null
        var applied: Applied? = null
        var reapplies = 0
    }

    private val states = ConcurrentHashMap<MessageId, State>()

    fun get(messageId: MessageId, now: Instant = Instant.now()): State {
        states.values.removeIf { Duration.between(it.seenAt, now) > KEEP_FOR }
        return states.computeIfAbsent(messageId) { State(now) }
    }
}

/** Whether an edited post, [age] after we first saw it, has lost our tags and should get them back. */
internal fun shouldReapply(text: String, hashtags: String, age: Duration, reapplies: Int): Boolean =
    age <= REAPPLY_WINDOW && reapplies < MAX_REAPPLIES && !text.contains(hashtags.trim())
