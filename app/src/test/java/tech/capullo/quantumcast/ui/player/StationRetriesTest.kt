package tech.capullo.quantumcast.ui.player

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** The player's buffering timeout: a start that gets no audio fails this long after it. */
private const val LOAD_MS = 15_000L

/** A start that gets audio plays this long after it. */
private const val STARTUP_MS = 1_000L

/** Longer than every run of retries: what has not happened by then does not happen. */
private const val LONG_MS = 600_000L

@OptIn(ExperimentalCoroutinesApi::class)
class StationRetriesTest {
    private val scope = TestScope()
    private val station = FakeStation()
    private val retries = StationRetries(scope.backgroundScope, station) {}

    /**
     * A station and its player as the retries see them, in virtual time. A start that gets no
     * audio fails at the buffering timeout, also behind a pause; a start that gets audio plays;
     * a stopped player does neither. It keeps what the retries did to it.
     */
    private inner class FakeStation : StationRetries.Player {
        var silent = true
        var inRotation = false
        val retriesAt = mutableListOf<Long>()
        val tones = mutableListOf<Long>()
        var toneOn = false
        var stops = 0
        var skips = 0
        private var load: Job? = null

        /** The listener picks the station, or a rotation comes to it. */
        fun tap() {
            retries.onStart(resetFailures = true)
            start()
        }

        fun pause() = retries.onPause()

        /** Play: true when it had to start the station again. */
        fun play(): Boolean = retries.onResume().also { if (it) tap() }

        private fun start() {
            toneOn = false
            load?.cancel()
            load = scope.backgroundScope.launch {
                if (silent) {
                    delay(LOAD_MS)
                    retries.onFailure(inRotation)
                } else {
                    delay(STARTUP_MS)
                    retries.onPlaying()
                }
            }
        }

        override fun startAgain() {
            retriesAt += scope.currentTime
            retries.onStart(resetFailures = false)
            start()
        }

        override fun errorToneOn(durationMs: Long) {
            tones += durationMs
            toneOn = true
        }

        override fun errorToneOff() {
            toneOn = false
        }

        override fun stop() {
            stops++
            load?.cancel()
        }

        override fun skip() {
            skips++
        }
    }

    private fun until(ms: Long) {
        scope.advanceTimeBy(ms - scope.currentTime)
        scope.runCurrent()
    }

    private fun pass(ms: Long) = until(scope.currentTime + ms)

    @Test
    fun `a silent station is retried after a delay that doubles, then no more`() = scope.runTest {
        station.tap()
        until(LONG_MS)

        val delays = generateSequence(FIRST_RETRY_MS) { it * 2 }
            .take(RETRIES_BEFORE_GIVING_UP).map { minOf(it, LONGEST_RETRY_MS) }.toList()
        val starts = delays.runningFold(0L) { at, delay -> at + LOAD_MS + delay }.drop(1)
        assertEquals(starts, station.retriesAt)
        assertEquals(delays, station.tones)
        assertFalse(station.toneOn)

        // The count starts again with the end of the retries: when Play makes the player go on
        // and it fails once more, that failure gets a retry.
        retries.onFailure(inRotation = false)
        runCurrent()
        assertEquals(delays + FIRST_RETRY_MS, station.tones)
    }

    @Test
    fun `a station that played starts from the first delay again`() = scope.runTest {
        station.tap()
        // Two failures; the second retry gets audio.
        until(2 * LOAD_MS + FIRST_RETRY_MS + 1)
        station.silent = false
        pass(2 * FIRST_RETRY_MS + STARTUP_MS)
        assertEquals(2, station.retriesAt.size)

        retries.onFailure(inRotation = false)
        runCurrent()
        assertEquals(FIRST_RETRY_MS, station.tones.last())
    }

    @Test
    fun `a new start ends a waiting retry`() = scope.runTest {
        station.tap()
        until(LOAD_MS + FIRST_RETRY_MS / 2)
        station.tap()
        val second = currentTime

        until(second + LOAD_MS)
        assertEquals(emptyList<Long>(), station.retriesAt)
        pass(FIRST_RETRY_MS)
        assertEquals(listOf(second + LOAD_MS + FIRST_RETRY_MS), station.retriesAt)
    }

    @Test
    fun `a pause while a retry waits ends it, and Play starts the station again`() = scope.runTest {
        station.tap()
        // In the delay after the third failure (2 s and 4 s are over, 8 s run).
        until(3 * LOAD_MS + 3 * FIRST_RETRY_MS + FIRST_RETRY_MS)
        assertEquals(2, station.retriesAt.size)
        assertTrue(station.toneOn)

        station.pause()
        assertFalse(station.toneOn)
        assertEquals(1, station.stops)
        pass(LONG_MS)
        assertEquals(2, station.retriesAt.size)

        assertTrue(station.play())
        // Started by Play, it counts its failures from the beginning.
        pass(LOAD_MS)
        assertEquals(FIRST_RETRY_MS, station.tones.last())
    }

    @Test
    fun `a station that fails behind a pause is stopped, and Play starts it`() = scope.runTest {
        station.tap()
        until(5_000)
        station.pause()
        assertEquals(0, station.stops)

        until(LONG_MS)
        assertEquals(1, station.stops)
        assertEquals(emptyList<Long>(), station.retriesAt)
        assertEquals(emptyList<Long>(), station.tones)

        assertTrue(station.play())
    }

    @Test
    fun `a second pause keeps a station that failed behind the first`() = scope.runTest {
        station.tap()
        until(5_000)
        station.pause()
        until(LOAD_MS)
        station.pause()

        assertTrue(station.play())
    }

    @Test
    fun `a pause of a station that plays leaves the player, and Play goes on`() = scope.runTest {
        station.silent = false
        station.tap()
        until(12_000)
        station.pause()
        pass(20_000)
        assertEquals(0, station.stops)

        assertFalse(station.play())
        // The hold is gone: a failure is answered with a retry again.
        retries.onFailure(inRotation = false)
        runCurrent()
        assertEquals(listOf(FIRST_RETRY_MS), station.tones)
    }

    @Test
    fun `in a rotation the second failure in a row moves on to the next station`() = scope.runTest {
        station.inRotation = true
        station.tap()
        until(LONG_MS)

        assertEquals(ROTATION_FAILURES_BEFORE_SKIP - 1, station.retriesAt.size)
        assertEquals(List(station.retriesAt.size) { FIRST_RETRY_MS }, station.tones)
        assertEquals(1, station.skips)
        assertFalse(station.toneOn)

        // The skip starts the count again: a failure with no new start in between (a skip that
        // the rotation did not take) is a retry, not a second skip.
        retries.onFailure(inRotation = true)
        runCurrent()
        assertEquals(1, station.skips)
        assertTrue(station.toneOn)
    }
}
