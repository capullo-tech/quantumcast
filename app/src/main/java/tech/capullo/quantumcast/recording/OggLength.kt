package tech.capullo.quantumcast.recording

import android.content.Context
import android.net.Uri
import android.util.Log
import java.io.FileInputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * The recorded length of an Ogg recording, from its pages. A page's granule position counts from
 * the start of the station's stream, not of the file, and one file holds several streams: one per
 * song, and one more after each reconnect of the recorder (whose gap is not recorded time). Each
 * starts with a BOS page, so a span runs from one BOS page to the next and the length is the sum of
 * the spans' (last - first audio granule) at the span's sample rate. Each span loses its first
 * audio page's own duration (under a second); the length is kept as a whole kbit/s, which does
 * not hold a second either.
 *
 * Only page headers and segment tables are read (an hour of FLAC is ~440 MB). The one body read is
 * the start of a BOS page's first packet, for the sample rate.
 */
internal object OggLength {
    private const val TAG = "OggLength"

    /** A page header up to and including its segment count (RFC 3533 section 6). */
    private const val HEADER = 27

    /** A header with the longest segment table, 255 lacing values: one read gets any header. */
    private const val HEADER_MAX = HEADER + 255

    /**
     * Bytes of a BOS page's first packet that hold the sample rate of every codec read here. Ogg
     * FLAC needs the most: its 20-bit rate ends in byte 29 (9-byte mapping header, "fLaC", 4-byte
     * block header, then STREAMINFO with the rate at its byte 10). Vorbis needs 16, Opus 8.
     */
    private const val ID_PREFIX = 30

    /**
     * Bytes read at a time when looking for the next "OggS" after garbage or a cut page. A guess
     * that sets only how many reads a resync takes: it holds the longest page (65 307 B), so
     * rescanning a cut page's body takes one read. Below 4 the pattern cannot fit and no resync
     * ever finds a page.
     */
    private const val SCAN_CHUNK = 64 * 1024

    /** Opus counts granules in 48 kHz whatever the input rate (RFC 7845 section 4). */
    private const val OPUS_RATE = 48_000

    /** What [walk] found. [ms] is null when it cannot tell; [spans] and [pages] are for the log. */
    class Walk(val ms: Long?, val spans: Int, val pages: Int)

    private class Page(
        val start: Long,
        val body: Long,
        val end: Long,
        val bos: Boolean,
        val granule: Long,
        val serial: Int,
    )

    private class Span(val serial: Int, val rate: Int?) {
        var first = -1L
        var last = -1L

        fun add(granule: Long) {
            // Header pages carry 0 (RFC 7845 section 3, Vorbis I A.2, Ogg FLAC mapping) and a page
            // on which no packet ends -1: neither is a position in the audio.
            if (granule <= 0) return
            if (first < 0) first = granule
            last = granule
        }

        fun ms(): Long = if (first < 0 || rate == null) 0 else (last - first) * 1000 / rate
    }

    /** [walk] over a file of the app's folder or a picked document; null when it cannot tell. */
    fun ms(context: Context, uri: Uri): Long? = runCatching {
        context.contentResolver.openFileDescriptor(uri, "r")?.use { pfd ->
            // Not closed itself: that would close pfd's fd.
            val ch = FileInputStream(pfd.fileDescriptor).channel
            val walk = walk(ch.size()) { buf, at -> ch.read(buf, at) }
            Log.i(TAG, "$uri: ${walk.pages} pages, ${walk.spans} spans, ${walk.ms} ms")
            walk.ms
        }
    }.onFailure { Log.w(TAG, "$uri: ${it.message}") }.getOrNull()

    /** The recorded length of the Ogg file of [size] bytes behind the positional [read]. */
    fun walk(size: Long, read: (ByteBuffer, Long) -> Int): Walk {
        val head = ByteBuffer.allocate(HEADER_MAX).order(ByteOrder.LITTLE_ENDIAN)
        val scan = ByteBuffer.allocate(SCAN_CHUNK)
        val spans = mutableListOf<Span>()
        var pages = 0
        var pending: Page? = null
        var pos = 0L
        while (true) {
            val page = if (pos < size) page(head, pos, read) else null
            // A page counts once the next one starts where its length says, or the file ends
            // there: a page cut by a kill or a reconnect claims bytes that are not its own.
            val done = pending?.takeIf { page != null || pos == size }
            if (done != null) {
                pages++
                if (done.bos) {
                    // Also for a known serial: after a reconnect the granule jumps over the gap.
                    spans += Span(done.serial, rate(done, read))
                } else {
                    spans.lastOrNull()?.takeIf { it.serial == done.serial }?.add(done.granule)
                }
            }
            when {
                page != null -> {
                    pending = page
                    pos = page.end
                }
                pos == size -> break
                else -> {
                    // No page where the last one said: it was cut or corrupt, and what follows a
                    // cut (the BOS page of a reconnect) starts inside its claimed body. Or garbage.
                    pos = find((pending?.start ?: pos) + 1, size, scan, read) ?: break
                    pending = null
                }
            }
        }
        val ms = if (spans.any { it.rate == null }) null else spans.sumOf { it.ms() }
        return Walk(ms?.takeIf { it > 0 }, spans.size, pages)
    }

    /** The page header at [at], or null if there is none. */
    private fun page(head: ByteBuffer, at: Long, read: (ByteBuffer, Long) -> Int): Page? {
        head.clear()
        val n = readFully(head, at, read)
        val h = head.array()
        if (n < HEADER || String(h, 0, 4, Charsets.ISO_8859_1) != "OggS") return null
        // Version 0 and only the 3 defined flags: fewer "OggS" in audio data taken for a page.
        if (h[4].toInt() != 0 || (h[5].toInt() and 0xF8) != 0) return null
        val segments = h[26].toInt() and 0xFF
        if (n < HEADER + segments) return null
        var bodySize = 0L
        for (i in HEADER until HEADER + segments) bodySize += h[i].toInt() and 0xFF
        val body = at + HEADER + segments
        return Page(
            start = at,
            body = body,
            end = body + bodySize,
            bos = (h[5].toInt() and 0x02) != 0,
            granule = head.getLong(6),
            serial = head.getInt(14),
        )
    }

    /** The sample rate of the codec whose first packet starts [bos]; null for one not read here. */
    private fun rate(bos: Page, read: (ByteBuffer, Long) -> Int): Int? {
        val prefix = ByteBuffer.allocate(minOf(ID_PREFIX.toLong(), bos.end - bos.body).toInt())
            .order(ByteOrder.LITTLE_ENDIAN)
        val n = readFully(prefix, bos.body, read)
        val b = prefix.array()
        val id = String(b, 0, n, Charsets.ISO_8859_1)
        val rate = when {
            id.startsWith("OpusHead") -> OPUS_RATE
            id.startsWith("\u0001vorbis") && n >= 16 -> prefix.getInt(12)
            id.startsWith("\u007FFLAC") && id.startsWith("fLaC", 9) && n >= ID_PREFIX ->
                ((b[27].toInt() and 0xFF) shl 12) or ((b[28].toInt() and 0xFF) shl 4) or
                    ((b[29].toInt() and 0xFF) shr 4)
            else -> null
        }
        return rate?.takeIf { it > 0 }
    }

    /** The position of the next "OggS" from [from] on, or null if there is none. */
    private fun find(
        from: Long,
        size: Long,
        scan: ByteBuffer,
        read: (ByteBuffer, Long) -> Int,
    ): Long? {
        var at = from
        while (at + 4 <= size) {
            scan.clear()
            val n = readFully(scan, at, read)
            val b = scan.array()
            for (i in 0..n - 4) {
                if (b[i] == 'O'.code.toByte() && b[i + 1] == 'g'.code.toByte() &&
                    b[i + 2] == 'g'.code.toByte() && b[i + 3] == 'S'.code.toByte()
                ) {
                    return at + i
                }
            }
            if (n < SCAN_CHUNK) return null
            // Keep the last 3 bytes: a pattern across the boundary of two reads.
            at += n - 3
        }
        return null
    }

    /** Fills [buf] from [at] on, short only at the end of the file; the count read. */
    private fun readFully(buf: ByteBuffer, at: Long, read: (ByteBuffer, Long) -> Int): Int {
        while (buf.hasRemaining()) {
            if (read(buf, at + buf.position()) <= 0) break
        }
        return buf.position()
    }
}
