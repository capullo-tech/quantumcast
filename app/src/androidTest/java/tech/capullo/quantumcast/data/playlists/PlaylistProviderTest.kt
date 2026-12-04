package tech.capullo.quantumcast.data.playlists

import android.content.ContentValues
import android.database.Cursor
import android.net.Uri
import androidx.room.Room
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import tech.capullo.quantumcast.data.playlists.PlaylistContract.Playlists
import tech.capullo.quantumcast.data.playlists.PlaylistContract.Tracks

/**
 * [PlaylistProvider]'s SQL against an in-memory database on the device's own SQLite (API 23's
 * is the oldest the app meets). Not covered here: the manifest's read permission and the
 * notification URI, which need the provider's real database.
 */
@RunWith(AndroidJUnit4::class)
class PlaylistProviderTest {
    private lateinit var db: PlaylistDatabase
    private val provider = PlaylistProvider()

    private val watch = "https://www.youtube.com/watch?v=dQw4w9WgXcQ"
    private val short = "https://www.youtube.com/shorts/dQw4w9WgXcQ"
    private val search = "https://www.youtube.com/results?search_query=x"

    @Before
    fun open() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        db = Room.inMemoryDatabaseBuilder(context, PlaylistDatabase::class.java).build()
        val dao = db.playlistDao()
        dao.record(station("s1", name = "One"), track("A", at = 100, youtube = watch), maxSongs = 0)
        dao.record(station("s2", name = "Two"), track("B", at = 200, youtube = search, spotify = "https://open.spotify.com/track/b"), maxSongs = 0)
        dao.record(station("s1", name = "One"), track("C", at = 300, youtube = short, apple = "https://music.apple.com/c"), maxSongs = 0)
    }

    @After
    fun close() = db.close()

    private fun id(key: String) = runBlocking { db.playlistDao().stationByKey(key)!!.id }

    private fun query(uri: Uri, projection: Array<String>? = null): List<Map<String, Any?>> = db.openHelper.readableDatabase.query(provider.queryFor(uri, projection)).use { it.rows() }

    private fun Cursor.rows(): List<Map<String, Any?>> = buildList {
        while (moveToNext()) {
            add(
                columnNames.withIndex().associate { (i, name) ->
                    name to when (getType(i)) {
                        Cursor.FIELD_TYPE_NULL -> null
                        Cursor.FIELD_TYPE_INTEGER -> getLong(i)
                        else -> getString(i)
                    }
                },
            )
        }
    }

    private fun tracksWithLink(link: String) = PlaylistContract.TRACKS_URI.buildUpon().appendQueryParameter(PlaylistContract.PARAM_LINK, link).build()

    @Test
    fun playlistsCarryEveryContractColumnInOrderNewestUpdateFirst() {
        val cursor = db.openHelper.readableDatabase.query(provider.queryFor(PlaylistContract.PLAYLISTS_URI, null))
        cursor.use { assertEquals(Playlists.COLUMNS, it.columnNames.toList()) }

        val rows = query(PlaylistContract.PLAYLISTS_URI)
        assertEquals(listOf("s1", "s2"), rows.map { it[Playlists.STATION_KEY] })
        assertEquals(listOf("One", "Two"), rows.map { it[Playlists.NAME] })
        assertEquals(listOf(2L, 1L), rows.map { it[Playlists.TRACK_COUNT] })
        assertEquals(listOf(2L, 0L), rows.map { it[Playlists.YOUTUBE_COUNT] })
        assertEquals(listOf(300L, 200L), rows.map { it[Playlists.UPDATED_AT] })
    }

    @Test
    fun onePlaylistByIdAndNoneForAnUnknownId() {
        val rows = query(PlaylistContract.playlistUri(id("s2")))
        assertEquals(listOf("Two"), rows.map { it[Playlists.NAME] })
        assertEquals(emptyList<Map<String, Any?>>(), query(PlaylistContract.playlistUri(9_999)))
    }

    @Test
    fun aPlaylistsTracksAreOnlyThatStationsLastDetectedFirst() {
        val cursor = db.openHelper.readableDatabase.query(provider.queryFor(PlaylistContract.tracksUri(id("s1")), null))
        cursor.use { assertEquals(Tracks.COLUMNS, it.columnNames.toList()) }

        val rows = query(PlaylistContract.tracksUri(id("s1")))
        assertEquals(listOf("C", "A"), rows.map { it[Tracks.TITLE] })
        assertEquals(listOf("One", "One"), rows.map { it[Tracks.STATION_NAME] })
        assertEquals(listOf(id("s1"), id("s1")), rows.map { it[Tracks.PLAYLIST_ID] })
    }

    @Test
    fun allTracksLastDetectedFirst() {
        assertEquals(listOf("C", "B", "A"), query(PlaylistContract.TRACKS_URI).map { it[Tracks.TITLE] })
    }

    @Test
    fun theLinkParameterKeepsOnlyTracksWithThatKindOfLink() {
        assertEquals(listOf("C", "A"), query(tracksWithLink(PlaylistContract.LINK_YOUTUBE)).map { it[Tracks.TITLE] })
        assertEquals(listOf("B"), query(tracksWithLink(PlaylistContract.LINK_SPOTIFY)).map { it[Tracks.TITLE] })
        assertEquals(listOf("C"), query(tracksWithLink(PlaylistContract.LINK_APPLE_MUSIC)).map { it[Tracks.TITLE] })
        val inPlaylist = PlaylistContract.tracksUri(id("s1")).buildUpon()
            .appendQueryParameter(PlaylistContract.PARAM_LINK, PlaylistContract.LINK_APPLE_MUSIC).build()
        assertEquals(listOf("C"), query(inPlaylist).map { it[Tracks.TITLE] })
        assertThrows(IllegalArgumentException::class.java) { provider.queryFor(tracksWithLink("deezer"), null) }
    }

    @Test
    fun aProjectionSelectsThoseColumnsAndTheOrderStillAppliesToAColumnLeftOut() {
        val rows = query(PlaylistContract.TRACKS_URI, arrayOf(Tracks.TITLE))
        assertEquals(listOf(listOf(Tracks.TITLE)), rows.map { it.keys.toList() }.distinct())
        assertEquals(listOf("C", "B", "A"), rows.map { it[Tracks.TITLE] })
    }

    @Test
    fun columnsOutsideTheContractAreRefused() {
        val uri = PlaylistContract.TRACKS_URI
        assertThrows(IllegalArgumentException::class.java) { provider.queryFor(uri, arrayOf("stationKey")) }
        assertThrows(IllegalArgumentException::class.java) { provider.queryFor(uri, arrayOf("title FROM playlist_track --")) }
        assertThrows(IllegalArgumentException::class.java) { provider.queryFor(uri, emptyArray()) }
        // A playlist column on a track URI.
        assertThrows(IllegalArgumentException::class.java) { provider.queryFor(uri, arrayOf(Playlists.TRACK_COUNT)) }
    }

    @Test
    fun unknownUrisAreRefused() {
        val unknown = listOf(
            Uri.parse("content://${PlaylistContract.AUTHORITY}/stations"),
            Uri.parse("content://${PlaylistContract.AUTHORITY}/playlists/abc"),
            Uri.parse("content://other.authority/playlists"),
        )
        for (uri in unknown) {
            assertThrows(uri.toString(), IllegalArgumentException::class.java) { provider.queryFor(uri, null) }
            assertThrows(uri.toString(), IllegalArgumentException::class.java) { provider.getType(uri) }
        }
    }

    @Test
    fun typesPerUri() {
        assertEquals(PlaylistContract.MIME_PLAYLIST_DIR, provider.getType(PlaylistContract.PLAYLISTS_URI))
        assertEquals(PlaylistContract.MIME_PLAYLIST_ITEM, provider.getType(PlaylistContract.playlistUri(1)))
        assertEquals(PlaylistContract.MIME_TRACK_DIR, provider.getType(PlaylistContract.TRACKS_URI))
        assertEquals(PlaylistContract.MIME_TRACK_DIR, provider.getType(PlaylistContract.tracksUri(1)))
    }

    @Test
    fun writesAreRefused() {
        val uri = PlaylistContract.TRACKS_URI
        assertThrows(UnsupportedOperationException::class.java) { provider.insert(uri, ContentValues()) }
        assertThrows(UnsupportedOperationException::class.java) { provider.update(uri, ContentValues(), null, null) }
        assertThrows(UnsupportedOperationException::class.java) { provider.delete(uri, null, null) }
    }
}
