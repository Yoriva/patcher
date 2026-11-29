package com.yoriva.ui.screens

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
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
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ArrowUpward
import androidx.compose.material.icons.filled.Folder
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.yoriva.patcher.EngineProbe
import com.yoriva.patcher.GamePathStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun GamePathPickerScreen(
    currentRoot: String?,
    detectedRoot: String?,
    storageGranted: Boolean,
    onRequestStorage: () -> Unit,
    onPick: (String) -> Unit,
    onReset: () -> Unit,
    onDismiss: () -> Unit,
) {
    BackHandler(onBack = onDismiss)
    var directory by remember {
        mutableStateOf(File(currentRoot ?: detectedRoot ?: "/storage/emulated/0"))
    }
    var typedPath by remember { mutableStateOf(directory.absolutePath) }
    var children by remember { mutableStateOf<List<File>>(emptyList()) }
    var message by remember { mutableStateOf<String?>(null) }
    var confirmReset by remember { mutableStateOf(false) }
    var reloadKey by remember { mutableStateOf(0) }
    val selectedRoot = GamePathStore.normalize(directory.absolutePath)

    LaunchedEffect(storageGranted) { reloadKey++ }
    LaunchedEffect(directory, reloadKey) {
        typedPath = directory.absolutePath
        val listed = withContext(Dispatchers.IO) {
            runCatching {
                directory.listFiles()
                    ?.filter { it.isDirectory }
                    ?.sortedWith(compareBy(String.CASE_INSENSITIVE_ORDER) { it.name })
            }.getOrNull()
        }
        children = listed.orEmpty()
        message = when {
            listed == null -> "Cannot list this folder. Grant all files access to browse Android/data."
            children.isEmpty() -> "No subfolders here."
            else -> null
        }
    }

    Scaffold(
        contentWindowInsets = topAndHorizontalInsets(),
        topBar = {
            TopAppBar(
                title = {
                    Text(
                        text = "Game folder",
                        style = MaterialTheme.typography.titleLarge,
                        fontWeight = FontWeight.Bold,
                        color = MaterialTheme.colorScheme.onBackground,
                    )
                },
                navigationIcon = { TopBarBackButton(onClick = onDismiss) },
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
                .padding(horizontal = 20.dp, vertical = 12.dp),
        ) {
            Text(
                text = "Select the folder that contains cstrike, for example Android/data/${EngineProbe.ENGINE_TEST}/files/cstrike, then use its parent folder.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Spacer(Modifier.height(10.dp))

            if (!storageGranted) {
                Card(
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(16.dp),
                    colors = CardDefaults.cardColors(
                        containerColor = MaterialTheme.colorScheme.errorContainer,
                    ),
                ) {
                    Column(modifier = Modifier.padding(16.dp)) {
                        Text(
                            text = "All files access is required to browse Android/data.",
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onErrorContainer,
                        )
                        Spacer(Modifier.height(8.dp))
                        Row {
                            TextButton(onClick = onRequestStorage) {
                                Text(
                                    "Grant access",
                                    color = MaterialTheme.colorScheme.onErrorContainer,
                                )
                            }
                            TextButton(onClick = { reloadKey++ }) {
                                Text(
                                    "Retry",
                                    color = MaterialTheme.colorScheme.onErrorContainer,
                                )
                            }
                        }
                    }
                }
                Spacer(Modifier.height(10.dp))
            }

            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                val shortcuts = listOf(
                    "Internal storage" to "/storage/emulated/0",
                    "Engine test" to "/storage/emulated/0/Android/data/${EngineProbe.ENGINE_TEST}/files",
                    "Engine" to "/storage/emulated/0/Android/data/${EngineProbe.ENGINE_RELEASE}/files",
                    "xash" to "/storage/emulated/0/xash",
                    ".xash" to "/storage/emulated/0/.xash",
                )
                shortcuts.forEach { (label, path) ->
                    FilterChip(
                        selected = directory.absolutePath == path,
                        onClick = { directory = File(path) },
                        label = { Text(label) },
                    )
                }
            }
            Spacer(Modifier.height(10.dp))

            OutlinedTextField(
                value = typedPath,
                onValueChange = { typedPath = it },
                label = { Text("Folder path") },
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
            )
            Spacer(Modifier.height(8.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(onClick = {
                    val target = File(typedPath.trim()).absoluteFile
                    if (target.isDirectory) directory = target
                    else message = "Folder not found: ${target.path}"
                }) {
                    Text("Open path")
                }
                OutlinedButton(onClick = {
                    directory.parentFile?.let { directory = it }
                }) {
                    Icon(
                        imageVector = Icons.Filled.ArrowUpward,
                        contentDescription = null,
                        modifier = Modifier.size(18.dp),
                    )
                    Spacer(Modifier.width(6.dp))
                    Text("Parent")
                }
            }
            Spacer(Modifier.height(10.dp))

            LazyColumn(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth(),
            ) {
                items(children, key = { it.absolutePath }) { child ->
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable { directory = child }
                            .padding(vertical = 12.dp, horizontal = 4.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Box(
                            modifier = Modifier
                                .size(34.dp)
                                .clip(CircleShape),
                            contentAlignment = Alignment.Center,
                        ) {
                            Icon(
                                imageVector = Icons.Filled.Folder,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.onSecondaryContainer,
                                modifier = Modifier.size(18.dp),
                            )
                        }
                        Spacer(Modifier.width(12.dp))
                        Text(
                            text = child.name,
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurface,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                }
            }

            if (message != null) {
                Text(
                    text = message!!,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error,
                )
                Spacer(Modifier.height(6.dp))
            }
            Text(
                text = "Game data root: ${selectedRoot ?: "not selected"}",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Spacer(Modifier.height(8.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(
                    onClick = { confirmReset = true },
                    modifier = Modifier.weight(1f),
                ) {
                    Text("Auto-detect")
                }
                Button(
                    onClick = { selectedRoot?.let(onPick) },
                    enabled = selectedRoot != null,
                    modifier = Modifier.weight(1f),
                ) {
                    Text("Use folder")
                }
            }
            Spacer(Modifier.height(12.dp + navigationBarBottomPadding()))
        }
    }

    if (confirmReset) {
        AlertDialog(
            onDismissRequest = { confirmReset = false },
            title = { Text("Use auto-detection?") },
            text = {
                Text(
                    "The custom game path will be removed and the app will search its default locations again.",
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    confirmReset = false
                    onReset()
                }) {
                    Text("Reset")
                }
            },
            dismissButton = {
                TextButton(onClick = { confirmReset = false }) { Text("Cancel") }
            },
        )
    }
}
