package tech.capullo.quantumcast.recording

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.util.Log
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.MutablePreferences
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.floatPreferencesKey
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import tech.capullo.quantumcast.data.settings.RESET_NOTICE
import tech.capullo.quantumcast.data.settings.defaultsOnReadError
import tech.capullo.quantumcast.data.settings.editOrLog
import tech.capullo.quantumcast.data.settings.replaceCorruptStore
import javax.inject.Inject
import javax.inject.Singleton

private const val RECORDING_STORE = "recording"

private val Context.recordingStore: DataStore<Preferences> by preferencesDataStore(
    name = RECORDING_STORE,
    corruptionHandler = replaceCorruptStore(RECORDING_STORE),
)

/** What we know about a recording file. Its presence in the index is also the ownership mark rotation obeys. */
@Serializable
data class RecMeta(
    /**
     * Measured while recording, or from the finished file when that left none (0 = unknown /
     * still recording).
     */
    val kbps: Int = 0,
    val station: String = "",
    val favicon: String = "",
    val startedAt: Long = 0,
)

/** Where playback of a recording stopped, and when (smart rewind measures the gap from [savedAt]). */
@Serializable
data class ResumePoint(val posMs: Long, val savedAt: Long)

data class RecordingPrefs(
    /** 0 = no cap. */
    val capMb: Int = DEFAULT_CAP_MB,
    /** Persisted SAF tree URI; empty = the app's own folder. */
    val folderUri: String = "",
    val schedules: List<Schedule> = emptyList(),
    val index: Map<String, RecMeta> = emptyMap(),
    /** file name → resume point. */
    val resume: Map<String, ResumePoint> = emptyMap(),
    /** schedule id → occurrence start (epoch ms) last started. Prevents double starts. */
    val lastStarted: Map<String, Long> = emptyMap(),
    val lastMissed: Map<String, Long> = emptyMap(),
    /** Pending schedule self-test (station + alarm time), null/0 when none. */
    val test: RecStation? = null,
    val testAt: Long = 0,
    /** Process that armed the test; a wake-up in the same process proves nothing. */
    val testPid: Int = 0,
    /** The one-time "this phone needs auto start" warning was shown. */
    val oemWarned: Boolean = false,
    // --- playback of recordings ---
    val skipSeconds: Int = 5,
    val smartRewind: Boolean = true,
    val smartRewindLimitSeconds: Int = 30,
    val pitchCorrection: Boolean = true,
    /** Current speed, shared by all recordings. */
    val speed: Float = 1f,
    /** Last non-1× speed; long-press play toggles 1× ⇄ this. */
    val customSpeed: Float = 1.5f,
    /**
     * The recording file was corrupt and has been replaced by the defaults; true until the user
     * has been told (see [replaceCorruptStore]).
     */
    val resetNotice: Boolean = false,
) {
    val treeUri: Uri? get() = folderUri.takeIf { it.isNotEmpty() }?.let(Uri::parse)

    companion object {
        const val DEFAULT_CAP_MB = 1024

        /** Choices for both the skip interval and the smart rewind limit, in seconds. */
        val INTERVAL_CHOICES = listOf(2, 5, 10, 15, 20, 30, 45, 60, 90, 120, 180, 240, 300)

        fun intervalLabel(s: Int): String = when {
            s < 60 -> "$s s"
            s % 60 == 0 -> "${s / 60} min"
            else -> "${s / 60} min ${s % 60} s"
        }
    }
}

/**
 * Single source of truth for recording: persisted prefs (cap, folder, schedules, file index,
 * resume points, playback options) and the in-memory set of recordings in progress, shared by
 * RecordingService, the scheduler, the player and the UI (same process).
 */
@Singleton
class RecordingRepository @Inject constructor(@ApplicationContext private val context: Context) {

    private val json = Json { ignoreUnknownKeys = true }

    private object Keys {
        val CAP_MB = intPreferencesKey("cap_mb")
        val FOLDER = stringPreferencesKey("folder_uri")
        val SCHEDULES = stringPreferencesKey("schedules")
        val FILES = stringPreferencesKey("files")
        val RESUME = stringPreferencesKey("resume")
        val LAST_STARTED = stringPreferencesKey("last_started")
        val LAST_MISSED = stringPreferencesKey("last_missed")
        val TEST = stringPreferencesKey("test_station")
        val TEST_AT = longPreferencesKey("test_at")
        val OEM_WARNED = booleanPreferencesKey("oem_warned")
        val TEST_PID = intPreferencesKey("test_pid")
        val SKIP_SECONDS = intPreferencesKey("skip_seconds")
        val SMART_REWIND = booleanPreferencesKey("smart_rewind")
        val SMART_REWIND_LIMIT = intPreferencesKey("smart_rewind_limit")
        val PITCH_CORRECTION = booleanPreferencesKey("pitch_correction")
        val SPEED = floatPreferencesKey("speed")
        val CUSTOM_SPEED = floatPreferencesKey("custom_speed")
    }

    private inline fun <reified T> Preferences.decode(key: Preferences.Key<String>, default: T): T = this[key]?.let { runCatching { json.decodeFromString<T>(it) }.getOrNull() } ?: default

    val prefs: Flow<RecordingPrefs> = context.recordingStore.data.defaultsOnReadError(RECORDING_STORE).map { p ->
        RecordingPrefs(
            capMb = p[Keys.CAP_MB] ?: RecordingPrefs.DEFAULT_CAP_MB,
            folderUri = p[Keys.FOLDER] ?: "",
            schedules = p.decode(Keys.SCHEDULES, emptyList()),
            index = p.decode(Keys.FILES, emptyMap()),
            resume = p.decode(Keys.RESUME, emptyMap()),
            lastStarted = p.decode(Keys.LAST_STARTED, emptyMap()),
            lastMissed = p.decode(Keys.LAST_MISSED, emptyMap()),
            test = p[Keys.TEST]?.takeIf { it.isNotEmpty() }?.let { runCatching { json.decodeFromString<RecStation>(it) }.getOrNull() },
            testAt = p[Keys.TEST_AT] ?: 0L,
            testPid = p[Keys.TEST_PID] ?: 0,
            oemWarned = p[Keys.OEM_WARNED] ?: false,
            skipSeconds = p[Keys.SKIP_SECONDS] ?: 5,
            smartRewind = p[Keys.SMART_REWIND] ?: true,
            smartRewindLimitSeconds = p[Keys.SMART_REWIND_LIMIT] ?: 30,
            pitchCorrection = p[Keys.PITCH_CORRECTION] ?: true,
            speed = p[Keys.SPEED] ?: 1f,
            customSpeed = p[Keys.CUSTOM_SPEED] ?: 1.5f,
            resetNotice = p[RESET_NOTICE] ?: false,
        )
    }

    suspend fun current(): RecordingPrefs = prefs.first()

    /** The user has been told that the recording data was reset. */
    suspend fun acknowledgeReset() = write { it.remove(RESET_NOTICE) }

    private val _active = MutableStateFlow<Map<String, ActiveRecording>>(emptyMap())
    val active: StateFlow<Map<String, ActiveRecording>> = _active

    /** Bumped whenever files change so the list screen reloads. */
    private val _filesVersion = MutableStateFlow(0)
    val filesVersion: StateFlow<Int> = _filesVersion

    fun putActive(rec: ActiveRecording) = _active.update { it + (rec.id to rec) }
    fun updateActive(id: String, f: (ActiveRecording) -> ActiveRecording) = _active.update { m -> m[id]?.let { m + (id to f(it)) } ?: m }
    fun removeActive(id: String) = _active.update { it - id }
    fun filesChanged() = _filesVersion.update { it + 1 }

    fun activeFileNames(): Set<String> = _active.value.values.map { it.fileName }.filter { it.isNotEmpty() }.toSet()

    suspend fun store(): RecordingStore {
        restoreFolderFromGrant()
        return RecordingStore(context, current().treeUri)
    }

    /** Keeps [restoreFolderFromGrant] and [setFolder] apart: both decide from the folder and the grants. */
    private val folderGate = Mutex()
    private var folderRestoreDone = false

    /**
     * A reset store (see [replaceCorruptStore]) has lost the folder URI and the index, but not the
     * SAF grant, which only [setFolder] releases. So "no folder, but a grant" means the store was
     * reset. Without this, new recordings would go to the app's own folder from then on, and the
     * old ones would be out of the list and of the size cap. It sets the folder again and indexes
     * the files in it that are named like recordings ([RecordingStore.stationFromName]): the
     * folder is the user's, and rotation deletes what the index names, so nothing else may get in.
     * Once per process, because a reset can only happen when the store is first read.
     */
    private suspend fun restoreFolderFromGrant() = folderGate.withLock {
        if (folderRestoreDone) return@withLock
        folderRestoreDone = true
        if (current().folderUri.isNotEmpty()) return@withLock
        // setFolder leaves one grant at most. The newest, should an older build have left more.
        val tree = context.contentResolver.persistedUriPermissions
            .filter { it.isReadPermission && it.isWritePermission }
            .maxByOrNull { it.persistedTime }?.uri ?: return@withLock
        val names = withContext(Dispatchers.IO) { RecordingStore(context, tree).recordingNames() }
        if (names == null) {
            Log.w(TAG, "the recording folder has a grant but cannot be read, staying on the app's own folder")
            return@withLock
        }
        val saved = write { p ->
            p[Keys.FOLDER] = tree.toString()
            val index = p.decode(Keys.FILES, emptyMap<String, RecMeta>())
            p[Keys.FILES] = json.encodeToString(names.associateWith { RecMeta() } + index)
        }
        Log.i(TAG, "recording folder restored from its grant, ${names.size} recordings indexed again (saved=$saved)")
        if (saved) filesChanged()
    }

    // --- edits ---

    /** Every write goes through here; false when it failed (logged, see [editOrLog]). */
    private suspend fun write(transform: suspend (MutablePreferences) -> Unit): Boolean = context.recordingStore.editOrLog(RECORDING_STORE, transform)

    suspend fun setCapMb(mb: Int) = write { it[Keys.CAP_MB] = mb.coerceAtLeast(0) }

    /**
     * null = back to the app's own folder. Takes the persistable SAF grant of the new folder and
     * releases every other one, so the only grant held is the current folder's:
     * [restoreFolderFromGrant] depends on that.
     */
    suspend fun setFolder(uri: Uri?) = folderGate.withLock {
        val old = current().treeUri
        val flags = Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
        if (uri != null) context.contentResolver.takePersistableUriPermission(uri, flags)
        if (!write { it[Keys.FOLDER] = uri?.toString() ?: "" }) {
            // Not saved: recordings still go to the old folder, so it keeps its grant.
            if (uri != null && uri != old) runCatching { context.contentResolver.releasePersistableUriPermission(uri, flags) }
            return@withLock
        }
        context.contentResolver.persistedUriPermissions.map { it.uri }.filter { it != uri }.forEach {
            runCatching { context.contentResolver.releasePersistableUriPermission(it, flags) }
        }
        filesChanged()
    }

    suspend fun indexFile(name: String, meta: RecMeta) = editMap<RecMeta>(Keys.FILES) { it + (name to meta) }

    /** Recordings whose file gave no length in this process: asked once per start, not per list. */
    private val noLength = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
    private val measuring = Mutex()

    /**
     * Gives a bitrate, and with it a length, to the finished recordings in [files] that have none:
     * the index was reset, the process was killed while it recorded, or the file is from a build
     * that kept its bitrates elsewhere. The value comes from the file ([RecordingLength]). Returns
     * at once while an earlier call still reads files.
     */
    suspend fun measureLengths(files: List<RecordingFile>) {
        // [files] can be older than the newest recording: ask again which files are being written.
        val active = activeFileNames()
        val unknown = files.filter {
            !it.inProgress && it.name !in active && it.kbps == 0 && it.size > 0 && it.name !in noLength
        }
        if (unknown.isEmpty() || !measuring.tryLock()) return
        try {
            val measured = withContext(Dispatchers.IO) {
                unknown.mapNotNull { f ->
                    val kbps = RecordingLength.kbps(context, f)
                    if (kbps == null) noLength += f.name
                    kbps?.let { f.name to it }
                }.toMap()
            }
            if (measured.isEmpty()) return
            val saved = write { p ->
                val index = p.decode(Keys.FILES, emptyMap<String, RecMeta>())
                val ownFolder = p[Keys.FOLDER].isNullOrEmpty()
                p[Keys.FILES] = json.encodeToString(RecordingLength.merged(index, measured, ownFolder))
            }
            // Not saved: the next list would read the same files again, every few seconds.
            if (!saved) noLength += measured.keys
        } finally {
            measuring.unlock()
        }
    }

    /** Forgets files (index + resume points), e.g. after deletion. */
    suspend fun unindexFiles(names: Collection<String>) {
        if (names.isEmpty()) return
        val set = names.toSet()
        editMap<RecMeta>(Keys.FILES) { it - set }
        editMap<ResumePoint>(Keys.RESUME) { it - set }
    }

    suspend fun setResume(name: String, posMs: Long) = editMap<ResumePoint>(Keys.RESUME) { it + (name to ResumePoint(posMs, System.currentTimeMillis())) }

    suspend fun clearResume(name: String) = editMap<ResumePoint>(Keys.RESUME) { it - name }

    private suspend inline fun <reified V> editMap(key: Preferences.Key<String>, crossinline f: (Map<String, V>) -> Map<String, V>) = write { p ->
        val m: Map<String, V> = p[key]?.let { runCatching { json.decodeFromString<Map<String, V>>(it) }.getOrNull() } ?: emptyMap()
        p[key] = json.encodeToString(f(m))
    }

    suspend fun saveSchedule(s: Schedule) = editSchedules { list ->
        if (list.any { it.id == s.id }) list.map { if (it.id == s.id) s else it } else list + s
    }

    suspend fun deleteSchedule(id: String) = editSchedules { list -> list.filterNot { it.id == id } }

    private suspend fun editSchedules(f: (List<Schedule>) -> List<Schedule>) = write { p ->
        p[Keys.SCHEDULES] = json.encodeToString(f(p.decode(Keys.SCHEDULES, emptyList<Schedule>())))
    }

    suspend fun markStarted(scheduleId: String, occurrence: Long) = editMap<Long>(Keys.LAST_STARTED) { it + (scheduleId to occurrence) }
    suspend fun markMissed(scheduleId: String, occurrence: Long) = editMap<Long>(Keys.LAST_MISSED) { it + (scheduleId to occurrence) }

    suspend fun setTest(station: RecStation?, at: Long = 0, pid: Int = 0) = write {
        it[Keys.TEST] = station?.let { s -> json.encodeToString(s) } ?: ""
        it[Keys.TEST_AT] = if (station == null) 0L else at
        it[Keys.TEST_PID] = pid
    }

    suspend fun setOemWarned() = write { it[Keys.OEM_WARNED] = true }

    // --- playback options ---

    suspend fun setSkipSeconds(s: Int) = write { it[Keys.SKIP_SECONDS] = s }
    suspend fun setSmartRewind(on: Boolean) = write { it[Keys.SMART_REWIND] = on }
    suspend fun setSmartRewindLimit(s: Int) = write { it[Keys.SMART_REWIND_LIMIT] = s }
    suspend fun setPitchCorrection(on: Boolean) = write { it[Keys.PITCH_CORRECTION] = on }

    /** Sets the speed; a non-1× value also becomes the long-press toggle target. */
    suspend fun setSpeed(speed: Float) = write {
        val s = (Math.round(speed * 100) / 100f).coerceIn(MIN_SPEED, MAX_SPEED)
        it[Keys.SPEED] = s
        if (s != 1f) it[Keys.CUSTOM_SPEED] = s
    }

    companion object {
        private const val TAG = "RecordingRepository"
        const val MIN_SPEED = 0.5f
        const val MAX_SPEED = 4f
    }
}
