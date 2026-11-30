package tech.capullo.quantumcast.player

import org.junit.Assert.assertEquals
import org.junit.Test

class LoadProgressTest {
    private var now = 1_000L
    private val progress = LoadProgress { now }.apply { restart() }

    @Test
    fun `a slow stream that keeps sending is never quiet for long`() {
        progress.onConnection()
        repeat(40) {
            now += 1_000
            progress.onBytes(1_280)
        }
        assertEquals(0, progress.quietMs())
    }

    @Test
    fun `no byte at all counts from the start`() {
        progress.onConnection()
        now += 15_000
        assertEquals(15_000, progress.quietMs())
    }

    @Test
    fun `a reconnect that sends the same first bytes again is not progress`() {
        progress.onConnection()
        progress.onBytes(4_096)
        // The read times out, ExoPlayer connects again, and the server sends the same burst.
        now += 11_000
        progress.onConnection()
        progress.onBytes(4_096)
        assertEquals(11_000, progress.quietMs())
    }

    @Test
    fun `a reconnect that gets further than the first connection is progress`() {
        progress.onConnection()
        progress.onBytes(4_096)
        now += 11_000
        progress.onConnection()
        progress.onBytes(4_096)
        progress.onBytes(1)
        assertEquals(0, progress.quietMs())
    }

    @Test
    fun `a new start forgets the bytes of the start before it`() {
        progress.onConnection()
        progress.onBytes(500_000)
        now += 20_000
        progress.restart()
        now += 3_000
        progress.onConnection()
        progress.onBytes(1_000)
        assertEquals(0, progress.quietMs())
    }
}
