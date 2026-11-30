package tech.capullo.quantumcast.recording

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.time.LocalDateTime

/**
 * After an index reset the file name is all that tells a recording from a user's own file in a
 * picked folder, and rotation deletes what gets adopted. So the names RecordingStore gives must
 * be recognised, and nothing looser.
 */
class RecordingNameTest {

    private val start = LocalDateTime.of(2026, 11, 28, 9, 30)

    private fun created(station: String) = RecordingStore.baseName(station, start)

    @Test
    fun `a name the store creates gives its station back`() {
        for (station in listOf("RPR1. Sommerhits", "Radio Futura - 91.1 FM", "Top_40", "Canal 2026-01-01_0000")) {
            assertEquals(station, RecordingStore.stationFromName(created(station) + ".mp3"))
        }
    }

    @Test
    fun `a second file of the same minute is still that station's`() {
        assertEquals("Top_40", RecordingStore.stationFromName(created("Top_40") + "_2.aac"))
        assertEquals("Top_40", RecordingStore.stationFromName(created("Top_40") + " (1).aac"))
    }

    @Test
    fun `other files in the folder are not recordings`() {
        for (name in listOf(
            "song.mp3",
            "holiday_2026-11-28.mp3",
            "mix_2026-11-28_0930_final.mp3",
            "mix_2026-11-28_09300.mp3",
            "_2026-11-28_0930.mp3",
            created("Top_40"),
        )) {
            assertNull(name, RecordingStore.stationFromName(name))
        }
    }
}
