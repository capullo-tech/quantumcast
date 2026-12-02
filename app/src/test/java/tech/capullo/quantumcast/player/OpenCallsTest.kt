package tech.capullo.quantumcast.player

import okhttp3.Request
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

class OpenCallsTest {
    private val openCalls = OpenCalls()
    private val client = playerHttpClient(openCalls)
    private val server = ServerSocket(0, 1, InetAddress.getLoopbackAddress())

    @After
    fun close() = server.close()

    /**
     * Answers one connection with [response] and then waits until the client closes it. The
     * result is the time from the response to that close.
     */
    private fun serveOnce(response: String): CompletableFuture<Long> {
        val closedAfterMs = CompletableFuture<Long>()
        thread(isDaemon = true) {
            server.accept().use { socket ->
                val request = socket.getInputStream().bufferedReader()
                while (request.readLine().isNotEmpty()) Unit
                socket.getOutputStream().apply {
                    write(response.toByteArray())
                    flush()
                }
                val answeredAt = System.nanoTime()
                // The close can arrive as a reset, which the read reports as an exception.
                runCatching { while (request.read() != -1) Unit }
                closedAfterMs.complete(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - answeredAt))
            }
        }
        return closedAfterMs
    }

    private fun request() = Request.Builder().url("http://127.0.0.1:${server.localPort}/stream").build()

    @Test
    fun `a stop ends a call whose body is being read`() {
        // A station that answers and then sends nothing: the read waits for the read timeout, 10 s.
        val closedAfterMs = serveOnce("HTTP/1.1 200 OK\r\nContent-Type: audio/mpeg\r\n\r\n")
        val body = client.newCall(request()).execute().body!!
        val read = CompletableFuture<Throwable?>()
        thread(isDaemon = true) {
            read.complete(runCatching { body.use { it.byteStream().read() } }.exceptionOrNull())
        }
        Thread.sleep(300) // the reader waits in the body by now
        assertEquals(1, openCalls.count)

        openCalls.cancelAll()

        assertTrue(read.get(2, TimeUnit.SECONDS) is IOException)
        assertTrue(closedAfterMs.get(2, TimeUnit.SECONDS) < 2_000)
        assertEquals(0, openCalls.count)
    }

    @Test
    fun `a call that ended is not kept`() {
        val closedAfterMs = serveOnce("HTTP/1.1 200 OK\r\nContent-Length: 4\r\nConnection: close\r\n\r\nabcd")
        client.newCall(request()).execute().use { assertEquals("abcd", it.body!!.string()) }
        closedAfterMs.get(2, TimeUnit.SECONDS)
        assertEquals(0, openCalls.count)
    }
}
