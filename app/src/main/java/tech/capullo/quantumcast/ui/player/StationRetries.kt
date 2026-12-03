package tech.capullo.quantumcast.ui.player

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * Delay before a failed station is started again the first time, and the length of the error
 * tone that fills it. The delay doubles with each failure in a row. In a rotation it is the one
 * delay there is. Chosen with the first version of the app (fd89581, 2026-07-05); no measurement
 * is recorded for it. Shorter, and a station that drops for a moment is asked again before its
 * server is back; longer, and the listener waits in the error tone.
 */
internal const val FIRST_RETRY_MS = 2_000L

/**
 * The longest delay between two starts. With doubling from [FIRST_RETRY_MS] it only cuts the
 * fifth delay (32 s to 30 s). Chosen with the first version of the app, not measured.
 */
internal const val LONGEST_RETRY_MS = 30_000L

/**
 * Retries of a station outside a rotation; the failure after the last one ends them. With a
 * station that fails at the 15 s buffering timeout that is 6 starts in 150 s. Chosen with the
 * first version of the app, not measured.
 */
internal const val RETRIES_BEFORE_GIVING_UP = 5

/**
 * In a rotation, the failure in a row that moves on to the next station. 2 gives a station one
 * retry, so a dead station holds the rotation for two loads and no longer. Chosen with the first
 * version of the app, not measured.
 */
internal const val ROTATION_FAILURES_BEFORE_SKIP = 2

/**
 * What a station failure leads to, and what a pause holds back. A station that fails is started
 * again after a delay that doubles with each failure in a row, with the error tone in between; in
 * a rotation the second failure in a row moves on to the next station. A pause holds all of that:
 * no retry starts the station again behind it, and Play then starts it again.
 *
 * No Android type, so the rules run in a unit test in virtual time (`StationRetriesTest`). All
 * calls come on the thread of [scope]; nothing here is synchronized.
 */
internal class StationRetries(
    private val scope: CoroutineScope,
    private val player: Player,
    private val warn: (String) -> Unit,
) {
    /** What the retries do to the player; [RadioViewModel] gives the real one. */
    interface Player {
        /**
         * Starts the current station again. Like every start it is reported with [onStart], here
         * with `resetFailures = false`: the count must go on to the skip and to the end of the
         * retries.
         */
        fun startAgain()

        fun errorToneOn(durationMs: Long)

        fun errorToneOff()

        /** Stops the station's player. The broadcast and the station's name stay. */
        fun stop()

        /** In a rotation: on to the next station. */
        fun skip()
    }

    /**
     * What a pause holds back. [PAUSED]: a station that fails starts no retry. [FAILED]: the
     * station failed during the pause, or the pause cancelled its retry. Its player is stopped
     * then (a station that failed by the buffering timeout still has one that loads), so there
     * is nothing to resume and Play starts the station again.
     */
    private enum class Hold { NONE, PAUSED, FAILED }

    private var hold = Hold.NONE
    private var failures = 0
    private var retryJob: Job? = null

    /**
     * A station, or a recording, is started. A retry of the same station passes
     * `resetFailures = false`: when every retry set the count to zero, the skip after
     * [ROTATION_FAILURES_BEFORE_SKIP] failures was never reached and a dead station (an empty
     * body ends at once) was retried without end.
     */
    fun onStart(resetFailures: Boolean) {
        if (resetFailures) failures = 0
        retryJob?.cancel()
        hold = Hold.NONE
    }

    /** The station sends audio. */
    fun onPlaying() {
        failures = 0
        retryJob?.cancel()
    }

    /** A pause, from the app or from outside it. A waiting retry ends, and its station's player. */
    fun onPause() {
        hold = if (retryJob?.isActive == true || hold == Hold.FAILED) Hold.FAILED else Hold.PAUSED
        retryJob?.cancel()
        player.errorToneOff()
        if (hold == Hold.FAILED) player.stop()
    }

    /**
     * Play after a pause. True: the station failed behind the pause and has to be started again.
     * False: the player is where the pause left it and can go on.
     */
    fun onResume(): Boolean {
        val failed = hold == Hold.FAILED
        hold = Hold.NONE
        return failed
    }

    /** The station failed: no data in time, an error of the player, or the end of the stream. */
    fun onFailure(inRotation: Boolean) {
        warn("Station error - rotation=$inRotation consecutive=$failures")
        retryJob?.cancel()

        if (hold != Hold.NONE) {
            warn("Station failed while paused - no retry, Play starts it again")
            hold = Hold.FAILED
            player.stop()
            return
        }

        failures++
        if (inRotation) {
            if (failures >= ROTATION_FAILURES_BEFORE_SKIP) {
                failures = 0
                player.errorToneOff()
                player.skip()
                return
            }
            retryAfter(FIRST_RETRY_MS)
            return
        }

        if (failures > RETRIES_BEFORE_GIVING_UP) {
            warn("Too many consecutive errors - giving up")
            failures = 0
            player.errorToneOff()
            return
        }
        val delayMs = minOf(FIRST_RETRY_MS * (1L shl (failures - 1)), LONGEST_RETRY_MS)
        warn("Retrying in ${delayMs}ms (attempt $failures)")
        retryAfter(delayMs)
    }

    private fun retryAfter(delayMs: Long) {
        retryJob = scope.launch {
            player.errorToneOn(delayMs)
            delay(delayMs)
            player.startAgain()
        }
    }
}
