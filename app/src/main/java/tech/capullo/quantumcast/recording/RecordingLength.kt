package tech.capullo.quantumcast.recording

import android.content.Context
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.util.Log
import kotlin.math.roundToInt

/**
 * The bitrate of a finished recording, taken from the file: for a recording that got none while
 * it was written (see [RecordingRepository.measureLengths]). The platform reads the length, and
 * [OggLength] that of an Ogg file, so this works for a file of the app's own folder and for a
 * document of a picked one.
 */
internal object RecordingLength {
    private const val TAG = "RecordingLength"

    /**
     * The average kbit/s over the whole file, the number that gives the file's length back from
     * its size ([RecordingFile.durationSeconds]). Null when the length cannot be told.
     */
    fun kbps(context: Context, file: RecordingFile): Int? {
        // A native FLAC recording has no sample count, and so no length, until this fills it in.
        if (file.name.endsWith(".flac", ignoreCase = true)) {
            FlacFrames.fixTotalSamples(context, file.uri)
        }
        // Ogg: not the platform's length, which is the position of the last page (AOSP
        // OggExtractor, android-11.0.0_r1: `getTimeUsOfGranule(lastGranulePosition)`). In a
        // recording of a live stream that position counts from the start of the station's stream,
        // not of the file, so the length would be hours for a file of minutes. The app's own walk
        // counts from the file's first audio page.
        val ogg = file.name.endsWith(".ogg", ignoreCase = true)
        val ms = (if (ogg) OggLength.ms(context, file.uri) else durationMs(context, file.uri))
            ?: return null
        val kbps = kbps(file.size, ms)
        Log.i(TAG, "${file.name}: $ms ms in ${file.size} B, ${kbps ?: 0} kbit/s")
        return kbps
    }

    /** Bits per millisecond are kbit/s. Null when it rounds to 0: 0 in [RecMeta] means unknown. */
    fun kbps(bytes: Long, ms: Long): Int? = (bytes * 8.0 / ms).roundToInt().takeIf { it > 0 }

    /**
     * [index] with the bitrates in [measured] (file name to kbit/s). A bitrate that is already
     * there stays: the recorder's own, written since the file was read. A file the index does not
     * name gets an entry only in the app's own folder ([ownFolder]): in a picked folder the index
     * says which files are ours, and rotation deletes what it names.
     */
    fun merged(
        index: Map<String, RecMeta>,
        measured: Map<String, Int>,
        ownFolder: Boolean,
    ): Map<String, RecMeta> = index + measured.mapNotNull { (name, kbps) ->
        val meta = index[name] ?: RecMeta().takeIf { ownFolder }
        meta?.takeIf { it.kbps == 0 }?.let { name to it.copy(kbps = kbps) }
    }

    private fun durationMs(context: Context, uri: Uri): Long? {
        val retriever = MediaMetadataRetriever()
        return try {
            retriever.setDataSource(context, uri)
            retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)
                ?.toLongOrNull()?.takeIf { it > 0 }
        } catch (e: RuntimeException) {
            // What the retriever throws for a file it cannot open or parse.
            Log.w(TAG, "no length from $uri", e)
            null
        } finally {
            runCatching { retriever.release() }
        }
    }
}
