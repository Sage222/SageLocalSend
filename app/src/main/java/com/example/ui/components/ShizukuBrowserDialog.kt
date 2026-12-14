package com.example.ui.components

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Folder
import androidx.compose.material.icons.filled.InsertDriveFile
import androidx.compose.material.icons.filled.Security
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.example.network.NetworkUtils
import com.example.shizuku.PrivilegedBackend
import com.example.shizuku.RootStatus
import com.example.shizuku.ShizukuFileEntry
import com.example.shizuku.ShizukuManager
import com.example.shizuku.ShizukuStatus
import com.example.ui.theme.MonoFontFamily

enum class ShizukuBrowserMode {
    PICK_FOLDER_FOR_SYNC,
    PICK_FILES_OR_FOLDER_FOR_SEND
}

@Composable
fun ShizukuBrowserDialog(
    mode: ShizukuBrowserMode,
    rootStatus: RootStatus,
    shizukuStatus: ShizukuStatus,
    activeBackend: PrivilegedBackend,
    onRequestRoot: () -> Unit,
    onRequestShizuku: () -> Unit,
    onLoadDirectory: suspend (String) -> Result<List<ShizukuFileEntry>>,
    onSelectFolder: (String) -> Unit,
    onSelectFiles: (List<ShizukuFileEntry>) -> Unit,
    onDismiss: () -> Unit
) {
    val storageRoot = remember { ShizukuManager.storageRootPath() }
    val androidDataDir = remember { ShizukuManager.androidDataPath() }
    val androidObbDir = remember { ShizukuManager.androidObbPath() }

    var currentPath by remember { mutableStateOf(androidDataDir) }
    var entries by remember { mutableStateOf<List<ShizukuFileEntry>>(emptyList()) }
    var loading by remember { mutableStateOf(false) }
    var errorMsg by remember { mutableStateOf<String?>(null) }
    var selectedFilePaths by remember { mutableStateOf<Set<String>>(emptySet()) }

    val isReady = activeBackend != PrivilegedBackend.NONE

    LaunchedEffect(activeBackend, currentPath) {
        if (activeBackend != PrivilegedBackend.NONE) {
            loading = true
            errorMsg = null
            val res = onLoadDirectory(currentPath)
            loading = false
            res.onSuccess { list ->
                entries = list
            }.onFailure { err ->
                entries = emptyList()
                errorMsg = err.message ?: "Unable to read directory"
            }
        }
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        icon = {
            Icon(
                imageVector = Icons.Default.Security,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.primary
            )
        },
        title = {
            Column(
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                Text(
                    text = if (mode == ShizukuBrowserMode.PICK_FOLDER_FOR_SYNC) {
                        "Android/data Folder Picker"
                    } else {
                        "Android/data File & Folder Picker"
                    },
                    style = MaterialTheme.typography.titleLarge
                )
                if (isReady) {
                    Surface(
                        color = if (activeBackend == PrivilegedBackend.ROOT) {
                            MaterialTheme.colorScheme.primaryContainer
                        } else {
                            MaterialTheme.colorScheme.secondaryContainer
                        },
                        shape = RoundedCornerShape(8.dp)
                    ) {
                        Text(
                            text = if (activeBackend == PrivilegedBackend.ROOT) "ACTIVE: ROOT (su)" else "ACTIVE: SHIZUKU",
                            style = MaterialTheme.typography.labelSmall,
                            color = if (activeBackend == PrivilegedBackend.ROOT) {
                                MaterialTheme.colorScheme.onPrimaryContainer
                            } else {
                                MaterialTheme.colorScheme.onSecondaryContainer
                            },
                            modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp)
                        )
                    }
                }
            }
        },
        text = {
            Column(
                modifier = Modifier.fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                if (!isReady) {
                    // Option 1: Root Access (for rooted devices)
                    Surface(
                        color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.6f),
                        shape = RoundedCornerShape(12.dp),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Column(
                            modifier = Modifier.padding(14.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            Text(
                                text = "Option 1: Root Access (su)",
                                style = MaterialTheme.typography.titleSmall
                            )
                            Text(
                                text = when (rootStatus) {
                                    RootStatus.CHECKING -> "Checking for root (su) access…"
                                    RootStatus.NOT_ROOTED -> "No root access detected on this device. Non-rooted devices can use Shizuku below."
                                    else -> "On rooted devices (Magisk / KernelSU), grant root access for direct Android/data browsing and sync."
                                },
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                            Button(
                                onClick = onRequestRoot,
                                enabled = rootStatus != RootStatus.CHECKING,
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .testTag("root_dialog_check_button")
                            ) {
                                Text(
                                    if (rootStatus == RootStatus.CHECKING) "Checking Root…"
                                    else "Check / Request Root"
                                )
                            }
                        }
                    }

                    // Option 2: Shizuku (for non-rooted devices)
                    Surface(
                        color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.6f),
                        shape = RoundedCornerShape(12.dp),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Column(
                            modifier = Modifier.padding(14.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            Text(
                                text = "Option 2: Shizuku (No Root Required)",
                                style = MaterialTheme.typography.titleSmall
                            )
                            Text(
                                text = when (shizukuStatus) {
                                    ShizukuStatus.NOT_RUNNING ->
                                        "Shizuku is not running. Start Shizuku via Wireless Debugging or ADB, then tap Connect."
                                    ShizukuStatus.PERMISSION_REQUIRED ->
                                        "Shizuku is running! Grant SageLocalSend permission to browse Android/data."
                                    ShizukuStatus.CONNECTING ->
                                        "Connecting to Shizuku privileged file service…"
                                    ShizukuStatus.READY -> ""
                                },
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                            OutlinedButton(
                                onClick = onRequestShizuku,
                                enabled = shizukuStatus != ShizukuStatus.CONNECTING,
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .testTag("shizuku_dialog_connect_button")
                            ) {
                                Text(
                                    when (shizukuStatus) {
                                        ShizukuStatus.PERMISSION_REQUIRED -> "Grant Shizuku Permission"
                                        ShizukuStatus.CONNECTING -> "Connecting…"
                                        else -> "Check / Connect Shizuku"
                                    }
                                )
                            }
                        }
                    }
                } else {
                    // Quick root jump chips
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        FilterChip(
                            selected = currentPath.startsWith(androidDataDir),
                            onClick = {
                                currentPath = androidDataDir
                                selectedFilePaths = emptySet()
                            },
                            label = { Text("Android/data") }
                        )
                        FilterChip(
                            selected = currentPath.startsWith(androidObbDir),
                            onClick = {
                                currentPath = androidObbDir
                                selectedFilePaths = emptySet()
                            },
                            label = { Text("obb") }
                        )
                        FilterChip(
                            selected = !currentPath.startsWith(androidDataDir) && !currentPath.startsWith(androidObbDir),
                            onClick = {
                                currentPath = storageRoot
                                selectedFilePaths = emptySet()
                            },
                            label = { Text("Storage") }
                        )
                    }

                    // Current Path bar + Up navigation
                    Surface(
                        color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.55f),
                        shape = RoundedCornerShape(10.dp),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 6.dp, vertical = 4.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            val canGoUp = currentPath.trimEnd('/') != storageRoot.trimEnd('/') && currentPath.contains('/')
                            IconButton(
                                onClick = {
                                    if (canGoUp) {
                                        val parent = currentPath.trimEnd('/').substringBeforeLast('/', storageRoot)
                                        currentPath = if (parent.length < storageRoot.length) storageRoot else parent
                                        selectedFilePaths = emptySet()
                                    }
                                },
                                enabled = canGoUp,
                                modifier = Modifier.size(36.dp)
                            ) {
                                Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Parent folder")
                            }
                            Text(
                                text = ShizukuManager.relativePathFromAbsolute(currentPath).ifBlank { "/" },
                                style = MaterialTheme.typography.labelSmall.copy(fontFamily = MonoFontFamily),
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier
                                    .weight(1f)
                                    .padding(end = 6.dp)
                            )
                        }
                    }

                    if (loading) {
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(160.dp),
                            contentAlignment = Alignment.Center
                        ) {
                            CircularProgressIndicator()
                        }
                    } else if (errorMsg != null) {
                        Text(
                            text = errorMsg!!,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.error
                        )
                    } else if (entries.isEmpty()) {
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(120.dp),
                            contentAlignment = Alignment.Center
                        ) {
                            Text(
                                text = "This folder is empty.",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    } else {
                        LazyColumn(
                            modifier = Modifier
                                .fillMaxWidth()
                                .heightIn(max = 280.dp)
                        ) {
                            items(entries, key = { it.absolutePath }) { entry ->
                                val isChecked = entry.absolutePath in selectedFilePaths
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .clickable {
                                            if (entry.isDirectory) {
                                                currentPath = entry.absolutePath
                                                selectedFilePaths = emptySet()
                                            } else if (mode == ShizukuBrowserMode.PICK_FILES_OR_FOLDER_FOR_SEND) {
                                                selectedFilePaths = if (isChecked) {
                                                    selectedFilePaths - entry.absolutePath
                                                } else {
                                                    selectedFilePaths + entry.absolutePath
                                                }
                                            }
                                        }
                                        .padding(vertical = 8.dp, horizontal = 4.dp),
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    if (!entry.isDirectory && mode == ShizukuBrowserMode.PICK_FILES_OR_FOLDER_FOR_SEND) {
                                        Checkbox(
                                            checked = isChecked,
                                            onCheckedChange = { checked ->
                                                selectedFilePaths = if (checked) {
                                                    selectedFilePaths + entry.absolutePath
                                                } else {
                                                    selectedFilePaths - entry.absolutePath
                                                }
                                            }
                                        )
                                    } else {
                                        Icon(
                                            imageVector = if (entry.isDirectory) Icons.Default.Folder else Icons.Default.InsertDriveFile,
                                            contentDescription = null,
                                            tint = if (entry.isDirectory) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                                            modifier = Modifier.size(22.dp)
                                        )
                                        Spacer(modifier = Modifier.width(10.dp))
                                    }
                                    Column(modifier = Modifier.weight(1f)) {
                                        Text(
                                            text = entry.name,
                                            style = MaterialTheme.typography.bodyMedium,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis
                                        )
                                        if (!entry.isDirectory) {
                                            Text(
                                                text = NetworkUtils.formatBytes(entry.size),
                                                style = MaterialTheme.typography.labelSmall,
                                                color = MaterialTheme.colorScheme.onSurfaceVariant
                                            )
                                        }
                                    }
                                }
                                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.35f))
                            }
                        }
                    }
                }
            }
        },
        confirmButton = {
            if (isReady) {
                if (mode == ShizukuBrowserMode.PICK_FILES_OR_FOLDER_FOR_SEND && selectedFilePaths.isNotEmpty()) {
                    Button(
                        onClick = {
                            val picked = entries.filter { it.absolutePath in selectedFilePaths }
                            onSelectFiles(picked)
                            onDismiss()
                        },
                        modifier = Modifier.testTag("shizuku_add_selected_files_button")
                    ) {
                        Text("Add ${selectedFilePaths.size} File(s)")
                    }
                } else {
                    Button(
                        onClick = {
                            onSelectFolder(currentPath)
                            onDismiss()
                        },
                        modifier = Modifier.testTag("shizuku_select_folder_button")
                    ) {
                        Text(
                            if (mode == ShizukuBrowserMode.PICK_FOLDER_FOR_SYNC) "Sync This Folder"
                            else "Send This Folder"
                        )
                    }
                }
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text("Cancel")
            }
        }
    )
}
