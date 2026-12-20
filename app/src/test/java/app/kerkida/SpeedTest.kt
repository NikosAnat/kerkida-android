package app.kerkida

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import app.kerkida.data.DataException
import app.kerkida.data.espn.EspnProvider
import app.kerkida.data.net.CachedHttpClient
import app.kerkida.data.net.RateLimiter
import app.kerkida.data.net.ResponseCache
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.IOException
import java.nio.file.Files
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneOffset
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

/** v1.1: faster and steadier loading. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class SpeedTest {
    private var time = Instant.parse("2026-12-20T10:00:00Z").toEpochMilli()
    private val calls = ConcurrentHashMap<String, AtomicInteger>()
    private var answer: (String) -> Response.Builder = { _ -> ok("{}") }

    private fun ok(body: String) = Response.Builder().code(200).message("OK").body(body.toResponseBody(JSON))

    private fun http(limiter: RateLimiter = RateLimiter(minGapMs = 0, maxPerMinute = 10_000, now = { time })) = CachedHttpClient(
        http = OkHttpClient.Builder().addInterceptor { chain ->
            val url = chain.request().url.toString()
            calls.getOrPut(url) { AtomicInteger() }.incrementAndGet()
            answer(url).request(chain.request()).protocol(Protocol.HTTP_1_1).build()
        }.build(),
        cache = ResponseCache(Files.createTempDirectory("kerkida-speed").toFile()),
        limiter = limiter,
        now = { time },
        retryDelayMs = 1,
    )

    private fun count(part: String) = calls.filterKeys { part in it }.values.sumOf { it.get() }

    // ------------------------------------------------------------------ rate limiter

    @Test
    fun aBurstLeavesTogetherThenTheStepPaceApplies() = runTest {
        var now = 0L
        val limiter = RateLimiter(minGapMs = 1_000, maxPerMinute = 100, maxWaitMs = 10, burst = 5, now = { now })
        repeat(5) { limiter.acquire() }
        var waited = false
        try {
            limiter.acquire()
        } catch (_: DataException.RateLimited) {
            waited = true
        }
        assertTrue("The sixth one has to wait for the pace", waited)
        now += 1_000
        limiter.acquire()
        now += 10_000
        repeat(5) { limiter.acquire() } // the bucket filled up again, but never past five
    }

    @Test
    fun aBurstStillRespectsThePerMinuteCap() = runTest {
        val now = 0L
        val limiter = RateLimiter(minGapMs = 0, maxPerMinute = 3, maxWaitMs = 10, burst = 30, now = { now })
        repeat(3) { limiter.acquire() }
        var capped = false
        try {
            limiter.acquire()
        } catch (_: DataException.RateLimited) {
            capped = true
        }
        assertTrue(capped)
    }

    // ------------------------------------------------------------------ client

    @Test
    fun aPassingServerErrorIsTriedOnceMore() = runTest {
        var first = true
        answer = { _ -> if (first) Response.Builder().code(503).message("busy").body("".toResponseBody(JSON)).also { first = false } else ok("fine") }
        assertEquals("fine", http().get("https://x.test/a", 1_000).body)
        assertEquals(2, count("/a"))
    }

    @Test
    fun aDroppedConnectionIsTriedOnceMore() = runTest {
        var first = true
        val client = CachedHttpClient(
            http = OkHttpClient.Builder().addInterceptor { chain ->
                calls.getOrPut("drop") { AtomicInteger() }.incrementAndGet()
                if (first) {
                    first = false
                    throw IOException("reset")
                }
                ok("back").request(chain.request()).protocol(Protocol.HTTP_1_1).build()
            }.build(),
            cache = ResponseCache(Files.createTempDirectory("kerkida-speed").toFile()),
            limiter = RateLimiter(minGapMs = 0, maxPerMinute = 100, now = { time }),
            now = { time },
            retryDelayMs = 1,
        )
        assertEquals("back", client.get("https://x.test/b", 1_000).body)
        assertEquals(2, count("drop"))
    }

    @Test
    fun notFoundIsNotTriedAgain() = runTest {
        answer = { _ -> Response.Builder().code(404).message("no").body("".toResponseBody(JSON)) }
        var notFound = false
        try {
            http().get("https://x.test/c", 1_000)
        } catch (_: DataException.NotFound) {
            notFound = true
        }
        assertTrue(notFound)
        assertEquals(1, count("/c"))
    }

    @Test
    fun peekGivesTheSavedAnswerWithoutTheNetwork() = runTest {
        answer = { _ -> ok("saved") }
        val client = http()
        assertNull(client.peek("https://x.test/d"))
        client.get("https://x.test/d", 1_000)
        time += 3_600_000
        assertEquals("saved", client.peek("https://x.test/d")?.body)
        assertEquals("Peeking never downloads", 1, count("/d"))
    }

    @Test
    fun manySmallAnswersStayInMemoryAndBigOnesDoNotPushOutEverything() = runTest {
        val dir = Files.createTempDirectory("kerkida-mem").toFile()
        val cache = ResponseCache(dir, maxMemoryChars = 1_000)
        repeat(150) { cache.put("k$it", "x".repeat(5), it.toLong()) }
        dir.listFiles()?.forEach { it.delete() } // only memory can answer now
        assertNotNull("The 48-answer limit is gone", cache.get("k0"))
        cache.put("big", "y".repeat(900), 1)
        assertNotNull(cache.get("big"))
        assertNotNull(cache.get("k149"))
    }

    // ------------------------------------------------------------------ football day

    private fun event(id: String, at: String, state: String, name: String) = """
        {"id":"$id","date":"$at","competitions":[{"date":"$at",
        "status":{"displayClock":"0'","type":{"name":"$name","state":"$state","description":"d"}},
        "competitors":[{"homeAway":"home","score":"1","team":{"id":"1","displayName":"Home"}},
                       {"homeAway":"away","score":"0","team":{"id":"2","displayName":"Away"}}]}]}
    """.trimIndent()

    private fun board(vararg events: String) = """{"leagues":[{"name":"L"}],"events":[${events.joinToString(",")}]}"""

    private fun espnDay(previousBoard: String) {
        answer = { url ->
            when {
                "dates=20261219" in url -> ok(previousBoard)
                "dates=20261220" in url -> ok(board(event("7", "2026-12-20T17:30Z", "pre", "STATUS_SCHEDULED")))
                else -> ok(board())
            }
        }
    }

    private fun provider(client: CachedHttpClient) = EspnProvider(
        ApplicationProvider.getApplicationContext<Application>(),
        client,
        clock = { Instant.ofEpochMilli(time) },
        zone = { ZoneOffset.UTC },
    )

    @Test
    fun yesterdaysBoardIsNotReadAgainWhileAllItsGamesAreOver() = runTest {
        espnDay(board(event("1", "2026-12-19T19:00Z", "post", "STATUS_FULL_TIME")))
        val espn = provider(http())
        val today = LocalDate.parse("2026-12-20")
        espn.matchDay(today, emptyList(), false).toList()
        val leagues = count("dates=20261220")
        assertEquals(leagues, count("dates=20261219"))

        time += 60_000 // past the 25-second life of today's list
        espn.matchDay(today, emptyList(), false).toList()
        assertEquals("Today's boards are read again", 2 * leagues, count("dates=20261220"))
        assertEquals("Yesterday's quiet boards are not", leagues, count("dates=20261219"))

        espn.matchDay(today, emptyList(), refresh = true).toList()
        assertEquals("Not even when pulled to refresh", leagues, count("dates=20261219"))
    }

    @Test
    fun yesterdaysBoardIsReadAgainWhileItHoldsOneOfTodaysGames() = runTest {
        // A game shortly after midnight sits on ESPN's previous day but belongs to today here.
        espnDay(board(event("2", "2026-12-20T00:30Z", "in", "STATUS_IN_PROGRESS")))
        val espn = provider(http())
        val today = LocalDate.parse("2026-12-20")
        espn.matchDay(today, emptyList(), false).toList()
        val leagues = count("dates=20261220")
        time += 60_000
        espn.matchDay(today, emptyList(), false).toList()
        assertEquals(2 * leagues, count("dates=20261219"))
    }

    @Test
    fun theSavedListShowsAtOnceThenTheFreshOneReplacesIt() = runTest {
        espnDay(board(event("1", "2026-12-19T19:00Z", "post", "STATUS_FULL_TIME")))
        val espn = provider(http())
        val today = LocalDate.parse("2026-12-20")
        espn.matchDay(today, emptyList(), false).toList()
        time += 60_000
        val before = calls.values.sumOf { it.get() }
        val steps = espn.matchDay(today, emptyList(), false).toList()
        val first = steps.first()
        assertTrue("The first list comes from the saved copy", first.matches.isNotEmpty())
        assertEquals("Nothing counted as fresh yet", 0, first.loadedSources)
        assertFalse(first.isComplete)
        assertFalse("A saved copy is not an offline notice", first.isStale)
        assertTrue(calls.values.sumOf { it.get() } > before)
        val last = steps.last()
        assertTrue(last.isComplete)
        assertEquals(first.matches.map { it.id }, last.matches.map { it.id })
    }

    @Test
    fun aPullToRefreshDoesNotShowTheSavedCopyFirst() = runTest {
        espnDay(board())
        val espn = provider(http())
        val today = LocalDate.parse("2026-12-20")
        espn.matchDay(today, emptyList(), false).toList()
        time += 60_000
        val steps = espn.matchDay(today, emptyList(), refresh = true).toList()
        assertTrue(steps.first().loadedSources + steps.first().failedSources > 0)
    }

    private companion object {
        val JSON = "application/json".toMediaType()
    }
}
