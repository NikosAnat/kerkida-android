package app.kerkida.data.net

import app.kerkida.data.DataException
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * Keeps requests well under the source's limit: a steady pace, a cap per minute,
 * and a full stop after the source answers "too many requests".
 *
 * The pace is a token bucket: up to [burst] requests may leave together (a screen opening needs
 * them all at once), after that one more every [minGapMs]. With burst = 1 it is a plain minimum gap.
 */
class RateLimiter(
    // The service blocked about 12 calls in 35 seconds, but accepted steady calls 9 seconds apart.
    private val minGapMs: Long = 6_000,
    private val maxPerMinute: Int = 10,
    private val maxWaitMs: Long = 60_000,
    private val burst: Int = 1,
    private val now: () -> Long = System::currentTimeMillis,
) {
    private val mutex = Mutex()
    private val recent = ArrayDeque<Long>()
    private var tokens = burst.toDouble()
    private var refilledAt = Long.MIN_VALUE

    @Volatile
    private var blockedUntil = 0L

    suspend fun acquire() {
        val requestedAt = now()
        mutex.withLock {
            while (true) {
                val time = now()
                throwIfCoolingDown(time)
                while (recent.isNotEmpty() && time - recent.first() >= WINDOW_MS) recent.removeFirst()
                refill(time)

                val paceWait = if (tokens >= 1.0) 0L else ((1.0 - tokens) * minGapMs).toLong().coerceAtLeast(1)
                val windowWait = if (recent.size >= maxPerMinute) WINDOW_MS - (time - recent.first()) else 0L
                val wait = maxOf(paceWait, windowWait, 0L)
                if (wait == 0L) {
                    tokens -= 1.0
                    recent.addLast(time)
                    return
                }
                if (time + wait - requestedAt > maxWaitMs) {
                    throw DataException.RateLimited((wait / 1000).coerceAtLeast(1))
                }
                delay(wait)
            }
        }
    }

    private fun refill(time: Long) {
        if (refilledAt == Long.MIN_VALUE || minGapMs <= 0) {
            if (minGapMs <= 0) tokens = burst.toDouble()
            refilledAt = time
            return
        }
        tokens = minOf(burst.toDouble(), tokens + (time - refilledAt).toDouble() / minGapMs)
        refilledAt = time
    }

    fun coolDown(seconds: Long) {
        blockedUntil = maxOf(blockedUntil, now() + seconds * 1000)
    }

    private fun throwIfCoolingDown(time: Long) {
        val remaining = blockedUntil - time
        if (remaining > 0) throw DataException.RateLimited((remaining / 1000).coerceAtLeast(1))
    }

    private companion object {
        const val WINDOW_MS = 60_000L
    }
}
