package tech.capullo.quantumcast.recording

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * An Ogg recording of a live station: header pages, then audio pages whose granule position counts
 * from the start of the station's stream. Pages are built here; the repo holds no audio files.
 */
class OggLengthTest {

    private val opus = 48_000L

    /** A position deep in a station's stream, as the first audio page of a recording has it. */
    private val live = 2_808_076_352L

    private fun le(size: Int, fill: ByteBuffer.() -> Unit): ByteArray {
        val buf = ByteBuffer.allocate(size).order(ByteOrder.LITTLE_ENDIAN)
        return buf.apply(fill).array()
    }

    private fun opusHead() = "OpusHead".toByteArray() +
        le(11) { put(1).put(2).putShort(312).putInt(44_100).putShort(0).put(0) }

    private fun vorbisId(rate: Int) = byteArrayOf(1) + "vorbis".toByteArray() +
        le(23) {
            putInt(0).put(2).putInt(rate)
            putInt(0).putInt(128_000).putInt(0).put(0xB8.toByte()).put(1)
        }

    /** Ogg FLAC's first packet: mapping header, "fLaC", STREAMINFO with [rate] at its byte 10. */
    private fun flacId(rate: Int): ByteArray {
        val info = ByteArray(34)
        info[0] = 0x10
        info[2] = 0x10
        info[10] = (rate shr 12).toByte()
        info[11] = (rate shr 4).toByte()
        info[12] = ((rate and 0x0F) shl 4 or 0x02).toByte()
        return byteArrayOf(0x7F) + "FLAC".toByteArray() + byteArrayOf(1, 0, 0, 1) +
            "fLaC".toByteArray() + byteArrayOf(0, 0, 0, 34) + info
    }

    private fun page(
        serial: Int,
        granule: Long,
        bos: Boolean = false,
        body: ByteArray = ByteArray(700),
    ): ByteArray {
        val full = ByteArray(body.size / 255) { 0xFF.toByte() }
        val lacing = full + byteArrayOf((body.size % 255).toByte())
        val head = le(27) {
            put("OggS".toByteArray()).put(0).put(if (bos) 2 else 0).putLong(granule).putInt(serial)
            putInt(0).putInt(0).put(lacing.size.toByte())
        }
        return head + lacing + body
    }

    /** One logical stream: BOS page, comment page, then audio pages ending at [granules]. */
    private fun stream(serial: Int, id: ByteArray, granules: List<Long>): ByteArray {
        val headers = page(serial, 0, bos = true, body = id) + page(serial, 0)
        return granules.fold(headers) { file, g -> file + page(serial, g) }
    }

    /** Audio pages of 1 s each, the first ending at [first]. */
    private fun seconds(
        first: Long,
        count: Int,
        rate: Long = opus,
    ): List<Long> = List(count) { first + it * rate }

    private fun ms(file: ByteArray): Long? = OggLength.walk(file.size.toLong()) { buf, at ->
        if (at >= file.size) {
            -1
        } else {
            val n = minOf(buf.remaining().toLong(), file.size - at).toInt()
            buf.put(file, at.toInt(), n)
            n
        }
    }.ms

    @Test
    fun `a recording that starts in a live stream has the file's length, not the stream's`() {
        assertEquals(9_000L, ms(stream(1, opusHead(), seconds(live, 10))))
    }

    @Test
    fun `a chain of songs adds up the songs across the granule restart`() {
        val file = stream(1, opusHead(), seconds(live, 5)) + stream(2, opusHead(), seconds(960, 3))
        assertEquals(4_000L + 2_000L, ms(file))
    }

    @Test
    fun `the gap of a reconnect is not recorded time, under the same serial too`() {
        val later = live + 600 * opus
        val file = stream(7, opusHead(), seconds(live, 5)) +
            stream(7, opusHead(), seconds(later, 3))
        assertEquals(4_000L + 2_000L, ms(file))
    }

    @Test
    fun `a page cut by a kill does not count`() {
        val file = stream(1, opusHead(), seconds(live, 5)) + page(1, live + 5 * opus).copyOf(400)
        assertEquals(4_000L, ms(file))
    }

    @Test
    fun `a page cut by a reconnect does not hide the stream that follows it`() {
        val cut = page(1, live + 5 * opus).copyOf(400)
        val later = live + 600 * opus
        val file = stream(1, opusHead(), seconds(live, 5)) + cut +
            stream(1, opusHead(), seconds(later, 3))
        assertEquals(4_000L + 2_000L, ms(file))
    }

    @Test
    fun `an unknown codec gives no length`() {
        assertNull(ms(stream(1, "Speex   ".toByteArray() + ByteArray(72), seconds(live, 5))))
    }

    @Test
    fun `Ogg FLAC counts in the rate of its STREAMINFO`() {
        val rate = 44_100L
        assertEquals(4_000L, ms(stream(1, flacId(44_100), seconds(63_288_750_080L, 5, rate))))
    }

    @Test
    fun `Vorbis counts in the rate of its identification header`() {
        val rate = 32_000L
        assertEquals(4_000L, ms(stream(1, vorbisId(32_000), seconds(live, 5, rate))))
    }
}
