package tech.capullo.quantumcast.ui.player

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import tech.capullo.audio.player.DeviceSilence
import tech.capullo.audio.snapcast.Snapclient.ConnectionState.CONNECTED
import tech.capullo.audio.snapcast.Snapclient.ConnectionState.ERROR
import tech.capullo.audio.snapcast.Snapclient.ConnectionState.STARTING
import tech.capullo.audio.ui.DeviceSilenceText

class LocalClientTextTest {

    private val host = "192.168.1.20"
    private val broadcaster = ""

    private val playing = PlayerState(isPlaying = true, localClient = CONNECTED)
    private val earphonesOut = DeviceSilence.Status(
        hold = DeviceSilence.Hold.SILENT,
        cause = DeviceSilence.Cause.OUTPUT_DISCONNECTED,
    )

    @Test
    fun `a join says whether the station is heard, not only that it was joined`() {
        assertEquals("Connecting to $host…", LocalClientText.joinTitle(host, STARTING))
        assertEquals("Listening to $host", LocalClientText.joinTitle(host, CONNECTED))
        assertEquals("Can't reach $host", LocalClientText.joinTitle(host, ERROR))
    }

    @Test
    fun `a join with its client stopped still names the station`() {
        assertEquals("Listening to $host", LocalClientText.joinTitle(host, null))
    }

    @Test
    fun `a phone that plays its station has no line`() {
        assertNull(LocalClientText.silentLine(playing, broadcaster))
        assertNull(LocalClientText.silentLine(playing, host))
        assertNull(LocalClientText.barLine(playing, broadcaster))
        assertNull(LocalClientText.barLine(playing, host))
    }

    @Test
    fun `another app has the speaker while the station plays for the others`() {
        val stopped = playing.copy(localClient = null, focusLost = true)
        assertEquals(LocalClientText.OTHER_APP, LocalClientText.silentLine(stopped, broadcaster))
        assertEquals(LocalClientText.OTHER_APP, LocalClientText.silentLine(stopped, host))
        assertEquals(LocalClientText.OTHER_APP, LocalClientText.barLine(stopped, broadcaster))
    }

    @Test
    fun `a paused station is not silent because of another app`() {
        val paused = PlayerState(isPlaying = false, localClient = null, focusLost = true)
        assertNull(LocalClientText.silentLine(paused, broadcaster))
        assertNull(LocalClientText.barLine(paused, host))
    }

    @Test
    fun `the earphones line stays the reason when another app plays afterwards`() {
        val both = playing.copy(localClient = null, focusLost = true, silence = earphonesOut)
        val earphones = DeviceSilenceText.silentLine(DeviceSilence.Cause.OUTPUT_DISCONNECTED)
        assertEquals(earphones, LocalClientText.silentLine(both, broadcaster))
        assertEquals(earphones, LocalClientText.barLine(both, host))
    }

    @Test
    fun `the earphones line does not wait for the station to play`() {
        val paused = PlayerState(isPlaying = false, silence = earphonesOut)
        assertEquals(
            DeviceSilenceText.silentLine(DeviceSilence.Cause.OUTPUT_DISCONNECTED),
            LocalClientText.silentLine(paused, broadcaster),
        )
    }

    @Test
    fun `a broadcaster whose own client lost the broadcast says that it reconnects`() {
        val cutOff = playing.copy(localClient = ERROR)
        assertEquals(LocalClientText.RECONNECTING, LocalClientText.silentLine(cutOff, broadcaster))
        assertEquals(LocalClientText.RECONNECTING, LocalClientText.barLine(cutOff, broadcaster))
        assertNull(LocalClientText.silentLine(cutOff.copy(isPlaying = false), broadcaster))
    }

    @Test
    fun `a broadcaster's client that starts has no line`() {
        val starting = playing.copy(localClient = STARTING)
        assertNull(LocalClientText.silentLine(starting, broadcaster))
        assertNull(LocalClientText.barLine(starting, broadcaster))
    }

    @Test
    fun `a joined phone's failed client is in the title and on the bar, not in the silent line`() {
        val cutOff = playing.copy(localClient = ERROR)
        assertNull(LocalClientText.silentLine(cutOff, host))
        assertEquals("Can't reach $host", LocalClientText.barLine(cutOff, host))
        // The stream's last word was "paused": the join has failed all the same.
        assertEquals("Can't reach $host", LocalClientText.barLine(cutOff.copy(isPlaying = false), host))
    }

    @Test
    fun `the bar says that a join is still connecting`() {
        val joining = PlayerState(isPlaying = false, localClient = STARTING)
        assertEquals("Connecting to $host…", LocalClientText.barLine(joining, host))
    }
}
