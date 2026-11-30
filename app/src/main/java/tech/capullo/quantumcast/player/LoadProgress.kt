package tech.capullo.quantumcast.player

/**
 * Tells how long a station that is starting has made no progress, for the buffering timeout of
 * [PlaybackService].
 *
 * Bytes are progress only while a connection gets further than every earlier connection of the
 * same start. ExoPlayer opens a new connection after each read timeout, and a server that sends
 * its first bytes again and then goes quiet would otherwise look alive for as long as ExoPlayer
 * retries.
 *
 * [onConnection] and [onBytes] are called on ExoPlayer's loading thread, [restart] and [quietMs]
 * by the service. A value that one thread writes while the other reads is off by one read at
 * most, which the timeout does not notice.
 */
internal class LoadProgress(private val nowMs: () -> Long) {
    @Volatile
    private var lastProgressAtMs = 0L

    @Volatile
    private var connectionBytes = 0L

    @Volatile
    private var mostBytes = 0L

    /** A new start: nothing is loaded yet, and the quiet time counts from now. */
    fun restart() {
        connectionBytes = 0
        mostBytes = 0
        lastProgressAtMs = nowMs()
    }

    fun onConnection() {
        connectionBytes = 0
    }

    fun onBytes(count: Int) {
        val bytes = connectionBytes + count
        connectionBytes = bytes
        if (bytes > mostBytes) {
            mostBytes = bytes
            lastProgressAtMs = nowMs()
        }
    }

    fun quietMs(): Long = nowMs() - lastProgressAtMs
}
