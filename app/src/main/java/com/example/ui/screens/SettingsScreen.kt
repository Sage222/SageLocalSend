package com.example.ui.screens

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.AdminPanelSettings
import androidx.compose.material.icons.filled.DeleteOutline
import androidx.compose.material.icons.filled.FolderOpen
import androidx.compose.material.icons.filled.History
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.NotificationsActive
import androidx.compose.material.icons.filled.Router
import androidx.compose.material.icons.filled.Security
import androidx.compose.material.icons.filled.Terminal
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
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
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import com.example.R
import com.example.data.local.AppSettings
import com.example.data.local.FavoritePeerEntity
import com.example.shizuku.RootStatus
import com.example.shizuku.ShizukuStatus
import com.example.ui.theme.MonoFontFamily

@Composable
fun SettingsScreen(
    settings: AppSettings,
    localIp: String?,
    favorites: List<FavoritePeerEntity>,
    hasAllFilesAccess: Boolean,
    rootStatus: RootStatus,
    shizukuStatus: ShizukuStatus,
    onRequestAllFilesAccess: () -> Unit,
    onRequestRoot: () -> Unit,
    onRequestShizuku: () -> Unit,
    onUpdateAlias: (String) -> Unit,
    onUpdatePort: (Int) -> Unit,
    onToggleQuickSave: (Boolean) -> Unit,
    onPickReceiveFolder: () -> Unit,
    onResetReceiveFolder: () -> Unit,
    onPickSyncTargetRoot: () -> Unit,
    onResetSyncTargetRoot: () -> Unit,
    onRemoveFavorite: (String) -> Unit,
    onOpenHistory: () -> Unit,
    modifier: Modifier = Modifier
) {
    var aliasField by remember { mutableStateOf(settings.deviceAlias) }
    var portField by remember { mutableStateOf(settings.serverPort.toString()) }

    LaunchedEffect(settings.deviceAlias) {
        aliasField = settings.deviceAlias
    }
    LaunchedEffect(settings.serverPort) {
        portField = settings.serverPort.toString()
    }

    Box(
        modifier = modifier.fillMaxSize(),
        contentAlignment = Alignment.TopCenter
    ) {
        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .widthIn(max = 620.dp),
            contentPadding = PaddingValues(horizontal = 20.dp, vertical = 16.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp)
        ) {
            item {
                Text(
                    text = stringResource(R.string.settings_title),
                    style = MaterialTheme.typography.headlineSmall
                )
            }

            // Network Settings Card
            item {
                Card(
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(18.dp),
                    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)
                ) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(16.dp),
                        verticalArrangement = Arrangement.spacedBy(12.dp)
                    ) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            Icon(Icons.Default.Router, contentDescription = null, tint = MaterialTheme.colorScheme.primary)
                            Text(
                                text = stringResource(R.string.settings_network),
                                style = MaterialTheme.typography.titleMedium
                            )
                        }

                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            OutlinedTextField(
                                value = aliasField,
                                onValueChange = { aliasField = it },
                                label = { Text(stringResource(R.string.settings_alias)) },
                                singleLine = true,
                                modifier = Modifier
                                    .weight(1f)
                                    .testTag("settings_alias_input")
                            )
                            Button(
                                onClick = { onUpdateAlias(aliasField) },
                                enabled = aliasField.isNotBlank() && aliasField.trim() != settings.deviceAlias,
                                modifier = Modifier.testTag("settings_save_alias_button")
                            ) {
                                Text(stringResource(R.string.action_save))
                            }
                        }

                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            OutlinedTextField(
                                value = portField,
                                onValueChange = { portField = it.filter { ch -> ch.isDigit() } },
                                label = { Text(stringResource(R.string.settings_port)) },
                                singleLine = true,
                                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                                modifier = Modifier
                                    .weight(1f)
                                    .testTag("settings_port_input")
                            )
                            val parsedPort = portField.toIntOrNull()
                            Button(
                                onClick = { parsedPort?.let(onUpdatePort) },
                                enabled = parsedPort != null && parsedPort in 1024..65535 && parsedPort != settings.serverPort,
                                modifier = Modifier.testTag("settings_save_port_button")
                            ) {
                                Text(stringResource(R.string.action_save))
                            }
                        }

                        Text(
                            text = "Local IP: ${localIp ?: "Not connected to Wi-Fi"}  •  Fingerprint: ${settings.fingerprint.take(12)}…",
                            style = MaterialTheme.typography.labelSmall.copy(fontFamily = MonoFontFamily),
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )

                        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f))

                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = stringResource(R.string.receive_quick_save),
                                    style = MaterialTheme.typography.titleSmall
                                )
                                Text(
                                    text = stringResource(R.string.receive_quick_save_desc),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                            Switch(
                                checked = settings.quickSave,
                                onCheckedChange = onToggleQuickSave,
                                modifier = Modifier.testTag("settings_quick_save_switch")
                            )
                        }
                    }
                }
            }

            // Storage Folders Card
            item {
                Card(
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(18.dp),
                    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)
                ) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(16.dp),
                        verticalArrangement = Arrangement.spacedBy(12.dp)
                    ) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            Icon(Icons.Default.FolderOpen, contentDescription = null, tint = MaterialTheme.colorScheme.primary)
                            Text(
                                text = stringResource(R.string.settings_save_paths),
                                style = MaterialTheme.typography.titleMedium
                            )
                        }

                        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            Text(
                                text = stringResource(R.string.receive_save_folder),
                                style = MaterialTheme.typography.titleSmall
                            )
                            Text(
                                text = settings.receiveFolderName ?: stringResource(R.string.receive_save_folder_default),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                OutlinedButton(
                                    onClick = onPickReceiveFolder,
                                    modifier = Modifier.testTag("settings_pick_receive_folder_button")
                                ) {
                                    Text(stringResource(R.string.receive_change_folder))
                                }
                                if (settings.receiveFolderUri != null) {
                                    TextButton(onClick = onResetReceiveFolder) {
                                        Text("Reset Default")
                                    }
                                }
                            }
                        }

                        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f))

                        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            Text(
                                text = stringResource(R.string.sync_target_root_label),
                                style = MaterialTheme.typography.titleSmall
                            )
                            Text(
                                text = settings.syncTargetRootName
                                    ?: "Identical storage path (/storage/emulated/0/<source path>)",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                OutlinedButton(
                                    onClick = onPickSyncTargetRoot,
                                    modifier = Modifier.testTag("settings_pick_sync_root_button")
                                ) {
                                    Text(stringResource(R.string.receive_change_folder))
                                }
                                if (settings.syncTargetRootUri != null) {
                                    TextButton(onClick = onResetSyncTargetRoot) {
                                        Text("Reset Exact Path")
                                    }
                                }
                            }
                        }

                        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f))

                        // All Files Access Row
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(10.dp)
                        ) {
                            Icon(
                                Icons.Default.AdminPanelSettings,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.primary
                            )
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = "All Files Access",
                                    style = MaterialTheme.typography.titleSmall
                                )
                                Text(
                                    text = if (hasAllFilesAccess) "Granted — exact root paths enabled"
                                    else "Required on target device for custom folders like Mp3s/#90s",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                            if (!hasAllFilesAccess) {
                                FilledTonalButton(
                                    onClick = onRequestAllFilesAccess,
                                    modifier = Modifier.testTag("settings_all_files_button")
                                ) {
                                    Text("Allow")
                                }
                            }
                        }

                        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f))

                        // Root Access Row (preferred for Android/data on rooted devices)
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(10.dp)
                        ) {
                            Icon(
                                Icons.Default.Terminal,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.primary
                            )
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = "Root Access (su)",
                                    style = MaterialTheme.typography.titleSmall
                                )
                                Text(
                                    text = when (rootStatus) {
                                        RootStatus.GRANTED -> "Granted (uid=0) — Android/data & exact root paths ready"
                                        RootStatus.CHECKING -> "Checking for root (su) access…"
                                        RootStatus.NOT_ROOTED -> "Not rooted — non-rooted devices can use Shizuku below"
                                        RootStatus.UNKNOWN -> "Check for root access to browse & sync Android/data"
                                    },
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                            if (rootStatus != RootStatus.GRANTED) {
                                OutlinedButton(
                                    onClick = onRequestRoot,
                                    enabled = rootStatus != RootStatus.CHECKING,
                                    modifier = Modifier.testTag("settings_root_button")
                                ) {
                                    Text(if (rootStatus == RootStatus.CHECKING) "Checking…" else "Check Root")
                                }
                            }
                        }

                        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f))

                        // Shizuku Row (fallback for non-rooted devices)
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(10.dp)
                        ) {
                            Icon(
                                Icons.Default.Security,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.secondary
                            )
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = "Shizuku (Android/data Fallback)",
                                    style = MaterialTheme.typography.titleSmall
                                )
                                Text(
                                    text = when {
                                        shizukuStatus == ShizukuStatus.READY -> "Connected — Android/data browsing & sync ready"
                                        rootStatus == RootStatus.GRANTED -> "Optional — Root access is already active"
                                        shizukuStatus == ShizukuStatus.PERMISSION_REQUIRED -> "Shizuku running — tap Authorize"
                                        shizukuStatus == ShizukuStatus.CONNECTING -> "Connecting to Shizuku…"
                                        else -> "For non-rooted devices — start Shizuku app first"
                                    },
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                            if (shizukuStatus != ShizukuStatus.READY) {
                                OutlinedButton(
                                    onClick = onRequestShizuku,
                                    enabled = shizukuStatus != ShizukuStatus.CONNECTING,
                                    modifier = Modifier.testTag("settings_shizuku_button")
                                ) {
                                    Text(if (shizukuStatus == ShizukuStatus.PERMISSION_REQUIRED) "Authorize" else "Connect")
                                }
                            }
                        }
                    }
                }
            }

            // Saved Peers Card
            item {
                Card(
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(18.dp),
                    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)
                ) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(16.dp),
                        verticalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        Text(
                            text = stringResource(R.string.settings_favorites),
                            style = MaterialTheme.typography.titleMedium
                        )
                        if (favorites.isEmpty()) {
                            Text(
                                text = stringResource(R.string.settings_no_favorites),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        } else {
                            favorites.forEach { fav ->
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Column(modifier = Modifier.weight(1f)) {
                                        Text(text = fav.alias, style = MaterialTheme.typography.titleSmall)
                                        Text(
                                            text = "${fav.ip}:${fav.port} (${fav.protocol.uppercase()})",
                                            style = MaterialTheme.typography.labelSmall.copy(fontFamily = MonoFontFamily),
                                            color = MaterialTheme.colorScheme.onSurfaceVariant
                                        )
                                    }
                                    IconButton(onClick = { onRemoveFavorite(fav.fingerprint) }) {
                                        Icon(Icons.Default.DeleteOutline, contentDescription = stringResource(R.string.action_remove))
                                    }
                                }
                            }
                        }
                    }
                }
            }

            // Transfer History Action
            item {
                OutlinedButton(
                    onClick = onOpenHistory,
                    shape = RoundedCornerShape(14.dp),
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("settings_open_history_button")
                ) {
                    Icon(Icons.Default.History, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(modifier = Modifier.width(8.dp))
                    Text(stringResource(R.string.dialog_history_title))
                }
            }

            // Protocol & Background Service Info Card
            item {
                Card(
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(16.dp),
                    colors = CardDefaults.cardColors(
                        containerColor = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.45f)
                    )
                ) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(14.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Row(
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalAlignment = Alignment.Top
                        ) {
                            Icon(
                                Icons.Default.Info,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.primary,
                                modifier = Modifier.size(18.dp)
                            )
                            Text(
                                text = stringResource(R.string.settings_protocol_note),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                        Row(
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalAlignment = Alignment.Top
                        ) {
                            Icon(
                                Icons.Default.NotificationsActive,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.primary,
                                modifier = Modifier.size(18.dp)
                            )
                            Text(
                                text = stringResource(R.string.settings_background_sync_note),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }
                }
            }

            item { Spacer(modifier = Modifier.height(14.dp)) }
        }
    }
}
