package com.example

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.Send
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.Sync
import androidx.compose.material.icons.outlined.Download
import androidx.compose.material.icons.outlined.Send
import androidx.compose.material.icons.outlined.Settings
import androidx.compose.material.icons.outlined.Sync
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.NavigationRail
import androidx.compose.material3.NavigationRailItem
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.navigation.NavGraph.Companion.findStartDestination
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.currentBackStackEntryAsState
import androidx.navigation.compose.rememberNavController
import com.example.data.model.TransferStatus
import com.example.ui.LocalSendViewModel
import com.example.ui.components.AddIpPeerDialog
import com.example.ui.components.HistoryBottomSheet
import com.example.ui.components.IncomingTransferDialog
import com.example.ui.components.SendTextDialog
import com.example.ui.components.ShizukuBrowserDialog
import com.example.ui.components.ShizukuBrowserMode
import com.example.ui.components.SyncOverwriteConfirmationDialog
import com.example.ui.screens.ReceiveScreen
import com.example.ui.screens.SendScreen
import com.example.ui.screens.SettingsScreen
import com.example.ui.screens.SyncScreen
import com.example.ui.theme.LocalSendSyncTheme

const val ROUTE_RECEIVE = "receive"
const val ROUTE_SEND = "send"
const val ROUTE_SYNC = "sync"
const val ROUTE_SETTINGS = "settings"

private data class NavTab(
    val route: String,
    val labelRes: Int,
    val selectedIcon: ImageVector,
    val unselectedIcon: ImageVector,
    val testTag: String
)

private val APP_TABS = listOf(
    NavTab(ROUTE_RECEIVE, R.string.nav_receive, Icons.Filled.Download, Icons.Outlined.Download, "nav_tab_receive"),
    NavTab(ROUTE_SEND, R.string.nav_send, Icons.Filled.Send, Icons.Outlined.Send, "nav_tab_send"),
    NavTab(ROUTE_SYNC, R.string.nav_sync, Icons.Filled.Sync, Icons.Outlined.Sync, "nav_tab_sync"),
    NavTab(ROUTE_SETTINGS, R.string.nav_settings, Icons.Filled.Settings, Icons.Outlined.Settings, "nav_tab_settings")
)

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent {
            LocalSendSyncTheme {
                LocalSendSyncApp()
            }
        }
    }
}

@Composable
fun LocalSendSyncApp(
    viewModel: LocalSendViewModel = viewModel()
) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val navController = rememberNavController()
    val snackbarHostState = remember { SnackbarHostState() }

    val settings by viewModel.settings.collectAsStateWithLifecycle()
    val localIp by viewModel.localIp.collectAsStateWithLifecycle()
    val serverState by viewModel.serverState.collectAsStateWithLifecycle()
    val boundPort by viewModel.boundPort.collectAsStateWithLifecycle()
    val serverError by viewModel.serverError.collectAsStateWithLifecycle()
    val peers by viewModel.discoveredPeers.collectAsStateWithLifecycle()
    val isScanning by viewModel.isScanning.collectAsStateWithLifecycle()
    val activeTransfer by viewModel.activeTransfer.collectAsStateWithLifecycle()
    val incomingRequest by viewModel.incomingRequest.collectAsStateWithLifecycle()
    val syncFolders by viewModel.syncFolders.collectAsStateWithLifecycle()
    val favorites by viewModel.favoritePeers.collectAsStateWithLifecycle()
    val history by viewModel.transferHistory.collectAsStateWithLifecycle()
    val selectedSendFiles by viewModel.selectedSendFiles.collectAsStateWithLifecycle()
    val selectedSyncPeerFp by viewModel.selectedSyncPeerFingerprint.collectAsStateWithLifecycle()
    val isRescanningFolders by viewModel.isRescanningFolders.collectAsStateWithLifecycle()
    val hasAllFilesAccess by viewModel.hasAllFilesAccess.collectAsStateWithLifecycle()
    val rootStatus by viewModel.rootStatus.collectAsStateWithLifecycle()
    val shizukuStatus by viewModel.shizukuStatus.collectAsStateWithLifecycle()
    val privilegedBackend by viewModel.privilegedBackend.collectAsStateWithLifecycle()

    var showAddIpDialog by remember { mutableStateOf(false) }
    var addIpSelectForSync by remember { mutableStateOf(false) }
    var showSendTextDialog by remember { mutableStateOf(false) }
    var showHistorySheet by remember { mutableStateOf(false) }
    var shizukuBrowserMode by remember { mutableStateOf<ShizukuBrowserMode?>(null) }
    var pendingNotificationAction by remember { mutableStateOf<(() -> Unit)?>(null) }

    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                viewModel.refreshStoragePermissions()
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    LaunchedEffect(Unit) {
        viewModel.snackbarMessages.collect { msg ->
            snackbarHostState.showSnackbar(msg)
        }
    }

    fun openAllFilesAccessSettings() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val specificIntent = Intent(
                Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION,
                Uri.parse("package:${context.packageName}")
            )
            runCatching {
                context.startActivity(specificIntent)
            }.onFailure {
                runCatching {
                    context.startActivity(Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION))
                }
            }
        }
    }

    val notificationPermissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission()
    ) { _ ->
        pendingNotificationAction?.invoke()
        pendingNotificationAction = null
    }

    fun runWithNotificationPermission(action: () -> Unit) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val granted = ContextCompat.checkSelfPermission(
                context,
                Manifest.permission.POST_NOTIFICATIONS
            ) == PackageManager.PERMISSION_GRANTED
            if (!granted) {
                pendingNotificationAction = action
                notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
                return
            }
        }
        action()
    }

    val pickFilesLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenMultipleDocuments()
    ) { uris ->
        viewModel.addPickedFiles(uris)
    }

    val pickMediaLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.PickMultipleVisualMedia()
    ) { uris ->
        viewModel.addPickedFiles(uris)
    }

    val pickSendFolderLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocumentTree()
    ) { uri ->
        if (uri != null) viewModel.addPickedFolderForSend(uri)
    }

    val pickSyncFolderLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocumentTree()
    ) { uri ->
        if (uri != null) viewModel.addSyncFolder(uri)
    }

    val pickReceiveFolderLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocumentTree()
    ) { uri ->
        if (uri != null) viewModel.setReceiveFolder(uri)
    }

    val pickSyncTargetRootLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocumentTree()
    ) { uri ->
        if (uri != null) viewModel.setSyncTargetRoot(uri)
    }

    val navBackStackEntry by navController.currentBackStackEntryAsState()
    val currentRoute = navBackStackEntry?.destination?.route ?: ROUTE_RECEIVE

    fun navigateToTab(route: String) {
        navController.navigate(route) {
            popUpTo(navController.graph.findStartDestination().id) {
                saveState = true
            }
            launchSingleTop = true
            restoreState = true
        }
    }

    BoxWithConstraints(modifier = Modifier.fillMaxSize()) {
        val useNavigationRail = maxWidth >= 720.dp

        Scaffold(
            modifier = Modifier.fillMaxSize(),
            containerColor = MaterialTheme.colorScheme.background,
            contentWindowInsets = WindowInsets.safeDrawing,
            snackbarHost = { SnackbarHost(hostState = snackbarHostState) },
            bottomBar = {
                if (!useNavigationRail) {
                    NavigationBar(
                        containerColor = MaterialTheme.colorScheme.surface,
                        tonalElevation = 4.dp
                    ) {
                        APP_TABS.forEach { tab ->
                            val selected = currentRoute == tab.route
                            NavigationBarItem(
                                selected = selected,
                                onClick = { navigateToTab(tab.route) },
                                icon = {
                                    Icon(
                                        imageVector = if (selected) tab.selectedIcon else tab.unselectedIcon,
                                        contentDescription = stringResource(tab.labelRes)
                                    )
                                },
                                label = { Text(stringResource(tab.labelRes)) },
                                modifier = Modifier.testTag(tab.testTag)
                            )
                        }
                    }
                }
            }
        ) { innerPadding ->
            Row(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(innerPadding)
            ) {
                if (useNavigationRail) {
                    NavigationRail(
                        modifier = Modifier.fillMaxHeight(),
                        containerColor = MaterialTheme.colorScheme.surface
                    ) {
                        APP_TABS.forEach { tab ->
                            val selected = currentRoute == tab.route
                            NavigationRailItem(
                                selected = selected,
                                onClick = { navigateToTab(tab.route) },
                                icon = {
                                    Icon(
                                        imageVector = if (selected) tab.selectedIcon else tab.unselectedIcon,
                                        contentDescription = stringResource(tab.labelRes)
                                    )
                                },
                                label = { Text(stringResource(tab.labelRes)) },
                                modifier = Modifier.testTag(tab.testTag)
                            )
                        }
                    }
                }

                Box(modifier = Modifier.weight(1f)) {
                    NavHost(
                        navController = navController,
                        startDestination = ROUTE_RECEIVE
                    ) {
                        composable(ROUTE_RECEIVE) {
                            ReceiveScreen(
                                settings = settings,
                                localIp = localIp,
                                boundPort = boundPort,
                                serverState = serverState,
                                serverError = serverError,
                                activeTransfer = activeTransfer,
                                onUpdateAlias = viewModel::updateDeviceAlias,
                                onToggleQuickSave = viewModel::setQuickSave,
                                onPickReceiveFolder = { pickReceiveFolderLauncher.launch(null) },
                                onRestartServer = viewModel::restartServer,
                                onOpenHistory = { showHistorySheet = true },
                                onCancelTransfer = viewModel::cancelActiveTransfer,
                                onDismissTransfer = viewModel::dismissTransferStatus
                            )
                        }
                        composable(ROUTE_SEND) {
                            SendScreen(
                                selectedFiles = selectedSendFiles,
                                peers = peers,
                                isScanning = isScanning,
                                activeTransfer = activeTransfer,
                                privilegedBackend = privilegedBackend,
                                onPickFiles = { pickFilesLauncher.launch(arrayOf("*/*")) },
                                onPickMedia = {
                                    pickMediaLauncher.launch(
                                        PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageAndVideo)
                                    )
                                },
                                onPickFolder = { pickSendFolderLauncher.launch(null) },
                                onPickShizuku = {
                                    viewModel.refreshStoragePermissions()
                                    shizukuBrowserMode = ShizukuBrowserMode.PICK_FILES_OR_FOLDER_FOR_SEND
                                },
                                onAddTextClick = { showSendTextDialog = true },
                                onRemoveFile = viewModel::removeSelectedSendFile,
                                onClearSelection = viewModel::clearSelectedSendFiles,
                                onScanNetwork = viewModel::refreshNetworkAndScan,
                                onAddIpClick = {
                                    addIpSelectForSync = false
                                    showAddIpDialog = true
                                },
                                onSendToPeer = { peer ->
                                    runWithNotificationPermission {
                                        viewModel.sendToPeer(peer)
                                    }
                                },
                                onToggleFavorite = viewModel::toggleFavoritePeer,
                                onCancelTransfer = viewModel::cancelActiveTransfer,
                                onDismissTransfer = viewModel::dismissTransferStatus
                            )
                        }
                        composable(ROUTE_SYNC) {
                            SyncScreen(
                                settings = settings,
                                syncFolders = syncFolders,
                                peers = peers,
                                selectedPeerFingerprint = selectedSyncPeerFp,
                                isScanning = isScanning,
                                isRescanningFolders = isRescanningFolders,
                                activeTransfer = activeTransfer,
                                hasAllFilesAccess = hasAllFilesAccess,
                                privilegedBackend = privilegedBackend,
                                onAddFolderClick = { pickSyncFolderLauncher.launch(null) },
                                onAddShizukuFolderClick = {
                                    viewModel.refreshStoragePermissions()
                                    shizukuBrowserMode = ShizukuBrowserMode.PICK_FOLDER_FOR_SYNC
                                },
                                onRequestAllFilesAccess = ::openAllFilesAccessSettings,
                                onToggleFolder = viewModel::toggleSyncFolder,
                                onRemoveFolder = viewModel::removeSyncFolder,
                                onRescanFolders = viewModel::rescanSyncFolders,
                                onSelectPeer = viewModel::selectSyncPeer,
                                onToggleFavoritePeer = viewModel::toggleFavoritePeer,
                                onScanNetwork = viewModel::refreshNetworkAndScan,
                                onAddIpClick = {
                                    addIpSelectForSync = true
                                    showAddIpDialog = true
                                },
                                onPickSyncTargetRoot = { pickSyncTargetRootLauncher.launch(null) },
                                onStartSyncClick = {
                                    runWithNotificationPermission {
                                        viewModel.startSyncBackup()
                                    }
                                },
                                onCancelTransfer = viewModel::cancelActiveTransfer,
                                onDismissTransfer = viewModel::dismissTransferStatus
                            )
                        }
                        composable(ROUTE_SETTINGS) {
                            SettingsScreen(
                                settings = settings,
                                localIp = localIp,
                                favorites = favorites,
                                hasAllFilesAccess = hasAllFilesAccess,
                                rootStatus = rootStatus,
                                shizukuStatus = shizukuStatus,
                                onRequestAllFilesAccess = ::openAllFilesAccessSettings,
                                onRequestRoot = viewModel::checkOrRequestRoot,
                                onRequestShizuku = viewModel::requestShizukuPermission,
                                onUpdateAlias = viewModel::updateDeviceAlias,
                                onUpdatePort = viewModel::updateServerPort,
                                onToggleQuickSave = viewModel::setQuickSave,
                                onPickReceiveFolder = { pickReceiveFolderLauncher.launch(null) },
                                onResetReceiveFolder = { viewModel.setReceiveFolder(null) },
                                onPickSyncTargetRoot = { pickSyncTargetRootLauncher.launch(null) },
                                onResetSyncTargetRoot = { viewModel.setSyncTargetRoot(null) },
                                onRemoveFavorite = viewModel::removeFavoritePeer,
                                onOpenHistory = { showHistorySheet = true }
                            )
                        }
                    }
                }
            }
        }
    }

    // Root / Shizuku Browser Dialog for Android/data & privileged storage picking
    shizukuBrowserMode?.let { mode ->
        ShizukuBrowserDialog(
            mode = mode,
            rootStatus = rootStatus,
            shizukuStatus = shizukuStatus,
            activeBackend = privilegedBackend,
            onRequestRoot = viewModel::checkOrRequestRoot,
            onRequestShizuku = viewModel::requestShizukuPermission,
            onLoadDirectory = viewModel::listPrivilegedDirectory,
            onSelectFolder = { absPath ->
                if (mode == ShizukuBrowserMode.PICK_FOLDER_FOR_SYNC) {
                    viewModel.addPrivilegedSyncFolder(absPath)
                } else {
                    viewModel.addPrivilegedFolderForSend(absPath)
                }
            },
            onSelectFiles = { entries ->
                viewModel.addPrivilegedFilesForSend(entries)
            },
            onDismiss = { shizukuBrowserMode = null }
        )
    }

    if (activeTransfer.status == TransferStatus.AWAITING_OVERWRITE_CONFIRMATION &&
        activeTransfer.pendingConflicts.isNotEmpty()
    ) {
        SyncOverwriteConfirmationDialog(
            peerAlias = activeTransfer.peerAlias,
            conflicts = activeTransfer.pendingConflicts,
            onOverwriteAll = { viewModel.confirmSyncOverwrite(overwriteExisting = true) },
            onSkipExisting = { viewModel.confirmSyncOverwrite(overwriteExisting = false) },
            onCancel = viewModel::cancelOverwriteConfirmation
        )
    }

    incomingRequest?.let { req ->
        IncomingTransferDialog(
            request = req,
            onAction = { action ->
                runWithNotificationPermission {
                    viewModel.respondToIncomingTransfer(action)
                }
            }
        )
    }

    if (showAddIpDialog) {
        AddIpPeerDialog(
            defaultPort = settings.serverPort,
            onConnect = { ip, port ->
                viewModel.connectPeerByIp(ip, port, selectForSync = addIpSelectForSync)
            },
            onDismiss = { showAddIpDialog = false }
        )
    }

    if (showSendTextDialog) {
        SendTextDialog(
            onAddText = viewModel::addTextSnippet,
            onDismiss = { showSendTextDialog = false }
        )
    }

    if (showHistorySheet) {
        HistoryBottomSheet(
            history = history,
            onClearHistory = viewModel::clearHistory,
            onDismiss = { showHistorySheet = false }
        )
    }
}
