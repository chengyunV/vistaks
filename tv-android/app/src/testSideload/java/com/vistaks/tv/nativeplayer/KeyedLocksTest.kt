package com.vistaks.tv.nativeplayer

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread

/** ADR-0117 §3: the lookup ahead and the video's own load share one lookup; other videos never wait. */
class KeyedLocksTest {

    @Test
    fun theSameKeyRunsOneAtATimeAndTheSecondSeesTheFirstsWork() {
        val locks = KeyedLocks()
        val cache = HashMap<String, String>()
        val lookups = AtomicInteger(0)
        val firstInside = CountDownLatch(1)
        val letFirstFinish = CountDownLatch(1)
        val resolve = { key: String, hold: Boolean ->
            locks.withKey(key) {
                synchronized(cache) { cache[key] }?.let { return@withKey it }
                lookups.incrementAndGet()
                if (hold) {
                    firstInside.countDown()
                    assertTrue(letFirstFinish.await(5, TimeUnit.SECONDS))
                }
                "streams-of-$key".also { synchronized(cache) { cache[key] = it } }
            }
        }
        var ahead = ""
        var own = ""
        val preload = thread { ahead = resolve("video|2160|60|false", true) }
        assertTrue(firstInside.await(5, TimeUnit.SECONDS))
        val load = thread { own = resolve("video|2160|60|false", false) }
        Thread.sleep(100) // the load is waiting on the key now
        assertEquals(1, lookups.get())
        letFirstFinish.countDown()
        preload.join(5000)
        load.join(5000)
        assertEquals("streams-of-video|2160|60|false", ahead)
        assertEquals(ahead, own)
        assertEquals("the video was looked up once", 1, lookups.get())
        assertEquals("nothing is kept per video once everybody left", 0, locks.size())
    }

    @Test
    fun anotherKeyDoesNotWait() {
        val locks = KeyedLocks()
        val inside = CountDownLatch(1)
        val release = CountDownLatch(1)
        val slow = thread {
            locks.withKey("next-video") {
                inside.countDown()
                release.await(5, TimeUnit.SECONDS)
            }
        }
        assertTrue(inside.await(5, TimeUnit.SECONDS))
        val started = System.nanoTime()
        val answer = locks.withKey("another-video") { "at once" }
        val waitedMs = (System.nanoTime() - started) / 1_000_000
        assertEquals("at once", answer)
        assertTrue("a different video never waits for a lookup ahead ($waitedMs ms)", waitedMs < 200)
        release.countDown()
        slow.join(5000)
        assertEquals(0, locks.size())
    }

    @Test
    fun aWaiterThatWentStaleGivesUp() {
        val locks = KeyedLocks()
        val inside = CountDownLatch(1)
        val release = CountDownLatch(1)
        val holder = thread {
            locks.withKey("video") {
                inside.countDown()
                release.await(5, TimeUnit.SECONDS)
            }
        }
        assertTrue(inside.await(5, TimeUnit.SECONDS))
        var stale = false
        val giveUpSoon = thread { Thread.sleep(120); stale = true }
        try {
            locks.withKey("video", pollMs = 20, stale = { stale }) { "never" }
            fail("a load the page replaced must not sit behind the lookup")
        } catch (_: StaleResolveException) {
            // expected
        }
        giveUpSoon.join(5000)
        release.countDown()
        holder.join(5000)
        assertEquals(0, locks.size())
    }

    @Test
    fun aFailingLookupFreesTheKey() {
        val locks = KeyedLocks()
        try {
            locks.withKey("video") { throw IllegalStateException("extraction failed") }
        } catch (_: IllegalStateException) {
            // expected
        }
        assertEquals(0, locks.size())
        assertEquals("the video's own load can ask again", "again", locks.withKey("video") { "again" })
    }
}
