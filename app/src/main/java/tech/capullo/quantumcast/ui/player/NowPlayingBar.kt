package tech.capullo.quantumcast.ui.player

import android.util.Log
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.basicMarquee
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.SkipNext
import androidx.compose.material.icons.filled.SkipPrevious
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import coil.compose.AsyncImage
import tech.capullo.source.radiobrowser.data.model.TrackLookup

private fun countryCodeToFlag(code: String): String {
    if (code.length != 2) return ""
    val base = 0x1F1E6 - 0x41
    return String(Character.toChars(code[0].uppercaseChar().code + base)) +
        String(Character.toChars(code[1].uppercaseChar().code + base))
}

@Composable
fun NowPlayingBar(
    state: PlayerState,
    latestTrack: TrackLookup? = null,
    rotationState: RotationState = RotationState(),
    isSnapclientMode: Boolean = false,
    /** The host this phone joined; empty on a broadcaster. */
    snapclientHost: String = "",
    streamCanGoNext: Boolean = false,
    streamCanGoPrevious: Boolean = false,
    isStreamLocked: Boolean = false,
    onTogglePlayPause: () -> Unit,
    onSkipPrev: () -> Unit = {},
    onSkip: () -> Unit = {},
    onOpenDetail: () -> Unit = {},
    isRecording: Boolean = false,
    onToggleRecord: () -> Unit = {},
    /** Non-null while a recording (not a station) plays. */
    recording: RecordingPlaybackUi? = null,
    onToggleSpeed: () -> Unit = {},
    modifier: Modifier = Modifier,
) {
    AnimatedVisibility(
        visible = state.station != null,
        enter = slideInVertically { it },
        exit = slideOutVertically { it },
        modifier = modifier,
    ) {
        val station = state.station ?: return@AnimatedVisibility

        LaunchedEffect(station.name) {
            Log.d("RG2UI", "bar: station → ${station.name}")
        }
        LaunchedEffect(state.icyTitle) {
            Log.d("RG2UI", "bar: icyTitle → ${state.icyTitle}")
        }

        // Stable art: advances to track art when available, resets to favicon on station change.
        // In snapclient mode, station.favicon is updated from StreamOnProperties art URL.
        var stableBarArt by remember { mutableStateOf<String?>(null) }
        LaunchedEffect(station.uuid) {
            stableBarArt = station.favicon.takeIf { it.isNotEmpty() }
        }
        LaunchedEffect(latestTrack?.timestamp) {
            if (latestTrack?.isLoading == true) return@LaunchedEffect
            val art = latestTrack?.takeIf { !it.notFound && it.artworkUrl.isNotBlank() }?.artworkUrl
            stableBarArt = art ?: station.favicon.takeIf { it.isNotEmpty() }
        }
        LaunchedEffect(station.favicon) {
            if (latestTrack == null || latestTrack.notFound || latestTrack.artworkUrl.isBlank()) {
                stableBarArt = station.favicon.takeIf { it.isNotEmpty() }
            }
        }
        val barArt = stableBarArt ?: station.favicon.takeIf { it.isNotEmpty() }

        Surface(
            color = MaterialTheme.colorScheme.surfaceVariant,
            tonalElevation = 8.dp,
            modifier = Modifier.fillMaxWidth(),
        ) {
            Column {
                if (recording != null) MiniProgressLine(recording.progress)
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable(onClick = onOpenDetail)
                        // Pad the CONTENT above the system nav bar (the Surface bg still fills
                        // edge-to-edge behind it) so the transport controls don't collide with
                        // the 3-button nav bar under enableEdgeToEdge().
                        .navigationBarsPadding()
                        .padding(horizontal = 16.dp, vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    AsyncImage(
                        model = barArt,
                        contentDescription = null,
                        modifier = Modifier
                            .size(44.dp)
                            .clip(RoundedCornerShape(8.dp))
                            .background(MaterialTheme.colorScheme.surface),
                    )

                    Spacer(Modifier.width(12.dp))

                    Column(modifier = Modifier.weight(1f)) {
                        val flag = countryCodeToFlag(station.countryCode)
                        val nameWithFlag = if (flag.isNotEmpty()) "$flag ${station.name}" else station.name
                        Text(
                            text = nameWithFlag,
                            style = MaterialTheme.typography.bodyMedium,
                            fontWeight = FontWeight.SemiBold,
                            maxLines = 1,
                            color = MaterialTheme.colorScheme.onSurface,
                            modifier = Modifier.basicMarquee(iterations = Int.MAX_VALUE),
                        )
                        val shazamLine = latestTrack
                            ?.takeIf { !it.notFound && it.trackName.isNotBlank() }
                            ?.let { t ->
                                if (t.artistName.isNotBlank()) {
                                    "${t.artistName} - ${t.trackName}"
                                } else {
                                    t.trackName
                                }
                            }
                        // A recording's subtitle is when it was recorded (its synthetic station's country).
                        val subtitle = if (recording != null) station.country else shazamLine ?: state.icyTitle.ifEmpty { station.country }
                        if (subtitle.isNotEmpty()) {
                            Text(
                                text = subtitle,
                                style = MaterialTheme.typography.bodySmall,
                                maxLines = 1,
                                color = MaterialTheme.colorScheme.secondary,
                                modifier = Modifier.basicMarquee(iterations = Int.MAX_VALUE),
                            )
                        }
                        // This phone is silent while the station plays, or a join has not
                        // connected: say why the button shows what it shows.
                        val clientLine = LocalClientText.barLine(state, snapclientHost)
                        if (clientLine != null) {
                            Text(
                                text = clientLine,
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        } else if (state.isBuffering) {
                            Text(
                                text = "Connecting...",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }

                    // Never locked while silent: the press only brings the sound back here.
                    val silentHere = state.silence.silentHere
                    val lockedInClient = isSnapclientMode && isStreamLocked && !silentHere
                    val showsPause = !silentHere && (state.isPlaying || state.isBuffering)
                    if (recording != null) {
                        SkipIntervalButton(
                            forward = false,
                            seconds = recording.skipSeconds,
                            onTap = recording.onSkipBack,
                            onLongPress = recording.onPrevious,
                            size = 44.dp,
                            iconSize = 30.dp,
                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    } else if (rotationState.isActive || (isSnapclientMode && streamCanGoPrevious) || lockedInClient) {
                        IconButton(onClick = onSkipPrev, enabled = !lockedInClient) {
                            Icon(
                                Icons.Default.SkipPrevious,
                                "Previous",
                                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.alpha(if (lockedInClient) 0.38f else 1f),
                            )
                        }
                    }
                    // Tap = play/pause. Long-press = record this station (live) or 1× ⇄ last speed
                    // (recording). Never in client mode: there is no stream on this device.
                    PlayPauseButton(
                        size = 48.dp,
                        enabled = !lockedInClient,
                        recordingThis = isRecording,
                        glyph = when {
                            lockedInClient -> null
                            showsPause -> PlayGlyph.PAUSE
                            else -> PlayGlyph.PLAY
                        },
                        glyphColor = MaterialTheme.colorScheme.primary,
                        onClick = onTogglePlayPause,
                        onLongClick = when {
                            isSnapclientMode -> null
                            recording != null -> onToggleSpeed
                            else -> onToggleRecord
                        },
                        longClickLabel = when {
                            recording != null -> "Switch speed"
                            isRecording -> "Stop recording"
                            else -> "Record"
                        },
                    ) {
                        if (lockedInClient) {
                            Icon(
                                Icons.Default.Lock,
                                "Locked",
                                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.alpha(0.38f),
                            )
                        } else {
                            Icon(
                                imageVector = if (showsPause) Icons.Default.Pause else Icons.Default.PlayArrow,
                                contentDescription = if (showsPause) "Pause" else "Play",
                                tint = MaterialTheme.colorScheme.primary,
                            )
                        }
                    }
                    if (recording != null) {
                        SkipIntervalButton(
                            forward = true,
                            seconds = recording.skipSeconds,
                            onTap = recording.onSkipForward,
                            onLongPress = recording.onNext,
                            size = 44.dp,
                            iconSize = 30.dp,
                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    } else if (rotationState.isActive || (isSnapclientMode && streamCanGoNext) || lockedInClient) {
                        IconButton(onClick = onSkip, enabled = !lockedInClient) {
                            Icon(
                                Icons.Default.SkipNext,
                                "Next",
                                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.alpha(if (lockedInClient) 0.38f else 1f),
                            )
                        }
                    }
                }
            }
        }
    }
}
