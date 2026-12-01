package tech.capullo.quantumcast.recording

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * A bitrate measured from a file goes into the index that rotation obeys: in a picked folder it
 * deletes the files the index names. So a measured bitrate may fill an entry in, and must not
 * make one there, nor replace what the recorder measured.
 */
class RecordingLengthTest {

    private val futura = RecMeta(station = "Radio Futura", favicon = "f.png", startedAt = 1_794L)
    private val a = mapOf("a.mp3" to 96)
    private val b = mapOf("b.mp3" to 96)

    @Test
    fun `the bitrate is the file's average`() {
        // 47.7 s of 96 kbit/s MP3: the Radio Futura file of the OnePlus 3.
        assertEquals(96, RecordingLength.kbps(bytes = 572_933, ms = 47_700))
    }

    @Test
    fun `a length that makes the bitrate round to nothing gives none`() {
        assertNull(RecordingLength.kbps(bytes = 120_000, ms = 3 * 24 * 3600 * 1000L))
    }

    @Test
    fun `an entry without a bitrate gets it and keeps the rest`() {
        val merged = RecordingLength.merged(mapOf("a.mp3" to futura), a, ownFolder = false)
        assertEquals(mapOf("a.mp3" to futura.copy(kbps = 96)), merged)
    }

    @Test
    fun `the recorder's bitrate is not replaced`() {
        val index = mapOf("a.mp3" to futura.copy(kbps = 128))
        assertEquals(index, RecordingLength.merged(index, a, ownFolder = true))
    }

    @Test
    fun `a file the index does not name gets an entry in the app's own folder only`() {
        val index = mapOf("a.mp3" to futura.copy(kbps = 128))
        val own = RecordingLength.merged(index, b, ownFolder = true)
        assertEquals(index + ("b.mp3" to RecMeta(kbps = 96)), own)
        assertEquals(index, RecordingLength.merged(index, b, ownFolder = false))
    }
}
