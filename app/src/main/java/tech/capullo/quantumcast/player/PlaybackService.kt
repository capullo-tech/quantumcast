package tech.capullo.quantumcast.player

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Binder
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.SystemClock
import android.support.v4.media.MediaMetadataCompat
import android.support.v4.media.session.MediaSessionCompat
import android.support.v4.media.session.PlaybackStateCompat
import android.util.Log
import android.widget.Toast
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.Metadata
import androidx.media3.common.PlaybackException
import androidx.media3.common.PlaybackParameters
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.datasource.TransferListener
import androidx.media3.datasource.okhttp.OkHttpDataSource
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.audio.AudioSink
import androidx.media3.exoplayer.audio.DefaultAudioSink
import androidx.media3.exoplayer.audio.TeeAudioProcessor
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.exoplayer.upstream.DefaultLoadErrorHandlingPolicy
import androidx.media3.extractor.DefaultExtractorsFactory
import androidx.media3.extractor.metadata.icy.IcyInfo
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import tech.capullo.audio.calibration.AndroidOsVolume
import tech.capullo.audio.calibration.FileAlignmentMemory
import tech.capullo.audio.calibration.FileCalibrationHistory
import tech.capullo.audio.calibration.FileCalibrationJournal
import tech.capullo.audio.calibration.FileCalibrationLog
import tech.capullo.audio.calibration.FileOsVolumeJournal
import tech.capullo.audio.calibration.FileVolumeUndo
import tech.capullo.audio.contracts.NowPlaying
import tech.capullo.audio.contracts.PlaybackController
import tech.capullo.audio.player.AudioFocusController
import tech.capullo.audio.player.BalanceAudioProcessor
import tech.capullo.audio.player.DeviceSilence
import tech.capullo.audio.player.GainAudioProcessor
import tech.capullo.audio.player.LiveLoudnessAgcProcessor
import tech.capullo.audio.player.OutputWatcher
import tech.capullo.audio.player.SnapcastPcmFormat
import tech.capullo.audio.player.SnapcastPcmSink
import tech.capullo.audio.snapcast.SnapcastArt
import tech.capullo.audio.snapcast.SnapcastArtwork
import tech.capullo.audio.snapcast.SnapcastRemoteArt
import tech.capullo.audio.snapcast.SnapcastStreamControl
import tech.capullo.audio.snapcast.Snapclient
import tech.capullo.audio.snapcast.Snapserver
import tech.capullo.audio.snapcast.SnapserverPorts
import tech.capullo.audio.snapcast.deviceState
import tech.capullo.audio.snapcast.firstArtist
import tech.capullo.audio.snapcast.isLocal
import tech.capullo.audio.snapcast.isLocalClientId
import tech.capullo.audio.snapcast.othersListening
import tech.capullo.audio.snapcast.withoutReferenceTaps
import tech.capullo.audio.tunnel.TunnelManager
import tech.capullo.audio.ui.DeviceSilenceText
import tech.capullo.quantumcast.MainActivity
import tech.capullo.quantumcast.data.settings.BroadcastMode
import tech.capullo.quantumcast.data.settings.SettingsRepository
import tech.capullo.source.radiobrowser.resolver.PlaylistResolver
import java.nio.ByteBuffer
import java.nio.ByteOrder
import javax.inject.Inject
import kotlin.random.Random

@AndroidEntryPoint
@androidx.annotation.OptIn(UnstableApi::class)
class PlaybackService : Service() {

    @Inject
    lateinit var settingsRepository: SettingsRepository

    @Inject
    lateinit var tunnelManager: TunnelManager

    // --- State exposed to ViewModel ---

    data class PlaybackState(
        val stationName: String = "",
        val stationUrl: String = "",
        val stationFavicon: String = "",
        val stationCountry: String = "",
        val stationUuid: String = "",
        val isPlaying: Boolean = false,
        val isBuffering: Boolean = false,
        val bufferingPercent: Float = 0f,
        val icyTitle: String = "",
        val broadcastMode: BroadcastMode = BroadcastMode.QUANTUMCAST,
        val snapclientHost: String = "",
        val snapclientPort: Int = 1604,
        /** How the listener's snapclient dials: `tcp` on the LAN, `wss` through a public-link join. */
        val snapclientScheme: String = "tcp",
        /** This broadcaster's resolved HTTP (web player + control) port - for the web/QR URL. */
        val broadcastHttpPort: Int = 1680,
        /**
         * Snapserver up and serving, so broadcastHttpPort is real. QC had no such flag - broadcast
         * liveness lived only in `snapserverProcess != null && snapserverJob?.isActive`, which a
         * flow cannot observe. Set in startSnapcast, cleared in stopSnapcast: the only two places
         * that own the snapserver's lifetime.
         */
        val isBroadcasting: Boolean = false,
        val snapclientChannel: String = "stereo",
        /**
         * This phone's own Snapcast client. Null while none runs: stopped for another app
         * ([focusLost]), for the earphones rule, after a long pause, or because nothing plays.
         */
        val snapclientState: Snapclient.ConnectionState? = null,
        /**
         * The audio focus went to another app and the local client stopped for it, while the
         * broadcast, or the station this phone joined, goes on for the others. False again once
         * a client starts, the focus comes back, or the client is stopped for another reason.
         * The rotation countdown waits while it is true.
         */
        val focusLost: Boolean = false,
        val snapcastGroups: List<tech.capullo.audio.snapcast.Group> = emptyList(),
        val snapcastStreamArtUrl: String = "",
        val artworkUrl: String = "", // Shazam artwork; falls back to favicon
        val streamCanPlay: Boolean = false,
        val streamCanPause: Boolean = false,
        /** The stream takes control commands at all. False until its properties have arrived. */
        val streamCanControl: Boolean = false,
        val streamCanGoNext: Boolean = false,
        val streamCanGoPrevious: Boolean = false,
        val snapserverHostname: String = "",
        val snapcastStationName: String = "",
        val snapcastTrackName: String = "",
        val snapcastArtistName: String = "",
        val snapcastCountry: String = "",
        val snapcastCountryCode: String = "",
        val snapcastCodec: String = "",
        val snapcastBitrate: Int = 0,
        val snapcastUrl: String = "",
        val snapcastYoutubeUrl: String = "",
        val snapcastSpotifyUrl: String = "",
        val snapcastAppleMusicUrl: String = "",
        val snapcastTags: String = "",
        val snapcastUuid: String = "",
        val snapclientDisplayName: String = "",
        val stationCountryCode: String = "",
        val stationCodec: String = "",
        val stationBitrate: Int = 0,
        val stationTags: String = "",
        val shazamTrackName: String = "",
        val shazamArtistName: String = "",
        val shazamYoutubeUrl: String = "",
        val shazamSpotifyUrl: String = "",
        val shazamAppleMusicUrl: String = "",
        val isStreamLocked: Boolean = false,
        /** What the earphones rule holds; while silent on this device the app shows Play. */
        val silence: DeviceSilence.Status = DeviceSilence.Status.NONE,
        /** Playing a recording (seekable file), not a live station. */
        val mediaMode: Boolean = false,
    ) {
        /**
         * What the buttons, the notification and the lock screen show. While this phone is
         * silent after a disconnect it is Play, although the broadcast plays for the others:
         * the next press brings the sound back here.
         */
        val showsPlaying: Boolean get() = isPlaying && !silence.silentHere

        /**
         * What a phone that listens to this stream sees of the broadcaster's lock: the stream
         * takes commands, and allows neither Play nor Pause (`SnapcontrolPlugin` reports a lock
         * that way). Before the properties arrive nothing is known, and that is not a lock.
         */
        val remoteStreamLocked: Boolean get() = streamCanControl && !streamCanPlay && !streamCanPause

        /**
         * This state with nothing left of the stream the control client was reading. Stream
         * properties are merged field by field and a blank field keeps the previous value, so a
         * station that sends no country, codec or URL (CapulloTube, Telecloud) would otherwise
         * show the ones of the stream read before it: this device's own broadcast, or the last
         * station it listened to.
         */
        fun withoutRemoteStream(): PlaybackState = copy(
            icyTitle = "",
            snapcastGroups = emptyList(),
            snapcastStreamArtUrl = "",
            streamCanPlay = false,
            streamCanPause = false,
            streamCanControl = false,
            streamCanGoNext = false,
            streamCanGoPrevious = false,
            snapcastStationName = "",
            snapcastTrackName = "",
            snapcastArtistName = "",
            snapcastCountry = "",
            snapcastCountryCode = "",
            snapcastCodec = "",
            snapcastBitrate = 0,
            snapcastUrl = "",
            snapcastYoutubeUrl = "",
            snapcastSpotifyUrl = "",
            snapcastAppleMusicUrl = "",
            snapcastTags = "",
            snapcastUuid = "",
            snapclientDisplayName = "",
        )

        /**
         * This state describing the stream as [meta] does, with [artUrl] its art resolved against
         * the server. A broadcaster publishes its whole metadata on every change
         * (`SnapcontrolMetadataMapper`), so a field missing from [meta] is one the stream no
         * longer has and is cleared: keeping it showed the previous station's country, codec and
         * tags, or the previous song's links, under the new one. [icyTitle] alone keeps its value
         * through a blank title, since this device's own broadcast reads it back too.
         */
        fun describedBy(meta: tech.capullo.audio.snapcast.StreamMetadata, artUrl: String): PlaybackState {
            val title = meta.title.orEmpty()
            return copy(
                icyTitle = title.ifBlank { icyTitle },
                snapcastTrackName = title,
                snapcastArtistName = meta.firstArtist(),
                snapcastStationName = meta.station.orEmpty(),
                snapcastStreamArtUrl = artUrl,
                snapcastCountry = meta.country.orEmpty(),
                snapcastCountryCode = meta.countryCode.orEmpty(),
                snapcastCodec = meta.codec.orEmpty(),
                snapcastBitrate = meta.bitrate ?: 0,
                snapcastUrl = meta.url.orEmpty(),
                snapcastYoutubeUrl = meta.youtubeUrl.orEmpty(),
                snapcastSpotifyUrl = meta.spotifyUrl.orEmpty(),
                snapcastAppleMusicUrl = meta.appleMusicUrl.orEmpty(),
                snapcastTags = meta.tags.orEmpty(),
                snapcastUuid = meta.uuid.orEmpty(),
            )
        }
    }

    private val _state = MutableStateFlow(PlaybackState())
    val state: StateFlow<PlaybackState> = _state.asStateFlow()

    // --- IPC ---

    inner class LocalBinder : Binder() {
        fun getService(): PlaybackService = this@PlaybackService
    }

    private val binder = LocalBinder()

    override fun onBind(intent: Intent?): IBinder = binder

    // --- Playback engine (ExoPlayer → TeeAudioProcessor → FIFO) ---

    // ExoPlayer decodes the stream; a custom DefaultAudioSink chain (see
    // FifoAudioSink.kt) forces 44100:16:2 and tees the PCM into the Snapcast
    // FIFO. Player volume is 0 - local audio comes from the snapclient; the
    // tee sits before volume so the FIFO always gets full-scale PCM.
    private var exoPlayer: ExoPlayer? = null
    private var pcmSink: SnapcastPcmSink? = null

    @Volatile private var intentionalStop = false

    // Playlist resolution (.pls/.m3u/.asx → first stream entry; VLC did this
    // internally, ExoPlayer has no extractor for plain playlists).
    private var resolveJob: Job? = null
    private var engineUrl = "" // URL actually handed to ExoPlayer (post-resolution)
    private var engineCachingMs = 1500

    // Stereo balance applied to the broadcast mix (before the FIFO tee, so every listener -
    // local snapclient, LAN clients, web players - hears the same image). Persistent across
    // station changes; the per-station renderers factory references this same instance, and
    // an onCreate observer keeps its @Volatile balance in sync with Settings live.
    private val balanceProcessor = BalanceAudioProcessor()

    // Volume normalization for the broadcast mix - same "before the FIFO tee" placement as
    // balanceProcessor above, right after it in the chain. gainProcessor applies whatever gain
    // agcProcessor (a passthrough that measures loudness and slews the gain toward -18 LUFS over
    // tens of seconds - see its class doc for why a live rolling estimate, not a per-track cache
    // like Telecloud's, is the right design for a stream with no fixed track boundaries) computes.
    // Persistent across station changes, same reasoning as balanceProcessor; an onCreate observer
    // keeps agcProcessor.enabled in sync with Settings live.
    private val gainProcessor = GainAudioProcessor()
    private val agcProcessor = LiveLoudnessAgcProcessor(gainProcessor)

    @Volatile private var triedPlaylistFallback = false

    @Volatile private var customServerName: String = ""

    // Snapserver base port (0 = OS-assigned/random). Cached from Settings so ensureSnapserver
    // can read it synchronously; applied on the next broadcast start.
    @Volatile private var snapserverFixedPort: Int = 0

    // Settings: whether an ultrasound calibration raises every phone's media volume, and to what.
    @Volatile private var calibrationRaiseVolume: Boolean = true

    @Volatile private var calibrationMaxVolumePercent: Int =
        tech.capullo.audio.calibration.UltrasoundCalibrator.DEFAULT_BOOST_CEILING_PERCENT

    // --- Acoustic sync calibration (mic vs broadcast-PCM cross-correlation) ---

    /**
     * The calibration, assembled once instead of at every call site.
     *
     * Everything here that looks app-specific is app-specific: where the journal files live, how a
     * boost lease is published, and which clients this service currently sees. The rest — building
     * the calibrator, ordering the client list, focus suppression, state mirroring, undo, crash
     * recovery — is identical in every app on the platform and lives in the library.
     */
    private val calHost by lazy {
        tech.capullo.audio.calibration.CalibrationHost(
            context = this,
            control = { snapcastControl },
            connectedClients = {
                _state.value.snapcastGroups.flatMap { it.clients }.filter { it.connected }.map {
                    tech.capullo.audio.calibration.SyncCalibrator.CalClient(
                        id = it.id,
                        name = it.config.name,
                        latencyMs = it.config.latency,
                        volumePercent = it.config.volume.percent,
                        muted = it.config.volume.muted,
                        outputVolume = it.deviceState.outputVolume,
                        outputType = it.deviceState.outputType,
                    )
                }
            },
            // ALL clients, connected or not — see the parameter's own note. Matches what this
            // service passed before the extraction.
            clientLatencies = {
                _state.value.snapcastGroups.flatMap { it.clients }
                    .associate { it.id to it.config.latency }
            },
            localClientId = { snapclient?.storedHostId.orEmpty() },
            reference = { ring -> armReference(ring, "calibrate") },
            publishOsBoost = { targets, leaseMs -> publishCalBoost(targets, leaseMs) },
            // ColorOS signals a focus loss when this app's own recorder opens, which would stop the
            // local snapclient — the reference speaker — mid measurement.
            suppressAudioFocusLosses = { audioFocus.suppressLosses = it },
            nowPlaying = {
                val st = _state.value
                "${st.stationName} | ${st.icyTitle.ifEmpty { st.snapcastTrackName }}"
            },
            refreshStatus = { snapcastControl?.sendGetStatus() },
            journal = calibrationJournal,
            history = calibrationHistory,
            volumeUndo = calibrationVolumeUndo,
            runLog = calibrationLog,
            alignment = calibrationAligned,
            raiseVolumes = { calibrationRaiseVolume },
            boostCeilingPercent = { calibrationMaxVolumePercent },
        )
    }

    /** The calibration the sheet shows: this phone's own run, or, on a phone listening to a
     *  broadcaster that takes requests, that broadcaster's run as [calAsker] has it. Refusals
     *  decided here are published on the host's flow via [CalibrationHost.refuse], so the UI has
     *  one source of truth. */
    val calibrationState: StateFlow<tech.capullo.audio.calibration.SyncCalibrator.State> by lazy {
        combine(calHost.state, calAsker.state) { own, asked ->
            if (asked != null && own !is tech.capullo.audio.calibration.SyncCalibrator.State.Running) asked else own
        }.stateIn(scope, SharingStarted.Eagerly, calHost.state.value)
    }

    /** True while this phone listens to a broadcaster that takes calibration requests: its
     *  calibrate button then asks that broadcaster ([askToCalibrate]). */
    val calibrationOffered: StateFlow<Boolean> by lazy {
        calAsker.state.map { it != null }.stateIn(scope, SharingStarted.Eagerly, false)
    }

    /** A listening phone's requests to the broadcaster, through its own snapclient's state. */
    private val calAsker by lazy {
        tech.capullo.audio.calibration.CalibrationAsker(scope, { id -> snapclient?.askCalibration(id) })
    }

    /** Mutex for the DIAGNOSTICS (micz, pcmdump, levelsweep). The calibration keeps its own job
     *  inside the host; [calibrationBusy] checks both. */
    private var calibrationJob: Job? = null

    // Armed ring for the running calibration. Held here (not by the calibrator) so an
    // engine restart mid-run re-arms the NEW sink in startEngine and the tap survives.
    @Volatile private var calibrationTap: tech.capullo.audio.calibration.ReferencePcmRing? = null

    // Crash journal for calibration: restored on control connect (undoes a killed run).
    private val calibrationJournal by lazy { FileCalibrationJournal(this) }

    // Append-only log of verified corrections (data for a future per-sink damping policy).
    private val calibrationHistory by lazy { FileCalibrationHistory(this) }

    // Pre-balance volumes, so the balance's persistent writes are one action away from reverted.
    private val calibrationVolumeUndo by lazy { FileVolumeUndo(this) }

    // What a calibration logged, kept when logcat has turned over. `--es dbg callog` copies it out.
    private val calibrationLog by lazy { FileCalibrationLog(this) }

    // What the ultrasound runs learned per speaker (latency, probe, place, drift). The host
    // forgets a speaker when its client connects again (it may play through another output), all
    // of them when this phone's own output changes and on "start fresh".
    private val calibrationAligned by lazy { FileAlignmentMemory(this) }

    /** This device's OS media-volume boost, the knob with real headroom when a client is too quiet
     *  to attribute (the snapclient SW gain is already 100% by default). Leased: the calibrating
     *  server refreshes it while it works, and it restores itself if that stops — see
     *  [tech.capullo.audio.calibration.OsVolumeBoost] and SPEC-os-volume-boost.md. */
    private val osVolumeBoost by lazy {
        tech.capullo.audio.calibration.OsVolumeBoost(AndroidOsVolume(this), FileOsVolumeJournal(this))
    }
    private var calBoostTicker: Job? = null

    /** The boost lease this device is currently broadcasting as the calibrating server, or null.
     *  Rides [buildSnapNowPlaying]'s extras out to every client. */
    @Volatile private var calBoostLease: String? = null

    /** What this broadcaster says to its clients about calibration requests, the JSON of a
     *  [tech.capullo.audio.calibration.CalibrationOffer]; null while it does not broadcast. Rides
     *  [buildSnapNowPlaying]'s extras like [calBoostLease]. */
    @Volatile private var calOffer: String? = null

    /** The last request answered: its id, and why it did not run (null: it ran). */
    @Volatile private var calAnswer: Pair<String, String?>? = null
    private var calOfferJob: Job? = null

    /** Per client, the request id answered last: the server hands a client's state on again
     *  after each of its hellos, and the same id must not run twice. */
    private val calRequestsAnswered = java.util.concurrent.ConcurrentHashMap<String, String>()

    /**
     * Requires RECORD_AUDIO already granted (Settings UI requests it before calling).
     *
     * While this device broadcasts, the run is the ultrasound one: probes mixed into this server's
     * stream, one speaker at a time; nothing follows it. [askedBy]: the listening phone whose
     * request it answers ([answerCalibrationRequests]). A client has no stream to mix into: its
     * button asks the broadcaster instead ([askToCalibrate]), and only the rig's
     * `--es dbg calibrate` still gets it the music run here, as it does a broadcaster asked for
     * [music] (`--ez music true`).
     */
    fun startSyncCalibration(music: Boolean = false, askedBy: String? = null) {
        // BUSY covers the diagnostics too. micz, pcmdump and levelsweep share calibrationJob as a
        // mutex, and the host keeps its own job, so checking only one of the two would let a
        // diagnostic and a calibration record the room at the same time — two recorders, one of
        // them writing latencies underneath the other.
        if (calibrationBusy()) {
            Log.w("SyncCalibrator", "calibrate ignored: a run is already in progress")
            return
        }
        if (checkSelfPermission(android.Manifest.permission.RECORD_AUDIO) !=
            android.content.pm.PackageManager.PERMISSION_GRANTED
        ) {
            return calHost.refuse("microphone permission not granted")
        }
        // WHICH ROLE THIS DEVICE IS IN is the app's knowledge, so the check stays here even though
        // the run itself has moved to the library. A broadcaster mirrors its FIFO buffers; a client
        // starts a silent second snapclient; anything else has no reference PCM and cannot measure.
        if (pcmSink == null) {
            val st = _state.value
            if (st.broadcastMode != BroadcastMode.SNAPCLIENT) {
                return calHost.refuse(
                    "neither broadcasting nor connected as a client — nothing to calibrate",
                )
            }
            if (snapclient == null || st.snapclientHost.isEmpty()) return calHost.refuse("snapclient not running")
        }
        val probes = if (!music && pcmSink != null) snapserver?.probes else null
        if (probes == null) Log.i("SyncCalibrator", "calibrate: the music run")
        calHost.start(scope, probes, askedBy)
    }

    /** Forgets what the ultrasound runs learned and sets every connected speaker's latency to 0.
     *  Only while this phone broadcasts; says what it did in a toast, also when it refused. */
    fun startFreshCalibration() {
        val text = when {
            calibrationBusy() -> "A calibration is running: start fresh after it"
            calHost.startFresh(scope, broadcasting = pcmSink != null && snapserver != null) ->
                "Every speaker forgotten and at latency 0. Calibrate to align them again"
            else -> (calHost.state.value as? tech.capullo.audio.calibration.SyncCalibrator.State.Failed)?.reason
                ?: "Start fresh did not run"
        }
        Handler(Looper.getMainLooper()).post { Toast.makeText(this, text, Toast.LENGTH_LONG).show() }
    }

    /** A listening phone's calibrate button: asks the broadcaster for its ultrasound run. */
    fun askToCalibrate() {
        val st = _state.value
        if (st.broadcastMode != BroadcastMode.SNAPCLIENT) return
        calAsker.ask(st.snapclientDisplayName.ifBlank { st.snapclientHost })
    }

    /**
     * The requests in [groups] this broadcaster has not answered yet: each is answered once, run
     * or refused, and the answer goes to every client in the stream metadata. Refused while the
     * stream is locked (a client may then touch only its own card, and the run mutes and
     * rewrites every speaker), while a run is going on, and without the microphone permission.
     */
    private fun answerCalibrationRequests(groups: List<tech.capullo.audio.snapcast.Group>) {
        if (_state.value.broadcastMode != BroadcastMode.QUANTUMCAST || calOfferJob == null) return
        for (client in groups.flatMap { it.clients }) {
            val id = client.deviceState.calibrate ?: continue
            if (calRequestsAnswered.put(client.id, id) == id) continue
            val who = client.config.name.replace(Regex("\\s*\\[[LRS]\\]$"), "").trim().ifBlank { client.host.name }
            val refused = when {
                _state.value.isStreamLocked -> "the stream is locked"
                calibrationBusy() -> "a calibration is already running"
                checkSelfPermission(android.Manifest.permission.RECORD_AUDIO) !=
                    android.content.pm.PackageManager.PERMISSION_GRANTED -> "it has no microphone permission"
                else -> null
            }
            Log.i("SyncCalibrator", "calibration asked by $who ($id): ${refused ?: "it runs"}")
            if (refused == null) startSyncCalibration(askedBy = who)
            calAnswer = id to refused
            publishCalOffer(calHost.state.value)
        }
    }

    private fun publishCalOffer(state: tech.capullo.audio.calibration.SyncCalibrator.State) {
        val answer = calAnswer
        calOffer = tech.capullo.audio.calibration.CalibrationOffer(state, answer?.first, answer?.second).toJson()
        publishNowPlaying()
    }

    /** True while a calibration OR a diagnostic is recording. */
    private fun calibrationBusy() = calibrationJob?.isActive == true || calHost.isRunning

    /**
     * Debug rig tool (non-mutating): one mic capture, correlate against the live broadcast
     * reference, and log every peak's lag/z plus the capture's overall level in dBFS. No
     * SetLatency/SetVolume — so a volume sweep can read z-vs-volume AND level-vs-volume without
     * perturbing sync. Intended use: mute all but one distant speaker, set its volume to each
     * step, fire this, read the one `micz:` logcat line. Answers the kill-test (does boosting
     * a quiet speaker move its z across the z=9 attribution floor) and the leveling question
     * (does level-at-mic respond predictably to SetVolume).
     */

    /**
     * Arm a reference PCM source for [ring] and return the disarm action, or null when this device
     * has no way to obtain one.
     *
     * The two sources are the two roles: a BROADCASTER mirrors the buffers already going into the
     * snapserver FIFO, a CLIENT starts a silent second snapclient (`--player file:`) because its
     * own snapclient hands PCM straight to oboe with nothing to tap. Both end up feeding the same
     * ring, which is why every caller can be indifferent to which one it got.
     *
     * Extracted because the three diagnostics (micz, pcmdump, levelsweep) each opened with
     * `fifoSink ?: return`, which is the question "am I the broadcaster?" wearing the clothes of
     * "can I measure?". They kept answering no on a client long after the calibration itself had
     * stopped caring, so a client could run the feature but not the tools used to debug it.
     */
    private fun armReference(
        ring: tech.capullo.audio.calibration.ReferencePcmRing,
        tag: String,
    ): (() -> Unit)? {
        pcmSink?.let { sink ->
            calibrationTap = ring
            sink.pcmTap = ring
            return {
                sink.pcmTap = null
                calibrationTap = null
            }
        }
        val st = _state.value
        val client = snapclient
        if (st.broadcastMode != BroadcastMode.SNAPCLIENT || client == null) {
            Log.w(
                "SyncCalibrator",
                "$tag: no reference source — neither broadcasting nor connected as a client",
            )
            return null
        }
        calibrationTap = ring
        client.setPcmTap(ring)
        return {
            client.setPcmTap(null)
            calibrationTap = null
        }
    }

    fun measureOnce() {
        if (calibrationJob?.isActive == true) return
        calibrationJob = scope.launch {
            val ring = tech.capullo.audio.calibration.ReferencePcmRing()
            val mic = tech.capullo.audio.calibration.MicCapture(this@PlaybackService)
            val disarm = armReference(ring, "micz") ?: return@launch
            audioFocus.suppressLosses = true
            try {
                delay(16_000L) // prime the ring past one full capture before measuring
                val cap = mic.record(12_000) ?: run {
                    Log.w("SyncCalibrator", "micz: capture failed")
                    return@launch
                }
                val snap = ring.snapshot()
                val peaks = tech.capullo.audio.calibration.DelayMeasurement
                    .estimateSpeakerDelays(snap, cap, 16)
                fun rmsDb(x: FloatArray): Double {
                    var s = 0.0
                    for (v in x) s += v.toDouble() * v
                    return 20.0 * kotlin.math.log10(kotlin.math.sqrt(s / x.size.coerceAtLeast(1)) + 1e-12)
                }
                // The REFERENCE level as well as the mic's. A volume sweep compares captures taken
                // minutes apart, and the program material moves the mic RMS by more than the gain
                // step does — a quiet passage is indistinguishable from an attenuated speaker.
                // mic−ref divides the program out, and it is the only one of the three figures that
                // can legitimately be compared across captures.
                val micDb = rmsDb(cap.pcm)
                val refDb = rmsDb(snap.pcm)
                Log.i(
                    "SyncCalibrator",
                    "micz: mic=%.1f ref=%.1f mic-ref=%.1f dBFS  peaks=".format(micDb, refDb, micDb - refDb) +
                        peaks.joinToString { "%.1fms(z=%.1f)".format(it.lagMs, it.z) },
                )
            } finally {
                disarm()
                audioFocus.suppressLosses = false
            }
        }
    }

    /**
     * Debug rig tool: dump one capture's PCM to disk so estimator questions stop costing rig time.
     *
     * Writes the two DECIMATED arrays the correlation actually consumes — `refD` (broadcast
     * reference) and `micD` (microphone) — as raw little-endian float32, plus a sidecar text file
     * with the sample rate and the `pre` offset needed to turn a correlation index into a delay.
     *
     * Decimated and windowed rather than raw, deliberately. The alternative is dumping the full
     * 30 s ring and re-implementing `DelayMeasurement`'s alignment offline, which risks answering a
     * subtly different question than the one the calibrator asks — precisely the failure mode this
     * whole effort has been unwinding. These are the exact arrays the estimator sees.
     *
     * The question it exists to answer first: the deconvolution assumes the room is LINEAR and
     * TIME-INVARIANT across the full 12 s capture, and nothing has ever checked that. Deconvolve four
     * 3 s sub-blocks separately and see whether the arrival's lag or amplitude moves. Plain
     * correlation degrades gracefully when time-invariance breaks; deconvolution does not, and the
     * OnePlus sink is already known to wander 25-40 ms BETWEEN captures.
     *
     * [probe] optionally offsets one client's latency first, so the dump can capture the SEPARATED
     * geometry the balance actually harvests from rather than the overlapped baseline.
     *
     * [settleMs] is the pause between commanding that offset and recording — the same quantity
     * SyncCalibrator spends as SETTLE_MS, exposed here so it can be MEASURED instead of assumed.
     * A dump costs ~40 s against a calibration's ~7 min, and the commanded offset (SWEEP_PROBE_MS)
     * is ground truth: recover it and the settle was long enough. Debug-only path; the default is
     * the production value.
     *
     * [captureMs] shortens the recording for the same reason. At the production 12 s, the ~1.15 s
     * of audio still in flight when a latency is written is only ~10 % of the window, so the
     * correlation averages it away and the measurement cannot tell a settle of 0 from one of 7000
     * — which is exactly what the first run of this experiment found. Shrink the window and the
     * contamination dominates instead: at 2 s it is more than half, so a too-short settle has to
     * move the peak. That is what makes the instrument able to discriminate at all.
     */
    fun dumpCapturePcm(
        targetName: String?,
        probe: Boolean,
        settleMs: Long = 7_000L,
        captureMs: Int = 12_000,
    ) {
        if (calibrationJob?.isActive == true) return
        val control = snapcastControl
        val connected = _state.value.snapcastGroups.flatMap { it.clients }.filter { it.connected }
        val localId = snapclient?.storedHostId.orEmpty()
        val target = connected.firstOrNull { targetName != null && it.config.name == targetName }
            ?: connected.firstOrNull { !it.isLocal(localId) }
        calibrationJob = scope.launch {
            val ring = tech.capullo.audio.calibration.ReferencePcmRing()
            val mic = tech.capullo.audio.calibration.MicCapture(this@PlaybackService)
            val baseLatency = target?.config?.latency ?: 0
            val probing = probe && target != null && control != null
            val disarm = armReference(ring, "pcmdump") ?: return@launch
            audioFocus.suppressLosses = true
            try {
                delay(16_000L) // prime the ring past one full capture
                if (probing) {
                    // Journalled for the same reason levelsweep journals: SetLatency is
                    // server-persisted, so a process kill here would strand the client de-synced.
                    if (!calibrationJournal.save(
                            mapOf(
                                target!!.id to tech.capullo.audio.calibration.ClientSnapshot(
                                    baseLatency,
                                    target.config.volume.percent,
                                    target.config.volume.muted,
                                ),
                            ),
                        )
                    ) {
                        Log.w(TAG_CAL, "pcmdump: could not journal — dumping unprobed to stay recoverable")
                    } else {
                        control!!.sendSetLatency(target.id, baseLatency - SWEEP_PROBE_MS)
                        Log.i(TAG_CAL, "pcmdump: settle ${settleMs}ms after probing $SWEEP_PROBE_MS ms")
                        delay(settleMs)
                    }
                }
                val cap = mic.record(captureMs)
                    ?: run {
                        Log.w(TAG_CAL, "pcmdump: capture failed")
                        return@launch
                    }
                val snap = ring.snapshot()
                val p = tech.capullo.audio.calibration.DelayMeasurement.prepare(snap, cap)
                    ?: run {
                        Log.w(TAG_CAL, "pcmdump: ring did not cover the capture")
                        return@launch
                    }

                val dir = getExternalFilesDir(null)
                    ?: run {
                        Log.w(TAG_CAL, "pcmdump: no external files dir")
                        return@launch
                    }
                val stamp = java.text.SimpleDateFormat("yyyyMMdd-HHmmss", java.util.Locale.US)
                    .format(java.util.Date())
                fun writeFloats(name: String, data: FloatArray): java.io.File {
                    val f = java.io.File(dir, name)
                    val bb = java.nio.ByteBuffer.allocate(data.size * 4)
                        .order(java.nio.ByteOrder.LITTLE_ENDIAN)
                    for (v in data) bb.putFloat(v)
                    f.writeBytes(bb.array())
                    return f
                }
                val refF = writeFloats("pcm-$stamp-ref.f32", p.refD)
                val micF = writeFloats("pcm-$stamp-mic.f32", p.micD)
                val meta = java.io.File(dir, "pcm-$stamp-meta.txt")
                meta.writeText(
                    buildString {
                        appendLine("fs=${p.fs}")
                        appendLine("pre=${p.pre}")
                        appendLine("refSamples=${p.refD.size}")
                        appendLine("micSamples=${p.micD.size}")
                        appendLine("format=float32-le-mono")
                        // delay(ms) of correlation index j = (j - pre) * 1000 / fs
                        appendLine("lagFormula=(index-pre)*1000/fs")
                        appendLine("probed=$probing")
                        appendLine("probeMs=${if (probing) SWEEP_PROBE_MS else 0}")
                        appendLine("settleMs=${if (probing) settleMs else 0}")
                        appendLine("captureMs=$captureMs")
                        appendLine("probeTarget=${if (probing) target?.config?.name else ""}")
                        appendLine(
                            "gains=" + connected.joinToString(",") {
                                "${it.config.name}=${it.config.volume.percent}${if (it.config.volume.muted) ":MUTED" else ""}"
                            },
                        )
                        appendLine("track=${_state.value.icyTitle.ifEmpty { _state.value.snapcastTrackName }}")
                    },
                )
                Log.i(
                    TAG_CAL,
                    "pcmdump: wrote ${refF.name} (${refF.length()}B) ${micF.name} (${micF.length()}B) " +
                        "${meta.name} in ${dir.absolutePath}",
                )
            } finally {
                if (probing && control != null && target != null) {
                    withContext(NonCancellable) {
                        control.sendSetLatency(target.id, baseLatency)
                        control.sendGetStatus()
                        calibrationJournal.clear()
                    }
                }
                disarm()
                audioFocus.suppressLosses = false
            }
        }
    }

    /** True when the last run balanced volumes and they can still be put back. */
    fun canUndoBalancedVolumes(): Boolean = calHost.canUndoBalance()

    /**
     * Put the pre-balance volumes back. Cheap to offer and cheap to get wrong, which is the point:
     * the balance writes server-persisted volumes off an estimator that is bounded rather than proven,
     * so the cost of a bad correction has to be one action rather than re-levelling the room by hand.
     */
    fun undoBalancedVolumes() {
        scope.launch {
            val restored = calHost.undoBalance()
            if (restored.isEmpty()) {
                Log.i(TAG_CAL, "undo: nothing to undo")
            } else {
                snapcastControl?.sendGetStatus() // refresh the volumes shown in the UI
                Log.i(TAG_CAL, "undo: restored ${restored.size} client(s)")
            }
        }
    }

    /**
     * Debug rig tool: the GO/NO-GO measurement for the mic-referenced volume balance.
     *
     * Answers one question and nothing else — **does the reported level ratio track a commanded gain
     * change?** Every rig number so far was taken at EQUAL gains, where an asymmetric reading is the
     * CORRECT answer (the mic sits beside one speaker and across the room from the other), so there
     * has never been any sensitivity data at all and "not achievable" was never supportable. Run this
     * at 0/−6/−12 dB on one client: if the ratio moves by the commanded amount within 3 dB the
     * estimator works and the remaining problem is labelling; if it does not, the feature dies here
     * with evidence behind it.
     *
     * Three deliberate design choices, each avoiding a way the previous attempts fooled themselves:
     *
     *  - **It DUMPS, it does not DECIDE.** Every peak of both captures is logged with its lag, its z
     *    and its un-whitened level. Nothing goes through [tech.capullo.audio.calibration.PeakAttribution],
     *    because attribution is the prime suspect — routing the diagnostic through the component under
     *    suspicion is exactly the mistake that let three fixes be declared on evidence that could not
     *    see the next defect down. Labelling happens offline, by hand, against the sweep itself: the
     *    arrival whose level tracks the command IS the client whose gain was changed.
     *  - **It probes.** The level estimator needs ~30 ms of arrival separation, and in a baseline
     *    capture two speakers can sit a millisecond apart. One client's latency is offset by
     *    [SWEEP_PROBE_MS] to force the separation, then restored in a finally.
     *  - **It writes no volumes.** The experimenter sets the gains; the tool never moves them. That
     *    keeps the commanded value the ground truth instead of something the run also edits.
     */
    fun measureLevelSweep(targetName: String?) {
        if (calibrationJob?.isActive == true) return
        val control = snapcastControl ?: run {
            Log.w(TAG_CAL, "levelsweep: no server control")
            return
        }
        val connected = _state.value.snapcastGroups.flatMap { it.clients }.filter { it.connected }
        // Probe the REMOTE client by default: the reference is this device's own snapclient, sitting
        // beside the mic, and it is the one whose latency must stay put.
        val localId = snapclient?.storedHostId.orEmpty()
        val target = connected.firstOrNull { targetName != null && it.config.name == targetName }
            ?: connected.firstOrNull { !it.isLocal(localId) }
            ?: run {
                Log.w(TAG_CAL, "levelsweep: no target client")
                return
            }
        if (connected.size < 2) {
            Log.w(TAG_CAL, "levelsweep: need 2 connected clients, got ${connected.size}")
            return
        }
        calibrationJob = scope.launch {
            val ring = tech.capullo.audio.calibration.ReferencePcmRing()
            val mic = tech.capullo.audio.calibration.MicCapture(this@PlaybackService)
            val baseLatency = target.config.latency
            val disarm = armReference(ring, "levelsweep") ?: return@launch
            audioFocus.suppressLosses = true
            // Log the commanded gains FIRST. This line is the ground truth the whole measurement is
            // scored against, and reading it out of the run rather than trusting the operator's notes
            // is what makes the result auditable afterwards.
            Log.i(
                TAG_CAL,
                "levelsweep: gains " + connected.joinToString {
                    "${it.config.name}=${it.config.volume.percent}%${if (it.config.volume.muted) " MUTED" else ""}"
                } + " | probing ${target.config.name} by ${SWEEP_PROBE_MS}ms",
            )
            try {
                delay(16_000L) // prime the ring past one full capture
                // Window the level grid is dumped over, fixed from the BASELINE's strongest arrival
                // and then reused for the probed capture so the two are directly comparable.
                var gridStartMs = -1.0
                suspend fun dump(tag: String) {
                    // ORDER MATTERS AND IS NOT COSMETIC: record FIRST, snapshot the ring SECOND.
                    // DelayMeasurement aligns the two by `ring.lastSampleNanos − mic.firstSampleNanos`,
                    // so a ring snapshot taken BEFORE the capture is one whose newest sample predates
                    // the mic's first — the search window then lands on audio that played before the
                    // capture and every peak is noise. Kotlin evaluates arguments left to right, so
                    // writing measure(ring.snapshot(), mic.record(...)) silently does exactly that.
                    val cap = mic.record(12_000)
                        ?: run {
                            Log.w(TAG_CAL, "levelsweep: $tag capture failed")
                            return
                        }
                    val snap = ring.snapshot()
                    val m = tech.capullo.audio.calibration.DelayMeasurement.measure(snap, cap, 6)
                        ?: run {
                            Log.w(TAG_CAL, "levelsweep: $tag ring did not cover the capture")
                            return
                        }
                    fun rmsDb(x: FloatArray): Double {
                        var s = 0.0
                        for (v in x) s += v.toDouble() * v
                        return 20.0 * kotlin.math.log10(kotlin.math.sqrt(s / x.size.coerceAtLeast(1)) + 1e-12)
                    }
                    // BOTH RMS figures, because the mic's alone is not a level. Program material
                    // changes the mic RMS by more than the gain step being measured does — a quiet
                    // passage looks exactly like an attenuated speaker — so mic dBFS on its own cannot
                    // be swept across captures minutes apart. The difference mic−ref divides the
                    // program out and is the figure to compare between steps.
                    val micDb = rmsDb(cap.pcm)
                    val refDb = rmsDb(snap.pcm)
                    Log.i(
                        TAG_CAL,
                        "levelsweep $tag: mic=%.1f ref=%.1f mic-ref=%.1f dBFS | ".format(
                            micDb,
                            refDb,
                            micDb - refDb,
                        ) + m.peaks.joinToString {
                            "%.1fms(z=%.1f,lvl=%.3e)".format(it.lagMs, it.z, m.levelAt(it.lagMs))
                        },
                    )
                    // A LEVEL GRID OVER A FIXED WINDOW, and this is the part that makes the sweep
                    // work at all. Reading levels only at the PHAT peak lags above would silently
                    // restrict the measurement to whatever was loud enough to make the top-N peak
                    // list — and the quiet speaker, the one whose level is most in question, is
                    // exactly what drops out of that list. Its level would then simply be absent from
                    // the very experiment meant to measure it.
                    //
                    // The window is anchored to the baseline's strongest arrival and reused
                    // unchanged for the probed capture, so a level at a given grid offset means the
                    // same thing in both. It spans the probe offset plus margin on each side, which
                    // covers both arrivals wherever the probe moved them and the OnePlus sink's
                    // 25-40ms wander.
                    if (gridStartMs < 0) {
                        gridStartMs = ((m.peaks.firstOrNull()?.lagMs ?: 1250.0) - GRID_MARGIN_MS)
                            .coerceAtLeast(0.0)
                    }
                    val steps = ((SWEEP_PROBE_MS + 2 * GRID_MARGIN_MS) / GRID_STEP_MS).toInt()
                    val sb = StringBuilder(
                        "levelsweep $tag grid: start=%.1fms step=%.1fms n=$steps |".format(
                            gridStartMs,
                            GRID_STEP_MS,
                        ),
                    )
                    for (i in 0 until steps) {
                        sb.append(" %.2e".format(m.levelAt(gridStartMs + i * GRID_STEP_MS)))
                    }
                    Log.i(TAG_CAL, sb.toString())
                }
                // Baseline first: it is what identifies which arrival MOVED, and its own peak list is
                // the cross-check that the probed capture's extra arrival is the probe and not a
                // music self-similarity ghost.
                dump("baseline")
                // JOURNAL BEFORE THE WRITE. SetLatency is server-persisted, so if ColorOS kills the
                // app during the probe window (it does exactly this when our own mic opens) the
                // client is stranded at latency−180ms permanently, with no record of the original.
                // The finally below cannot run in that case; the journal is what makes it recoverable
                // on the next start. A diagnostic that can leave the room audibly de-synced forever
                // is not non-mutating in any useful sense.
                if (!calibrationJournal.save(
                        mapOf(
                            target.id to tech.capullo.audio.calibration.ClientSnapshot(
                                latencyMs = baseLatency,
                                volumePercent = target.config.volume.percent,
                                volumeMuted = target.config.volume.muted,
                            ),
                        ),
                    )
                ) {
                    Log.w(TAG_CAL, "levelsweep: could not journal — skipping the probe to stay recoverable")
                    return@launch
                }
                val want = baseLatency - SWEEP_PROBE_MS
                control.sendSetLatency(target.id, want)
                control.sendGetStatus()
                delay(7_000L) // settle: the sink has to take the latency, and the status reply to land
                // READ THE PROBE BACK. At 380 ms this asks for a large negative latency (-479 ms on a
                // client already at -99), and a snapclient that clamped it would hand back a capture
                // whose arrivals never separated — which looks exactly like a measurement failure
                // unless the value that actually landed is logged beside the one requested.
                val got = _state.value.snapcastGroups.flatMap { it.clients }
                    .firstOrNull { it.id == target.id }?.config?.latency
                if (got != want) {
                    Log.w(TAG_CAL, "levelsweep: probe requested ${want}ms but read back ${got}ms — CLAMPED")
                } else {
                    Log.i(TAG_CAL, "levelsweep: probe ${want}ms confirmed")
                }
                dump("probed")
            } finally {
                // Restore unconditionally, with a read-back attempt: a stranded probe offset is an
                // audible de-sync that outlives the diagnostic.
                withContext(NonCancellable) {
                    control.sendSetLatency(target.id, baseLatency)
                    control.sendGetStatus()
                    calibrationJournal.clear()
                }
                disarm()
                audioFocus.suppressLosses = false
                Log.i(TAG_CAL, "levelsweep: done, ${target.config.name} latency restored to ${baseLatency}ms")
            }
        }
    }

    fun updateCustomServerName(name: String) {
        if (name.trim() == customServerName) return
        customServerName = name.trim()
        // Allow the local snapclient's channel tag (which embeds the name) to be
        // re-applied with the new name on the next GetStatus.
        localChannelTagSet = false
        // Restart NSD advertisement with the new name if the server is already running
        snapserverNsd?.let {
            it.stop()
            snapserverNsd = tech.capullo.audio.snapcast.SnapserverNsdRegistrar(this).also { r -> r.start(customServerName) }
        }
        // Rename the local Snapcast client if it is already connected
        val localId = snapclient?.storedHostId?.takeIf { it.isNotEmpty() } ?: return
        val channel = _state.value.snapclientChannel
        val tag = when (channel) {
            "left" -> "[L]"
            "right" -> "[R]"
            else -> "[S]"
        }
        val newName = "${customServerName.ifBlank { Build.MODEL }} $tag"
        _state.update { state ->
            state.copy(
                snapcastGroups = state.snapcastGroups.map { group ->
                    group.copy(
                        clients = group.clients.map { c ->
                            if (c.isLocal(localId)) {
                                c.copy(config = c.config.copy(name = newName))
                            } else {
                                c
                            }
                        },
                    )
                },
            )
        }
        scope.launch {
            snapcastControl?.sendSetClientName(localId, newName)
            snapcastControl?.sendGetStatus()
        }
    }

    // Engine zombie-state watchdog: fires every 10 s while playing in QUANTUMCAST mode.
    // Detects the case where the player reports playing but the FIFO write is blocked
    // (FIFO full because Snapserver stalled reading) - the blocked tee stalls the playback
    // thread, no error event fires. If player position hasn't advanced in two consecutive
    // checks (~20 s), the pipeline is silently dead and we trigger a full restart.
    // Threshold can be widened if legitimate buffering pauses exceed 20 s on slow connections.
    private var engineWatchdogJob: Job? = null
    private var lastEnginePosMs = -1L

    // Held between engine start and first "playing" - Snapcast starts only once the
    // FIFO write end is open and PCM is about to flow (the sink opens O_RDWR eagerly
    // at engine start, so the read end never sees EOF).
    private var pendingSnapserver: Snapserver? = null

    // --- Snapcast ---

    @Volatile private var snapserver: Snapserver? = null

    @Volatile private var snapclient: Snapclient? = null
    private var streamControl: SnapcastStreamControl? = null
    private var snapserverNsd: tech.capullo.audio.snapcast.SnapserverNsdRegistrar? = null
    private var snapcastControl: tech.capullo.audio.snapcast.SnapcastControlClient? = null
    private var snapclientStateJob: Job? = null
    private var snapcastControlJob: Job? = null
    private var localChannelTagSet = false

    // Own snapclient vol/latency restore + persist (spatial-role memory). Restore applies the saved
    // values on connect and is only marked done once the server reflects them, so the default 100/0
    // during the restore window can't be persisted over the saved value (restore-before-observe).
    @Volatile private var savedVol = 100

    @Volatile private var savedLat = 0
    private var volLatRestored = false
    private var volLatApplied = false
    private var lastPersistedVol = -1
    private var lastPersistedLat = Int.MIN_VALUE

    var onSkipNextRequested: (() -> Unit)? = null
    var onSkipPrevRequested: (() -> Unit)? = null

    // Whether broadcaster-side skipping is meaningful (rotation/queue active).
    // Set by RadioViewModel; pushed to Snapcast clients via canGoNext/canGoPrevious.
    @Volatile private var broadcastCanSkip = false
    fun updateBroadcastCanSkip(canSkip: Boolean) {
        if (broadcastCanSkip == canSkip) return
        broadcastCanSkip = canSkip
        publishNowPlaying()
    }

    // A play or pause asked from outside the app's UI: headset and Bluetooth buttons, the lock
    // screen and notification, a web player, the earphones rule. Set by RadioViewModel, which
    // also pauses and resumes the rotation timer with it; without a view model bound the service
    // just plays or pauses. Before these existed the outside path bypassed the view model, so
    // pausing in the app and resuming from the earbuds left the timer paused for good and the
    // station never changed.
    //
    // A Play says whether it was asked on this phone (lock screen, notification, earbud button):
    // only that one brings the sound back on a phone that is silent after a disconnect. A Pause
    // says whether somebody asked for it, or the earphones rule did (see DeviceSilence).
    var onPlayRequested: ((fromThisPhone: Boolean) -> Unit)? = null
    var onPauseRequested: ((byRequest: Boolean) -> Unit)? = null

    private fun requestPlay(fromThisPhone: Boolean) {
        onPlayRequested?.invoke(fromThisPhone) ?: runOnMain {
            if (!(fromThisPhone && playPressedHere())) play()
        }
    }

    private fun requestPause(byRequest: Boolean = true) {
        onPauseRequested?.invoke(byRequest) ?: run {
            if (byRequest) pausedByRequest()
            pause()
        }
    }
    var onStationError: (() -> Unit)? = null
    var onStationPlaying: (() -> Unit)? = null

    private var errorAudioJob: Job? = null

    private var bufferingTimeoutJob: Job? = null

    // What the engine's data source received since the last start (see startBufferingTimeout).
    private val loadProgress = LoadProgress { SystemClock.elapsedRealtime() }
    private val loadProgressListener = object : TransferListener {
        override fun onTransferInitializing(
            source: DataSource,
            dataSpec: DataSpec,
            isNetwork: Boolean,
        ) {}

        override fun onTransferStart(source: DataSource, dataSpec: DataSpec, isNetwork: Boolean) {
            loadProgress.onConnection()
        }

        override fun onBytesTransferred(
            source: DataSource,
            dataSpec: DataSpec,
            isNetwork: Boolean,
            bytesTransferred: Int,
        ) {
            loadProgress.onBytes(bytesTransferred)
        }

        override fun onTransferEnd(source: DataSource, dataSpec: DataSpec, isNetwork: Boolean) {}
    }

    // The engine's HTTP calls that are open; stopEngine() ends them (see OpenCalls).
    private val openCalls = OpenCalls()
    private val playerHttp by lazy { playerHttpClient(openCalls) }

    private val serviceJob = SupervisorJob()
    private val scope = CoroutineScope(Dispatchers.IO + serviceJob)

    // Speaker release after a long pause (scheduleSpeakerRelease). Main thread only.
    private var releaseSpeakerJob: Job? = null
    private var speakerReleased = false

    // --- MediaSession ---

    private var mediaSession: MediaSessionCompat? = null

    // Art for the media notification / lock screen. System UI does not fetch
    // http(s) ART_URIs on its own, so the bitmap is loaded here (via Coil) and
    // attached to both the metadata and the notification large icon.
    private var sessionArtUrl: String? = null
    private var sessionArtBitmap: android.graphics.Bitmap? = null
    private var sessionArtJob: Job? = null

    // --- Audio focus ---
    // Focus affects ONLY the local snapclient (the audible part of this device). The broadcast
    // pipeline (ExoPlayer → FIFO → snapserver → remote clients) must never react to focus changes:
    // other rooms keep playing while e.g. a YouTube video takes over this phone's speaker.
    // The shared controller owns the permanent/transient distinction + isMusicActive quiet-watcher
    // recovery; QuantumCast supplies only the local-snapclient stop/start callbacks.
    private val audioFocus by lazy {
        AudioFocusController(
            this,
            onPause = { stopLocalSnapclient(focusLost = true) },
            onResume = {
                // Also when no client starts below (silent here, the broadcast has ended).
                _state.update { it.copy(focusLost = false) }
                startLocalSnapclient()
            },
        )
    }

    // --- Earphones or a Bluetooth speaker disconnect ---
    // The rules are DeviceSilence (capullo-audio); this is what they do to this phone. "Silent on
    // this device" is the state that scheduleSpeakerRelease already knows: the audio focus given
    // up and the local snapclient stopped, with the broadcast untouched. Main thread only.
    private val deviceSilence = DeviceSilence(
        device = object : DeviceSilence.Device {
            override fun session(): DeviceSilence.Session {
                val st = _state.value
                val joined = st.broadcastMode == BroadcastMode.SNAPCLIENT
                return DeviceSilence.Session(
                    // A station that is still loading plays in a moment: it counts as playing.
                    playing = st.isPlaying || st.isBuffering,
                    audibleHere = snapclient != null,
                    othersListen = st.snapcastGroups
                        .othersListening(Snapclient.localHostId(this@PlaybackService)),
                    // A locked stream reports that it cannot be paused.
                    mayPause = !joined || st.streamCanPause,
                )
            }

            override fun goSilent() {
                audioFocus.abandon()
                stopLocalSnapclient()
            }

            override fun comeBack(askedByUser: Boolean): Boolean {
                val granted = audioFocus.request()
                if (!askedByUser && !granted) return false
                startLocalSnapclient(endsSilence = true)
                return true
            }

            override fun pauseBroadcast() {
                if (_state.value.broadcastMode == BroadcastMode.SNAPCLIENT) {
                    sendStreamCommand("pause")
                } else {
                    requestPause(byRequest = false)
                }
            }

            override fun playBroadcast(askedByUser: Boolean): Boolean {
                if (!askedByUser && !audioFocus.request()) return false
                if (_state.value.broadcastMode == BroadcastMode.SNAPCLIENT) {
                    sendStreamCommand("play")
                } else {
                    requestPlay(fromThisPhone = false)
                }
                return true
            }
        },
        settings = {
            val s = settingsRepository.settings.value
            DeviceSilence.Settings(s.resumeOnReconnect, s.resumeOnAppOpen, s.reconnectWindowMin)
        },
        nowMs = SystemClock::elapsedRealtime,
        log = { Log.i(SILENCE_TAG, it) },
    )

    /**
     * Takes the audio focus for the local snapclient when something starts to play, and starts
     * a client that a focus loss stopped. Not while this phone is silent after a disconnect: a
     * station change of the rotation, or a Play of another listener, would take the focus from
     * whatever the user plays on this phone now, for no sound of ours. Play on this phone ends
     * the silence before it gets here.
     */
    private fun takeSpeaker() {
        if (deviceSilence.status.value.silentHere) return
        audioFocus.request()
        audioFocus.refocus()
    }

    private val outputWatcher by lazy {
        OutputWatcher(
            this,
            onDisconnected = {
                // A calibration that runs has lost its reference speaker: this phone's output.
                calHost.stop(DeviceSilenceText.CALIBRATION_STOPPED)
                scope.launch { calHost.forgetAllSpeakers() }
                deviceSilence.onOutputDisconnected()
            },
            onConnected = {
                scope.launch { calHost.forgetAllSpeakers() }
                deviceSilence.onOutputConnected()
            },
        )
    }

    /** A stream command of a phone that listens to another phone's broadcast. */
    private fun sendStreamCommand(command: String) {
        val streamId = _state.value.snapcastGroups.firstOrNull()?.streamId
            ?: return Unit.also { Log.w(SILENCE_TAG, "$command: no stream id, not sent") }
        scope.launch { sendPlayerControl(streamId, command) }
    }

    /**
     * Play was pressed on this phone. True when the press is used up: the phone was silent after
     * a disconnect, the sound is back, and the broadcast plays already. Main thread.
     */
    fun playPressedHere(): Boolean = deviceSilence.onPlayPressed()

    /** Somebody asked for the pause that follows: the app, a media button, a web player, the
     *  sleep timer of a broadcaster. */
    fun pausedByRequest() = runOnMain { deviceSilence.onUserPause() }

    /** The app came to the front. Main thread. */
    fun appOpened() = deviceSilence.onAppOpened()

    /** The sleep timer of a phone that listens to another phone's broadcast ended. Main thread. */
    fun sleepTimerEnded() = deviceSilence.onSleepTimer()

    companion object {
        const val ACTION_SKIP_NEXT = "tech.capullo.quantumcast.SKIP_NEXT"
        const val ACTION_SKIP_PREV = "tech.capullo.quantumcast.SKIP_PREV"

        private const val CHANNEL_ID = "quantumcast_playback"
        private const val NOTIFICATION_ID = 1
        private const val TAG = "QCPlaybackService"

        /** The earphones rule's decisions, one info line each (also DeviceSilence's own). */
        private const val SILENCE_TAG = "DeviceSilence"

        // How long playback stays paused before the local speaker is released.
        private const val RELEASE_SPEAKER_AFTER_PAUSE_MS = 30_000L

        /** A station that is starting is given up as unreachable when [LoadProgress] saw no
         *  progress for this long. 15 s is the value this timeout always had; it was never
         *  measured. Until 2026-11 it counted from the start of the load, so it also failed a
         *  station that was still loading, and the retry then started that load again (OnePlus 3,
         *  2026-11-28: two AAC stations that needed more than 15 s, 2 of 2 attempts each). Keep it
         *  above the data source's 10 s read timeout, or one stalled read fails a station before
         *  ExoPlayer's own reconnect can save it. */
        private const val BUFFERING_STALL_MS = 15_000L

        /** Backoff bounds for restarting a local snapclient that exited on its own. Starts short
         *  so a one-off native fault is invisible, and caps so a genuinely broken device (missing
         *  server, unroutable host) retries forever without spinning. */
        // Removed SNAPCLIENT_RETRY_MIN_MS/MAX_MS: in-process Snapclient reconnects natively in Boost.Asio.

        /** Calibration logs go under the LIBRARY's tag, not this service's, so one
         *  `logcat -s SyncCalibrator` shows a run and its diagnostics together. */
        private const val TAG_CAL = "SyncCalibrator"

        /** Arrival separation forced by the level sweep.
         *
         *  The level estimator needs about 30 ms to be accurate (a true 0.25 ratio reads 0.42 at
         *  10 ms, 0.26 from 30 ms), and in a baseline capture two speakers can sit a millisecond
         *  apart. That requirement is what set the old value of 180 ms, and it is not the binding
         *  constraint.
         *
         *  THE BINDING CONSTRAINT IS THE LOUDER SPEAKER'S REVERBERANT TAIL. Separation in time does
         *  not separate a quiet speaker's direct sound from a loud speaker's tail arriving at the
         *  same lag. Measured on this rig at 180 ms of probe (250-290 ms of arrival separation), the
         *  tail is 60-75% of the quiet arrival's own peak — only 2.5-4.4 dB below it — so the level
         *  read there is mostly the other speaker, and the two-speaker sweeps did not track a
         *  commanded gain at all (FINDINGS 15-19).
         *
         *  The tail decays 5.4 dB per 100 ms, measured by fitting the region between the arrivals
         *  across 11 captures (9 of 11 in 4.0-6.7). 380 ms buys 10.9 dB over the old value and should
         *  put the quiet arrival 13-15 dB above the tail instead of 2.5-4.4.
         *
         *  Costs to keep in view. The grid widens with it automatically ([GRID_MARGIN_MS] on each
         *  side of the probe span), so nothing else needs changing. But the probe is written as
         *  `latency - probe`, so on a client already at -99 ms this asks for -479 ms, and a
         *  snapclient that clamps that would look like a measurement failure rather than a write
         *  failure — the write is read back for exactly this reason. */
        private const val SWEEP_PROBE_MS = 380

        /** Level-grid resolution. Matches [tech.capullo.audio.calibration.Dsp.levelAt]'s own ±3 ms
         *  read window, so consecutive grid points overlap slightly and an arrival cannot fall between
         *  two of them. */
        private const val GRID_STEP_MS = 5.0

        /** Margin the level grid extends on each side of the probe span.
         *
         *  220 ms, sized from the rig rather than guessed. The two natural arrivals sit about 130 ms
         *  apart (HK Neo ~1200 ms, Guer ~1330 ms), so the probe has to push the LATER one further out
         *  to separate them — probing the earlier one just slides it onto the other. That puts the
         *  probed arrival near 1510 ms while the grid is anchored 120 ms before the baseline's
         *  strongest peak at ~1200 ms, and at the old 120 ms margin the window ended at 1500 ms with
         *  the probed arrival just outside it. The measurement would have missed the very speaker it
         *  moved. */
        private const val GRID_MARGIN_MS = 220.0

        /** How often a boosted client re-checks its lease. Short relative to the lease so the
         *  volume comes back promptly when a calibrating server stops renewing. */
        private const val CAL_BOOST_TICK_MS = 2_000L

        /** Hard ceiling on a lease this device will honour, whatever expiry the server sends.
         *  Comfortably above the server's own lease so a healthy run is never truncated. */
        private const val MAX_CLIENT_LEASE_MS = 240_000L

        // Snapcast stream identity (the snapserver `name=`), shown in web players / to snapclients.
        // capullo-audio's Snapserver defaults to "Capullo"; QuantumCast keeps its own name so
        // multiple capullo apps stay distinguishable on a LAN.
        private const val STREAM_NAME = "QuantumCast"
    }

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
        setupMediaSession()
        startForegroundNotification()
        outputWatcher.start()
        scope.launch(Dispatchers.Main) {
            deviceSilence.status.collect { status ->
                _state.update { it.copy(silence = status) }
                updateNotification()
                updateMediaSession()
            }
        }
        // Undo an OS-volume detectability boost a process death interrupted, before anything else
        // touches the volume. The server's calibration journal cannot cover this one: OS volume is
        // not server state, so the boosted device owns its own recovery. No-op when clean.
        if (osVolumeBoost.recover()) Log.w(TAG, "restored OS media volume from an interrupted boost")
        // This device's saved name, spatial role, balance, normalization and port. The repository
        // has read the settings file before it hands out a value, so these are the saved values and
        // they are in place before a client can connect or a broadcast can start.
        val saved = settingsRepository.settings.value
        customServerName = saved.customServerName.trim()
        savedVol = saved.snapclientVolume
        savedLat = saved.snapclientLatency
        balanceProcessor.balance = saved.balance
        agcProcessor.enabled = saved.normalizationEnabled
        snapserverFixedPort = saved.snapserverFixedPort
        _state.update { it.copy(snapclientChannel = saved.snapclientChannel) }
        // Keep the broadcast balance + fixed-port + normalization choice in sync with Settings live.
        scope.launch {
            settingsRepository.settings.collect {
                balanceProcessor.balance = it.balance
                agcProcessor.enabled = it.normalizationEnabled
                snapserverFixedPort = it.snapserverFixedPort
                calibrationRaiseVolume = it.calibrationRaiseVolume
                calibrationMaxVolumePercent = it.calibrationMaxVolumePercent
            }
        }
        // Public-link tunnel: runs only while the snapserver (and thus the web player's HTTP port)
        // is live and the user asked for it (the QR dialog's Cloudflare chip). distinctUntilChanged
        // because _state churns on every ICY title and buffering tick, and start() is idempotent
        // but stop() is not free.
        scope.launch {
            combine(tunnelManager.requested, _state) { requested, s ->
                Triple(requested, s.isBroadcasting, s.broadcastHttpPort)
            }.distinctUntilChanged().collect { (requested, broadcasting, httpPort) ->
                if (requested && broadcasting) tunnelManager.start(httpPort) else tunnelManager.stop()
            }
        }
        // Persist own client's volume/latency on ANY change (slider, knob, remote controller).
        // GetStatus-only observation missed incremental ClientOnVolumeChanged updates, so this
        // watches state directly. Gated by volLatRestored so the connect-time default can't be
        // persisted over the saved values.
        scope.launch {
            _state.collect { s ->
                if (!volLatRestored) return@collect
                val localId = snapclient?.storedHostId?.takeIf { it.isNotEmpty() } ?: return@collect
                val own = s.snapcastGroups.flatMap { it.clients }
                    .find { it.isLocal(localId) } ?: return@collect
                val vol = own.config.volume.percent
                val lat = own.config.latency
                if (vol != lastPersistedVol || lat != lastPersistedLat) {
                    lastPersistedVol = vol
                    lastPersistedLat = lat
                    settingsRepository.setSnapclientVolume(vol)
                    settingsRepository.setSnapclientLatency(lat)
                }
            }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int = START_NOT_STICKY

    // --- Public API called from ViewModel ---

    fun playStation(
        url: String,
        title: String,
        artist: String,
        uuid: String,
        favicon: String,
        countryCode: String = "",
        codec: String = "",
        bitrate: Int = 0,
        tags: String = "",
        @Suppress("UNUSED_PARAMETER") broadcastMode: BroadcastMode = BroadcastMode.QUANTUMCAST,
        vlcNetworkCachingMs: Int = 1500,
    ) {
        val snapcastAlive = snapserver?.isRunning == true
        Log.d(TAG, "playStation: $title snapcastAlive=$snapcastAlive")
        _state.update {
            it.copy(
                stationName = title, stationUrl = url, stationFavicon = favicon,
                stationCountry = artist, stationUuid = uuid,
                stationCountryCode = countryCode, stationCodec = codec, stationBitrate = bitrate,
                stationTags = tags,
                isBuffering = true, broadcastMode = BroadcastMode.QUANTUMCAST, mediaMode = false,
                artworkUrl = "",
                snapclientHost = "",
                icyTitle = "",
                shazamTrackName = "", shazamArtistName = "",
                shazamYoutubeUrl = "", shazamSpotifyUrl = "", shazamAppleMusicUrl = "",
            )
        }
        stopEngine()

        if (snapcastAlive) {
            // Station change while Snapcast is already running - keep the entire Snapcast stack
            // alive and restart ExoPlayer into the running in-process Snapserver.
            startExo(url, vlcNetworkCachingMs)
            takeSpeaker()
        } else {
            // First play or after a full stop - build the Snapcast stack from scratch.
            stopSnapcast()
            val server = ensureSnapserver()
            pendingSnapserver = server
            startExo(url, vlcNetworkCachingMs)
        }

        updateNotification()
        updateMediaSession()
    }

    // play()/pause() are called from arbitrary threads (SnapcontrolPlugin's
    // control-socket reader dispatches web/remote commands on Dispatchers.IO).
    // ExoPlayer throws when accessed off its application thread - unlike VLC,
    // which was thread-safe - so marshal to main. The plugin's catch(Throwable)
    // used to swallow that exception silently (web pause/play did nothing).
    private fun runOnMain(block: () -> Unit) {
        if (android.os.Looper.myLooper() == android.os.Looper.getMainLooper()) {
            block()
        } else {
            android.os.Handler(android.os.Looper.getMainLooper()).post(block)
        }
    }

    fun play() = runOnMain {
        exoPlayer?.play()
        _state.update { it.copy(isPlaying = true) }
        // Explicit "make sound" action: request() unconditionally (re)acquires
        // focus so a co-broadcasting app yields the speaker, then refocus()
        // recovers a focus-paused local snapclient (no-op when not focus-paused).
        // Bare refocus() alone no-ops when audible-without-focus, so request()
        // is what forces the other app off the speaker.
        takeSpeaker()
        updateNotification()
        updateMediaSession()
    }

    fun pause() = runOnMain {
        exoPlayer?.pause()
        _state.update { it.copy(isPlaying = false) }
        updateNotification()
        updateMediaSession()
    }

    fun stop() {
        stopEngine()
        stopSnapcast()
        _state.update { PlaybackState() }
        updateNotification()
        updateMediaSession()
    }

    /**
     * Stops the player of a station that failed and keeps the Snapcast stack and the station's
     * name; [playStation] starts it again. A station that fails by the buffering timeout still
     * has a player that loads, and that player went on asking the address behind a pause: a
     * connection every 11 to 15 s, each open for 10.1 s (OnePlus 3, 2026-12-01).
     */
    fun stopStationEngine() = stopEngine()

    fun toggleStreamLock() {
        val locked = !_state.value.isStreamLocked
        _state.update { it.copy(isStreamLocked = locked) }
        streamControl?.isStreamLocked = locked
    }

    // [scheme] `wss` is a join through the broadcaster's public link (JoinUrl): only HTTPS on 443
    // crosses the tunnel, so the control client dials `wss://host/jsonrpc` there, and on the LAN
    // `ws://host:httpPort/jsonrpc`.
    fun connectAsSnapclient(host: String, port: Int = 1604, httpPort: Int = 1680, scheme: String = "tcp") {
        stopEngine()
        stopSnapcast()
        // Listening to another station ends this device's own public link, request included: back
        // from it, the next broadcast opens no link until it is asked for again.
        tunnelManager.setRequested(false)
        _state.update {
            it.withoutRemoteStream().copy(
                broadcastMode = BroadcastMode.SNAPCLIENT,
                snapclientHost = host,
                snapclientPort = port,
                snapclientScheme = scheme,
                // The client starts a few lines below. Without this the screen would say
                // "Listening to" for the moment between the join and the client's first state.
                snapclientState = Snapclient.ConnectionState.STARTING,
                stationName = "",
                stationUrl = "",
            )
        }
        launchSnapclient(
            host,
            port,
            channel = _state.value.snapclientChannel,
            scheme = scheme,
        )
        startSnapcastControl(host, httpPort, secure = scheme == "wss")
        audioFocus.request()
        Log.d(TAG, "Snapclient → $scheme://$host:$port (control :$httpPort)")
    }

    private fun applyStreamProperties(props: tech.capullo.audio.snapcast.StreamPlayerProperties) {
        val meta = props.metadata
        // A capullo broadcaster sends its art as a path on its own snapserver: resolved against the one
        // the control client talks to, Coil fetches it in the background like any other art URL.
        val art = SnapcastRemoteArt.resolveUrl(meta?.artUrl, snapControlHost, snapControlHttpPort, snapControlSecure) ?: ""
        Log.d(TAG, "applyStreamProperties: status=${props.playbackStatus} canNext=${props.canGoNext} title=${meta?.title} artist=${meta?.firstArtist()} station=${meta?.station}")
        _state.update { st ->
            // No metadata is a play/pause event, not a stream that lost its description: keep it.
            (meta?.let { st.describedBy(it, art) } ?: st).copy(
                streamCanPlay = props.canPlay,
                streamCanPause = props.canPause,
                streamCanControl = props.canControl,
                streamCanGoNext = props.canGoNext,
                streamCanGoPrevious = props.canGoPrevious,
                isPlaying = if (st.broadcastMode == BroadcastMode.SNAPCLIENT) {
                    props.playbackStatus == "playing"
                } else {
                    st.isPlaying
                },
            )
        }
        if (_state.value.broadcastMode == BroadcastMode.SNAPCLIENT && props.playbackStatus == "playing") {
            runOnMain { deviceSilence.onBroadcastPlaying() }
        }
        // Do NOT call notifyPropertiesChanged() here - echoes back in QUANTUMCAST mode
        applyCalBoost(meta?.calBoost, metadataPresent = meta != null)
        // The broadcaster's word on calibration requests. Only with metadata, as the boost: a
        // play or pause carries none and says nothing about it.
        if (meta != null && _state.value.broadcastMode == BroadcastMode.SNAPCLIENT) {
            calAsker.onOffer(tech.capullo.audio.calibration.CalibrationOffer.parse(meta.calibration))
        }
        updateMediaSession()
    }

    /**
     * Apply (or drop) a calibration detectability-boost lease addressed to THIS device.
     *
     * The calibrating server broadcasts `calBoost = "<clientId>:<osPercent>:<expiryEpochMs>"` in the
     * stream metadata; every client sees it and self-filters by id. Presence renews the lease,
     * absence releases it, and if neither ever arrives again the lease simply lapses (see
     * [tech.capullo.audio.calibration.OsVolumeBoost]) - so a server that crashes mid-run cannot
     * leave this phone loud.
     *
     * [metadataPresent] guards the release: a transport-only properties event (play/pause) carries
     * no metadata block and therefore says nothing about the boost, so it must not be read as
     * "released" mid-measurement.
     */
    private fun applyCalBoost(raw: String?, metadataPresent: Boolean) {
        if (!metadataPresent) return
        if (raw.isNullOrEmpty()) return releaseCalBoost()
        val localId = snapclient?.storedHostId?.takeIf { it.isNotEmpty() } ?: return
        // The payload lists every currently boosted speaker (`id:percent:expiry;…`) because the
        // no-mute batch boosts several at once. Find ours; a lease naming only other speakers means
        // we are not boosted, so it releases.
        // Parse the two numeric fields from the RIGHT: a client id is not guaranteed colon-free
        // (stock snapclients identify by MAC address), so splitting left-to-right would mis-parse
        // and the server would believe it had boosted a speaker that never heard the lease.
        val mine = raw.split(';').firstOrNull { entry ->
            val id = entry.substringBeforeLast(':').substringBeforeLast(':')
            isLocalClientId(id, localId)
        } ?: return releaseCalBoost()
        val expiryMs = mine.substringAfterLast(':').toLongOrNull() ?: return
        val percent = mine.substringBeforeLast(':').substringAfterLast(':').toIntOrNull() ?: return
        val now = System.currentTimeMillis()
        if (expiryMs <= now) return // already stale (clock skew or a late-delivered lease)
        // Clamp against the SERVER's clock being behind ours: the expiry is absolute epoch ms, so a
        // skewed peer could otherwise hand us a lease lasting hours and the failsafe would stop
        // being a bound at all. A bound that depends on a stranger's clock is not a bound.
        val leaseMs = minOf(expiryMs - now, MAX_CLIENT_LEASE_MS)
        if (osVolumeBoost.apply(percent, now, leaseMs)) startCalBoostTicker()
    }

    private fun releaseCalBoost() {
        if (osVolumeBoost.isBoosted) {
            osVolumeBoost.release()
            Log.i(TAG, "OS volume boost released")
        }
        calBoostTicker?.cancel()
        calBoostTicker = null
    }

    /** Drives the lease failsafe: restores the volume if the server stops renewing. */
    private fun startCalBoostTicker() {
        if (calBoostTicker?.isActive == true) return
        calBoostTicker = scope.launch {
            while (osVolumeBoost.isBoosted) {
                delay(CAL_BOOST_TICK_MS)
                if (osVolumeBoost.expireIfLapsed(System.currentTimeMillis())) {
                    Log.w(TAG, "OS volume boost lease lapsed - volume restored")
                }
            }
        }
    }

    private fun maybeSetInitialChannelTag(groups: List<tech.capullo.audio.snapcast.Group>) {
        if (localChannelTagSet) return
        val localId = snapclient?.storedHostId?.takeIf { it.isNotEmpty() } ?: return
        val client = groups.flatMap { it.clients }
            .find { it.isLocal(localId) } ?: return
        localChannelTagSet = true
        val channel = _state.value.snapclientChannel
        val tag = when (channel) {
            "left" -> "[L]"
            "right" -> "[R]"
            else -> "[S]"
        }
        val baseName = customServerName.ifBlank {
            client.config.name.replace(Regex("\\s*\\[[LRS]\\]$"), "").trim()
                .ifBlank { client.host.name.ifBlank { client.host.ip } }
        }
        Log.d(TAG, "Setting initial channel tag for ${client.id}: $baseName $tag")
        scope.launch {
            snapcastControl?.sendSetClientName(client.id, "$baseName $tag")
            snapcastControl?.sendGetStatus()
        }
    }

    private fun syncLocalChannelFromName(groups: List<tech.capullo.audio.snapcast.Group>) {
        val localId = snapclient?.storedHostId?.takeIf { it.isNotEmpty() } ?: return
        val client = groups.flatMap { it.clients }
            .find { it.isLocal(localId) } ?: return
        val tagMatch = Regex("\\s*\\[([LRS])\\]$").find(client.config.name)?.groupValues?.get(1) ?: return
        val newChannel = when (tagMatch) {
            "L" -> "left"
            "R" -> "right"
            else -> "stereo"
        }
        if (newChannel != _state.value.snapclientChannel) {
            Log.d(TAG, "Remote channel change detected → $newChannel")
            _state.update { it.copy(snapclientChannel = newChannel) }
            snapclient?.setChannel(newChannel)
            scope.launch { settingsRepository.setSnapclientChannel(newChannel) }
        }
    }

    // Restore this device's saved volume/latency onto its own snapclient on connect, then persist
    // any later change. Gated by volLatRestored - set only once the server reflects the saved values
    // back - so the server's transient default (100/0) during the restore window can't be persisted
    // over what we saved.
    private fun restoreOrPersistOwnVolLat(groups: List<tech.capullo.audio.snapcast.Group>) {
        val localId = snapclient?.storedHostId?.takeIf { it.isNotEmpty() } ?: return
        val own = groups.flatMap { it.clients }
            .find { it.isLocal(localId) } ?: return
        val vol = own.config.volume.percent
        val lat = own.config.latency
        if (!volLatRestored) {
            if (vol == savedVol && lat == savedLat) {
                volLatRestored = true
                lastPersistedVol = vol
                lastPersistedLat = lat
            } else if (!volLatApplied) {
                volLatApplied = true
                scope.launch {
                    snapcastControl?.sendSetVolume(own.id, own.config.volume.muted, savedVol)
                    snapcastControl?.sendSetLatency(own.id, savedLat)
                    snapcastControl?.sendGetStatus()
                }
            }
            return
        }
    }

    fun setSnapclientChannel(channel: String) {
        val localId = snapclient?.storedHostId?.takeIf { it.isNotEmpty() }
        if (localId != null) {
            changeClientChannelInternal(localId, channel)
        } else {
            // Snapclient not yet connected - just update state and channel for when it does
            _state.update { it.copy(snapclientChannel = channel) }
            scope.launch { settingsRepository.setSnapclientChannel(channel) }
        }
    }

    fun changeClientChannel(clientId: String, channel: String) {
        scope.launch { changeClientChannelInternal(clientId, channel) }
    }

    /** [client]'s name with the tag of [channel] ("left", "right" or "stereo"). */
    private fun channelName(client: tech.capullo.audio.snapcast.Client, channel: String): String {
        val tag = when (channel) {
            "left" -> "[L]"
            "right" -> "[R]"
            else -> "[S]"
        }
        val baseName = client.config.name.replace(Regex("\\s*\\[[LRS]\\]$"), "").trim()
            .ifBlank { client.host.name.ifBlank { client.host.ip } }
        return "$baseName $tag"
    }

    private fun changeClientChannelInternal(clientId: String, channel: String) {
        val client = _state.value.snapcastGroups.flatMap { it.clients }
            .find { it.id == clientId || it.id.contains(clientId) || clientId.contains(it.id) }
            ?: return
        val newName = channelName(client, channel)
        Log.d(TAG, "Updating channel tag for $clientId: $newName")

        // Optimistic update so badge refreshes immediately
        _state.update { state ->
            state.copy(
                snapcastGroups = state.snapcastGroups.map { group ->
                    group.copy(
                        clients = group.clients.map { c ->
                            if (c.id == clientId || c.id.contains(clientId) || clientId.contains(c.id)) {
                                c.copy(config = c.config.copy(name = newName))
                            } else {
                                c
                            }
                        },
                    )
                },
            )
        }

        scope.launch {
            snapcastControl?.sendSetClientName(clientId, newName)
            snapcastControl?.sendGetStatus()
        }

        // If this is our own local client, also switch the audio channel
        if (isLocalClientId(clientId, snapclient?.storedHostId.orEmpty())) {
            _state.update { it.copy(snapclientChannel = channel) }
            snapclient?.setChannel(channel)
            scope.launch { settingsRepository.setSnapclientChannel(channel) }
        }
    }

    fun disconnectSnapclient() {
        stopSnapcast()
        _state.update {
            it.copy(broadcastMode = BroadcastMode.QUANTUMCAST, snapclientHost = "", snapclientScheme = "tcp", isPlaying = false)
        }
        // As in stop(): without these the media session and the notification kept saying
        // PLAYING after the user left the station.
        updateNotification()
        updateMediaSession()
    }

    // Written next to the served index.html (snapserver doc_root); the web
    // player fetches webcfg.json on load. Missing file → web defaults apply.
    fun updateWebConfig(debug: Boolean, autoplay: Boolean) {
        scope.launch {
            try {
                val dir = java.io.File(filesDir, "webui").apply { mkdirs() }
                java.io.File(dir, "webcfg.json").writeText("""{"debug":$debug,"autoplay":$autoplay}""")
            } catch (e: Exception) {
                Log.w(TAG, "webcfg.json write failed: ${e.message}")
            }
        }
    }

    fun updateIcyTitle(title: String) {
        _state.update { it.copy(icyTitle = title) }
        publishNowPlaying()
        updateMediaSession()
    }

    fun updateIdentifiedTrack(
        trackName: String,
        artistName: String,
        youtubeUrl: String = "",
        spotifyUrl: String = "",
        appleMusicUrl: String = "",
    ) {
        _state.update {
            it.copy(
                shazamTrackName = trackName,
                shazamArtistName = artistName,
                shazamYoutubeUrl = youtubeUrl,
                shazamSpotifyUrl = spotifyUrl,
                shazamAppleMusicUrl = appleMusicUrl,
            )
        }
        publishNowPlaying()
        updateMediaSession()
    }

    fun updateArtwork(artUrl: String) {
        _state.update { it.copy(artworkUrl = artUrl) }
        publishNowPlaying()
        updateMediaSession()
    }

    // --- ExoPlayer engine ---

    private fun startExo(url: String, cachingMs: Int = 1500) {
        engineCachingMs = cachingMs
        triedPlaylistFallback = false
        if (PlaylistResolver.hasPlaylistExtension(url)) {
            // Resolve to the first stream entry before handing to ExoPlayer.
            // engineUrl marks this resolution as current; a station change
            // (stopEngine cancels resolveJob) or a newer start invalidates it.
            engineUrl = url
            startBufferingTimeout()
            resolveJob?.cancel()
            resolveJob = scope.launch {
                val r = PlaylistResolver.resolve(url)
                withContext(Dispatchers.Main) {
                    if (engineUrl != url || !isActive) return@withContext
                    if (r != null) {
                        Log.d(TAG, "Playlist resolved: $url → ${r.url}")
                    } else {
                        Log.w(TAG, "Playlist resolution failed, trying raw URL: $url")
                    }
                    startEngine(r?.url ?: url, r?.mimeType)
                }
            }
        } else {
            startEngine(url, null)
        }
    }

    private fun startEngine(url: String, mimeType: String? = null) {
        // A different station starts from unity: the previous one's gain says nothing about this
        // one (the library already drops a carried boost; this also drops a carried cut, which
        // would otherwise play a quieter station too softly until the slow window caught up).
        // Same-URL restarts (reconnects, codec fallbacks) keep their converged gain.
        if (url != engineUrl) gainProcessor.gain = 1f
        engineUrl = url
        // stopEngine() removes the listener before stop(), so the IDLE event that
        // would consume intentionalStop never arrives - reset it here instead.
        intentionalStop = false
        // Open the FIFO write end (O_RDWR) BEFORE anything else - parity with
        // VLC's sout, which held the write end open from sout start onward.
        val sink = SnapcastPcmSink({ snapserver }).also {
            pcmSink = it
            // A calibration may be mid-run across an engine restart: the fresh sink must
            // inherit the armed reference tap or the measurement ring silently starves.
            it.pcmTap = calibrationTap
        }

        val http = OkHttpDataSource.Factory(playerHttp).setUserAgent("QuantumCast")
        // Constant-bitrate seeking is for recordings only: they are raw MP3/ADTS with no seek index,
        // and a SAF document may report no length, hence ALWAYS. A live station gets neither flag.
        // It cannot seek either way, and with ALWAYS Media3 1.9.0's AdtsExtractor peeks 1000 ADTS
        // frames before the first sample (23 s of audio at 44.1 kHz, 46 s for HE-AAC at 22.05 kHz),
        // so AAC stations ran into the buffering timeout (OnePlus 3, 2026-11-28: 2 of 2 attempts
        // on two AAC stations, while MP3 stations started in 4.5 to 6 s). The plain flag is left
        // out too: it starts the same peek when a server sends a Content-Length for a live stream.
        val extractors = DefaultExtractorsFactory().apply {
            if (_state.value.mediaMode) {
                setConstantBitrateSeekingEnabled(true)
                setConstantBitrateSeekingAlwaysEnabled(true)
            }
        }
        val dataSources = DefaultDataSource.Factory(this, http)
            .setTransferListener(loadProgressListener)
        val mediaSourceFactory = DefaultMediaSourceFactory(dataSources, extractors)
            // Generous retries ≈ VLC's --http-reconnect for flaky radio streams
            .setLoadErrorHandlingPolicy(DefaultLoadErrorHandlingPolicy(8))
        val loadControl = DefaultLoadControl.Builder()
            .setBufferDurationsMs(
                /* minBufferMs = */
                maxOf(engineCachingMs * 4, 15_000),
                /* maxBufferMs = */
                maxOf(engineCachingMs * 4, 50_000),
                /* bufferForPlaybackMs = */
                engineCachingMs.coerceIn(500, 10_000),
                /* bufferForPlaybackAfterRebufferMs = */
                (engineCachingMs * 2).coerceIn(1_000, 20_000),
            )
            .build()
        // Local renderers factory = the shared FifoRenderersFactory's chain
        // ([FifoFormat.stage → 48000:16:2] → [tee → FIFO]) with AGC, balance, gain and speed
        // inserted before the tee. Mirrors Telecloud; EXTENSION_RENDERER_MODE_ON keeps the FFmpeg
        // fallback decoders for exotic codecs.
        val renderersFactory = object : DefaultRenderersFactory(this) {
            init {
                setExtensionRendererMode(EXTENSION_RENDERER_MODE_ON)
            }

            override fun buildAudioSink(
                context: Context,
                enableFloatOutput: Boolean,
                enableAudioTrackPlaybackParams: Boolean,
            ): AudioSink {
                // FifoFormat owns the FIFO format (LOCKSTEP with SnapserverProcess): any channel
                // count and rate in, the 48000:16:2 snapserver reads out.
                return DefaultAudioSink.Builder(context)
                    .setEnableFloatOutput(false) // keep the chain in 16-bit PCM
                    .setAudioProcessorChain(
                        // Speed (recordings) is applied BEFORE the tee, so every Snapcast listener and
                        // web player hears the same speed. DefaultAudioProcessorChain appends its speed
                        // stage after all given processors, i.e. after the tee: the FIFO would get 1×
                        // audio while the player clock ran faster.
                        SpeedBeforeTeeChain(
                            arrayOf(
                                *SnapcastPcmFormat.stage(),
                                // AGC measures the source before the user's balance: balance cuts the
                                // far channel, which would read as quieter and get boosted back.
                                agcProcessor,
                                balanceProcessor,
                                gainProcessor,
                            ),
                            TeeAudioProcessor(sink),
                        ),
                    )
                    .build()
            }
        }
        val player = ExoPlayer.Builder(this, renderersFactory)
            .setMediaSourceFactory(mediaSourceFactory)
            .setLoadControl(loadControl)
            .setWakeMode(C.WAKE_MODE_NETWORK)
            .build()
            .also { exoPlayer = it }
        player.volume = 0f // local audio comes from the snapclient; tee is pre-volume
        player.addListener(exoListener)
        // mimeType hint: set when resolution found an HLS manifest behind a
        // playlist-looking URL that lacks the .m3u8 extension the factory sniffs.
        val item = MediaItem.Builder().setUri(url)
            .apply { if (mimeType != null) setMimeType(mimeType) }
            .build()
        player.setMediaItem(item)
        if (_state.value.mediaMode) {
            if (mediaStartMs > 0) player.seekTo(mediaStartMs)
            player.playbackParameters = mediaParams
            startMediaTicker()
        }
        player.prepare()
        player.play()
        startBufferingTimeout()
        Log.d(TAG, "ExoPlayer → tee→Snapserver (caching=${engineCachingMs}ms)")
    }

    // --- Recording playback (a local file through the same engine → Snapcast path) ---

    data class MediaProgress(val positionMs: Long = 0, val durationMs: Long = 0)

    private val _mediaProgress = MutableStateFlow(MediaProgress())

    /** Position/duration of the recording being played, ticked every 500 ms (kept out of [state] so only progress UI recomposes). */
    val mediaProgress: StateFlow<MediaProgress> = _mediaProgress.asStateFlow()

    /** A recording reached its end (not an error, not a user stop). */
    var onMediaEnded: (() -> Unit)? = null

    private var mediaStartMs = 0L
    private var mediaParams = PlaybackParameters.DEFAULT
    private var mediaTickJob: Job? = null

    /**
     * Plays a recording ([uri]: file or content URI) through the broadcast engine, so Snapcast
     * speakers and web players hear it like a station. Same Snapcast handling as [playStation].
     */
    fun playMedia(uri: String, title: String, subtitle: String, favicon: String, startMs: Long, speed: Float, pitch: Float) {
        val snapcastAlive = snapserver?.isRunning == true
        _state.update {
            it.copy(
                stationName = title, stationUrl = uri, stationFavicon = favicon,
                stationCountry = subtitle, stationUuid = "rec:$uri",
                stationCountryCode = "", stationCodec = "", stationBitrate = 0, stationTags = "",
                isBuffering = true, broadcastMode = BroadcastMode.QUANTUMCAST,
                artworkUrl = "", snapclientHost = "", icyTitle = "",
                shazamTrackName = "", shazamArtistName = "",
                shazamYoutubeUrl = "", shazamSpotifyUrl = "", shazamAppleMusicUrl = "",
                mediaMode = true,
            )
        }
        stopEngine()
        _mediaProgress.value = MediaProgress(startMs, 0)
        mediaStartMs = startMs
        mediaParams = PlaybackParameters(speed, pitch)
        engineCachingMs = 1500
        if (snapcastAlive) {
            startEngine(uri, null)
            takeSpeaker()
        } else {
            stopSnapcast()
            val server = ensureSnapserver()
            pendingSnapserver = server
            startEngine(uri, null)
        }
        updateNotification()
        updateMediaSession()
    }

    fun seekTo(positionMs: Long) = runOnMain {
        val p = exoPlayer ?: return@runOnMain
        val dur = p.duration.takeIf { it != C.TIME_UNSET } ?: Long.MAX_VALUE
        val target = positionMs.coerceIn(0, dur)
        p.seekTo(target)
        _mediaProgress.value = _mediaProgress.value.copy(positionMs = target)
        updateMediaSession()
    }

    /** pitch == speed is the "tape" effect (pitch correction off); pitch 1 keeps voices natural. */
    fun setMediaSpeed(speed: Float, pitch: Float) = runOnMain {
        mediaParams = PlaybackParameters(speed, pitch)
        if (_state.value.mediaMode) exoPlayer?.playbackParameters = mediaParams
        updateMediaSession()
    }

    private fun startMediaTicker() {
        mediaTickJob?.cancel()
        mediaTickJob = scope.launch {
            while (isActive) {
                withContext(Dispatchers.Main) {
                    exoPlayer?.let { p ->
                        val dur = p.duration.takeIf { it != C.TIME_UNSET } ?: 0L
                        _mediaProgress.value = MediaProgress(p.currentPosition, dur)
                    }
                }
                delay(500)
            }
        }
    }

    private val exoListener = object : Player.Listener {
        override fun onPlaybackStateChanged(playbackState: Int) {
            when (playbackState) {
                Player.STATE_READY -> {
                    if (exoPlayer?.playWhenReady == true) onEnginePlaying() else onEnginePaused()
                }
                Player.STATE_BUFFERING -> {
                    _state.update {
                        it.copy(
                            isBuffering = true,
                            bufferingPercent = (exoPlayer?.bufferedPercentage ?: 0).toFloat(),
                        )
                    }
                }
                Player.STATE_ENDED -> {
                    // Live radio should never end - treat like VLC's EndReached
                    val wasIntentional = intentionalStop
                    intentionalStop = false
                    stopEngineWatchdog()
                    _state.update { it.copy(isPlaying = false, isBuffering = false, bufferingPercent = 0f) }
                    updateNotification()
                    // A recording reaching its end is normal: the VM advances the playlist.
                    if (!wasIntentional) {
                        if (_state.value.mediaMode) onMediaEnded?.invoke() else onStationError?.invoke()
                    }
                }
                Player.STATE_IDLE -> {
                    // After stop() (intentional) or error (handled in onPlayerError)
                    intentionalStop = false
                }
            }
        }

        override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) {
            if (exoPlayer?.playbackState == Player.STATE_READY) {
                if (playWhenReady) onEnginePlaying() else onEnginePaused()
            }
        }

        override fun onPlayerError(error: PlaybackException) {
            cancelBufferingTimeout()
            Log.e(TAG, "ExoPlayer error: ${error.errorCodeName}", error)
            if (!_state.value.mediaMode && maybeResolvePlaylistAndRetry(error)) return
            _state.update { it.copy(isPlaying = false, isBuffering = false, bufferingPercent = 0f, icyTitle = "") }
            onStationError?.invoke()
        }

        // ICY in-stream titles (StreamTitle) - VLC never surfaced these; Shazam
        // results still overwrite the field when a track is identified.
        override fun onMetadata(metadata: Metadata) {
            for (i in 0 until metadata.length()) {
                val entry = metadata.get(i)
                if (entry is IcyInfo) {
                    entry.title?.trim()?.takeIf { it.isNotEmpty() }?.let { updateIcyTitle(it) }
                }
            }
        }
    }

    // Some stations serve a .pls/.m3u body from an extension-less URL
    // (Content-Type audio/x-scpls etc.) - the proactive resolution in
    // startExoToFifo never triggers and ExoPlayer fails to parse. Sniff the
    // body once and retry with the first entry; also catches a nested
    // playlist behind an already-resolved URL. One attempt per station start
    // (triedPlaylistFallback), so a genuine bad stream still error-skips.
    private fun maybeResolvePlaylistAndRetry(error: PlaybackException): Boolean {
        val parseError = error.errorCode == PlaybackException.ERROR_CODE_PARSING_CONTAINER_UNSUPPORTED ||
            error.errorCode == PlaybackException.ERROR_CODE_PARSING_CONTAINER_MALFORMED
        if (!parseError || triedPlaylistFallback) return false
        triedPlaylistFallback = true
        val url = engineUrl
        Log.d(TAG, "Parse error - sniffing for a playlist body: $url")
        _state.update { it.copy(isBuffering = true) }
        startBufferingTimeout()
        resolveJob?.cancel()
        resolveJob = scope.launch {
            val r = PlaylistResolver.resolve(url)
            withContext(Dispatchers.Main) {
                if (engineUrl != url || !isActive) return@withContext
                if (r == null || (r.url == url && r.mimeType == null)) {
                    cancelBufferingTimeout()
                    _state.update { it.copy(isPlaying = false, isBuffering = false, bufferingPercent = 0f, icyTitle = "") }
                    onStationError?.invoke()
                    return@withContext
                }
                Log.d(TAG, "Playlist sniffed after parse error: $url → ${r.url}")
                releasePlayer()
                startEngine(r.url, r.mimeType)
            }
        }
        return true
    }

    // Tear down the player + sink WITHOUT touching pendingSnapserver or the
    // watchdog/timeout bookkeeping - used for the in-place playlist retry,
    // where the Snapcast stack must stay queued for onEnginePlaying().
    private fun releasePlayer() {
        exoPlayer?.let { p ->
            p.removeListener(exoListener)
            p.release()
        }
        exoPlayer = null
        pcmSink?.close()
        pcmSink = null
    }

    private fun onEnginePlaying() {
        cancelBufferingTimeout()
        stopErrorAudio()
        onStationPlaying?.invoke()
        startEngineWatchdog()
        _state.update { it.copy(isPlaying = true, isBuffering = false, bufferingPercent = 100f) }
        // Only NOW start feeding the FIFO (VLC parity: sout wrote only after
        // Event.Playing). Writing during preroll deadlocks: the 64KB pipe has
        // no reader yet and a blocked tee stalls READY forever.
        pcmSink?.enableWrites()
        // Release whatever the pause gate held, faded back in (no-op on first play).
        pcmSink?.resumeOutput()
        // Playing again after a long pause: take the speaker back (see scheduleSpeakerRelease).
        releaseSpeakerJob?.cancel()
        releaseSpeakerJob = null
        deviceSilence.onBroadcastPlaying()
        if (speakerReleased) {
            speakerReleased = false
            // Silent after a disconnect: the speaker stays released until DeviceSilence ends it.
            if (!deviceSilence.status.value.silentHere) {
                audioFocus.request()
                startLocalSnapclient()
                Log.d(TAG, "speaker reclaimed on Play")
            }
        }
        pendingSnapserver?.let { snapserver ->
            pendingSnapserver = null
            Log.d(TAG, "Engine playing: starting Snapcast (FIFO writes enabled)")
            startSnapcast(snapserver, snapserverAddress = "localhost")
        }
        publishNowPlaying()
        updateNotification()
        updateMediaSession()
    }

    private fun onEnginePaused() {
        // Hold the PCM ExoPlayer still pushes after a pause, so listeners hear one clean (faded)
        // stop instead of scattered blips; it's released on resume.
        pcmSink?.pauseOutput()
        scheduleSpeakerRelease()
        _state.update { it.copy(isPlaying = false) }
        publishNowPlaying()
        updateNotification()
        updateMediaSession()
    }

    // Paused for RELEASE_SPEAKER_AFTER_PAUSE_MS: give the speaker back to the system. Abandoning focus
    // means another app's playback is no longer a loss to recover from (the quiet-watcher can't
    // resume us into silence), and the local snapclient stops holding the output. The broadcast
    // keeps running for other listeners. onEnginePlaying undoes it.
    private fun scheduleSpeakerRelease() {
        releaseSpeakerJob?.cancel()
        releaseSpeakerJob = scope.launch {
            delay(RELEASE_SPEAKER_AFTER_PAUSE_MS)
            runOnMain {
                if (speakerReleased || exoPlayer?.playWhenReady == true || snapserver == null) return@runOnMain
                speakerReleased = true
                audioFocus.abandon()
                stopLocalSnapclient()
                Log.d(TAG, "speaker released after pause")
            }
        }
    }

    // Fails a station that does not start. The time counts from the last progress of the load,
    // not from its start: a slow station that still sends data keeps loading. While a playlist
    // URL is resolved there is no load yet, so that phase gets BUFFERING_STALL_MS in total.
    private fun startBufferingTimeout() {
        bufferingTimeoutJob?.cancel()
        loadProgress.restart()
        bufferingTimeoutJob = scope.launch {
            while (true) {
                val leftMs = BUFFERING_STALL_MS - loadProgress.quietMs()
                if (leftMs <= 0) break
                delay(leftMs)
            }
            val seconds = BUFFERING_STALL_MS / 1000
            Log.w(TAG, "Buffering timeout - no data for $seconds s, station unreachable")
            _state.update { it.copy(isPlaying = false, isBuffering = false, bufferingPercent = 0f, icyTitle = "") }
            onStationError?.invoke()
        }
    }

    private fun cancelBufferingTimeout() {
        bufferingTimeoutJob?.cancel()
        bufferingTimeoutJob = null
    }

    private fun startEngineWatchdog() {
        engineWatchdogJob?.cancel()
        lastEnginePosMs = -1L
        engineWatchdogJob = scope.launch {
            delay(20_000)
            while (isActive) {
                if (_state.value.isPlaying && _state.value.broadcastMode == BroadcastMode.QUANTUMCAST) {
                    // ExoPlayer must be accessed from its application thread
                    val t = withContext(Dispatchers.Main) { exoPlayer?.currentPosition ?: -1L }
                    if (t > 0 && t == lastEnginePosMs) {
                        Log.w(TAG, "Engine watchdog: position stuck at ${t}ms - FIFO write likely blocked, restarting")
                        onStationError?.invoke()
                        return@launch
                    }
                    if (t > 0) lastEnginePosMs = t
                }
                delay(10_000)
            }
        }
    }

    private fun stopEngineWatchdog() {
        engineWatchdogJob?.cancel()
        engineWatchdogJob = null
        lastEnginePosMs = -1L
    }

    fun startErrorAudio(durationMs: Long) {
        val srv = snapserver ?: return
        errorAudioJob?.cancel()
        errorAudioJob = scope.launch(Dispatchers.IO) {
            val chunkSamples = 4800 // 100ms at 48000Hz
            val direct = ByteBuffer.allocateDirect(chunkSamples * 4).order(ByteOrder.LITTLE_ENDIAN)
            try {
                var elapsed = 0L
                while (elapsed < durationMs && isActive && srv.isRunning) {
                    direct.clear()
                    for (i in 0 until chunkSamples) {
                        val s = Random.nextInt(-3276, 3276).toShort() // ~10% amplitude
                        direct.putShort(s)
                        direct.putShort(s)
                    }
                    direct.flip()
                    srv.writePcm(direct, 0, direct.limit())
                    elapsed += 100
                    delay(100)
                }
            } catch (_: Exception) {}
        }
    }

    fun stopErrorAudio() {
        errorAudioJob?.cancel()
        errorAudioJob = null
    }

    private fun stopEngine() {
        intentionalStop = true
        stopEngineWatchdog()
        stopErrorAudio()
        cancelBufferingTimeout()
        resolveJob?.cancel()
        resolveJob = null
        engineUrl = "" // invalidates any resolve completion that raced the cancel
        pendingSnapserver = null
        mediaTickJob?.cancel()
        mediaTickJob = null
        exoPlayer?.let { p ->
            p.removeListener(exoListener)
            p.stop()
            p.release()
        }
        exoPlayer = null
        // stop() and release() leave a read that waits for a byte to its timeout. After them, so
        // that the player is gone before its loader sees the read fail.
        openCalls.cancelAll()
        pcmSink?.close()
        pcmSink = null
    }

    // --- Snapcast ---

    // A random consecutive block (default) so multiple capullo apps coexist and the ports aren't a
    // fixed guess; the resolved trio is read back off snapserver.ports to wire the snapclient / NSD /
    // control / web URL. A fixed base port (Settings) instead pins the trio so the server address
    // survives broadcast restarts (snapclients reconnect without rediscovery; web origin stable).
    private fun ensureSnapserver(): Snapserver = snapserver ?: Snapserver(
        this,
        STREAM_NAME,
        resolveSnapserverPorts(),
    ).also { snapserver = it }

    /** Fixed base if set AND its trio is actually free; otherwise a random block. A busy fixed
     *  port falls back to random with a Toast so the broadcast never silently dies on a
     *  collision (user-editable base can clash with another app or a stale server). */
    private fun resolveSnapserverPorts(): SnapserverPorts {
        val base = snapserverFixedPort
        if (base <= 0) return SnapserverPorts.free()
        SnapserverPorts.fixedIfFree(base)?.let { return it }
        Log.w(TAG, "fixed snapserver port $base unavailable — falling back to a random block")
        Handler(Looper.getMainLooper()).post {
            Toast.makeText(
                this,
                "Fixed port $base is in use — broadcasting on a random port this session",
                Toast.LENGTH_LONG,
            ).show()
        }
        return SnapserverPorts.free()
    }

    // --- Snapcast control-plugin adapter (capullo-audio SnapcontrolPlugin) ---
    // The engine's SnapcontrolPlugin is driven by the platform contract: a StateFlow<NowPlaying>
    // (read) + a PlaybackController (transport), replacing QuantumCast's former fat
    // SnapcontrolCallbacks. buildSnapNowPlaying() maps this service's PlaybackState onto a
    // NowPlaying; app-specific web-player fields (country/codec/bitrate/streaming links/tags/uuid)
    // ride in NowPlaying.extras, emitted verbatim into the JSON metadata by the default mapper
    // (album -> "station"). Only meaningful in QUANTUMCAST broadcast mode - no plugin runs while
    // listening in as a snapclient.
    // MutableStateFlow is-a StateFlow, so it satisfies SnapcontrolPlugin's read-only param directly
    // (no separate public asStateFlow() view needed - this flow is service-internal).
    private val snapNowPlaying = MutableStateFlow(NowPlaying.EMPTY)

    private val snapController = object : PlaybackController {
        override fun play() = requestPlay(fromThisPhone = false)
        override fun pause() = requestPause()
        override fun next() {
            onSkipNextRequested?.invoke()
        }
        override fun previous() {
            onSkipPrevRequested?.invoke()
        }
        override fun seekTo(positionMs: Long) {
            // Live radio isn't seekable; a recording is.
            if (_state.value.mediaMode) this@PlaybackService.seekTo(positionMs)
        }
    }

    // Artwork: Shazam art wins, else the station favicon - parity with the old
    // SnapcontrolCallbacks.currentArtworkUrl. The download is published through SnapcastArtwork: our
    // snapserver serves the full image (`artUrl` = its path) and only a tiny thumbnail rides in
    // `artData` (full-size embedded art stalls the broadcast at every change). Until it lands, or when
    // the image can't be published (SVG, ICO favicons), `artUrl` is the source URL itself so web
    // players and listeners can still load it directly.
    @Volatile private var snapArtSourceUrl: String? = null

    @Volatile private var snapArt: SnapcastArt? = null

    // Source URL already downloaded, publishable or not: never downloaded again (a failed download is retried).
    @Volatile private var snapArtAttemptedUrl: String? = null
    private var snapArtJob: Job? = null
    private val snapArtwork by lazy { SnapcastArtwork.get(applicationContext) }

    // Push the current metadata to web players / snapclients. Replaces the old
    // snapcontrolPlugin?.notifyPropertiesChanged() call sites (no-op until a session connects).
    private fun publishNowPlaying() {
        refreshSnapArt()
        val next = buildSnapNowPlaying()
        if (next == snapNowPlaying.value) return
        snapNowPlaying.value = next
        streamControl?.notifyPropertiesChanged()
    }

    private fun buildSnapNowPlaying(): NowPlaying {
        val st = _state.value
        val title = st.shazamTrackName.ifEmpty { st.icyTitle.ifEmpty { st.stationName } }
        // Skipping is only meaningful with an active station while rotation is on (broadcastCanSkip),
        // matching the old callbacks' canGoNext/canGoPrevious gate.
        val canSkip = broadcastCanSkip && (st.isPlaying || st.stationUrl.isNotEmpty())
        return NowPlaying(
            title = title,
            artist = st.shazamArtistName,
            album = st.stationName,
            streamUrl = st.stationUrl.ifEmpty { null },
            artworkBase64 = snapArt?.thumbnailBase64,
            isPlaying = st.isPlaying,
            canGoNext = canSkip,
            canGoPrevious = canSkip,
            extras = buildMap {
                if (st.stationCountry.isNotEmpty()) put("country", st.stationCountry)
                if (st.stationCountryCode.isNotEmpty()) put("countrycode", st.stationCountryCode)
                if (st.stationCodec.isNotEmpty()) put("codec", st.stationCodec)
                if (st.stationBitrate > 0) put("bitrate", st.stationBitrate.toString())
                if (st.shazamYoutubeUrl.isNotEmpty()) put("youtubeUrl", st.shazamYoutubeUrl)
                if (st.shazamSpotifyUrl.isNotEmpty()) put("spotifyUrl", st.shazamSpotifyUrl)
                if (st.shazamAppleMusicUrl.isNotEmpty()) put("appleMusicUrl", st.shazamAppleMusicUrl)
                if (st.stationTags.isNotEmpty()) put("tags", st.stationTags)
                if (st.stationUuid.isNotEmpty()) put("uuid", st.stationUuid)
                (snapArt?.urlPath ?: snapArtSourceUrl?.takeIf { it.isNotEmpty() })?.let { put("artUrl", it) }
                calBoostLease?.let { put("calBoost", it) }
                calOffer?.let { put(tech.capullo.audio.calibration.CalibrationOffer.METADATA_KEY, it) }
            },
        )
    }

    /**
     * Broadcast a calibration OS-volume boost lease to the addressed client (or clear it with a
     * null [clientId]). Rides the stream metadata, which snapserver rebroadcasts to every control
     * connection; the addressed client self-filters and applies it, and the lease expiry means a
     * crash here cannot leave that phone loud.
     *
     * Deliberately NOT renewed on a short ticker: every extras change is a full metadata push that
     * snapserver parses on the thread reading the audio pipe and rebroadcasts to every control
     * connection. So the lease is issued generously once per round instead. If a round
     * outlives it the boost simply drops and that target reads as unmeasurable, which is a safe fail.
     */
    private fun publishCalBoost(targets: Map<String, Int>, leaseMs: Long) {
        val expiry = System.currentTimeMillis() + leaseMs
        // Several speakers can be boosted at once (the no-mute batch), so the payload is a list of
        // `id:percent:expiry` entries; each client picks out its own and ignores the rest.
        calBoostLease = targets.takeIf { it.isNotEmpty() }
            ?.entries?.joinToString(";") { "${it.key}:${it.value}:$expiry" }
        publishNowPlaying()
    }

    // Download the effective art URL and publish it; re-publish the now-playing when it lands.
    private fun refreshSnapArt() {
        val url = _state.value.artworkUrl.ifEmpty { _state.value.stationFavicon }
        // Same art: published, in flight, or downloaded but unusable. Only a failed download retries.
        if (url == snapArtSourceUrl &&
            (url.isEmpty() || snapArt != null || url == snapArtAttemptedUrl || snapArtJob?.isActive == true)
        ) {
            return
        }
        snapArtJob?.cancel()
        snapArtSourceUrl = url
        snapArt = null
        if (url.isEmpty()) return
        snapArtJob = scope.launch {
            val bytes = SnapcastRemoteArt.download(url) ?: return@launch
            // Named and labelled from the bytes, never from the URL's extension.
            val art = snapArtwork.publish(bytes)
            if (snapArtSourceUrl != url) return@launch // art changed while downloading
            snapArtAttemptedUrl = url
            snapArt = art ?: return@launch
            snapNowPlaying.value = buildSnapNowPlaying()
            streamControl?.notifyPropertiesChanged()
        }
    }

    private fun startSnapcast(server: Snapserver, snapserverAddress: String) {
        val ports = server.ports
        _state.update { it.copy(broadcastHttpPort = ports.httpPort, isBroadcasting = true) }
        val control = SnapcastStreamControl(
            state = snapNowPlaying,
            controller = snapController,
        ).apply {
            isStreamLocked = _state.value.isStreamLocked
        }.also { streamControl = it }
        server.start(control)
        // From here this broadcaster takes calibration requests from its clients and tells them
        // how its runs go.
        calAnswer = null
        calOfferJob = scope.launch {
            tech.capullo.audio.calibration.CalibrationOffer.paced(calHost.state).collect { publishCalOffer(it) }
        }
        launchSnapclient(snapserverAddress, ports.streamPort)
        publishNowPlaying()

        // Register Snapserver via NSD so other devices can discover us (carrying the resolved ports)
        snapserverNsd = tech.capullo.audio.snapcast.SnapserverNsdRegistrar(this)
            .also { it.start(customServerName, ports.streamPort, ports.tcpPort, ports.httpPort) }

        // Connect to our own Snapserver control socket to track connected clients
        startSnapcastControl("localhost", ports.httpPort)

        // Local snapclient is the audible part - join the focus arbitration for it
        audioFocus.request()
    }

    // The snapserver the control client talks to (our own while broadcasting, the remote one while
    // listening in): stream art paths (`artUrl`) resolve against it.
    @Volatile private var snapControlHost = ""

    @Volatile private var snapControlHttpPort = 0

    @Volatile private var snapControlSecure = false

    private fun startSnapcastControl(host: String, httpPort: Int, secure: Boolean = false) {
        snapControlHost = host
        snapControlHttpPort = httpPort
        snapControlSecure = secure
        snapcastControlJob?.cancel()
        val client = tech.capullo.audio.snapcast.SnapcastControlClient(host, httpPort, secure)
            .also { snapcastControl = it }
        snapcastControlJob = scope.launch {
            client.initialize()
            // Undo any calibration run a process death interrupted, once the first status is in:
            // the journaled pre-run latencies and volumes, before any run can start (none can
            // without clients). No-op when clean.
            var recoverPending = true
            client.notifications.collect { notif ->
                when (notif) {
                    is tech.capullo.audio.snapcast.ServerGetStatusResponse -> {
                        // Filtered here rather than at each list: a calibration reference tap is a
                        // connected client but not a speaker, and every consumer downstream (the
                        // control sheet, the device count, reset-all) wants it gone.
                        val groups = notif.result.server.groups.withoutReferenceTaps()
                        val hostname = notif.result.server.server.host.name
                        val displayName = if (_state.value.broadcastMode == BroadcastMode.SNAPCLIENT) {
                            val serverHost = notif.result.server.server.host.name
                            groups.flatMap { it.clients }
                                .find { it.host.name == serverHost }
                                ?.config?.name
                                ?.replace(Regex("\\s*\\[[LRS]\\]$"), "")?.trim()
                                ?.ifBlank { serverHost } ?: serverHost
                        } else {
                            ""
                        }
                        _state.update {
                            it.copy(
                                snapcastGroups = groups,
                                snapserverHostname = hostname.ifBlank { it.snapserverHostname },
                                snapclientDisplayName = displayName.ifBlank { it.snapclientDisplayName },
                            )
                        }
                        mergeGroupsIfNeeded(groups)
                        maybeSetInitialChannelTag(groups)
                        syncLocalChannelFromName(groups)
                        restoreOrPersistOwnVolLat(groups)
                        if (recoverPending) {
                            recoverPending = false
                            calHost.recoverInterrupted()
                        }
                        // After the recovery: a request found in the first status must not
                        // start a run before it.
                        answerCalibrationRequests(groups)
                        // Read current stream state on connect (so NowPlaying shows immediately)
                        val activeStreamId = groups.firstOrNull()?.streamId
                        notif.result.server.streams
                            .find { it.id == activeStreamId }?.properties
                            ?.let { sp ->
                                applyStreamProperties(
                                    tech.capullo.audio.snapcast.StreamPlayerProperties(
                                        playbackStatus = sp.playbackStatus ?: "",
                                        canPlay = sp.canPlay,
                                        canPause = sp.canPause,
                                        canGoNext = sp.canGoNext,
                                        canGoPrevious = sp.canGoPrevious,
                                        canControl = sp.canControl,
                                        metadata = sp.metadata,
                                    ),
                                )
                            }
                    }
                    is tech.capullo.audio.snapcast.ServerOnUpdate -> {
                        val groups = notif.params.server.groups.withoutReferenceTaps()
                        val displayName = if (_state.value.broadcastMode == BroadcastMode.SNAPCLIENT) {
                            val serverHost = notif.params.server.server.host.name
                            groups.flatMap { it.clients }
                                .find { it.host.name == serverHost }
                                ?.config?.name
                                ?.replace(Regex("\\s*\\[[LRS]\\]$"), "")?.trim()
                                ?.ifBlank { serverHost } ?: serverHost
                        } else {
                            ""
                        }
                        _state.update {
                            it.copy(
                                snapcastGroups = groups,
                                snapclientDisplayName = displayName.ifBlank { it.snapclientDisplayName },
                            )
                        }
                        mergeGroupsIfNeeded(groups)
                        maybeSetInitialChannelTag(groups)
                        syncLocalChannelFromName(groups)
                        restoreOrPersistOwnVolLat(groups)
                        if (!recoverPending) answerCalibrationRequests(groups)
                    }
                    is tech.capullo.audio.snapcast.StreamOnProperties -> {
                        val props = notif.params.properties
                        applyStreamProperties(props)
                    }
                    is tech.capullo.audio.snapcast.ClientOnVolumeChanged -> {
                        Log.d(TAG, "ClientOnVolumeChanged: client=${notif.params.clientId} volume=${notif.params.volume}")
                        _state.update { state ->
                            state.copy(
                                snapcastGroups = state.snapcastGroups.map { group ->
                                    group.copy(
                                        clients = group.clients.map { client ->
                                            if (client.id == notif.params.clientId) {
                                                client.copy(config = client.config.copy(volume = notif.params.volume))
                                            } else {
                                                client
                                            }
                                        },
                                    )
                                },
                            )
                        }
                    }
                    is tech.capullo.audio.snapcast.ClientOnLatencyChanged -> {
                        _state.update { state ->
                            state.copy(
                                snapcastGroups = state.snapcastGroups.map { group ->
                                    group.copy(
                                        clients = group.clients.map { client ->
                                            if (client.id == notif.params.clientId) {
                                                client.copy(config = client.config.copy(latency = notif.params.latency))
                                            } else {
                                                client
                                            }
                                        },
                                    )
                                },
                            )
                        }
                    }
                    // What a phone reports about itself (its media volume, its output, a
                    // calibration it asks for): the ultrasound run skips one at volume 0, the
                    // device list shows both, and a request is answered.
                    is tech.capullo.audio.snapcast.ClientOnStateChanged -> {
                        _state.update { state ->
                            state.copy(
                                snapcastGroups = state.snapcastGroups.map { group ->
                                    group.copy(
                                        clients = group.clients.map { client ->
                                            if (client.id == notif.params.clientId) client.copy(state = notif.params.state) else client
                                        },
                                    )
                                },
                            )
                        }
                        if (!recoverPending) answerCalibrationRequests(_state.value.snapcastGroups)
                    }
                    // Nothing sets a channel this way yet (the apps tag the name); kept in step
                    // so that the status this service holds is the server's.
                    is tech.capullo.audio.snapcast.ClientOnChannelChanged -> {
                        _state.update { state ->
                            state.copy(
                                snapcastGroups = state.snapcastGroups.map { group ->
                                    group.copy(
                                        clients = group.clients.map { client ->
                                            if (client.id == notif.params.clientId) {
                                                client.copy(config = client.config.copy(channel = notif.params.channel))
                                            } else {
                                                client
                                            }
                                        },
                                    )
                                },
                            )
                        }
                    }
                    is tech.capullo.audio.snapcast.ClientOnConnect,
                    is tech.capullo.audio.snapcast.ClientOnDisconnect,
                    // Renames carry channel tags ([L]/[R]/[S]) set by web clients; refresh so
                    // syncLocalChannelFromName picks them up - without this, channel changes
                    // made from the web UI are never applied by the app.
                    is tech.capullo.audio.snapcast.ClientOnNameChanged,
                    -> {
                        if (notif is tech.capullo.audio.snapcast.ClientOnConnect) {
                            calHost.forgetSpeaker(notif.params.id)
                        }
                        scope.launch { snapcastControl?.sendGetStatus() }
                    }
                    else -> {}
                }
            }
        }
    }

    private fun mergeGroupsIfNeeded(groups: List<tech.capullo.audio.snapcast.Group>) {
        // NOTE: do NOT delete disconnected clients here. Web players (and phones)
        // briefly disconnect when backgrounded, then reconnect with the same
        // persistent ID. Deleting on disconnect wiped their stored name (→ card
        // fell back to the raw IP) and latency calibration. The UI only renders
        // connected clients, so stale entries are harmless and get reused.
        //
        // Merge ONLY when CONNECTED clients are split across multiple groups.
        // Keying off groups.size would loop forever now that disconnected clients
        // (in their own leftover groups) keep groups.size > 1: setClients →
        // ServerOnUpdate → setClients → … a storm that floods the UI and drowns
        // volume/channel updates. Groups holding only disconnected clients are
        // ignored, so once all connected clients share a group we stop.
        val groupsWithConnected = groups.filter { g -> g.clients.any { it.connected } }
        if (groupsWithConnected.size <= 1) return
        val targetGroupId = groupsWithConnected.first().id
        val connectedIds = groups.flatMap { it.clients }.filter { it.connected }.map { it.id }
        scope.launch { snapcastControl?.sendGroupSetClients(targetGroupId, connectedIds) }
        Log.d(TAG, "Merging ${groupsWithConnected.size} groups with connected clients → $targetGroupId (${connectedIds.size} clients)")
    }

    suspend fun adjustClientVolume(clientId: String, percent: Int, muted: Boolean) {
        Log.d(TAG, "adjustClientVolume: client=$clientId percent=$percent muted=$muted")
        // Snapcast sends a Response (not a notification) back to the sender of Client.SetVolume,
        // and we don't parse arbitrary responses. Apply the change optimistically so the local
        // card updates immediately, same as every other client does via ClientOnVolumeChanged.
        _state.update { state ->
            state.copy(
                snapcastGroups = state.snapcastGroups.map { group ->
                    group.copy(
                        clients = group.clients.map { client ->
                            if (client.id == clientId) {
                                client.copy(
                                    config = client.config.copy(
                                        volume = tech.capullo.audio.snapcast.Volume(muted, percent),
                                    ),
                                )
                            } else {
                                client
                            }
                        },
                    )
                },
            )
        }
        snapcastControl?.sendSetVolume(clientId, muted, percent)
    }

    suspend fun sendPlayerControl(streamId: String, command: String) {
        Log.d(TAG, "sendPlayerControl: stream=$streamId command=$command control=${snapcastControl != null}")
        snapcastControl?.sendStreamControl(streamId, command)
    }

    suspend fun adjustClientLatency(clientId: String, latencyMs: Int) {
        snapcastControl?.sendSetLatency(clientId, latencyMs)
    }

    // Reset controls (broadcaster only). "Reset" = stereo / 100% / 0ms latency.
    private suspend fun resetClientToDefaults(clientId: String) {
        changeClientChannelInternal(clientId, "stereo")
        adjustClientVolume(clientId, 100, false)
        adjustClientLatency(clientId, 0)
    }

    // Reset forgets this device's saved spatial role so it sticks next launch. Only THIS device's
    // persistence is cleared - remote devices restore their own saved config on next reconnect.
    private suspend fun clearOwnPersistence() {
        savedVol = 100
        savedLat = 0
        lastPersistedVol = 100
        lastPersistedLat = 0
        settingsRepository.setSnapclientChannel("stereo")
        settingsRepository.setSnapclientVolume(100)
        settingsRepository.setSnapclientLatency(0)
        _state.update { it.copy(snapclientChannel = "stereo") }
    }

    fun resetSelf() {
        val localId = snapclient?.storedHostId?.takeIf { it.isNotEmpty() }
        scope.launch {
            clearOwnPersistence()
            if (localId != null) resetClientToDefaults(localId)
        }
    }

    fun resetAll() {
        val clients = _state.value.snapcastGroups.flatMap { it.clients }.filter { it.connected }
        scope.launch {
            clearOwnPersistence()
            clients.forEach { resetClientToDefaults(it.id) }
        }
    }

    private fun stopSnapcast() {
        releaseSpeakerJob?.cancel()
        releaseSpeakerJob = null
        speakerReleased = false
        audioFocus.abandon()
        deviceSilence.reset()
        streamControl?.stop()
        streamControl = null
        calOfferJob?.cancel()
        calOfferJob = null
        calOffer = null
        calAsker.onOffer(null)
        snapserverNsd?.stop()
        snapserverNsd = null
        snapcastControlJob?.cancel()
        snapcastControlJob = null
        snapcastControl?.close()
        snapcastControl = null
        stopLocalSnapclient()
        snapserver?.stop()
        snapserver = null
        _state.update { it.copy(isBroadcasting = false) }
        localChannelTagSet = false
        volLatRestored = false
        volLatApplied = false
    }

    // --- Local snapclient lifecycle (the audible part; the shared AudioFocusController's
    // onPause/onResume callbacks) ---

    // Stops the client and says so in the state. [focusLost]: the audio focus went to another
    // app. Every other stop (the earphones rule, a long pause, the end of the broadcast) clears it.
    private fun stopLocalSnapclient(focusLost: Boolean = false) {
        releaseLocalSnapclient()
        _state.update { it.copy(snapclientState = null, focusLost = focusLost) }
    }

    private fun releaseLocalSnapclient() {
        snapclientStateJob?.cancel()
        snapclientStateJob = null
        snapclient?.stop()
        snapclient = null
    }

    private fun startLocalSnapclient(endsSilence: Boolean = false) {
        if (snapclient != null) return
        if (!endsSilence && deviceSilence.status.value.silentHere) return
        val st = _state.value
        val (host, port) = if (st.broadcastMode == BroadcastMode.SNAPCLIENT) {
            if (st.snapclientHost.isEmpty()) return
            st.snapclientHost to st.snapclientPort
        } else {
            val sp = snapserver ?: return // broadcast ended meanwhile
            "localhost" to sp.ports.streamPort
        }
        launchSnapclient(
            host,
            port,
            channel = st.snapclientChannel,
            scheme = if (st.broadcastMode == BroadcastMode.SNAPCLIENT) st.snapclientScheme else "tcp",
        )
    }

    private fun launchSnapclient(
        host: String,
        port: Int,
        channel: String? = null,
        scheme: String = "tcp",
    ) {
        releaseLocalSnapclient()
        val sc = Snapclient(this).also { snapclient = it }
        // One step from the previous client's state to this one's, with no "no client" between.
        _state.update { it.copy(snapclientState = sc.connectionState.value, focusLost = false) }
        if (_state.value.broadcastMode == BroadcastMode.SNAPCLIENT) {
            calibrationTap?.let { sc.setPcmTap(it) }
        }
        snapclientStateJob = scope.launch {
            // Only while [sc] is the client: a value that arrives during a stop must not put a
            // state back after stopLocalSnapclient has cleared it.
            sc.connectionState.collect { s ->
                _state.update { if (snapclient === sc) it.copy(snapclientState = s) else it }
            }
        }
        if (channel != null) {
            sc.start(host, port, audioChannel = channel, scheme = scheme)
        } else {
            sc.start(host, port, scheme = scheme)
        }
    }

    // --- Notification / MediaSession ---

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val ch = NotificationChannel(CHANNEL_ID, "QuantumCast Playback", NotificationManager.IMPORTANCE_LOW)
            (getSystemService(NOTIFICATION_SERVICE) as NotificationManager).createNotificationChannel(ch)
        }
    }

    private fun setupMediaSession() {
        mediaSession = MediaSessionCompat(this, "QuantumCast").apply {
            // Without a callback the lockscreen/notification transport buttons -
            // even though PlaybackState advertises the actions - route nowhere
            // and do nothing. Wire them to the same play/pause/skip used in-app.
            setCallback(object : MediaSessionCompat.Callback() {
                // One info line per button, so what a headset really sends (a toggle, a bare
                // play, a next) can be read from logcat; what it does is decided below as before.
                override fun onMediaButtonEvent(mediaButtonEvent: Intent): Boolean {
                    @Suppress("DEPRECATION")
                    val key = mediaButtonEvent.getParcelableExtra<android.view.KeyEvent>(Intent.EXTRA_KEY_EVENT)
                    if (key?.action == android.view.KeyEvent.ACTION_DOWN) {
                        Log.i(TAG, "media button ${android.view.KeyEvent.keyCodeToString(key.keyCode)} repeat=${key.repeatCount} playing=${_state.value.isPlaying}")
                    }
                    return super.onMediaButtonEvent(mediaButtonEvent)
                }
                override fun onPlay() {
                    requestPlay(fromThisPhone = true)
                }
                override fun onPause() {
                    requestPause()
                }
                override fun onStop() {
                    requestPause()
                }
                override fun onSkipToNext() {
                    onSkipNextRequested?.invoke()
                }
                override fun onSkipToPrevious() {
                    onSkipPrevRequested?.invoke()
                }
                override fun onSeekTo(pos: Long) {
                    if (_state.value.mediaMode) seekTo(pos)
                }
            })
            isActive = true
        }
    }

    private fun buildNotification(): Notification {
        val st = _state.value
        val tap = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java).apply { flags = Intent.FLAG_ACTIVITY_SINGLE_TOP },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val builder = NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle(st.stationName.ifEmpty { "QuantumCast" })
            .setContentText(
                st.icyTitle.ifEmpty {
                    when (st.broadcastMode) {
                        BroadcastMode.QUANTUMCAST -> "Broadcasting"
                        BroadcastMode.SNAPCLIENT -> "Listening in"
                    }
                },
            )
            .setSmallIcon(android.R.drawable.ic_media_play)
            .setContentIntent(tap)
            .setOngoing(st.isPlaying)
            .setSilent(true)

        sessionArtBitmap?.let { builder.setLargeIcon(it) }

        mediaSession?.sessionToken?.let {
            builder.setStyle(
                androidx.media.app.NotificationCompat.MediaStyle()
                    .setMediaSession(it)
                    .setShowActionsInCompactView(),
            )
        }
        return builder.build()
    }

    /**
     * Foreground with the microphone too, when RECORD_AUDIO is granted: Android 11+ silences the
     * microphone of an app that is off screen unless its foreground service has that type, and a
     * calibration a client asks for usually reaches a broadcaster whose screen is off (rig,
     * 2026-12-22: the razr recorded exact zeros, `silenced:true`). Android gives it only to a
     * service put in the foreground while the app is on screen; Android 14+ throws instead, and
     * then the service stays foreground for playback alone. [allowMicOffScreen] asks again from
     * the screen.
     */
    private fun startForegroundNotification() {
        val notif = buildNotification()
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) {
            ServiceCompat.startForeground(this, NOTIFICATION_ID, notif, 0)
            return
        }
        val playback = ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK
        if (checkSelfPermission(android.Manifest.permission.RECORD_AUDIO) == android.content.pm.PackageManager.PERMISSION_GRANTED) {
            try {
                ServiceCompat.startForeground(this, NOTIFICATION_ID, notif, playback or ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE)
                return
            } catch (e: SecurityException) {
                Log.i(TAG, "foreground for playback only, the microphone not while off screen: ${e.message}")
            }
        }
        ServiceCompat.startForeground(this, NOTIFICATION_ID, notif, playback)
    }

    /** The app is on screen: the foreground service takes the microphone again, so that a
     *  calibration also records while the app is off screen. See [startForegroundNotification]. */
    fun allowMicOffScreen() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) startForegroundNotification()
    }

    private fun updateNotification() {
        (getSystemService(NOTIFICATION_SERVICE) as NotificationManager).notify(NOTIFICATION_ID, buildNotification())
    }

    private fun updateMediaSession() {
        val st = _state.value
        refreshSessionArt(st)
        val media = st.mediaMode
        mediaSession?.setPlaybackState(
            PlaybackStateCompat.Builder()
                .setActions(
                    PlaybackStateCompat.ACTION_PLAY or PlaybackStateCompat.ACTION_PAUSE or
                        PlaybackStateCompat.ACTION_SKIP_TO_NEXT or PlaybackStateCompat.ACTION_SKIP_TO_PREVIOUS or
                        (if (media) PlaybackStateCompat.ACTION_SEEK_TO else 0L),
                )
                .setState(
                    if (st.showsPlaying) PlaybackStateCompat.STATE_PLAYING else PlaybackStateCompat.STATE_PAUSED,
                    if (media) _mediaProgress.value.positionMs else PlaybackStateCompat.PLAYBACK_POSITION_UNKNOWN,
                    if (media) mediaParams.speed else 1f,
                )
                .build(),
        )
        mediaSession?.setMetadata(
            MediaMetadataCompat.Builder()
                .putString(MediaMetadataCompat.METADATA_KEY_TITLE, st.icyTitle.ifEmpty { st.stationName })
                .putString(MediaMetadataCompat.METADATA_KEY_ARTIST, st.stationCountry)
                .apply { if (media) putLong(MediaMetadataCompat.METADATA_KEY_DURATION, _mediaProgress.value.durationMs) }
                .apply {
                    sessionArtUrl?.takeIf { it.isNotBlank() }?.let {
                        putString(MediaMetadataCompat.METADATA_KEY_ART_URI, it)
                    }
                    sessionArtBitmap?.let {
                        putBitmap(MediaMetadataCompat.METADATA_KEY_ALBUM_ART, it)
                    }
                }
                .build(),
        )
    }

    // Shazam art wins, then stream art (snapclient mode), then station favicon.
    // Loads asynchronously; re-posts metadata + notification once the bitmap is in.
    private fun refreshSessionArt(st: PlaybackState) {
        val url = when {
            st.artworkUrl.isNotBlank() -> st.artworkUrl
            st.snapcastStreamArtUrl.isNotBlank() -> st.snapcastStreamArtUrl
            else -> st.stationFavicon
        }
        if (url == sessionArtUrl) return
        sessionArtUrl = url
        sessionArtJob?.cancel()
        val hadArt = sessionArtBitmap != null
        sessionArtBitmap = null
        if (url.isBlank()) {
            if (hadArt) updateNotification()
            return
        }
        sessionArtJob = scope.launch {
            val result = runCatching {
                coil.Coil.imageLoader(this@PlaybackService).execute(
                    coil.request.ImageRequest.Builder(this@PlaybackService)
                        .data(url)
                        .allowHardware(false)
                        .size(512)
                        .build(),
                )
            }.getOrNull()
            val bmp = (
                (result as? coil.request.SuccessResult)?.drawable
                    as? android.graphics.drawable.BitmapDrawable
                )?.bitmap
            if (bmp != null) {
                withContext(Dispatchers.Main) {
                    if (url == sessionArtUrl) {
                        sessionArtBitmap = bmp
                        updateNotification()
                        updateMediaSession()
                    }
                }
            }
        }
    }

    // Also the end of a swipe-away: the manifest sets stopWithTask, so the system stops the
    // service at task removal and onTaskRemoved is never called.
    override fun onDestroy() {
        stop()
        outputWatcher.stop()
        // Explicitly, not via the collector: cancelling `scope` below kills the collector, so
        // relying on it to observe isBroadcasting=false would leave cloudflared running. The
        // request goes with it: the next session opens no public link until asked again.
        tunnelManager.setRequested(false)
        tunnelManager.stop()
        mediaSession?.release()
        mediaSession = null
        serviceJob.cancel()
        scope.cancel()
        // Last, after everything that can still post it: stop() above refreshes the notification,
        // which is right while the service lives. Here the system has already taken the
        // foreground notification away, so that refresh left a plain one that nothing removed,
        // and an empty "QuantumCast" player card stayed in the shade after a swipe-away
        // (OnePlus 3, Android 11, 2026-11-30, also before stopWithTask).
        (getSystemService(NOTIFICATION_SERVICE) as NotificationManager).cancel(NOTIFICATION_ID)
        super.onDestroy()
    }
}
