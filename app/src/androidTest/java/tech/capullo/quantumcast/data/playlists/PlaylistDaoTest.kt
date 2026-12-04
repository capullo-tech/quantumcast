package tech.capullo.quantumcast.data.playlists

import androidx.room.Room
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/** [PlaylistDao] against an in-memory database: the device's own SQLite, never the app's file. */
@RunWith(AndroidJUnit4::class)
class PlaylistDaoTest {
    private lateinit var db: PlaylistDatabase
    private lateinit var dao: PlaylistDao

    @Before
    fun open() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        db = Room.inMemoryDatabaseBuilder(context, PlaylistDatabase::class.java).build()
        dao = db.playlistDao()
    }

    @After
    fun close() = db.close()

    @Test
    fun aFirstDetectionStoresTheStationAndTheSong() = runBlocking {
        dao.record(station("s1", name = "Radio One"), track("Creep", at = 1_000), maxSongs = 0)

        val row = dao.history().first().single()
        assertEquals("Radio One", row.stationName)
        assertEquals("DE", row.stationCountryCode)
        assertEquals("Creep", row.track.title)
        assertEquals(1, row.track.detections)
        assertEquals(1_000, row.track.firstDetectedAt)
        assertEquals(1_000, row.track.lastDetectedAt)
    }

    @Test
    fun theSameSongAgainUpdatesItsRowAndMatchesTitleAndArtistWithoutCase() = runBlocking {
        dao.record(station("s1"), track("Creep", "Radiohead", at = 1_000), maxSongs = 0)
        val later = 1_000 + SAME_PLAY_GAP_MS + 1
        dao.record(station("s1"), track("CREEP", "radiohead", at = later, spotify = "https://open.spotify.com/track/x"), maxSongs = 0)
        // Within the gap of the last one: the same play.
        dao.record(station("s1"), track("creep", "RADIOHEAD", at = later + 1_000), maxSongs = 0)

        val row = dao.history().first().single().track
        assertEquals("Creep", row.title)
        assertEquals("Radiohead", row.artist)
        assertEquals(2, row.detections)
        assertEquals(1_000, row.firstDetectedAt)
        assertEquals(later + 1_000, row.lastDetectedAt)
        assertEquals("https://open.spotify.com/track/x", row.spotifyUrl)
    }

    @Test
    fun newStationMetadataUpdatesItsRowAndKeepsItsId() = runBlocking {
        dao.record(station("s1", name = "Old name"), track("A", at = 1_000), maxSongs = 0)
        val id = dao.stationByKey("s1")!!.id
        dao.record(station("s1", name = "New name"), track("B", at = 2_000), maxSongs = 0)

        val playlist = dao.playlists().first().single()
        assertEquals(id, playlist.station.id)
        assertEquals("New name", playlist.station.name)
        assertEquals(2, playlist.trackCount)
    }

    @Test
    fun playlistsCountSongsAndVideoLinksNewestUpdateFirst() = runBlocking {
        dao.record(station("s1"), track("A", at = 100, youtube = "https://www.youtube.com/watch?v=dQw4w9WgXcQ"), maxSongs = 0)
        dao.record(station("s1"), track("B", at = 300, youtube = "https://www.youtube.com/results?search_query=B"), maxSongs = 0)
        dao.record(station("s2"), track("C", at = 200, youtube = "https://youtu.be/dQw4w9WgXcQ"), maxSongs = 0)

        val playlists = dao.playlists().first()
        assertEquals(listOf("s1", "s2"), playlists.map { it.station.stationKey })
        assertEquals(listOf(2, 1), playlists.map { it.trackCount })
        assertEquals(listOf(1, 1), playlists.map { it.youtubeCount })
        assertEquals(listOf(300L, 200L), playlists.map { it.updatedAt })
    }

    @Test
    fun tracksAreOneStationsSongsAndHistoryIsAllLastDetectedFirst() = runBlocking {
        dao.record(station("s1"), track("A", at = 100), maxSongs = 0)
        dao.record(station("s2"), track("B", at = 200), maxSongs = 0)
        dao.record(station("s1"), track("C", at = 300), maxSongs = 0)
        // The same song on another station is its own row.
        dao.record(station("s2"), track("A", at = 400), maxSongs = 0)

        val s1 = dao.stationByKey("s1")!!.id
        assertEquals(listOf("C", "A"), dao.tracks(s1).first().map { it.track.title })
        assertEquals(listOf("A", "C", "B", "A"), dao.history().first().map { it.track.title })
    }

    @Test
    fun theCapKeepsTheNewestSongsAcrossStationsAndDropsEmptiedStations() = runBlocking {
        dao.record(station("s1"), track("A", at = 100), maxSongs = 2)
        dao.record(station("s2"), track("B", at = 200), maxSongs = 2)
        dao.record(station("s1"), track("C", at = 300), maxSongs = 2)
        assertEquals(listOf("C", "B"), dao.history().first().map { it.track.title })

        dao.record(station("s3"), track("D", at = 400), maxSongs = 2)
        assertEquals(listOf("D", "C"), dao.history().first().map { it.track.title })
        assertNull("s2 lost its only song", dao.stationByKey("s2"))
        assertEquals(listOf("s3", "s1"), dao.playlists().first().map { it.station.stationKey })
    }

    @Test
    fun noCapKeepsEverySong() = runBlocking {
        repeat(5) { dao.record(station("s1"), track("T$it", at = 100L + it), maxSongs = 0) }
        assertEquals(5, dao.history().first().size)
    }

    @Test
    fun deletingAStationsLastSongDropsTheStation() = runBlocking {
        dao.record(station("s1"), track("A", at = 100), maxSongs = 0)
        dao.record(station("s1"), track("B", at = 200), maxSongs = 0)
        val s1 = dao.stationByKey("s1")!!.id
        val (b, a) = dao.tracks(s1).first().map { it.track.id }

        dao.deleteTrack(b)
        assertEquals(listOf("A"), dao.tracks(s1).first().map { it.track.title })
        dao.deleteTrack(a)
        assertNull(dao.stationByKey("s1"))
        assertEquals(emptyList<StationPlaylist>(), dao.playlists().first())
    }

    @Test
    fun deletePlaylistRemovesTheStationAndOnlyItsSongs() = runBlocking {
        dao.record(station("s1"), track("A", at = 100), maxSongs = 0)
        dao.record(station("s2"), track("B", at = 200), maxSongs = 0)

        dao.deletePlaylist(dao.stationByKey("s1")!!.id)
        assertNull(dao.stationByKey("s1"))
        assertEquals(listOf("B"), dao.history().first().map { it.track.title })
    }

    @Test
    fun clearRemovesEverything() = runBlocking {
        dao.record(station("s1"), track("A", at = 100), maxSongs = 0)
        dao.record(station("s2"), track("B", at = 200), maxSongs = 0)

        dao.clear()
        assertEquals(emptyList<DetectedTrack>(), dao.history().first())
        assertNull(dao.stationByKey("s1"))
        assertNull(dao.stationByKey("s2"))
    }
}

internal fun station(key: String, name: String = key) = PlaylistStationEntity(
    stationKey = key,
    name = name,
    country = "Germany",
    countryCode = "DE",
    favicon = "",
    streamUrl = "http://example.com/$key",
    tags = "",
    codec = "MP3",
    bitrate = 128,
)

internal fun track(
    title: String,
    artist: String = "Artist",
    at: Long,
    youtube: String = "",
    spotify: String = "",
    apple: String = "",
) = PlaylistTrackEntity(
    stationId = 0,
    title = title,
    artist = artist,
    artworkUrl = "",
    youtubeUrl = youtube,
    spotifyUrl = spotify,
    appleMusicUrl = apple,
    firstDetectedAt = at,
    lastDetectedAt = at,
    detections = 1,
)
