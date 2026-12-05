package com.vistaks.tv.nativeplayer

import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantLock

/**
 * One lock per key, kept only while somebody works under that key (ADR-0117 §3).
 *
 * The stream lookup of one video can now be asked twice at nearly the same moment: ahead of time
 * for the video that plays next ([NativePlayerHost.preload]) and by that video's own load. Under
 * this lock the second asker waits for the first and then reads its answer from the cache, so the
 * lookup runs once. Different videos never wait for each other.
 *
 * A waiter asks [stale] every [pollMs]: a load the page already replaced gives up
 * ([StaleResolveException]) instead of sitting behind a lookup nobody wants any more.
 */
internal class KeyedLocks {
    private class Entry {
        val lock = ReentrantLock()
        var users = 0
    }

    private val entries = HashMap<String, Entry>()

    @Throws(StaleResolveException::class)
    fun <T> withKey(key: String, pollMs: Long = 250L, stale: () -> Boolean = { false }, block: () -> T): T {
        val entry = synchronized(entries) { entries.getOrPut(key) { Entry() }.also { it.users += 1 } }
        try {
            while (!entry.lock.tryLock(pollMs, TimeUnit.MILLISECONDS)) {
                if (stale()) throw StaleResolveException()
            }
            try {
                return block()
            } finally {
                entry.lock.unlock()
            }
        } finally {
            synchronized(entries) {
                entry.users -= 1
                if (entry.users == 0) entries.remove(key)
            }
        }
    }

    /** Keys somebody holds or waits for right now (0 when idle: nothing is kept per video). */
    fun size(): Int = synchronized(entries) { entries.size }
}
