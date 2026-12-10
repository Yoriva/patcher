package com.yoriva.ui.screens
import android.provider.DocumentsContract
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.material.icons.filled.ChevronRight
import androidx.compose.material.icons.filled.DeleteSweep
import androidx.compose.material.icons.filled.Folder
import androidx.compose.material.icons.filled.MusicNote
import androidx.compose.material.icons.filled.Palette
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Share
import androidx.compose.material.icons.filled.Speed
import androidx.compose.material.icons.filled.SystemUpdate
import androidx.compose.material.icons.filled.Tune
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.Switch
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.AlertDialog
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.activity.compose.BackHandler
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Scaffold
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.yoriva.R
import com.yoriva.patcher.CleanupState
import com.yoriva.patcher.EngineProbe
import com.yoriva.patcher.MusicManager
import com.yoriva.patcher.PatcherViewModel
import com.yoriva.ui.theme.LocalThemeController
import kotlin.math.roundToInt
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SettingsScreen(
    vm: PatcherViewModel,
    onBack: () -> Unit = {},
    onOpenTheme: () -> Unit = {},
    onOpenUpdates: () -> Unit = {},
    onOpenAbout: () -> Unit = {},
    onShareLogs: () -> Unit = {},
    storageGranted: Boolean,
    onRequestStorage: () -> Unit,
) {
    BackHandler(onBack = onBack)
    val context = LocalContext.current
    val initialGamePathUri = remember {
        runCatching {
            DocumentsContract.buildDocumentUri(
                "com.android.externalstorage.documents",
                "primary:Android/data/${EngineProbe.ENGINE_TEST}/files",
            )
        }.getOrNull()
    }
    val gamePathPicker = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocumentTree(),
    ) { uri -> if (uri != null) vm.setGamePathFromUri(uri, initialGamePathUri) }
    val workers by vm.compileWorkers.collectAsState()
    val patchWorkers by vm.patchWorkers.collectAsState()
    val maxWorkers = vm.maxCompileWorkers()
    val maxPatchWorkers = vm.maxPatchWorkers()
    val themeController = LocalThemeController.current
    val themeChoice by themeController.choice.collectAsState()
    val cleanup by vm.cleanup.collectAsState()
    val cleanupAvailable by vm.cleanupAvailable.collectAsState()
    val patchState by vm.patch.collectAsState()
    val appUpdate by vm.appUpdate.collectAsState()
    val busyBulk by vm.downloadAllRunning.collectAsState()
    val compiling by vm.compile.collectAsState()
    val busyCleanup = patchState is com.yoriva.patcher.PatchUiState.Running ||
        compiling is com.yoriva.patcher.CompileState.Compiling ||
        busyBulk
    val canClean = cleanupAvailable && !busyCleanup
    val gamePath by vm.gamePath.collectAsState()
    val gamePathLabel by vm.gamePathLabel.collectAsState()
    val gamePathError by vm.gamePathError.collectAsState()
    val musicEnabled by vm.musicEnabled.collectAsState()
    val musicPlaying by vm.musicPlaying.collectAsState()
    val musicCover by vm.musicCover.collectAsState()
    val hasGamePath = gamePath != null || gamePathLabel != null
    val installPath by vm.installPath.collectAsState()
    var showCleanConfirm by remember { mutableStateOf(false) }
    var showClearGamePathConfirm by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) { vm.refreshCleanupAvailability() }
    Scaffold(
        contentWindowInsets = topAndHorizontalInsets(),
        topBar = {
            TopAppBar(
                title = {
                    Text(
                        text = "Settings",
                        style = MaterialTheme.typography.titleLarge,
                        fontWeight = FontWeight.Bold,
                        color = MaterialTheme.colorScheme.onBackground,
                    )
                },
                navigationIcon = {
                    TopBarBackButton(onClick = onBack)
                },
                colors = TopAppBarDefaults.topAppBarColors(
                    containerColor = MaterialTheme.colorScheme.background,
                ),
            )
        },
        containerColor = MaterialTheme.colorScheme.background,
    ) { innerPadding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 20.dp, vertical = 20.dp),
        ) {
            PreferenceCategoryHeader(
                title = "Engine & Performance",
            )
            Spacer(modifier = Modifier.height(6.dp))

            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                // 1. Compiler Workers
                Card(
                    modifier = Modifier.fillMaxWidth(),
                    shape = getGroupedItemShape(0, 2),
                    colors = CardDefaults.cardColors(
                        containerColor = MaterialTheme.colorScheme.surfaceContainer,
                    ),
                    elevation = CardDefaults.cardElevation(defaultElevation = 0.dp),
                ) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 20.dp, vertical = 16.dp),
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Box(
                                modifier = Modifier
                                    .size(40.dp)
                                    .clip(CircleShape)
                                    .background(MaterialTheme.colorScheme.secondaryContainer),
                                contentAlignment = Alignment.Center,
                            ) {
                                Icon(
                                    imageVector = Icons.Filled.Speed,
                                    contentDescription = null,
                                    tint = MaterialTheme.colorScheme.onSecondaryContainer,
                                    modifier = Modifier.size(20.dp),
                                )
                            }
                            Spacer(modifier = Modifier.width(16.dp))
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = "Compiler Workers",
                                    style = MaterialTheme.typography.titleMedium,
                                    fontWeight = FontWeight.SemiBold,
                                    color = MaterialTheme.colorScheme.onSurface,
                                )
                                Spacer(modifier = Modifier.height(2.dp))
                                Text(
                                    text = "Parallel .sma compilation threads",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                            Surface(
                                color = MaterialTheme.colorScheme.secondaryContainer,
                                shape = RoundedCornerShape(12.dp),
                            ) {
                                Text(
                                    text = "$workers Threads",
                                    style = MaterialTheme.typography.labelMedium,
                                    fontWeight = FontWeight.Bold,
                                    color = MaterialTheme.colorScheme.onSecondaryContainer,
                                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp),
                                )
                            }
                        }
                        Spacer(Modifier.height(10.dp))
                        Slider(
                            value = workers.toFloat(),
                            onValueChange = { vm.setCompileWorkers(it.roundToInt()) },
                            valueRange = 1f..maxWorkers.toFloat(),
                            steps = (maxWorkers - 2).coerceAtLeast(0),
                        )
                    }
                }

                // 2. Patcher Compression
                Card(
                    modifier = Modifier.fillMaxWidth(),
                    shape = getGroupedItemShape(1, 2),
                    colors = CardDefaults.cardColors(
                        containerColor = MaterialTheme.colorScheme.surfaceContainer,
                    ),
                    elevation = CardDefaults.cardElevation(defaultElevation = 0.dp),
                ) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 20.dp, vertical = 16.dp),
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Box(
                                modifier = Modifier
                                    .size(40.dp)
                                    .clip(CircleShape)
                                    .background(MaterialTheme.colorScheme.secondaryContainer),
                                contentAlignment = Alignment.Center,
                            ) {
                                Icon(
                                    imageVector = Icons.Filled.Tune,
                                    contentDescription = null,
                                    tint = MaterialTheme.colorScheme.onSecondaryContainer,
                                    modifier = Modifier.size(20.dp),
                                )
                            }
                            Spacer(modifier = Modifier.width(16.dp))
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = "Patcher Compression",
                                    style = MaterialTheme.typography.titleMedium,
                                    fontWeight = FontWeight.SemiBold,
                                    color = MaterialTheme.colorScheme.onSurface,
                                )
                                Spacer(modifier = Modifier.height(2.dp))
                                Text(
                                    text = "Parallel APK repack threads",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                            Surface(
                                color = MaterialTheme.colorScheme.secondaryContainer,
                                shape = RoundedCornerShape(12.dp),
                            ) {
                                Text(
                                    text = "$patchWorkers Threads",
                                    style = MaterialTheme.typography.labelMedium,
                                    fontWeight = FontWeight.Bold,
                                    color = MaterialTheme.colorScheme.onSecondaryContainer,
                                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp),
                                )
                            }
                        }
                        Spacer(Modifier.height(10.dp))
                        Slider(
                            value = patchWorkers.toFloat(),
                            onValueChange = { vm.setPatchWorkers(it.roundToInt()) },
                            valueRange = 1f..maxPatchWorkers.toFloat(),
                            steps = (maxPatchWorkers - 2).coerceAtLeast(0),
                        )
                    }
                }
            }

        PreferenceCategoryHeader(title = "Appearance & Theme")
        Spacer(modifier = Modifier.height(6.dp))
        Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Card(
                onClick = onOpenTheme,
                modifier = Modifier.fillMaxWidth(),
                shape = CardShape,
                colors = CardDefaults.cardColors(
                    containerColor = MaterialTheme.colorScheme.surfaceContainer,
                ),
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 18.dp, vertical = 14.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Box(
                        modifier = Modifier
                            .size(40.dp)
                            .background(MaterialTheme.colorScheme.secondaryContainer, CircleShape),
                        contentAlignment = Alignment.Center,
                    ) {
                        Icon(
                            imageVector = Icons.Filled.Palette,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.onSecondaryContainer,
                            modifier = Modifier.size(20.dp),
                        )
                    }
                    Spacer(modifier = Modifier.width(16.dp))
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = "Customization",
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.SemiBold,
                            color = MaterialTheme.colorScheme.onSurface,
                        )
                        Spacer(modifier = Modifier.height(2.dp))
                        Text(
                            text = themeChoice.mode.label,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    Spacer(modifier = Modifier.width(8.dp))
                    Icon(
                        imageVector = Icons.Filled.ChevronRight,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.6f),
                        modifier = Modifier.size(20.dp),
                    )
                }
            }
        }
        PreferenceCategoryHeader(title = "Music")
        Spacer(modifier = Modifier.height(6.dp))
        Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Card(
                modifier = Modifier.fillMaxWidth(),
                shape = CardShape,
                colors = CardDefaults.cardColors(
                    containerColor = MaterialTheme.colorScheme.surfaceContainer,
                ),
                elevation = CardDefaults.cardElevation(defaultElevation = 0.dp),
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 18.dp, vertical = 14.dp),
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        val coverBitmap = musicCover
                        if (coverBitmap != null) {
                            Image(
                                bitmap = coverBitmap.asImageBitmap(),
                                contentDescription = null,
                                modifier = Modifier
                                    .size(56.dp)
                                    .clip(RoundedCornerShape(12.dp)),
                                contentScale = ContentScale.Crop,
                            )
                        } else {
                            Box(
                                modifier = Modifier
                                    .size(56.dp)
                                    .clip(RoundedCornerShape(12.dp))
                                    .background(MaterialTheme.colorScheme.secondaryContainer),
                                contentAlignment = Alignment.Center,
                            ) {
                                Icon(
                                    imageVector = Icons.Filled.MusicNote,
                                    contentDescription = null,
                                    tint = MaterialTheme.colorScheme.onSecondaryContainer,
                                    modifier = Modifier.size(24.dp),
                                )
                            }
                        }
                        Spacer(modifier = Modifier.width(14.dp))
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = MusicManager.TRACK_TITLE,
                                style = MaterialTheme.typography.titleMedium,
                                fontWeight = FontWeight.SemiBold,
                                color = if (musicEnabled) {
                                    MaterialTheme.colorScheme.onSurface
                                } else {
                                    MaterialTheme.colorScheme.onSurfaceVariant
                                },
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                            Spacer(modifier = Modifier.height(2.dp))
                            Text(
                                text = MusicManager.TRACK_ARTIST,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                            Spacer(modifier = Modifier.height(4.dp))
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                if (musicPlaying) {
                                    EqualizerBars()
                                    Spacer(modifier = Modifier.width(6.dp))
                                }
                                Text(
                                    text = when {
                                        !musicEnabled -> "Music off"
                                        musicPlaying -> "Now playing · 15% volume"
                                        else -> "Paused · only while app is open"
                                    },
                                    style = MaterialTheme.typography.labelSmall,
                                    fontWeight = FontWeight.Bold,
                                    color = if (musicPlaying) {
                                        MaterialTheme.colorScheme.primary
                                    } else {
                                        MaterialTheme.colorScheme.onSurfaceVariant
                                    },
                                )
                            }
                        }
                        IconButton(
                            onClick = { vm.toggleMusicPlayback() },
                            enabled = musicEnabled,
                        ) {
                            Icon(
                                imageVector = if (musicPlaying) {
                                    Icons.Filled.Pause
                                } else {
                                    Icons.Filled.PlayArrow
                                },
                                contentDescription = if (musicPlaying) "Pause music" else "Play music",
                                tint = if (musicEnabled) {
                                    MaterialTheme.colorScheme.onSurface
                                } else {
                                    MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.4f)
                                },
                                modifier = Modifier.size(28.dp),
                            )
                        }
                    }
                    Spacer(modifier = Modifier.height(12.dp))
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = "Background music",
                                style = MaterialTheme.typography.titleSmall,
                                fontWeight = FontWeight.SemiBold,
                                color = MaterialTheme.colorScheme.onSurface,
                            )
                            Spacer(modifier = Modifier.height(2.dp))
                            Text(
                                text = "Plays at 15% volume only while Yoriva is open",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        Switch(
                            checked = musicEnabled,
                            onCheckedChange = { vm.setMusicEnabled(it) },
                        )
                    }
                }
            }
        }
        PreferenceCategoryHeader(title = "Tools & System")
        Spacer(modifier = Modifier.height(6.dp))
        Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
            val updateSubtitle = when (val u = appUpdate) {
                is com.yoriva.patcher.AppUpdate.Checking -> "Checking GitHub releases…"
                is com.yoriva.patcher.AppUpdate.Available -> "Update available · ${u.remoteVersion}"
                is com.yoriva.patcher.AppUpdate.Downloading -> "Downloading update…"
                is com.yoriva.patcher.AppUpdate.Downloaded,
                is com.yoriva.patcher.AppUpdate.Installing -> "Update ready to install"
                is com.yoriva.patcher.AppUpdate.Failed -> "Update check failed"
                else -> "Current version: ${vm.installedAppVersion}"
            }
            GroupedActionCard(
                title = "Updates",
                subtitle = updateSubtitle,
                icon = Icons.Filled.SystemUpdate,
                index = 0,
                total = 3,
                onClick = {
                    onOpenUpdates()
                    vm.checkAppUpdate(manual = true)
                    vm.refreshLibStatus()
                },
            )
            GroupedActionCard(
                title = "Share Logs",
                subtitle = "Export debug logs",
                icon = Icons.Filled.Share,
                index = 1,
                total = 3,
                onClick = onShareLogs,
            )
            GroupedActionCard(
                title = "About Yoriva",
                subtitle = "Version, developers, and repository",
                iconRes = R.drawable.yoriva_logo,
                index = 2,
                total = 3,
                onClick = onOpenAbout,
            )
        }
        PreferenceCategoryHeader(title = "Storage & Reset")
        Spacer(modifier = Modifier.height(6.dp))
        Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
            GroupedActionCard(
                title = "Game Folder",
                subtitle = when {
                    gamePathLabel != null -> "Custom · $gamePathLabel"
                    gamePath != null -> "Custom · $gamePath"
                    installPath.isNotBlank() -> "Auto · ${installPath.substringBeforeLast("/", installPath)}"
                    else -> "Not detected · tap to choose"
                },
                icon = Icons.Filled.Folder,
                index = 0,
                total = 2,
                subtitleMaxLines = 1,
                onClick = { gamePathPicker.launch(initialGamePathUri) },
            )
            GroupedActionCard(
                title = "Clean Everything",
                subtitle = when {
                    busyCleanup -> "Finish the current task first"
                    cleanupAvailable -> "Remove the patched client, libraries, downloads, and addons"
                    else -> "Nothing to clean"
                },
                icon = Icons.Filled.DeleteSweep,
                index = 1,
                total = 2,
                enabled = canClean,
                onClick = {
                    vm.refreshCleanupAvailability()
                    if (vm.cleanupAvailable.value && !busyCleanup) showCleanConfirm = true
                },
            )
        }
        if (!storageGranted) {
            Spacer(Modifier.height(8.dp))
            Text(
                text = "All files access is needed to use an app's Android/data folder.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            TextButton(onClick = onRequestStorage) {
                Text("Grant all files access")
            }
        }
        if (hasGamePath) {
            TextButton(onClick = { showClearGamePathConfirm = true }) {
                Text("Reset game folder to auto-detect")
            }
        }
        Spacer(Modifier.height(24.dp + navigationBarBottomPadding()))
    }
    }
    if (showClearGamePathConfirm) {
        AlertDialog(
            onDismissRequest = { showClearGamePathConfirm = false },
            title = { Text("Use auto-detection?") },
            text = {
                Text(
                    "The custom game folder will be removed and the app will search its default locations again.",
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    showClearGamePathConfirm = false
                    vm.clearGamePath()
                }) {
                    Text("Reset")
                }
            },
            dismissButton = {
                TextButton(onClick = { showClearGamePathConfirm = false }) { Text("Cancel") }
            },
        )
    }
    if (gamePathError != null) {
        AlertDialog(
            onDismissRequest = { vm.dismissGamePathError() },
            title = { Text("Game folder not selected") },
            text = {
                Text(
                    gamePathError!!,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            },
            confirmButton = {
                TextButton(onClick = { vm.dismissGamePathError() }) { Text("OK") }
            },
        )
    }
    if (showCleanConfirm) {
        AlertDialog(
            onDismissRequest = { showCleanConfirm = false },
            title = {
                Text(
                    text = "Clean everything?",
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.Bold,
                    color = MaterialTheme.colorScheme.onSurface,
                )
            },
            text = {
                Text(
                    text = "The patched client (including the installed game app), source APK, libraries, downloads and the cstrike addons folder will be deleted. This cannot be undone.",
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    showCleanConfirm = false
                    vm.cleanAll()
                }) {
                    Text("Clean", color = MaterialTheme.colorScheme.error)
                }
            },
            dismissButton = {
                TextButton(onClick = { showCleanConfirm = false }) {
                    Text("Cancel", color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            },
        )
    }
    when (val state = cleanup) {
        is CleanupState.Running -> AlertDialog(
            onDismissRequest = {},
            title = { Text("Cleaning…", color = MaterialTheme.colorScheme.onSurface) },
            text = {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    CircularProgressIndicator(
                        modifier = Modifier.size(20.dp),
                        strokeWidth = 2.dp,
                    )
                    Spacer(Modifier.width(12.dp))
                    Text(
                        text = "Removing build files and addons…",
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            },
            confirmButton = {},
        )
        is CleanupState.Done -> AlertDialog(
            onDismissRequest = { vm.dismissCleanup() },
            title = { Text("Cleaned up", color = MaterialTheme.colorScheme.onSurface) },
            text = {
                Text(
                    text = if (state.removed == 0) {
                        "Nothing to clean."
                    } else {
                        "${state.removed} locations removed."
                    },
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            },
            confirmButton = {
                TextButton(onClick = { vm.dismissCleanup() }) { Text("OK") }
            },
        )
        is CleanupState.Failed -> AlertDialog(
            onDismissRequest = { vm.dismissCleanup() },
            title = { Text("Cleanup failed", color = MaterialTheme.colorScheme.onSurface) },
            text = { Text(state.message, color = MaterialTheme.colorScheme.onSurfaceVariant) },
            confirmButton = {
                TextButton(onClick = { vm.dismissCleanup() }) { Text("OK") }
            },
        )
        CleanupState.Idle -> Unit
    }
}

@Composable
private fun EqualizerBars() {
    val transition = rememberInfiniteTransition(label = "equalizer")
    val heights = listOf(500, 700, 400, 600).map { duration ->
        transition.animateFloat(
            initialValue = 4f,
            targetValue = 14f,
            animationSpec = infiniteRepeatable(
                animation = tween(durationMillis = duration),
                repeatMode = RepeatMode.Reverse,
            ),
            label = "bar$duration",
        )
    }
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(2.dp),
        modifier = Modifier.height(14.dp),
    ) {
        heights.forEach { height ->
            Box(
                modifier = Modifier
                    .width(3.dp)
                    .height(height.value.dp)
                    .clip(RoundedCornerShape(2.dp))
                    .background(MaterialTheme.colorScheme.primary),
            )
        }
    }
}

@Composable
private fun GroupedActionCard(
    title: String,
    subtitle: String,
    icon: ImageVector? = null,
    iconRes: Int? = null,
    index: Int,
    total: Int,
    enabled: Boolean = true,
    subtitleMaxLines: Int = Int.MAX_VALUE,
    onClick: () -> Unit,
) {
    Card(
        onClick = onClick,
        modifier = Modifier.fillMaxWidth(),
        enabled = enabled,
        shape = getGroupedItemShape(index, total),
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.surfaceContainer,
        ),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 18.dp, vertical = 14.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Box(
                modifier = Modifier
                    .size(40.dp)
                    .clip(CircleShape)
                    .background(MaterialTheme.colorScheme.secondaryContainer),
                contentAlignment = Alignment.Center,
            ) {
                if (iconRes != null) {
                    Image(
                        painter = painterResource(iconRes),
                        contentDescription = null,
                        modifier = Modifier.size(26.dp),
                    )
                } else if (icon != null) {
                    Icon(
                        imageVector = icon,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.onSecondaryContainer,
                        modifier = Modifier.size(20.dp),
                    )
                }
            }
            Spacer(modifier = Modifier.width(16.dp))
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = title,
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold,
                    color = MaterialTheme.colorScheme.onSurface,
                )
                Spacer(modifier = Modifier.height(2.dp))
                Text(
                    text = subtitle,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = subtitleMaxLines,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            Spacer(modifier = Modifier.width(8.dp))
            Icon(
                imageVector = Icons.Filled.ChevronRight,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = if (enabled) 0.6f else 0.25f),
                modifier = Modifier.size(20.dp),
            )
        }
    }
}