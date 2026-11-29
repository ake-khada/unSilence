package com.unsilence.app.data.blossom

import java.util.concurrent.TimeUnit
import javax.inject.Inject
import javax.inject.Singleton

/** A completed image request can update only the session in which it started. */
@Singleton
class FeedAvatarFailures @Inject constructor() {
    @Volatile internal var session = Window()
        private set

    internal fun clear() { session = Window() }

    internal class Window(
        private val capacity: Int = 256,
        private val now: () -> Long = System::nanoTime,
    ) {
        private val gone = LinkedHashMap<String, String>()
        // In dispatch order. A full hour of reservations must survive URL changes and eviction.
        private val attempts = LinkedHashMap<String, Long>()
        private val hour = TimeUnit.HOURS.toNanos(1)

        @Synchronized fun recordGone(author: String, url: String) {
            gone.remove(author)
            gone[author] = url
            if (gone.size > capacity) gone.remove(gone.keys.first())
        }

        @Synchronized fun recordAvailable(author: String, url: String) {
            gone.remove(author, url)
        }

        @Synchronized fun eligiblePicture(author: String): String? {
            val url = gone[author] ?: return null
            val time = now()
            while (attempts.isNotEmpty() && time - attempts.values.first() >= hour) {
                attempts.remove(attempts.keys.first())
            }
            return url.takeIf { author !in attempts && attempts.size < capacity }
        }

        /** Called synchronously by the relay batch, after ordinary relay deduplication. */
        @Synchronized fun reserve(author: String, picture: String): Boolean {
            if (eligiblePicture(author) != picture) return false
            attempts[author] = now()
            return true
        }
    }
}
