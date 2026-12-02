package tech.capullo.quantumcast.player

import okhttp3.Call
import okhttp3.ConnectionSpec
import okhttp3.EventListener
import okhttp3.OkHttpClient
import okhttp3.Protocol
import java.io.IOException
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

/**
 * The player's HTTP calls that are open, so that a stop can end them at once.
 *
 * Stopping and releasing ExoPlayer does not end a read that waits for a byte. With the platform's
 * HTTP stack the connection of a silent station stayed until its read timeout of 10 s, whatever
 * stopped the player (OnePlus 3, 2026-12-02: 5.2 s past the stop). An OkHttp call can be
 * cancelled from another thread, and that closes its socket.
 *
 * The client's own `dispatcher.cancelAll()` does not reach these calls: the dispatcher knows a
 * call until the response headers are in, and a station's call spends its life after that, in
 * the body. Here a call stays from its start to its end, and it ends when its body is closed.
 */
internal class OpenCalls : EventListener() {
    private val calls: MutableSet<Call> = Collections.newSetFromMap(ConcurrentHashMap())

    val count: Int get() = calls.size

    override fun callStart(call: Call) {
        calls += call
    }

    override fun callEnd(call: Call) {
        calls -= call
    }

    override fun callFailed(call: Call, ioe: IOException) {
        calls -= call
    }

    /** Ends every open call: its reader gets an [IOException] and the connection is closed. */
    fun cancelAll() = calls.forEach { it.cancel() }
}

/**
 * The HTTP client of the player. Its calls are in [openCalls].
 *
 * Kept as close to the platform stack it replaces as OkHttp allows: HTTP/1.1 only, the TLS
 * versions below 1.2 still offered (a station's server can be old), and the two timeouts that
 * the buffering timeout of [PlaybackService] is built around. Redirects between http and https
 * are followed, which is OkHttp's default.
 */
internal fun playerHttpClient(openCalls: OpenCalls): OkHttpClient = OkHttpClient.Builder()
    .connectTimeout(10, TimeUnit.SECONDS)
    .readTimeout(10, TimeUnit.SECONDS)
    .protocols(listOf(Protocol.HTTP_1_1))
    .connectionSpecs(listOf(ConnectionSpec.COMPATIBLE_TLS, ConnectionSpec.CLEARTEXT))
    .eventListener(openCalls)
    .build()
