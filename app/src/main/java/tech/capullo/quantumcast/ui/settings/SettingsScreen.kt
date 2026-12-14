package tech.capullo.quantumcast.ui.settings

import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.Orientation
import androidx.compose.foundation.gestures.draggable
import androidx.compose.foundation.gestures.rememberDraggableState
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import tech.capullo.audio.ui.BalanceControls
import tech.capullo.audio.ui.DeviceSilenceControls
import tech.capullo.audio.ui.WebPlayerToggles
import tech.capullo.quantumcast.data.settings.AppSettings
import tech.capullo.quantumcast.data.settings.RadioServer
import tech.capullo.quantumcast.data.settings.ThemeMode
import tech.capullo.quantumcast.ui.favorites.FavoritesPlaylist

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SettingsScreen(
    settings: AppSettings,
    onSetApiServer: (String) -> Unit,
    onSetSearchLimit: (Int) -> Unit,
    onSetRandomBatchSize: (Int) -> Unit,
    onSetRotationMinutes: (Int) -> Unit,
    onSetVlcNetworkCachingMs: (Int) -> Unit = {},
    onSetShazamIntervalSeconds: (Int) -> Unit,
    onSetSleepTimerMinutes: (Int) -> Unit,
    onSetThemeMode: (ThemeMode) -> Unit = {},
    onSetBalance: (Float) -> Unit = {},
    onSetNormalizationEnabled: (Boolean) -> Unit = {},
    onSetShareService: (tech.capullo.quantumcast.data.settings.ShareService) -> Unit = {},
    onSetCustomServerName: (String) -> Unit = {},
    onSetSnapserverFixedPort: (Int) -> Unit = {},
    onSetAutoEntangleOnLaunch: (Boolean) -> Unit = {},
    onSetWebDebugPanel: (Boolean) -> Unit = {},
    onSetWebAutoplay: (Boolean) -> Unit = {},
    onSetResumeOnReconnect: (Boolean) -> Unit = {},
    onSetReconnectWindowMin: (Int) -> Unit = {},
    onSetCalibrationRaiseVolume: (Boolean) -> Unit = {},
    onSetCalibrationMaxVolumePercent: (Int) -> Unit = {},
    // Null hides "Start fresh": only the phone that broadcasts can start fresh.
    onStartFreshCalibration: (() -> Unit)? = null,
    onSetResumeOnAppOpen: (Boolean) -> Unit = {},
    onSetMaxHistorySongs: (Int) -> Unit = {},
    onExportFavorites: (Uri, Boolean) -> Unit = { _, _ -> },
    onShareFavorites: (Boolean) -> Unit = {},
    onPickImportFile: (Uri) -> Unit = {},
    onBack: () -> Unit = {},
    onOpenRecordingStorage: () -> Unit = {},
    /** Null until read; the "Recordings playback" section waits for it. */
    recordingPrefs: tech.capullo.quantumcast.recording.RecordingPrefs? = null,
    onSetSkipSeconds: (Int) -> Unit = {},
    onSetSmartRewind: (Boolean) -> Unit = {},
    onSetSmartRewindLimit: (Int) -> Unit = {},
    onSetPitchCorrection: (Boolean) -> Unit = {},
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    // Export: pick a format, then Save (file picker) or Share (share menu).
    var showExport by remember { mutableStateOf(false) }
    var exportM3u by remember { mutableStateOf(false) }
    val exportLauncher = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("*/*")) { uri ->
        // The VM opens/writes/closes the stream itself (closing it here raced the write → empty files).
        if (uri != null) onExportFavorites(uri, exportM3u)
    }
    // Import: the file is parsed, then the app-level dialog asks merge vs replace.
    val importLauncher = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) onPickImportFile(uri)
    }
    var swipeDx by remember { mutableFloatStateOf(0f) }

    if (showExport) {
        AlertDialog(
            onDismissRequest = { showExport = false },
            title = { Text("Export favorites") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    listOf(
                        Triple(false, "QuantumCast backup (.json)", "Restore after a reinstall, or give to a friend who uses QuantumCast"),
                        Triple(true, "Playlist (.m3u)", "Open your stations in VLC, Kodi and other players"),
                    ).forEach { (m3u, label, desc) ->
                        Row(
                            Modifier.fillMaxWidth().clickable { exportM3u = m3u },
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            RadioButton(selected = exportM3u == m3u, onClick = { exportM3u = m3u })
                            Column {
                                Text(label, style = MaterialTheme.typography.bodyMedium)
                                Text(desc, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                        }
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    showExport = false
                    exportLauncher.launch(FavoritesPlaylist.fileName(exportM3u))
                }) { Text("Save to file") }
            },
            dismissButton = {
                TextButton(onClick = {
                    showExport = false
                    onShareFavorites(exportM3u)
                }) { Text("Share") }
            },
        )
    }
    Column(
        modifier = modifier
            .fillMaxSize()
            .draggable(
                orientation = Orientation.Horizontal,
                state = rememberDraggableState { delta -> swipeDx += delta },
                onDragStarted = { swipeDx = 0f },
                onDragStopped = { if (swipeDx > 120f) onBack() else swipeDx = 0f },
            ),
    ) {
        TopAppBar(
            title = { Text("Settings") },
            navigationIcon = {
                IconButton(onClick = onBack) {
                    Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Back")
                }
            },
            colors = TopAppBarDefaults.topAppBarColors(
                containerColor = MaterialTheme.colorScheme.background,
            ),
            // Use the default top status-bar inset (like HomeScreen) so the title clears the
            // OS clock - the outer Scaffold zeroes its top inset, so each screen's own TopAppBar
            // applies it exactly once.
        )
        // Read live at dispose time: switching the pin off removes the Base port row, and its
        // dispose-time save must not turn the pin back on with an abandoned edit.
        val pinOn by rememberUpdatedState(settings.snapserverFixedPort > 0)
        LazyColumn(
            modifier = Modifier.fillMaxSize(),
            contentPadding = PaddingValues(vertical = 8.dp),
        ) {
            // --- Shared block: kept in the SAME order as Telecloud's Settings ---
            item { SectionHeader("Device") }

            item {
                TextInputRow(
                    label = "Server display name",
                    description = "Shown to other devices via NSD and in snapclient view. Leave blank to use device name.",
                    value = settings.customServerName,
                    placeholder = android.os.Build.MODEL,
                    onValueChange = onSetCustomServerName,
                    keyboardType = KeyboardType.Text,
                )
            }

            item { HorizontalDivider(modifier = Modifier.padding(vertical = 8.dp)) }
            item { SectionHeader("Network") }

            item {
                ToggleRow(
                    label = "Fixed server port",
                    description = "Pin the broadcast to a fixed port (base, base+1, base+2) so " +
                        "clients reconnect and the web player keeps its identity across restarts. " +
                        "Off = random port (default). Applies on the next broadcast.",
                    checked = settings.snapserverFixedPort > 0,
                    onToggle = { on -> onSetSnapserverFixedPort(if (on) -1 else 0) },
                )
            }

            if (settings.snapserverFixedPort > 0) {
                item {
                    TextInputRow(
                        label = "Base port",
                        description = "Uses this port and the next two (base+1, base+2). 1024-65531.",
                        value = settings.snapserverFixedPort.toString(),
                        placeholder = "34000",
                        // Blank/invalid input is rejected: turning the pin off is the toggle's job.
                        isValid = { s -> s.trim().toIntOrNull()?.let { it > 0 } == true },
                        onValueChange = { s -> if (pinOn) s.trim().toIntOrNull()?.let(onSetSnapserverFixedPort) },
                        keyboardType = KeyboardType.Number,
                    )
                }
            }

            item { HorizontalDivider(modifier = Modifier.padding(vertical = 8.dp)) }
            item { SectionHeader("Appearance") }

            item {
                ThemeModeRow(current = settings.themeMode, onSelect = onSetThemeMode)
            }

            item { HorizontalDivider(modifier = Modifier.padding(vertical = 8.dp)) }
            item { SectionHeader("Audio") }

            item {
                BalanceControls(
                    value = settings.balance,
                    onValueChange = onSetBalance,
                )
            }

            item {
                Row(
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text("Volume normalization", style = MaterialTheme.typography.bodyMedium)
                        Text(
                            "Continuously evens out loudness differences between stations " +
                                "(not within a song). Most streams are already normalized by " +
                                "their own encoder; this corrects the ones that aren't.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    Switch(checked = settings.normalizationEnabled, onCheckedChange = onSetNormalizationEnabled)
                }
            }

            item { HorizontalDivider(modifier = Modifier.padding(vertical = 8.dp)) }
            item { SectionHeader("Sleep Timer") }

            item {
                StepperRow(
                    label = "Sleep timer duration",
                    description = "Minutes before music pauses (tap moon icon in Now Playing)",
                    value = settings.sleepTimerMinutes,
                    range = 5..120,
                    step = 5,
                    onValueChange = onSetSleepTimerMinutes,
                )
            }

            item { HorizontalDivider(modifier = Modifier.padding(vertical = 8.dp)) }
            item { SectionHeader("Speaker calibration") }

            item {
                ToggleRow(
                    label = "Raise phone volumes while calibrating",
                    description = "Every phone's media volume goes up for the calibration, then back. " +
                        "A phone at 0 stays at 0",
                    checked = settings.calibrationRaiseVolume,
                    onToggle = onSetCalibrationRaiseVolume,
                )
            }

            if (settings.calibrationRaiseVolume) {
                item {
                    StepperRow(
                        label = "Volume while calibrating",
                        description = "Percent of each phone's range. A phone already louder stays as it is",
                        value = settings.calibrationMaxVolumePercent,
                        range = 20..100,
                        step = 10,
                        onValueChange = onSetCalibrationMaxVolumePercent,
                    )
                }
            }

            onStartFreshCalibration?.let { startFresh ->
                item {
                    var confirm by remember { mutableStateOf(false) }
                    if (confirm) {
                        tech.capullo.audio.ui.StartFreshDialog(onConfirm = startFresh, onDismiss = { confirm = false })
                    }
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable { confirm = true }
                            .padding(horizontal = 16.dp, vertical = 12.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text("Start fresh", style = MaterialTheme.typography.bodyMedium)
                            Text(
                                "Forget what calibrations learned about each speaker and set every latency to 0",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                }
            }

            item { HorizontalDivider(modifier = Modifier.padding(vertical = 8.dp)) }
            item { SectionHeader("Earphones and speakers") }

            item {
                DeviceSilenceControls(
                    resumeOnReconnect = settings.resumeOnReconnect,
                    onResumeOnReconnectChange = onSetResumeOnReconnect,
                    reconnectWindowMin = settings.reconnectWindowMin,
                    onReconnectWindowChange = onSetReconnectWindowMin,
                    resumeOnAppOpen = settings.resumeOnAppOpen,
                    onResumeOnAppOpenChange = onSetResumeOnAppOpen,
                )
            }

            item { HorizontalDivider(modifier = Modifier.padding(vertical = 8.dp)) }
            item { SectionHeader("Web player") }

            item {
                WebPlayerToggles(
                    autostart = settings.webAutoplay,
                    onAutostartChange = onSetWebAutoplay,
                    debugPanel = settings.webDebugPanel,
                    onDebugPanelChange = onSetWebDebugPanel,
                )
            }

            // --- QuantumCast-specific sections ---
            item { HorizontalDivider(modifier = Modifier.padding(vertical = 8.dp)) }
            item { SectionHeader("Radio Browser API") }

            item {
                ServerPickerRow(
                    current = settings.apiServer,
                    onSelect = onSetApiServer,
                )
            }

            item {
                StepperRow(
                    label = "Search results limit",
                    description = "Max stations returned per search",
                    value = settings.searchLimit,
                    range = 10..200,
                    step = 10,
                    onValueChange = onSetSearchLimit,
                )
            }

            item { HorizontalDivider(modifier = Modifier.padding(vertical = 8.dp)) }
            item { SectionHeader("Rotation") }

            item {
                ToggleRow(
                    label = "Discovery on launch",
                    description = "Start Discovery automatically when the app opens (unless already playing)",
                    checked = settings.autoEntangleOnLaunch,
                    onToggle = onSetAutoEntangleOnLaunch,
                )
            }

            item {
                StepperRow(
                    label = "Minutes per station",
                    description = "How long to play each station before switching",
                    value = settings.rotationMinutes,
                    range = 1..60,
                    step = 1,
                    onValueChange = onSetRotationMinutes,
                )
            }

            item {
                StepperRow(
                    label = "Stations per batch",
                    description = "Stations loaded per random/shuffle cycle",
                    value = settings.randomBatchSize,
                    range = 5..50,
                    step = 5,
                    onValueChange = onSetRandomBatchSize,
                )
            }

            item { HorizontalDivider(modifier = Modifier.padding(vertical = 8.dp)) }
            item { SectionHeader("Reckon") }

            item {
                StepperRow(
                    label = "Identification interval",
                    description = "Seconds between auto-identifications (default 120)",
                    value = settings.shazamIntervalSeconds,
                    range = 30..300,
                    step = 10,
                    onValueChange = onSetShazamIntervalSeconds,
                )
            }

            item {
                StepperRow(
                    label = "Max history songs",
                    description = if (settings.maxHistorySongs == 0) "Unlimited" else "Keeps the ${settings.maxHistorySongs} most recent songs across all playlists",
                    value = settings.maxHistorySongs,
                    range = 0..500,
                    step = 10,
                    onValueChange = onSetMaxHistorySongs,
                )
            }

            item { HorizontalDivider(modifier = Modifier.padding(vertical = 8.dp)) }
            item { SectionHeader("Share Service") }
            item {
                ShareServiceRow(current = settings.shareService, onSelect = onSetShareService)
            }

            item { HorizontalDivider(modifier = Modifier.padding(vertical = 8.dp)) }
            item { SectionHeader("Qcast") }

            item {
                IntInputRow(
                    label = "Stream buffer",
                    description = "Network caching (ms). Lower = faster start, less stutter tolerance. Range: 100–10000",
                    value = settings.vlcNetworkCachingMs,
                    onValueChange = onSetVlcNetworkCachingMs,
                )
            }

            item { HorizontalDivider(modifier = Modifier.padding(vertical = 8.dp)) }
            item { SectionHeader("Recordings") }

            item {
                ListItem(
                    headlineContent = { Text("Folder, size limit & schedule checklist") },
                    supportingContent = { Text("Where recordings are saved, how much space they may use, and what scheduled recordings need") },
                    modifier = Modifier.clickable(onClick = onOpenRecordingStorage),
                )
            }

            if (recordingPrefs != null) {
                item { HorizontalDivider(modifier = Modifier.padding(vertical = 8.dp)) }
                item { SectionHeader("Recordings playback") }
                item {
                    IntervalChoiceRow(
                        label = "Skip interval",
                        description = "Tap ⟲ / ⟳ to jump back or forward by this much (long-press: previous / next recording)",
                        seconds = recordingPrefs.skipSeconds,
                        onSelect = onSetSkipSeconds,
                    )
                }
                item {
                    ToggleRow(
                        label = "Smart rewind",
                        description = "When resuming, jump back further the longer playback was paused",
                        checked = recordingPrefs.smartRewind,
                        onToggle = onSetSmartRewind,
                    )
                }
                if (recordingPrefs.smartRewind) {
                    item {
                        IntervalChoiceRow(
                            label = "Smart rewind limit",
                            description = "Never jump back more than this",
                            seconds = recordingPrefs.smartRewindLimitSeconds,
                            onSelect = onSetSmartRewindLimit,
                        )
                    }
                }
                item {
                    ToggleRow(
                        label = "Pitch correction",
                        description = "Keep voices natural at other speeds. Off: faster also sounds higher, like tape",
                        checked = recordingPrefs.pitchCorrection,
                        onToggle = onSetPitchCorrection,
                    )
                }
            }

            item { HorizontalDivider(modifier = Modifier.padding(vertical = 8.dp)) }
            item { SectionHeader("Favorites Backup") }

            item {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable { showExport = true }
                        .padding(horizontal = 16.dp, vertical = 12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Icon(Icons.Default.SaveAlt, null, tint = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.size(20.dp))
                    Spacer(Modifier.width(12.dp))
                    Column(modifier = Modifier.weight(1f)) {
                        Text("Export or share favorites", style = MaterialTheme.typography.bodyMedium)
                        Text("Backup for QuantumCast (.json) or playlist for other players (.m3u)", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    Icon(Icons.Default.ChevronRight, null, tint = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }

            item {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable { importLauncher.launch(arrayOf("application/json", "application/octet-stream", "text/plain", "*/*")) }
                        .padding(horizontal = 16.dp, vertical = 12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Icon(Icons.Default.UploadFile, null, tint = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.size(20.dp))
                    Spacer(Modifier.width(12.dp))
                    Column(modifier = Modifier.weight(1f)) {
                        Text("Import favorites", style = MaterialTheme.typography.bodyMedium)
                        Text("Add a backup to your favorites, or replace them", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    Icon(Icons.Default.ChevronRight, null, tint = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }

            item { Spacer(Modifier.height(16.dp)) }
        }
    } // Column
}

/** Picks one of the shared interval choices (2 s … 5 min). */
@Composable
private fun IntervalChoiceRow(label: String, description: String, seconds: Int, onSelect: (Int) -> Unit) {
    var open by remember { mutableStateOf(false) }
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable { open = true }
            .padding(horizontal = 16.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(label, style = MaterialTheme.typography.bodyLarge)
            Text(description, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        Box {
            Text(
                tech.capullo.quantumcast.recording.RecordingPrefs.intervalLabel(seconds),
                style = MaterialTheme.typography.labelLarge,
                color = MaterialTheme.colorScheme.primary,
            )
            DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
                tech.capullo.quantumcast.recording.RecordingPrefs.INTERVAL_CHOICES.forEach { s ->
                    DropdownMenuItem(
                        text = { Text(tech.capullo.quantumcast.recording.RecordingPrefs.intervalLabel(s)) },
                        onClick = {
                            open = false
                            onSelect(s)
                        },
                    )
                }
            }
        }
    }
}

@Composable
private fun SectionHeader(title: String) {
    // Canonical Settings section-header style, matching Telecloud (plain titleMedium).
    Text(
        text = title,
        style = MaterialTheme.typography.titleMedium,
        modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp),
    )
}

@Composable
private fun ShareServiceRow(
    current: tech.capullo.quantumcast.data.settings.ShareService,
    onSelect: (tech.capullo.quantumcast.data.settings.ShareService) -> Unit,
) {
    Column(
        modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Text("Default share service", style = MaterialTheme.typography.bodyMedium)
        Text("Tap to share · long-press the share icon in Now Playing to cycle", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        SingleChoiceSegmentedButtonRow(modifier = Modifier.fillMaxWidth()) {
            listOf(
                tech.capullo.quantumcast.data.settings.ShareService.YOUTUBE to "YouTube",
                tech.capullo.quantumcast.data.settings.ShareService.SPOTIFY to "Spotify",
                tech.capullo.quantumcast.data.settings.ShareService.APPLE_MUSIC to "Apple",
            ).forEachIndexed { index, (svc, label) ->
                SegmentedButton(
                    selected = current == svc,
                    onClick = { onSelect(svc) },
                    shape = SegmentedButtonDefaults.itemShape(index = index, count = 3),
                    label = { Text(label, style = MaterialTheme.typography.labelSmall) },
                )
            }
        }
    }
}

@Composable
private fun ThemeModeRow(current: ThemeMode, onSelect: (ThemeMode) -> Unit) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text("Theme", style = MaterialTheme.typography.bodyMedium)
            Text("App color scheme", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        SingleChoiceSegmentedButtonRow {
            listOf(ThemeMode.SYSTEM to "System", ThemeMode.LIGHT to "Light", ThemeMode.DARK to "Dark")
                .forEachIndexed { index, (mode, label) ->
                    SegmentedButton(
                        selected = current == mode,
                        onClick = { onSelect(mode) },
                        shape = SegmentedButtonDefaults.itemShape(index = index, count = 3),
                        label = { Text(label, style = MaterialTheme.typography.labelSmall) },
                    )
                }
        }
    }
}

@Composable
private fun ServerPickerRow(current: String, onSelect: (String) -> Unit) {
    var expanded by remember { mutableStateOf(false) }
    val knownServer = RadioServer.entries.find { it.url == current }
    val displayLabel = knownServer?.label ?: "Custom ($current)"

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable { expanded = true }
            .padding(horizontal = 16.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(Icons.Default.Dns, null, tint = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.size(20.dp))
        Spacer(Modifier.width(12.dp))
        Column(modifier = Modifier.weight(1f)) {
            Text("API Server", style = MaterialTheme.typography.bodyMedium)
            Text(displayLabel, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        Icon(Icons.Default.ArrowDropDown, null, tint = MaterialTheme.colorScheme.onSurfaceVariant)

        DropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
            RadioServer.entries.filter { it != RadioServer.CUSTOM }.forEach { server ->
                DropdownMenuItem(
                    text = { Text(server.label) },
                    onClick = {
                        onSelect(server.url)
                        expanded = false
                    },
                    leadingIcon = {
                        if (server.url == current) Icon(Icons.Default.Check, null, tint = MaterialTheme.colorScheme.primary)
                    },
                )
            }
        }
    }
}

@Composable
private fun StepperRow(
    label: String,
    description: String,
    value: Int,
    range: IntRange,
    step: Int,
    onValueChange: (Int) -> Unit,
) {
    var showInputDialog by remember { mutableStateOf(false) }

    if (showInputDialog) {
        StepperInputDialog(
            label = label,
            current = value,
            range = range,
            onDismiss = { showInputDialog = false },
            onConfirm = {
                onValueChange(it)
                showInputDialog = false
            },
        )
    }

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(label, style = MaterialTheme.typography.bodyMedium)
            Text(description, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
            OutlinedIconButton(
                onClick = { if (value - step >= range.first) onValueChange(value - step) },
                modifier = Modifier.size(32.dp),
            ) {
                Icon(Icons.Default.Remove, "Decrease", modifier = Modifier.size(16.dp))
            }
            Text(
                text = value.toString(),
                style = MaterialTheme.typography.bodyMedium,
                modifier = Modifier
                    .widthIn(min = 36.dp)
                    .clickable { showInputDialog = true },
                textAlign = androidx.compose.ui.text.style.TextAlign.Center,
                color = MaterialTheme.colorScheme.primary,
            )
            OutlinedIconButton(
                onClick = { if (value + step <= range.last) onValueChange(value + step) },
                modifier = Modifier.size(32.dp),
            ) {
                Icon(Icons.Default.Add, "Increase", modifier = Modifier.size(16.dp))
            }
        }
    }
}

@Composable
private fun StepperInputDialog(
    label: String,
    current: Int,
    range: IntRange,
    onDismiss: () -> Unit,
    onConfirm: (Int) -> Unit,
) {
    var text by remember { mutableStateOf(current.toString()) }
    val focusRequester = remember { FocusRequester() }

    LaunchedEffect(Unit) { focusRequester.requestFocus() }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(label) },
        text = {
            OutlinedTextField(
                value = text,
                onValueChange = { text = it.filter { c -> c.isDigit() }.take(6) },
                label = { Text("${range.first}–${range.last}") },
                singleLine = true,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number, imeAction = ImeAction.Done),
                keyboardActions = KeyboardActions(onDone = {
                    text.toIntOrNull()?.coerceIn(range)?.let { onConfirm(it) } ?: onDismiss()
                }),
                modifier = Modifier.focusRequester(focusRequester),
            )
        },
        confirmButton = {
            TextButton(onClick = {
                text.toIntOrNull()?.coerceIn(range)?.let { onConfirm(it) } ?: onDismiss()
            }) { Text("Set") }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("Cancel") }
        },
    )
}

@Composable
private fun ToggleRow(label: String, description: String, checked: Boolean, onToggle: (Boolean) -> Unit) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable { onToggle(!checked) }
            .padding(horizontal = 16.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(label, style = MaterialTheme.typography.bodyMedium)
            Text(description, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        Switch(checked = checked, onCheckedChange = onToggle)
    }
}

@Composable
private fun IntInputRow(label: String, description: String, value: Int, onValueChange: (Int) -> Unit) {
    var text by remember(value) { mutableStateOf(value.toString()) }
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(label, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.padding(bottom = 2.dp))
            Text(description, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(bottom = 4.dp))
            OutlinedTextField(
                value = text,
                onValueChange = { text = it },
                singleLine = true,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number, imeAction = ImeAction.Done),
                keyboardActions = KeyboardActions(onDone = { text.toIntOrNull()?.let(onValueChange) }),
                modifier = Modifier.fillMaxWidth(),
                trailingIcon = {
                    val parsed = text.toIntOrNull()
                    if (parsed != null && parsed != value) {
                        IconButton(onClick = { onValueChange(parsed) }) {
                            Icon(Icons.Default.Check, "Save", tint = MaterialTheme.colorScheme.primary)
                        }
                    }
                },
            )
        }
    }
}

@Composable
private fun TextInputRow(
    label: String,
    value: String,
    placeholder: String,
    onValueChange: (String) -> Unit,
    description: String = "",
    keyboardType: KeyboardType = KeyboardType.Uri,
    isValid: (String) -> Boolean = { true },
) {
    var text by remember(value) { mutableStateOf(value) }
    // Saved on the check button, the keyboard's Done, losing focus, or leaving the screen (Back):
    // a typed value used to be dropped silently unless the check button was tapped.
    val latestText by rememberUpdatedState(text)
    val latestValue by rememberUpdatedState(value)
    val latestOnValueChange by rememberUpdatedState(onValueChange)
    val latestIsValid by rememberUpdatedState(isValid)
    val focusManager = LocalFocusManager.current
    var hadFocus by remember { mutableStateOf(false) }
    fun commit() {
        if (latestText != latestValue && latestIsValid(latestText)) latestOnValueChange(latestText)
    }
    DisposableEffect(Unit) { onDispose { commit() } }
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(label, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.padding(bottom = 2.dp))
            if (description.isNotEmpty()) {
                Text(description, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(bottom = 4.dp))
            }
            OutlinedTextField(
                value = text,
                onValueChange = { text = it },
                placeholder = { Text(placeholder, color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.5f)) },
                singleLine = true,
                keyboardOptions = KeyboardOptions(keyboardType = keyboardType, imeAction = ImeAction.Done),
                // Clearing focus commits through the focus-loss path below.
                keyboardActions = KeyboardActions(onDone = { focusManager.clearFocus() }),
                modifier = Modifier
                    .fillMaxWidth()
                    .onFocusChanged { state ->
                        if (hadFocus && !state.isFocused) commit()
                        hadFocus = state.isFocused
                    },
                trailingIcon = {
                    if (text != value && isValid(text)) {
                        IconButton(onClick = { commit() }) {
                            Icon(Icons.Default.Check, "Save", tint = MaterialTheme.colorScheme.primary)
                        }
                    }
                },
            )
        }
    }
}
