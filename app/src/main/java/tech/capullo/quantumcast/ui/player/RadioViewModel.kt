package tech.capullo.quantumcast.ui.player

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.IBinder
import android.util.Log
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.core.content.ContextCompat
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import tech.capullo.audio.tunnel.TunnelManager
import tech.capullo.quantumcast.data.playlists.DetectedTrack
import tech.capullo.quantumcast.data.playlists.PlaylistRepository
import tech.capullo.quantumcast.data.settings.AppSettings
import tech.capullo.quantumcast.data.settings.SettingsRepository
import tech.capullo.quantumcast.player.PlaybackService
import tech.capullo.quantumcast.ui.favorites.FavoritesPlaylist
import tech.capullo.source.radiobrowser.data.db.FavoriteEntity
import tech.capullo.source.radiobrowser.data.db.FavoriteGroupEntity
import tech.capullo.source.radiobrowser.data.model.Country
import tech.capullo.source.radiobrowser.data.model.Station
import tech.capullo.source.radiobrowser.data.repository.RadioRepository
import tech.capullo.source.radiobrowser.shazam.AudioCapturer
import tech.capullo.source.radiobrowser.shazam.ShazamRecognizer
import java.io.InputStream
import java.io.OutputStream
import javax.inject.Inject

data class PlayerState(
    val station: Station? = null,
    val isPlaying: Boolean = false,
    val isBuffering: Boolean = false,
    val bufferingPercent: Float = 0f,
    val icyTitle: String = "",
    val currentTrack: tech.capullo.source.radiobrowser.data.model.TrackLookup? = null,
    /** What the earphones rule holds on this phone (DeviceSilence). */
    val silence: tech.capullo.audio.player.DeviceSilence.Status = tech.capullo.audio.player.DeviceSilence.Status.NONE,
    /** This phone's own Snapcast client; null while none runs (`PlaybackState.snapclientState`). */
    val localClient: tech.capullo.audio.snapcast.Snapclient.ConnectionState? = null,
    /** The local client stopped because another app took the audio focus. */
    val focusLost: Boolean = false,
) {
    /**
     * What the play button shows. While this phone is silent after a disconnect it is Play,
     * although the broadcast plays for the others: the press brings the sound back here.
     */
    val showsPlaying: Boolean get() = isPlaying && !silence.silentHere
}

sealed class UiState<out T> {
    object Idle : UiState<Nothing>()
    object Loading : UiState<Nothing>()
    data class Success<T>(val data: T) : UiState<T>()
    data class Error(val message: String) : UiState<Nothing>()
}

enum class RotationMode { RANDOM, FAVORITES, CUSTOM }

// Play-order of the (custom) rotation queue - SEQUENTIAL = the order the user built it in,
// SHUFFLED = the upcoming stations reshuffled. RANDOM/FAVORITES don't carry a user order.
enum class RotationOrder { SEQUENTIAL, SHUFFLED }

// End-of-queue behaviour for a finite rotation (moot for endless RANDOM). Cycled by the
// repeat button OFF -> LOOP -> DISCOVER -> OFF.
//  OFF      = stop after the last station (leave it playing, deactivate the rotation).
//  LOOP     = replay the same queue (reshuffle a SHUFFLED custom queue each cycle).
//  DISCOVER = pull a fresh random batch and keep going as a custom rotation - endless.
enum class RepeatMode { OFF, LOOP, DISCOVER }

data class RotationState(
    val isActive: Boolean = false,
    val mode: RotationMode = RotationMode.RANDOM,
    val secondsRemaining: Int = 0,
    val totalSeconds: Int = 0,
    val stationIndex: Int = 0,
    val totalStations: Int = 0,
    // The user's hold on the timer (long-press on Skip), shown on the ring. Only the user sets
    // and clears it: pausing and resuming the audio leave it as it is.
    val timerPaused: Boolean = false,
    // The audio is paused, from the app or from outside it: the countdown waits for it too, but
    // resuming the audio lifts only this, never the user's hold above.
    val audioPaused: Boolean = false,
    val order: RotationOrder = RotationOrder.SEQUENTIAL,
    // How a finite rotation behaves when it reaches the last station (see RepeatMode).
    // LOOP is the default; RANDOM ignores it (inherently endless).
    val repeatMode: RepeatMode = RepeatMode.LOOP,
) {
    val progress: Float get() = if (totalSeconds > 0) 1f - secondsRemaining.toFloat() / totalSeconds else 0f
}

@HiltViewModel
class RadioViewModel @Inject constructor(
    private val repo: RadioRepository,
    val settingsRepo: SettingsRepository,
    private val tunnelManager: TunnelManager,
    @ApplicationContext private val context: Context,
    private val recordings: tech.capullo.quantumcast.recording.RecordingRepository,
    private val playlists: PlaylistRepository,
) : ViewModel() {

    // The tunnel's own state, straight from the manager - it is not part of PlaybackState, because
    // the tunnel outlives no broadcast and the manager is the single source of truth for it.
    val tunnelState: StateFlow<TunnelManager.TunnelState> = tunnelManager.state

    /** The QR dialog's Cloudflare chip: ask for the public link, or turn it off. */
    fun setPublicLink(on: Boolean) = tunnelManager.setRequested(on)

    val settings: StateFlow<AppSettings> = settingsRepo.settings

    private val _searchResults = MutableStateFlow<UiState<List<Station>>>(UiState.Idle)
    val searchResults: StateFlow<UiState<List<Station>>> = _searchResults

    private val _countryList = MutableStateFlow<UiState<List<Country>>>(UiState.Idle)
    val countryList: StateFlow<UiState<List<Country>>> = _countryList

    private val _countryStations = MutableStateFlow<UiState<List<Station>>>(UiState.Idle)
    val countryStations: StateFlow<UiState<List<Station>>> = _countryStations

    private val _selectedCountry = MutableStateFlow<Country?>(null)
    val selectedCountry: StateFlow<Country?> = _selectedCountry

    /** Every song identified on any station, newest first; it outlives station changes and restarts. */
    val trackHistory: Flow<List<DetectedTrack>> = playlists.history

    private val _isShazamRunning = MutableStateFlow(false)
    val isShazamRunning: StateFlow<Boolean> = _isShazamRunning

    data class StreamStats(val codec: String, val bitrate: Int, val sampleRate: Int, val channels: Int)
    private val _streamStats = MutableStateFlow<StreamStats?>(null)
    val streamStats: StateFlow<StreamStats?> = _streamStats

    private val _playerState = MutableStateFlow(PlayerState())
    val playerState: StateFlow<PlayerState> = _playerState

    private val _rotationState = MutableStateFlow(RotationState())
    val rotationState: StateFlow<RotationState> = _rotationState

    private val _rotationQueue = MutableStateFlow<List<Station>>(emptyList())
    val rotationQueue: StateFlow<List<Station>> = _rotationQueue

    // The custom rotation's original order, used to restore SEQUENTIAL after a SHUFFLED toggle.
    private var rotationBaseQueue: List<Station> = emptyList()

    private val _liveMinutes = MutableStateFlow(3)
    val liveMinutes: StateFlow<Int> = _liveMinutes

    val favorites: StateFlow<List<FavoriteEntity>> = repo.getFavorites()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    val favoriteUuids: StateFlow<Set<String>> = repo.getFavoriteUuids()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptySet())

    val groups: StateFlow<List<FavoriteGroupEntity>> = repo.getGroups()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    private val _expandedGroupIds = MutableStateFlow<Set<String>>(emptySet())
    val expandedGroupIds: StateFlow<Set<String>> = _expandedGroupIds

    private val _showDetailScreen = MutableStateFlow(false)
    val showDetailScreen: StateFlow<Boolean> = _showDetailScreen
    fun showDetail() {
        _showDetailScreen.value = true
    }
    fun hideDetail() {
        _showDetailScreen.value = false
    }

    init {
        // The directory server follows the setting for as long as this ViewModel lives.
        viewModelScope.launch { settings.collect { repo.setServerUrl(it.apiServer) } }
        // Entangle on launch: runs once per VM lifetime (= app open, not config change).
        viewModelScope.launch {
            val s = settings.value
            if (!s.autoEntangleOnLaunch) return@launch
            // Wait for the PlaybackService bind (connectPlayer runs in Activity.onCreate)
            withTimeoutOrNull(5_000) { while (playbackService == null) delay(50) }
            val svc = playbackService ?: return@launch
            // Don't hijack a session that survived app close (foreground service):
            // broadcaster with a station, or connected snapclient.
            val st = svc.state.value
            if (st.isPlaying || st.stationName.isNotEmpty() || st.snapclientHost.isNotEmpty()) return@launch
            if (_rotationState.value.isActive || _playerState.value.station != null) return@launch
            Log.d(TAG, "Auto-entangle on launch")
            startShuffleRotation()
        }
    }

    private val _snapclientHost = MutableStateFlow("")
    val snapclientHost: StateFlow<String> = _snapclientHost

    // This broadcaster's resolved HTTP (web player) port, for the web/QR URL shown in the snapcast sheet.
    private val _broadcastHttpPort = MutableStateFlow(1680)
    val broadcastHttpPort: StateFlow<Int> = _broadcastHttpPort

    // Whether this device's broadcast stack is live - only then does the QR dialog offer the
    // public link, since the tunnel has nothing to reach otherwise.
    private val _isBroadcasting = MutableStateFlow(false)
    val isBroadcasting: StateFlow<Boolean> = _isBroadcasting

    private val _snapclientChannel = MutableStateFlow("stereo")
    val snapclientChannel: StateFlow<String> = _snapclientChannel

    private val _snapcastGroups = MutableStateFlow<List<tech.capullo.audio.snapcast.Group>>(emptyList())
    val snapcastGroups: StateFlow<List<tech.capullo.audio.snapcast.Group>> = _snapcastGroups

    private val _streamCanGoNext = MutableStateFlow(false)
    val streamCanGoNext: StateFlow<Boolean> = _streamCanGoNext
    private val _streamCanGoPrevious = MutableStateFlow(false)
    val streamCanGoPrevious: StateFlow<Boolean> = _streamCanGoPrevious
    private val _isStreamLocked = MutableStateFlow(false)
    val isStreamLocked: StateFlow<Boolean> = _isStreamLocked

    private val _sleepTimerActive = MutableStateFlow(false)
    val sleepTimerActive: StateFlow<Boolean> = _sleepTimerActive

    private val _sleepTimerSecondsRemaining = MutableStateFlow(0)
    val sleepTimerSecondsRemaining: StateFlow<Int> = _sleepTimerSecondsRemaining

    private sealed class CountdownResult {
        object Next : CountdownResult()
        object Prev : CountdownResult()
        data class Jump(val targetIndex: Int) : CountdownResult()
    }

    // --- Service binding (replaces Media3 MediaController) ---

    private var playbackService: PlaybackService? = null

    // Another app owns this phone's audio and the local client stopped for it: the rotation
    // countdown waits, so a focus-lost QC never advances the station and steals the focus
    // back. Read from the service's state, which also ends when the focus is given up without
    // a gain (the speaker release after a long pause, the end of a broadcast). A flag set from
    // the focus callbacks stayed true there, and the countdown did not run again. Apart from
    // timerPaused, so that regaining the focus never lifts the user's hold.
    private val focusLost: Boolean get() = playbackService?.state?.value?.focusLost == true

    private var serviceStateJob: Job? = null
    private var mediaProgressJob: Job? = null
    private var rotationSkipJob: Job? = null
    private var customNameJob: Job? = null
    private var webCfgJob: Job? = null
    private var calibrationJob: Job? = null

    // Mirrors PlaybackService.calibrationState for the Settings UI.
    var calibrationState by mutableStateOf<tech.capullo.audio.calibration.SyncCalibrator.State>(
        tech.capullo.audio.calibration.SyncCalibrator.State.Idle,
    )
        private set

    // Mirrors PlaybackService.calibrationOffered: this phone listens to a broadcaster that takes
    // calibration requests, so its calibrate button asks that broadcaster.
    var calibrationOffered by mutableStateOf(false)
        private set

    fun startSyncCalibration(music: Boolean = false) {
        playbackService?.startSyncCalibration(music) ?: run {
            calibrationState = tech.capullo.audio.calibration.SyncCalibrator.State.Failed(
                "playback service not bound",
            )
        }
    }

    /** Forget what the calibrations learned and set every speaker's latency to 0. */
    fun startFreshCalibration() {
        playbackService?.startFreshCalibration()
    }

    /** A listening phone's calibrate button: asks the broadcaster for its ultrasound run. */
    fun askToCalibrate() {
        playbackService?.askToCalibrate()
    }

    /** The app is on screen: the playback service takes the microphone for a later calibration
     *  while it is off screen. */
    fun allowMicOffScreen() {
        playbackService?.allowMicOffScreen()
    }

    /** Debug rig tool: one non-mutating mic measurement, logs peak z + level (dBFS). */
    fun measureOnce() = playbackService?.measureOnce()

    /** GO/NO-GO sensitivity sweep for the volume balance: probes one client apart and dumps every
     *  arrival's lag/z/level for offline analysis. Writes no volumes — the operator sets the gains. */
    fun measureLevelSweep(target: String?) = playbackService?.measureLevelSweep(target)

    /** Dump one capture's decimated reference+mic PCM to external files, for offline estimator work. */
    fun dumpCapturePcm(
        target: String?,
        probe: Boolean,
        settleMs: Long = 7_000L,
        captureMs: Int = 12_000,
    ) = playbackService?.dumpCapturePcm(target, probe, settleMs, captureMs)

    /** Revert the volumes the last calibration balance overwrote. */
    fun undoBalancedVolumes() = playbackService?.undoBalancedVolumes()

    fun canUndoBalancedVolumes(): Boolean = playbackService?.canUndoBalancedVolumes() == true

    /** The activity is being built again for a new configuration; nobody opened the app then. */
    var restartingForConfiguration = false

    // The app came to the front before the service was bound: told in onServiceConnected.
    private var appOpenedBeforeBind = false

    /**
     * The app came to the front. A phone that is silent after its earphones disconnected plays
     * again, when the setting says so.
     */
    fun onAppOpened() {
        val svc = playbackService
        if (svc == null) appOpenedBeforeBind = true else svc.appOpened()
    }

    private var sleepTimerJob: Job? = null
    private var rotationJob: Job? = null
    private var shazamJob: Job? = null
    private val skipChannel = kotlinx.coroutines.channels.Channel<CountdownResult>(kotlinx.coroutines.channels.Channel.BUFFERED)
    private var lastSkipMs = 0L
    private val reachabilityCache = java.util.concurrent.ConcurrentHashMap<String, Boolean>()

    // Sort state (persists across navigation)
    var searchSortBy by mutableStateOf<String?>(null)
    var searchSortDir by mutableStateOf("DESC")
    var favSortBy by mutableStateOf("NAME")
    var favSortAscending by mutableStateOf(true)
    var countryListSortByName by mutableStateOf(false)
    var countryListSortAscending by mutableStateOf(false)
    var countryStationsSortField by mutableStateOf<Int?>(null)
    var countryStationsSortAsc by mutableStateOf(false)

    private val serviceConnection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName, binder: IBinder) {
            val svc = (binder as PlaybackService.LocalBinder).getService()
            playbackService = svc
            svc.onSkipNextRequested = { viewModelScope.launch { skipStation() } }
            svc.onSkipPrevRequested = { viewModelScope.launch { skipPrevStation() } }
            svc.onPlayRequested = { fromThisPhone -> viewModelScope.launch { resume(fromThisPhone) } }
            svc.onPauseRequested = { byRequest -> viewModelScope.launch { pause(byRequest) } }
            svc.onStationError = { viewModelScope.launch { handleStationError() } }
            svc.onMediaEnded = { viewModelScope.launch { onRecordingEnded() } }
            svc.onStationPlaying = { retries.onPlaying() }
            if (appOpenedBeforeBind) {
                appOpenedBeforeBind = false
                svc.appOpened()
            }
            // Bound while the app is on screen, mostly: the service takes the microphone then too
            // (the resume may have come before the bind).
            svc.allowMicOffScreen()
            calibrationJob?.cancel()
            calibrationJob = viewModelScope.launch {
                launch { svc.calibrationOffered.collect { calibrationOffered = it } }
                svc.calibrationState.collect { calibrationState = it }
            }
            customNameJob?.cancel()
            customNameJob = viewModelScope.launch {
                settings.map { it.customServerName }.distinctUntilChanged()
                    .collect { svc.updateCustomServerName(it) }
            }
            webCfgJob?.cancel()
            webCfgJob = viewModelScope.launch {
                settings.map { it.webDebugPanel to it.webAutoplay }.distinctUntilChanged()
                    .collect { (debug, autoplay) -> svc.updateWebConfig(debug, autoplay) }
            }
            rotationSkipJob?.cancel()
            rotationSkipJob = viewModelScope.launch {
                // Skipping only makes sense while rotation is active; tells Snapcast
                // clients to hide prev/next for a single station via canGoNext/Previous.
                _rotationState.collect { svc.updateBroadcastCanSkip(it.isActive) }
            }
            mediaProgressJob?.cancel()
            mediaProgressJob = viewModelScope.launch {
                svc.mediaProgress.collect { mp ->
                    val rec = _playingRecording.value ?: return@collect
                    _mediaProgress.value = mp
                    // Resume point every 5 s while playing (pause/stop/switch save immediately).
                    val now = System.currentTimeMillis()
                    if (_playerState.value.isPlaying && now - lastResumeSaveMs > 5_000) {
                        lastResumeSaveMs = now
                        recordings.setResume(rec.name, mp.positionMs)
                    }
                }
            }
            serviceStateJob = viewModelScope.launch {
                svc.state.collect { svcState ->
                    _playerState.update { ps ->
                        val isSnapclient = svcState.broadcastMode == tech.capullo.quantumcast.data.settings.BroadcastMode.SNAPCLIENT
                        val updatedStation = if (isSnapclient) listeningStation(ps.station, svcState) else ps.station

                        // Mirror local Shazam: when broadcaster has identified the track, build a
                        // synthetic TrackLookup so NowPlayingHero takes the same identified-track
                        // branch as it does locally. When no identification, null → falls back to
                        // station.name + icyTitle, identical to local no-Shazam rule.
                        val snapTrack = if (isSnapclient && svcState.snapcastArtistName.isNotBlank()) {
                            tech.capullo.source.radiobrowser.data.model.TrackLookup(
                                icyTitle = svcState.icyTitle,
                                trackName = svcState.snapcastTrackName,
                                artistName = svcState.snapcastArtistName,
                                artworkUrl = svcState.snapcastStreamArtUrl,
                                youtubeUrl = svcState.snapcastYoutubeUrl,
                                spotifyUrl = svcState.snapcastSpotifyUrl,
                                appleMusicUrl = svcState.snapcastAppleMusicUrl,
                            )
                        } else {
                            null
                        }

                        ps.copy(
                            isPlaying = svcState.isPlaying,
                            silence = svcState.silence,
                            localClient = svcState.snapclientState,
                            focusLost = svcState.focusLost,
                            isBuffering = svcState.isBuffering,
                            bufferingPercent = svcState.bufferingPercent,
                            icyTitle = svcState.icyTitle,
                            station = updatedStation,
                            currentTrack = if (isSnapclient) snapTrack else ps.currentTrack,
                        )
                    }
                    _snapclientHost.value = svcState.snapclientHost
                    _broadcastHttpPort.value = svcState.broadcastHttpPort
                    _isBroadcasting.value = svcState.isBroadcasting
                    _snapclientChannel.value = svcState.snapclientChannel
                    _snapcastGroups.value = svcState.snapcastGroups
                    _streamCanGoNext.value = svcState.streamCanGoNext
                    _streamCanGoPrevious.value = svcState.streamCanGoPrevious
                    _isStreamLocked.value = if (svcState.broadcastMode == tech.capullo.quantumcast.data.settings.BroadcastMode.SNAPCLIENT) {
                        svcState.remoteStreamLocked
                    } else {
                        svcState.isStreamLocked
                    }
                }
            }
            Log.d(TAG, "PlaybackService connected")
        }

        override fun onServiceDisconnected(name: ComponentName) {
            playbackService?.onMediaEnded = null
            playbackService?.onSkipNextRequested = null
            playbackService?.onSkipPrevRequested = null
            playbackService?.onPlayRequested = null
            playbackService?.onPauseRequested = null
            playbackService?.onStationError = null
            playbackService = null
            serviceStateJob?.cancel()
            // The mirror gates the QR dialog's Cloudflare chip: no service, no broadcast to link to.
            _isBroadcasting.value = false
            rotationSkipJob?.cancel()
            customNameJob?.cancel()
            webCfgJob?.cancel()
            Log.d(TAG, "PlaybackService disconnected")
        }
    }

    fun connectPlayer() {
        val ctx = context
        // A foreground-service start, not startService: the activity can be created while the
        // phone sleeps (screen off, the uid idle), and Android 8+ then refuses a plain startService
        // with "Not allowed to start service" (OnePlus 3T, Android 11, 2026-12-07). The service
        // calls startForeground in its own onCreate, as this call requires.
        ContextCompat.startForegroundService(ctx, Intent(ctx, PlaybackService::class.java))
        ctx.bindService(Intent(ctx, PlaybackService::class.java), serviceConnection, Context.BIND_AUTO_CREATE)
    }

    fun disconnectPlayer() {
        try {
            context.unbindService(serviceConnection)
        } catch (_: Exception) {}
        playbackService = null
        serviceStateJob?.cancel()
    }

    // --- Playback ---

    /** A station that the user picked. Like Play, it brings the sound back on a silent phone. */
    fun play(station: Station) {
        playbackService?.playPressedHere()
        playInternal(station, openDetail = true)
    }

    private fun playInternal(station: Station, openDetail: Boolean, resetErrors: Boolean = true) {
        Log.d(TAG, "play: ${station.name}")
        leaveRecording()
        // Error-retries of the SAME station pass resetErrors=false, see StationRetries.onStart.
        retries.onStart(resetFailures = resetErrors)
        playbackService?.stopErrorAudio()
        if (openDetail) _showDetailScreen.value = true
        _playerState.update { it.copy(station = station, icyTitle = "", currentTrack = null) }
        _streamStats.value = null
        startShazamLoop(station.streamUrl)

        playbackService?.playStation(
            url = station.streamUrl,
            title = station.name,
            artist = station.country,
            uuid = station.uuid,
            favicon = station.favicon,
            countryCode = station.countryCode,
            codec = station.codec,
            bitrate = station.bitrate,
            tags = station.tags,
            vlcNetworkCachingMs = settings.value.vlcNetworkCachingMs,
        )
    }

    fun playFromFavorite(fav: FavoriteEntity) {
        play(
            Station(
                uuid = fav.uuid,
                name = fav.name,
                url = fav.url,
                favicon = fav.favicon,
                country = fav.country,
                tags = fav.tags,
                codec = fav.codec,
                bitrate = fav.bitrate,
            ),
        )
    }

    fun togglePlayPause() = if (_playerState.value.showsPlaying) pause() else resume()

    /**
     * Pauses what plays, from the app or from outside it (headset, lock screen, a web player): the
     * rotation timer pauses with it, so a paused rotation does not move to the next station. A
     * station that failed and waits for its retry is not started again behind the pause, and its
     * player is stopped.
     *
     * [byRequest] is false only for the pause of the earphones rule (nobody else listened when
     * the earphones disconnected): that one may be undone by a reconnect, a pause that somebody
     * asked for may not.
     */
    fun pause(byRequest: Boolean = true) {
        val svc = playbackService ?: return
        if (byRequest) svc.pausedByRequest()
        if (_snapclientHost.value.isNotEmpty()) {
            Log.d(TAG, "pause [SNAPCLIENT]")
            sendPlayerControl("pause")
            _playerState.update { it.copy(isPlaying = false) }
            return
        }
        svc.pause()
        retries.onPause()
        shazamJob?.cancel()
        shazamJob = null
        _isShazamRunning.value = false
        if (_rotationState.value.isActive) _rotationState.update { it.copy(audioPaused = true) }
        _playingRecording.value?.let { rec ->
            pausedAtMs = System.currentTimeMillis()
            val pos = _mediaProgress.value.positionMs
            viewModelScope.launch { recordings.setResume(rec.name, pos) }
        }
    }

    /**
     * Plays again after [pause], from wherever it was asked; the rotation timer runs again too. A
     * station that failed during the pause is started again: its engine has nothing to resume.
     *
     * [fromThisPhone] is true for the app's button, the notification, the lock screen and an
     * earbud button. On a phone that is silent after a disconnect such a press only brings the
     * sound back here, because the broadcast plays already.
     */
    fun resume(fromThisPhone: Boolean = true) {
        val svc = playbackService ?: return
        if (fromThisPhone && svc.playPressedHere()) return
        if (_snapclientHost.value.isNotEmpty()) {
            Log.d(TAG, "resume [SNAPCLIENT]")
            sendPlayerControl("play")
            _playerState.update { it.copy(isPlaying = true) }
            return
        }
        val failed = retries.onResume()
        if (_playingRecording.value != null) {
            // Smart rewind on resume, sized by how long this pause lasted.
            val back = if (pausedAtMs > 0) recordingPrefs.value?.let { smartRewindMs(System.currentTimeMillis() - pausedAtMs, it) } ?: 0 else 0
            pausedAtMs = 0
            if (back > 0) seekRecording((_mediaProgress.value.positionMs - back).coerceAtLeast(0))
            svc.play()
            return
        }
        val station = _playerState.value.station
        if (failed && station != null) {
            playInternal(station, openDetail = false)
        } else {
            svc.play()
            station?.streamUrl?.let { startShazamLoop(it) }
        }
        if (_rotationState.value.isActive) _rotationState.update { it.copy(audioPaused = false) }
    }

    private fun sendPlayerControl(command: String) {
        viewModelScope.launch {
            val streamId = _snapcastGroups.value.firstOrNull()?.streamId
            Log.d(TAG, "sendPlayerControl: command=$command streamId=$streamId groups=${_snapcastGroups.value.size}")
            if (streamId == null) {
                Log.w(TAG, "sendPlayerControl: no stream id - groups empty, aborting")
                return@launch
            }
            playbackService?.sendPlayerControl(streamId, command)
        }
    }

    fun stop() {
        sleepTimerJob?.cancel()
        sleepTimerJob = null
        _sleepTimerActive.value = false
        _sleepTimerSecondsRemaining.value = 0
        shazamJob?.cancel()
        shazamJob = null
        _isShazamRunning.value = false
        leaveRecording()
        playbackService?.stop()
        _playerState.update { it.copy(station = null, isPlaying = false) }
    }

    // --- Recording playback ---
    // A recording plays through the same service/engine as a station (so Snapcast hears it), as a
    // synthetic Station for the existing UI. The playlist is the Recordings list as shown.

    private val _playingRecording = MutableStateFlow<tech.capullo.quantumcast.recording.RecordingFile?>(null)
    val playingRecording: StateFlow<tech.capullo.quantumcast.recording.RecordingFile?> = _playingRecording
    private var recordingQueue: List<tech.capullo.quantumcast.recording.RecordingFile> = emptyList()

    private val _mediaProgress = MutableStateFlow(PlaybackService.MediaProgress())
    val mediaProgress: StateFlow<PlaybackService.MediaProgress> = _mediaProgress

    /**
     * Null until the recording data has been read, so no screen shows the defaults in place of
     * what was saved. A recording can only be picked from a list built from the same data, so
     * the actions below that need it return early only in that first moment.
     */
    val recordingPrefs: StateFlow<tech.capullo.quantumcast.recording.RecordingPrefs?> = recordings.prefs
        .stateIn(viewModelScope, SharingStarted.Eagerly, null)

    /** When the current recording was paused (in this session), for smart rewind. 0 = not paused. */
    private var pausedAtMs = 0L
    private var lastResumeSaveMs = 0L
    private var flacFixJob: Job? = null

    /** [byUser] is false when the queue moves on by itself: that does not end a silence. */
    fun playRecording(
        file: tech.capullo.quantumcast.recording.RecordingFile,
        queue: List<tech.capullo.quantumcast.recording.RecordingFile>,
        byUser: Boolean = true,
    ) {
        val svc = playbackService ?: return
        if (byUser) svc.playPressedHere()
        val p = recordingPrefs.value ?: return
        leaveRecording()
        cancelRotation()
        retries.onStart(resetFailures = false)
        shazamJob?.cancel()
        shazamJob = null
        _isShazamRunning.value = false
        recordingQueue = queue.filterNot { it.inProgress }
        val now = System.currentTimeMillis()
        val start = p.resume[file.name]?.let { rp ->
            val est = (file.durationSeconds ?: 0) * 1000
            // Finished, or so close to the end that resuming would just end it: start over.
            if (est > 0 && rp.posMs > est - 30_000) 0L else (rp.posMs - smartRewindMs(now - rp.savedAt, p)).coerceAtLeast(0)
        } ?: 0L
        pausedAtMs = 0
        _playingRecording.value = file
        _mediaProgress.value = PlaybackService.MediaProgress(start, (file.durationSeconds ?: 0) * 1000)
        val subtitle = java.text.DateFormat.getDateTimeInstance(java.text.DateFormat.MEDIUM, java.text.DateFormat.SHORT)
            .format(java.util.Date(file.startedAt))
        val station = Station(uuid = "rec:${file.name}", name = file.stationName, favicon = file.meta.favicon, country = subtitle)
        _showDetailScreen.value = true
        _playerState.update { it.copy(station = station, icyTitle = "", currentTrack = null) }
        _streamStats.value = null
        val play = { svc.playMedia(file.uri.toString(), file.stationName, subtitle, file.meta.favicon, start, p.speed, pitchFor(p.speed, p)) }
        flacFixJob?.cancel()
        if (file.name.endsWith(".flac") && !file.inProgress) {
            // FLAC from fMP4 HLS is seekable only once STREAMINFO has its total-samples (filled once).
            flacFixJob = viewModelScope.launch {
                withContext(Dispatchers.IO) { tech.capullo.quantumcast.recording.FlacFrames.fixTotalSamples(context, file.uri) }
                play()
            }
        } else {
            play()
        }
    }

    private fun pitchFor(speed: Float, p: tech.capullo.quantumcast.recording.RecordingPrefs) = if (p.pitchCorrection) 1f else speed

    /**
     * Smart rewind: back 1/10 of the pause, nothing for pauses under 3 s (accidental taps), at
     * least 2 s otherwise, never more than the user's limit.
     */
    private fun smartRewindMs(pausedMs: Long, p: tech.capullo.quantumcast.recording.RecordingPrefs): Long {
        if (!p.smartRewind || pausedMs < 3_000) return 0
        return (pausedMs / 10).coerceIn(2_000, p.smartRewindLimitSeconds * 1000L)
    }

    /** Saves where the current recording is and forgets it as "playing" (switching to a station or stopping). */
    private fun leaveRecording() {
        flacFixJob?.cancel()
        val rec = _playingRecording.value ?: return
        val pos = _mediaProgress.value.positionMs
        viewModelScope.launch { recordings.setResume(rec.name, pos) }
        _playingRecording.value = null
        recordingQueue = emptyList()
    }

    fun seekRecording(posMs: Long) {
        playbackService?.seekTo(posMs)
        _mediaProgress.update { it.copy(positionMs = posMs) }
    }

    fun skipForward() {
        val s = recordingPrefs.value?.skipSeconds ?: return
        seekRecording(_mediaProgress.value.positionMs + s * 1000L)
    }
    fun skipBackward() {
        val s = recordingPrefs.value?.skipSeconds ?: return
        seekRecording((_mediaProgress.value.positionMs - s * 1000L).coerceAtLeast(0))
    }

    /** Next row in the Recordings list (older); stops after the last. */
    fun nextRecording() {
        val cur = _playingRecording.value ?: return
        val i = recordingQueue.indexOfFirst { it.name == cur.name }
        recordingQueue.getOrNull(i + 1)?.let { playRecording(it, recordingQueue) }
    }

    fun previousRecording() {
        val cur = _playingRecording.value ?: return
        val i = recordingQueue.indexOfFirst { it.name == cur.name }
        recordingQueue.getOrNull(i - 1)?.let { playRecording(it, recordingQueue) }
    }

    private fun onRecordingEnded(failed: Boolean = false) {
        val cur = _playingRecording.value ?: return
        // Finished: next time it starts from the top.
        if (!failed) viewModelScope.launch { recordings.clearResume(cur.name) }
        val i = recordingQueue.indexOfFirst { it.name == cur.name }
        val next = recordingQueue.getOrNull(i + 1)
        val queue = recordingQueue
        _playingRecording.value = null // finished; don't save its end as a resume point
        if (next != null) {
            playRecording(next, queue, byUser = false)
        } else {
            recordingQueue = emptyList()
            playbackService?.stop()
            _playerState.update { it.copy(station = null, isPlaying = false) }
            _showDetailScreen.value = false
        }
    }

    fun setRecordingSpeed(speed: Float) {
        val p = recordingPrefs.value ?: return
        val s = (Math.round(speed * 100) / 100f).coerceIn(
            tech.capullo.quantumcast.recording.RecordingRepository.MIN_SPEED,
            tech.capullo.quantumcast.recording.RecordingRepository.MAX_SPEED,
        )
        viewModelScope.launch { recordings.setSpeed(s) }
        playbackService?.setMediaSpeed(s, pitchFor(s, p))
    }

    /** Long-press play while a recording plays: 1× ⇄ the last custom speed. */
    fun toggleRecordingSpeed() {
        val p = recordingPrefs.value ?: return
        setRecordingSpeed(if (p.speed != 1f) 1f else p.customSpeed)
    }

    fun setPitchCorrection(on: Boolean) {
        viewModelScope.launch { recordings.setPitchCorrection(on) }
        val s = recordingPrefs.value?.speed ?: return
        playbackService?.setMediaSpeed(s, if (on) 1f else s)
    }

    fun updateRecordingPrefs(block: suspend tech.capullo.quantumcast.recording.RecordingRepository.() -> Unit) {
        viewModelScope.launch { recordings.block() }
    }

    // --- Rotation ---

    fun startFavRotation() {
        startRotation(RotationMode.FAVORITES)
    }

    private val _isShuffleLoading = MutableStateFlow(false)
    val isShuffleLoading: StateFlow<Boolean> = _isShuffleLoading

    // All five entangle dots lit - discovery succeeded; the UI holds on this
    // state briefly before the now-playing screen is revealed.
    private val _shuffleConnected = MutableStateFlow(false)
    val shuffleConnected: StateFlow<Boolean> = _shuffleConnected

    fun startShuffleRotation() {
        if (_isShuffleLoading.value) return
        viewModelScope.launch(Dispatchers.IO) {
            _isShuffleLoading.value = true
            var stations = emptyList<Station>()
            var lastError = "No stations returned"
            for (attempt in 1..3) {
                val result = runCatching { repo.getRandomStations(settings.value.randomBatchSize) }
                stations = result.getOrElse { emptyList() }
                if (stations.isNotEmpty()) break
                lastError = result.exceptionOrNull()?.message?.take(80) ?: "No stations returned"
            }
            withContext(Dispatchers.Main) {
                if (stations.isNotEmpty()) {
                    // Show "entangled" (all dots lit) while playback spins up
                    // underneath, then reveal now-playing.
                    _shuffleConnected.value = true
                    startCustomRotation(stations, openDetail = false)
                    delay(900)
                    _isShuffleLoading.value = false
                    _shuffleConnected.value = false
                    _showDetailScreen.value = true
                } else {
                    _isShuffleLoading.value = false
                    android.widget.Toast.makeText(context, "Shuffle: $lastError", android.widget.Toast.LENGTH_LONG).show()
                }
            }
        }
    }

    fun startCustomRotation(stations: List<Station>, openDetail: Boolean = true) {
        _rotationQueue.value = stations
        rotationBaseQueue = stations
        _liveMinutes.value = settings.value.rotationMinutes
        startRotation(RotationMode.CUSTOM, openDetail)
    }

    fun setLiveMinutes(minutes: Int) {
        _liveMinutes.value = minutes.coerceIn(1, 60)
    }

    private fun startRotation(startMode: RotationMode, openDetailOnFirstPlay: Boolean = true) {
        rotationJob?.cancel()
        reachabilityCache.clear()
        rotationJob = viewModelScope.launch {
            // Mutable: DISCOVER repeat switches a finished rotation to CUSTOM (fresh random batch).
            var mode = startMode
            _liveMinutes.value = settings.value.rotationMinutes
            _rotationState.value = RotationState(isActive = true, mode = mode)
            var currentIndex = 0
            var firstPlay = true
            while (isActive) {
                val stations: List<Station> = when (mode) {
                    RotationMode.RANDOM -> runCatching { repo.getRandomStations(settings.value.randomBatchSize) }.getOrElse { emptyList() }
                    RotationMode.FAVORITES -> favorites.value.map { fav ->
                        Station(uuid = fav.uuid, name = fav.name, url = fav.url, favicon = fav.favicon, country = fav.country, tags = fav.tags, codec = fav.codec, bitrate = fav.bitrate)
                    }.shuffled()
                    RotationMode.CUSTOM -> _rotationQueue.value
                }
                if (stations.isEmpty()) {
                    _rotationState.value = RotationState()
                    return@launch
                }
                _rotationQueue.value = stations
                reachabilityCache.clear()
                var consecutiveSkips = 0
                inner@ while (isActive) {
                    val liveStations = if (mode == RotationMode.CUSTOM) _rotationQueue.value else stations
                    if (liveStations.isEmpty()) {
                        _rotationState.value = RotationState()
                        return@launch
                    }
                    if (currentIndex >= liveStations.size) {
                        // Reached the end of a finite queue - behaviour depends on repeatMode
                        // (RANDOM is endless and always wraps to a fresh batch below).
                        if (mode != RotationMode.RANDOM) {
                            when (_rotationState.value.repeatMode) {
                                RepeatMode.OFF -> {
                                    // Stop advancing but leave the last station playing
                                    // (rotation deactivates → single-station UI).
                                    _rotationState.value = RotationState()
                                    return@launch
                                }
                                RepeatMode.LOOP -> {
                                    // Replay the same queue; reshuffle a SHUFFLED custom queue each
                                    // cycle (FAVORITES already reshuffles in the outer loop). Leave
                                    // rotationBaseQueue intact so shuffle⇄sequential still restores order.
                                    if (mode == RotationMode.CUSTOM && _rotationState.value.order == RotationOrder.SHUFFLED) {
                                        _rotationQueue.value = _rotationQueue.value.shuffled()
                                    }
                                }
                                RepeatMode.DISCOVER -> {
                                    // Endless discovery: pull a fresh random batch and continue as a
                                    // CUSTOM rotation. Keep the current queue if the fetch fails.
                                    val fresh = runCatching { repo.getRandomStations(settings.value.randomBatchSize) }.getOrElse { emptyList() }
                                    if (fresh.isNotEmpty()) {
                                        _rotationQueue.value = fresh
                                        rotationBaseQueue = fresh
                                        mode = RotationMode.CUSTOM
                                    }
                                }
                            }
                        }
                        currentIndex = 0
                        break@inner
                    }
                    val station = liveStations[currentIndex]
                    val reachable = reachabilityCache.remove(station.streamUrl) ?: isReachable(station.streamUrl)
                    if (!reachable) {
                        currentIndex++
                        if (++consecutiveSkips >= liveStations.size) {
                            _rotationState.value = RotationState()
                            return@launch
                        }
                        continue@inner
                    }
                    consecutiveSkips = 0
                    playInternal(station, openDetail = firstPlay && openDetailOnFirstPlay)
                    firstPlay = false
                    val prewarmJob = launch(Dispatchers.IO) {
                        var look = currentIndex + 1
                        var found = 0
                        while (look < liveStations.size && found < 3 && isActive) {
                            val url = liveStations[look].streamUrl
                            if (!reachabilityCache.containsKey(url)) {
                                val ok = isReachable(url)
                                reachabilityCache[url] = ok
                                if (ok) found++
                            } else if (reachabilityCache[url] == true) {
                                found++
                            }
                            look++
                        }
                    }
                    _rotationState.update { it.copy(isActive = true, mode = mode, secondsRemaining = _liveMinutes.value * 60, totalSeconds = _liveMinutes.value * 60, stationIndex = currentIndex + 1, totalStations = liveStations.size, timerPaused = false, audioPaused = false) }
                    val direction = runCountdown()
                    prewarmJob.cancel()
                    if (!isActive) return@launch
                    currentIndex = when (direction) {
                        CountdownResult.Prev -> (currentIndex - 1).coerceAtLeast(0)
                        is CountdownResult.Jump -> direction.targetIndex
                        else -> currentIndex + 1
                    }
                }
                currentIndex = 0
            }
        }
    }

    private suspend fun runCountdown(): CountdownResult {
        var elapsed = 0L
        var lastLiveMinutes = _liveMinutes.value
        val tickMs = 200L
        while (currentCoroutineContext().isActive) {
            skipChannel.tryReceive().getOrNull()?.let { return it }
            val currentMinutes = _liveMinutes.value
            if (currentMinutes != lastLiveMinutes) {
                lastLiveMinutes = currentMinutes
                elapsed = 0L
            }
            val totalSec = currentMinutes * 60
            val remainingSec = (totalSec - (elapsed / 1000).toInt()).coerceAtLeast(0)
            _rotationState.update { it.copy(secondsRemaining = remainingSec, totalSeconds = totalSec) }
            if (remainingSec <= 0) return CountdownResult.Next
            val signal = withTimeoutOrNull(tickMs) { skipChannel.receive() }
            if (signal != null) return signal
            // Advance the countdown only when neither the user's hold (timerPaused), a paused
            // audio (audioPaused) nor an audio-focus loss (focusLost) has stopped it.
            val st = _rotationState.value
            if (!st.timerPaused && !st.audioPaused && !focusLost) elapsed += tickMs
        }
        return CountdownResult.Next
    }

    private val retries = StationRetries(
        scope = viewModelScope,
        player = object : StationRetries.Player {
            // openDetail=false: a background retry of the current station must not force the
            // now-playing screen open - that ejected the user out of Settings (any screen)
            // whenever a station kept failing.
            override fun startAgain() {
                _playerState.value.station?.let { playInternal(it, openDetail = false, resetErrors = false) }
            }

            override fun errorToneOn(durationMs: Long) {
                playbackService?.startErrorAudio(durationMs)
            }

            override fun errorToneOff() {
                playbackService?.stopErrorAudio()
            }

            override fun stop() {
                playbackService?.stopStationEngine()
            }

            override fun skip() = skipStation()
        },
        warn = { Log.w(TAG, it) },
    )

    private fun handleStationError() {
        // A recording that can't be read (deleted, folder permission gone) is not a flaky stream:
        // no retries, move on to the next one.
        _playingRecording.value?.let { rec ->
            Log.w(TAG, "Recording failed to play: ${rec.name}")
            android.widget.Toast.makeText(context, "Can't play ${rec.name}", android.widget.Toast.LENGTH_SHORT).show()
            onRecordingEnded(failed = true)
            return
        }
        retries.onFailure(inRotation = _rotationState.value.isActive)
    }

    fun skipStation() {
        // Lock screen / headset / web "next" while a recording plays = skip forward.
        if (_playingRecording.value != null) {
            skipForward()
            return
        }
        if (_snapclientHost.value.isNotEmpty()) {
            Log.d(TAG, "skipStation [SNAPCLIENT] canGoNext=${_streamCanGoNext.value}")
            if (_streamCanGoNext.value) {
                _playerState.update { it.copy(currentTrack = null, icyTitle = "") }
                sendPlayerControl("next")
            }
            return
        }
        val now = System.currentTimeMillis()
        if (now - lastSkipMs < 400) return
        lastSkipMs = now
        Log.d(TAG, "skipStation [QUANTUMCAST] → CountdownResult.Next")
        skipChannel.trySend(CountdownResult.Next)
    }
    fun skipPrevStation() {
        // Lock screen / headset / web "previous" while a recording plays = skip back.
        if (_playingRecording.value != null) {
            skipBackward()
            return
        }
        if (_snapclientHost.value.isNotEmpty()) {
            Log.d(TAG, "skipPrevStation [SNAPCLIENT] canGoPrevious=${_streamCanGoPrevious.value}")
            if (_streamCanGoPrevious.value) {
                _playerState.update { it.copy(currentTrack = null, icyTitle = "") }
                sendPlayerControl("previous")
            }
            return
        }
        val now = System.currentTimeMillis()
        if (now - lastSkipMs < 400) return
        lastSkipMs = now
        Log.d(TAG, "skipPrevStation [QUANTUMCAST] → CountdownResult.Prev")
        skipChannel.trySend(CountdownResult.Prev)
    }
    fun jumpToQueueStation(index: Int) {
        skipChannel.trySend(CountdownResult.Jump(index))
    }
    fun removeFromRotationQueue(index: Int) {
        val newQueue = _rotationQueue.value.toMutableList().also { if (index in it.indices) it.removeAt(index) }
        _rotationQueue.value = newQueue
        if (newQueue.isEmpty()) stopRotation()
    }
    fun clearTrackHistory() {
        viewModelScope.launch { playlists.clear() }
    }
    fun deleteTrackHistory(trackId: Long) {
        viewModelScope.launch { playlists.deleteTrack(trackId) }
    }
    fun toggleTimerPause() {
        _rotationState.update { it.copy(timerPaused = !it.timerPaused) }
    }

    // Shuffle ⇄ sequential the UPCOMING stations of a custom rotation (the currently-playing
    // station and anything already played stay put, so the countdown isn't interrupted). The
    // rotation loop live-reads _rotationQueue for CUSTOM, so the reorder takes effect on the
    // next advance without touching the running coroutine.
    fun toggleRotationOrder() {
        val st = _rotationState.value
        if (!st.isActive || st.mode != RotationMode.CUSTOM) return
        val newOrder = if (st.order == RotationOrder.SHUFFLED) RotationOrder.SEQUENTIAL else RotationOrder.SHUFFLED
        val q = _rotationQueue.value
        if (q.isEmpty()) {
            _rotationState.update { it.copy(order = newOrder) }
            return
        }
        val curIdx = (st.stationIndex - 1).coerceIn(0, q.lastIndex)
        val prefix = q.take(curIdx + 1)
        val remainingUuids = q.drop(curIdx + 1).map { it.uuid }.toSet()
        val newSuffix = when (newOrder) {
            RotationOrder.SHUFFLED -> q.drop(curIdx + 1).shuffled()
            RotationOrder.SEQUENTIAL -> rotationBaseQueue.filter { it.uuid in remainingUuids }
        }
        _rotationQueue.value = prefix + newSuffix
        _rotationState.update { it.copy(order = newOrder) }
    }

    // Cycle the end-of-queue behaviour OFF -> LOOP -> DISCOVER -> OFF. Honoured by the
    // rotation loop's wrap check; moot for endless RANDOM.
    fun cycleRepeatMode() {
        _rotationState.update {
            it.copy(
                repeatMode = when (it.repeatMode) {
                    RepeatMode.OFF -> RepeatMode.LOOP
                    RepeatMode.LOOP -> RepeatMode.DISCOVER
                    RepeatMode.DISCOVER -> RepeatMode.OFF
                },
            )
        }
    }
    fun stopRotation() {
        rotationJob?.cancel()
        rotationJob = null
        _rotationState.value = RotationState()
        stop()
    }
    fun cancelRotation() {
        rotationJob?.cancel()
        rotationJob = null
        _rotationState.value = RotationState()
    }

    // --- Search ---

    fun resetSearch() {
        _searchResults.value = UiState.Idle
    }
    fun searchStations(query: String) {
        if (query.isBlank()) {
            loadTopStations()
            return
        }
        viewModelScope.launch {
            _searchResults.value = UiState.Loading
            runCatching { repo.search(query, settings.value.searchLimit) }
                .onSuccess { _searchResults.value = UiState.Success(it) }
                .onFailure { _searchResults.value = UiState.Error(it.message ?: "Search failed") }
        }
    }
    fun loadTopStations() {
        viewModelScope.launch {
            _searchResults.value = UiState.Loading
            runCatching { repo.getTopStations(settings.value.searchLimit) }
                .onSuccess { _searchResults.value = UiState.Success(it) }
                .onFailure { _searchResults.value = UiState.Error(it.message ?: "Failed") }
        }
    }
    fun loadRandomStations() {
        viewModelScope.launch {
            _searchResults.value = UiState.Loading
            runCatching { repo.getRandomStations(settings.value.randomBatchSize) }
                .onSuccess { _searchResults.value = UiState.Success(it) }
                .onFailure { _searchResults.value = UiState.Error(it.message ?: "Failed") }
        }
    }

    // --- Country browser ---

    fun loadCountries() {
        if (_countryList.value is UiState.Success) return
        viewModelScope.launch {
            _countryList.value = UiState.Loading
            runCatching { repo.getCountries() }
                .onSuccess { _countryList.value = UiState.Success(it.filter { c -> c.name.isNotBlank() }) }
                .onFailure { _countryList.value = UiState.Error(it.message ?: "Failed") }
        }
    }
    fun selectCountry(country: Country) {
        _selectedCountry.value = country
        _countryStations.value = UiState.Loading
        viewModelScope.launch {
            runCatching { repo.getStationsByCountry(country.name, settings.value.searchLimit) }
                .onSuccess { _countryStations.value = UiState.Success(it) }
                .onFailure { _countryStations.value = UiState.Error(it.message ?: "Failed") }
        }
    }
    fun clearCountrySelection() {
        _selectedCountry.value = null
        _countryStations.value = UiState.Idle
    }

    // --- Favorites ---

    fun toggleFavorite(station: Station) {
        viewModelScope.launch { runCatching { repo.toggleFavorite(station) } }
    }
    fun toggleGroupExpanded(id: String) {
        _expandedGroupIds.update { ids -> if (id in ids) ids - id else ids + id }
    }
    fun createGroup(name: String, uuids: Set<String>) {
        viewModelScope.launch {
            val id = repo.createGroup(name, uuids)
            _expandedGroupIds.update { it + id }
        }
    }
    fun renameGroup(id: String, name: String) {
        viewModelScope.launch { repo.renameGroup(id, name) }
    }
    fun deleteGroup(id: String) {
        viewModelScope.launch {
            repo.deleteGroup(id)
            _expandedGroupIds.update { it - id }
        }
    }
    fun assignToGroup(uuids: Set<String>, groupId: String) {
        viewModelScope.launch { repo.assignToGroup(uuids, groupId, startOrder = favorites.value.count { it.groupId == groupId }) }
    }
    fun unassignFromGroup(uuids: Set<String>) {
        viewModelScope.launch { repo.unassignFromGroup(uuids) }
    }
    fun reorderFavoriteInGroup(uuid: String, newSortOrder: Int) {
        viewModelScope.launch { repo.updateFavoriteSortOrder(uuid, newSortOrder) }
    }
    fun reorderGroup(id: String, newSortOrder: Int) {
        viewModelScope.launch { repo.updateGroupSortOrder(id, newSortOrder) }
    }
    // --- Favorites backup (JSON, restorable) and playlist (M3U, for other players) ---

    private fun toast(msg: String) = viewModelScope.launch(Dispatchers.Main) {
        android.widget.Toast.makeText(context, msg, android.widget.Toast.LENGTH_LONG).show()
    }

    /** Writes the backup or playlist; the stream is opened and closed inside (the old export closed it early → empty files). */
    private suspend fun writeFavorites(m3u: Boolean, open: () -> OutputStream?): Int {
        val out = open() ?: error("Can't open the file")
        return if (m3u) {
            // Straight from the DB: the UI-facing flows may have no subscriber here.
            val favs = repo.getFavorites().first()
            out.use { it.write(FavoritesPlaylist.m3u(favs, repo.getGroups().first()).toByteArray()) }
            favs.size
        } else {
            repo.exportFavorites(out) // closes the stream itself
        }
    }

    /** Save to a user-picked document. */
    fun exportFavorites(uri: android.net.Uri, m3u: Boolean) = viewModelScope.launch(Dispatchers.IO) {
        runCatching { writeFavorites(m3u) { context.contentResolver.openOutputStream(uri, "wt") } }
            .onSuccess { toast("Exported $it favorites") }
            .onFailure { toast("Export failed: ${it.message}") }
    }

    /** Share via the Android share menu (WhatsApp, Telegram, email…). */
    fun shareFavorites(m3u: Boolean) = viewModelScope.launch(Dispatchers.IO) {
        runCatching {
            val dir = java.io.File(context.cacheDir, "share").apply { mkdirs() }
            val file = java.io.File(dir, FavoritesPlaylist.fileName(m3u))
            writeFavorites(m3u) { file.outputStream() }
            val uri = androidx.core.content.FileProvider.getUriForFile(context, "${context.packageName}.recordings", file)
            val send = Intent(Intent.ACTION_SEND)
                .setType(if (m3u) "audio/x-mpegurl" else "application/json")
                .putExtra(Intent.EXTRA_STREAM, uri)
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            context.startActivity(
                Intent.createChooser(send, "Share favorites").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            )
        }.onFailure { toast("Share failed: ${it.message}") }
    }

    /** A parsed backup waiting for the user's merge/replace choice (from Settings or an opened file). */
    private val _pendingImport = MutableStateFlow<tech.capullo.source.radiobrowser.data.repository.FavoritesBackup?>(null)
    val pendingImport: StateFlow<tech.capullo.source.radiobrowser.data.repository.FavoritesBackup?> = _pendingImport

    fun readFavoritesFile(uri: android.net.Uri) = viewModelScope.launch(Dispatchers.IO) {
        val backup = runCatching {
            context.contentResolver.openInputStream(uri)?.use { repo.readFavoritesBackup(it) }
        }.getOrNull()
        if (backup == null) toast("This isn't a QuantumCast favorites file") else _pendingImport.value = backup
    }

    fun importPending(replace: Boolean) {
        val backup = _pendingImport.value ?: return
        _pendingImport.value = null
        viewModelScope.launch(Dispatchers.IO) {
            runCatching { repo.importFavorites(backup, replace) }
                .onSuccess { r ->
                    toast(
                        if (replace) {
                            "Replaced favorites with ${r.added} from the file"
                        } else {
                            "Imported ${r.added} new favorites" + if (r.alreadyThere > 0) " (${r.alreadyThere} already there)" else ""
                        },
                    )
                }
                .onFailure { toast("Import failed: ${it.message}") }
        }
    }

    fun cancelImport() {
        _pendingImport.value = null
    }

    // --- Snapclient (QuantumCast tab) ---

    // Manual listen-in: the user types whichever port they KNOW, usually the HTTP port from the
    // web-player URL. A broadcaster's ports are one consecutive stream/tcp/http block, so resolve()
    // probes the typed port and the two above it for its listen.json and learns all three. If nothing
    // resolves (stock/legacy server, or the typed port really was a stream port), fall back to
    // treating the typed port as a direct stream port with the default control port.
    // Navigate / show the "connecting" UI IMMEDIATELY - the listen.json probes are network round-trips
    // (up to a few seconds each on an unreachable host); making the user stare at an unchanged Home
    // until they return reads as a frozen tap. So show the connecting screen synchronously, then dial
    // once resolved.
    fun connectManually(host: String, typedPort: Int?) {
        showConnectingTo(host)
        viewModelScope.launch {
            val ports = tech.capullo.audio.snapcast.SnapserverListenInfo.resolve(host, typedPort, defaultHttpPort = 1680)
            if (ports != null) {
                playbackService?.connectAsSnapclient(host, ports.streamPort, ports.httpPort)
            } else {
                playbackService?.connectAsSnapclient(host, typedPort ?: 1604, 1680)
            }
        }
    }

    fun connectToSnapserver(host: String, port: Int = 1604, httpPort: Int = 1680) {
        showConnectingTo(host)
        playbackService?.connectAsSnapclient(host, port, httpPort)
    }

    // A scanned capullo join QR (JoinUrl), handed over by MainActivity: the same listener mode as a
    // discovered or typed server, with routeJoin deciding where the snapclient dials. A cold start
    // from the QR gets here before the PlaybackService bind completes, so wait for it (the same
    // bound auto-entangle uses; the synthetic station set here already keeps that from starting).
    fun joinStation(target: tech.capullo.audio.snapcast.JoinTarget) {
        // A tunnel host is no use to Home's manual-connect shortcut, which dials plain tcp.
        showConnectingTo(target.host, rememberHost = !target.secure)
        viewModelScope.launch {
            withTimeoutOrNull(5_000) { while (playbackService == null) delay(50) }
            val svc = playbackService ?: return@launch
            val route = routeJoin(target)
            svc.connectAsSnapclient(route.host, route.port, route.httpPort, route.scheme)
        }
    }

    // The UI/state transition into listener mode: swap to a synthetic station for [host] and navigate to
    // the now-playing screen. No network work, so it can run synchronously ahead of the actual dial.
    private fun showConnectingTo(host: String, rememberHost: Boolean = true) {
        // Stop any active rotation and Shazam - we're switching to listener mode
        cancelRotation()
        shazamJob?.cancel()
        shazamJob = null
        _isShazamRunning.value = false
        // Synthetic station so NowPlayingBar + Screen show the connected server
        _playerState.update {
            it.copy(
                station = tech.capullo.source.radiobrowser.data.model.Station(uuid = "snapclient-$host", name = host),
                isPlaying = false,
                icyTitle = "",
                currentTrack = null,
            )
        }
        _streamStats.value = null
        _showDetailScreen.value = true
        if (rememberHost) viewModelScope.launch { settingsRepo.setLastManualHost(host) }
    }

    fun disconnectSnapclient() {
        playbackService?.disconnectSnapclient()
        _playerState.update { it.copy(station = null, isPlaying = false) }
        _showDetailScreen.value = false
    }

    fun setSnapclientChannel(channel: String) {
        playbackService?.setSnapclientChannel(channel)
    }

    fun toggleStreamLock() {
        playbackService?.toggleStreamLock()
    }

    fun adjustClientVolume(clientId: String, muted: Boolean, percent: Int) {
        Log.d(TAG, "adjustClientVolume: client=$clientId percent=$percent muted=$muted")
        viewModelScope.launch { playbackService?.adjustClientVolume(clientId, percent, muted) }
    }

    fun adjustClientLatency(clientId: String, latencyMs: Int) {
        viewModelScope.launch { playbackService?.adjustClientLatency(clientId, latencyMs) }
    }

    fun changeClientChannel(clientId: String, channel: String) {
        Log.d(TAG, "changeClientChannel: client=$clientId channel=$channel")
        playbackService?.changeClientChannel(clientId, channel)
    }

    fun resetSelf() {
        playbackService?.resetSelf()
    }

    fun resetAll() {
        playbackService?.resetAll()
    }

    // --- Settings ---

    fun updateSetting(block: suspend SettingsRepository.() -> Unit) {
        viewModelScope.launch { settingsRepo.block() }
    }
    fun setShareService(v: tech.capullo.quantumcast.data.settings.ShareService) {
        viewModelScope.launch { settingsRepo.setShareService(v) }
    }

    /** The user has read that a store was replaced by its defaults (StoreResetDialog). */
    fun acknowledgeStoreReset() {
        viewModelScope.launch {
            if (settings.value.resetNotice) settingsRepo.acknowledgeReset()
            if (recordingPrefs.value?.resetNotice == true) recordings.acknowledgeReset()
        }
    }

    /** Set the snapserver base port (0 = random). Applied on the next broadcast start. A
     *  negative value auto-picks a random base so "fixed" can be enabled without typing one. */
    fun setSnapserverFixedPort(base: Int) {
        viewModelScope.launch {
            val v = if (base < 0) (30000..50000).random() else base
            settingsRepo.setSnapserverFixedPort(v)
        }
    }

    /** The service takes the new name from the `customNameJob` collector, as for every change. */
    fun setCustomServerName(v: String) {
        viewModelScope.launch { settingsRepo.setCustomServerName(v) }
    }

    // --- Shazam ---

    fun identifyNow() {
        _playerState.value.station?.streamUrl?.let { startShazamLoop(it) }
    }
    fun cancelIdentify() {
        shazamJob?.cancel()
        shazamJob = null
        _isShazamRunning.value = false
    }

    private fun startShazamLoop(streamUrl: String) {
        shazamJob?.cancel()
        _isShazamRunning.value = true
        // The station this loop identifies, fixed here: playerState already names the next station
        // while a previous loop's last capture is still finishing.
        val station = _playerState.value.station
        shazamJob = viewModelScope.launch(Dispatchers.IO) {
            delay(4_000)
            while (isActive) {
                // A defect in the detection must not look like "no song": log what it throws. A
                // cancelled round throws too, and that is no failure.
                val result = runCatching { ShazamRecognizer.recognize(streamUrl, context) }
                    .onFailure {
                        if (it !is CancellationException) Log.w(TAG, "song detection failed", it)
                    }
                    .getOrNull()
                // recognize() isn't cancellable mid-capture: its result can land after this loop
                // was cancelled for another station. It describes that station's audio, so it
                // must not become this one's track or go into this one's playlist.
                ensureActive()
                // Same for a recording that started playing meanwhile.
                if (_playingRecording.value != null) {
                    _isShazamRunning.value = false
                    return@launch
                }
                _isShazamRunning.value = false
                if (AudioCapturer.lastOutRate > 0) {
                    _streamStats.value = StreamStats(codec = AudioCapturer.lastCodec, bitrate = AudioCapturer.lastBitrate / 1000, sampleRate = AudioCapturer.lastOutRate, channels = AudioCapturer.lastOutCh)
                }
                if (result != null) {
                    val entry = result.copy(stationName = station?.name ?: "", stationCountryCode = station?.countryCode ?: "")
                    _playerState.update { it.copy(currentTrack = entry) }
                    if (station != null) {
                        // A failed write costs this one song, not the identification loop.
                        try {
                            playlists.record(station, entry, settings.value.maxHistorySongs)
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            Log.w(TAG, "playlist write failed", e)
                        }
                    }
                    if (result.trackName.isNotBlank()) {
                        withContext(Dispatchers.Main) {
                            playbackService?.updateIcyTitle("${result.trackName} - ${result.artistName}")
                            playbackService?.updateIdentifiedTrack(
                                result.trackName,
                                result.artistName,
                                result.youtubeUrl,
                                result.spotifyUrl,
                                result.appleMusicUrl,
                            )
                            if (result.artworkUrl.isNotBlank()) {
                                playbackService?.updateArtwork(result.artworkUrl)
                            }
                        }
                    }
                } else {
                    _playerState.update { it.copy(currentTrack = null) }
                    playbackService?.updateIdentifiedTrack("", "")
                    playbackService?.updateArtwork("")
                }
                val intervalMs = (settings.value.shazamIntervalSeconds - 4).coerceAtLeast(10) * 1000L
                delay(intervalMs)
                if (isActive) _isShazamRunning.value = true
            }
        }
    }

    // --- Sleep timer ---

    /** [seconds] replaces the length from the settings; only the debug hook passes it. */
    fun toggleSleepTimer(seconds: Int? = null) {
        if (_sleepTimerActive.value) {
            sleepTimerJob?.cancel()
            sleepTimerJob = null
            _sleepTimerActive.value = false
            _sleepTimerSecondsRemaining.value = 0
        } else {
            val totalSec = seconds ?: (settings.value.sleepTimerMinutes * 60)
            _sleepTimerActive.value = true
            _sleepTimerSecondsRemaining.value = totalSec
            sleepTimerJob = viewModelScope.launch {
                val startMs = System.currentTimeMillis()
                while (isActive) {
                    val remaining = (totalSec - ((System.currentTimeMillis() - startMs) / 1000).toInt()).coerceAtLeast(0)
                    _sleepTimerSecondsRemaining.value = remaining
                    if (remaining <= 0) {
                        _sleepTimerActive.value = false
                        // A broadcaster's timer is the Pause button: the song detection stops,
                        // a failing station is held, the rotation waits. On a phone that listens
                        // to another phone's broadcast the earphones rule decides: it pauses the
                        // broadcast when nobody else listens, else only this phone goes silent.
                        if (_snapclientHost.value.isEmpty()) pause() else playbackService?.sleepTimerEnded()
                        return@launch
                    }
                    delay(1000)
                }
            }
        }
    }

    // --- Utilities ---

    private suspend fun isReachable(url: String): Boolean = withContext(Dispatchers.IO) {
        try {
            val parsed = java.net.URL(url)
            val port = if (parsed.port != -1) parsed.port else (if (parsed.protocol == "https") 443 else 80)
            java.net.Socket().use { it.connect(java.net.InetSocketAddress(parsed.host, port), 1500) }
            true
        } catch (_: Exception) {
            false
        }
    }

    override fun onCleared() {
        rotationJob?.cancel()
        shazamJob?.cancel()
        sleepTimerJob?.cancel()
        disconnectPlayer()
        super.onCleared()
    }

    // --- ADB self-test ---
    // Trigger: adb shell am start -n tech.capullo.quantumcast/.MainActivity --es dbg snaptest
    // Monitors: adb logcat | grep -E "SnapTest|QCPlaybackService|SnapserverProcess|SnapclientProcess"
    fun startSnapTest() = startSnapTest(null, null)

    /**
     * Rig broadcast starter. [url]/[name] override the default station so a test can control the
     * PROGRAM MATERIAL, which is a first-class variable for calibration: the mic capture is
     * cross-correlated against this audio, so sustained/loopy/tonal material self-correlates and
     * smears the peak (rig-observed: the reference speaker became undetectable on ambient tracks at
     * a level where it had measured z=13), while percussive broadband material gives a sharp one.
     */
    fun startSnapTest(url: String?, name: String?) {
        val station = url ?: "https://ice2.somafm.com/groovesalad-256-mp3"
        val title = name ?: "SnapTest: Groove Salad"
        Log.i("SnapTest", "=== SNAP TEST START ===")
        Log.i("SnapTest", "Mode: QUANTUMCAST | Station: $title | $station")
        _showDetailScreen.value = true
        // Call playStation directly with QUANTUMCAST - bypasses DataStore so mode is guaranteed
        playbackService?.playStation(
            url = station,
            title = title,
            artist = "SomaFM",
            uuid = "snaptest-001",
            favicon = "",
            broadcastMode = tech.capullo.quantumcast.data.settings.BroadcastMode.QUANTUMCAST,
        ) ?: Log.e("SnapTest", "FAIL: PlaybackService not bound yet - retry in 2s")
        Log.i("SnapTest", "=== SNAP TEST playStation dispatched ===")
    }

    companion object {
        private const val TAG = "RadioViewModel"
    }
}
