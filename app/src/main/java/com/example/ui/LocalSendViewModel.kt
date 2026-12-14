package com.example.ui

import android.app.Application
import android.content.Intent
import android.net.Uri
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.example.LocalSendApplication
import com.example.data.local.AppSettings
import com.example.data.local.FavoritePeerEntity
import com.example.data.local.SyncFolderEntity
import com.example.data.local.TransferHistoryEntity
import com.example.data.model.ActiveTransferState
import com.example.data.model.IncomingAction
import com.example.data.model.IncomingTransferRequest
import com.example.data.model.PeerDevice
import com.example.data.model.SelectedFileItem
import com.example.data.model.ServerState
import com.example.shizuku.PrivilegedBackend
import com.example.shizuku.RootStatus
import com.example.shizuku.ShizukuFileEntry
import com.example.shizuku.ShizukuManager
import com.example.shizuku.ShizukuStatus
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.util.UUID

class LocalSendViewModel(application: Application) : AndroidViewModel(application) {

    private val coordinator = (application as LocalSendApplication).coordinator
    private val appContext = application.applicationContext

    val settings: StateFlow<AppSettings> = coordinator.settings
    val localIp: StateFlow<String?> = coordinator.localIp
    val serverState: StateFlow<ServerState> = coordinator.serverState
    val boundPort: StateFlow<Int> = coordinator.boundPort
    val serverError: StateFlow<String?> = coordinator.serverError
    val discoveredPeers: StateFlow<List<PeerDevice>> = coordinator.discoveredPeers
    val isScanning: StateFlow<Boolean> = coordinator.isScanning
    val activeTransfer: StateFlow<ActiveTransferState> = coordinator.activeTransfer
    val incomingRequest: StateFlow<IncomingTransferRequest?> = coordinator.incomingRequest
    val rootStatus: StateFlow<RootStatus> = coordinator.rootStatus
    val shizukuStatus: StateFlow<ShizukuStatus> = coordinator.shizukuStatus
    val privilegedBackend: StateFlow<PrivilegedBackend> = coordinator.privilegedBackend

    private val _hasAllFilesAccess = MutableStateFlow(coordinator.storageHelper.hasAllFilesAccess())
    val hasAllFilesAccess: StateFlow<Boolean> = _hasAllFilesAccess.asStateFlow()

    val syncFolders: StateFlow<List<SyncFolderEntity>> = coordinator.syncFolders
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    val favoritePeers: StateFlow<List<FavoritePeerEntity>> = coordinator.favoritePeers
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    val transferHistory: StateFlow<List<TransferHistoryEntity>> = coordinator.transferHistory
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    private val _selectedSendFiles = MutableStateFlow<List<SelectedFileItem>>(emptyList())
    val selectedSendFiles: StateFlow<List<SelectedFileItem>> = _selectedSendFiles.asStateFlow()

    private val _selectedSyncPeerFingerprint = MutableStateFlow<String?>(null)
    val selectedSyncPeerFingerprint: StateFlow<String?> = _selectedSyncPeerFingerprint.asStateFlow()

    private val _isRescanningFolders = MutableStateFlow(false)
    val isRescanningFolders: StateFlow<Boolean> = _isRescanningFolders.asStateFlow()

    private val _snackbarMessages = MutableSharedFlow<String>(extraBufferCapacity = 4)
    val snackbarMessages: SharedFlow<String> = _snackbarMessages.asSharedFlow()

    fun refreshStoragePermissions() {
        _hasAllFilesAccess.value = coordinator.storageHelper.hasAllFilesAccess()
        coordinator.shizukuManager.refreshStatus()
        if (coordinator.rootStatus.value == RootStatus.UNKNOWN) {
            viewModelScope.launch {
                coordinator.rootFileManager.checkRootAccess(forcePrompt = false)
            }
        }
        coordinator.ensureServerRunningAndAnnounce()
    }

    fun checkOrRequestRoot() {
        viewModelScope.launch {
            val granted = coordinator.rootFileManager.checkRootAccess(forcePrompt = true)
            if (granted) {
                _snackbarMessages.tryEmit("Root access granted (uid=0) — Android/data ready")
            } else {
                _snackbarMessages.tryEmit("Root not available on this device — use Shizuku instead")
            }
        }
    }

    fun requestShizukuPermission() {
        val triggered = coordinator.shizukuManager.requestPermissionOrConnect()
        if (!triggered) {
            _snackbarMessages.tryEmit("Shizuku is not running. Start Shizuku first, then try again.")
        }
    }

    suspend fun listPrivilegedDirectory(absolutePath: String): Result<List<ShizukuFileEntry>> {
        return coordinator.listPrivilegedDirectory(absolutePath)
    }

    fun refreshNetworkAndScan() {
        coordinator.refreshNetworkAndScan()
    }

    fun restartServer() {
        coordinator.startNetworking(settings.value.serverPort)
        _snackbarMessages.tryEmit("SageLocalSend server restarted on port ${settings.value.serverPort}")
    }

    fun updateDeviceAlias(alias: String) {
        viewModelScope.launch {
            coordinator.settingsRepository.setDeviceAlias(alias)
            coordinator.refreshNetworkAndScan()
            _snackbarMessages.tryEmit("Device name updated")
        }
    }

    fun updateServerPort(port: Int) {
        viewModelScope.launch {
            coordinator.settingsRepository.setServerPort(port)
            _snackbarMessages.tryEmit("Server port updated to $port")
        }
    }

    fun setQuickSave(enabled: Boolean) {
        viewModelScope.launch {
            coordinator.settingsRepository.setQuickSave(enabled)
        }
    }

    fun setReceiveFolder(treeUri: Uri?) {
        viewModelScope.launch {
            if (treeUri == null) {
                coordinator.settingsRepository.setReceiveFolder(null, null)
                _snackbarMessages.tryEmit("Reset save location to default Downloads / SageLocalSend")
            } else {
                persistTreePermission(treeUri)
                val name = coordinator.storageHelper.getFolderDisplayName(treeUri)
                coordinator.settingsRepository.setReceiveFolder(treeUri.toString(), name)
                _snackbarMessages.tryEmit("Save folder set to $name")
            }
        }
    }

    fun setSyncTargetRoot(treeUri: Uri?) {
        viewModelScope.launch {
            if (treeUri == null) {
                coordinator.settingsRepository.setSyncTargetRoot(null, null)
                _snackbarMessages.tryEmit("Sync target reset to exact identical storage paths")
            } else {
                persistTreePermission(treeUri)
                val name = coordinator.storageHelper.getFolderDisplayName(treeUri)
                coordinator.settingsRepository.setSyncTargetRoot(treeUri.toString(), name)
                _snackbarMessages.tryEmit("Sync destination base folder set to $name")
            }
        }
    }

    // --- Send Tab Operations ---

    fun addPickedFiles(uris: List<Uri>) {
        if (uris.isEmpty()) return
        viewModelScope.launch(Dispatchers.IO) {
            val added = uris.mapNotNull { coordinator.storageHelper.inspectPickedUri(it) }
            if (added.isNotEmpty()) {
                _selectedSendFiles.update { it + added }
            }
        }
    }

    fun addPickedFolderForSend(treeUri: Uri) {
        viewModelScope.launch(Dispatchers.IO) {
            val scan = coordinator.storageHelper.scanFolderTree(treeUri)
            if (scan.files.isEmpty()) {
                _snackbarMessages.tryEmit("Selected folder '${scan.folderName}' is empty")
            } else {
                _selectedSendFiles.update { it + scan.files }
                _snackbarMessages.tryEmit("Added ${scan.files.size} file(s) from ${scan.folderName}")
            }
        }
    }

    fun addPrivilegedFolderForSend(absolutePath: String) {
        viewModelScope.launch(Dispatchers.IO) {
            val scan = coordinator.scanPrivilegedFolder(absolutePath)
            val backendName = if (coordinator.rootFileManager.isReady()) "Root" else "Shizuku"
            if (scan.files.isEmpty()) {
                _snackbarMessages.tryEmit("Selected folder '${scan.folderName}' is empty")
            } else {
                _selectedSendFiles.update { it + scan.files }
                _snackbarMessages.tryEmit("Added ${scan.files.size} file(s) from ${scan.folderName} via $backendName")
            }
        }
    }

    fun addPrivilegedFilesForSend(entries: List<ShizukuFileEntry>) {
        if (entries.isEmpty()) return
        val backendName = if (coordinator.rootFileManager.isReady()) "Root" else "Shizuku"
        val items = entries.filterNot { it.isDirectory }.map { entry ->
            val relPath = ShizukuManager.relativePathFromAbsolute(entry.absolutePath).ifBlank { entry.name }
            SelectedFileItem(
                id = UUID.randomUUID().toString(),
                uriString = coordinator.toActivePrivilegedUri(entry.absolutePath),
                displayName = entry.name,
                relativePath = relPath,
                size = entry.size,
                mimeType = coordinator.storageHelper.guessMimeType(entry.name),
                lastModified = entry.lastModified
            )
        }
        if (items.isNotEmpty()) {
            _selectedSendFiles.update { it + items }
            _snackbarMessages.tryEmit("Added ${items.size} file(s) via $backendName")
        }
    }

    fun addTextSnippet(text: String) {
        val cleaned = text.trim()
        if (cleaned.isEmpty()) return
        val bytes = cleaned.toByteArray(Charsets.UTF_8)
        val item = SelectedFileItem(
            id = UUID.randomUUID().toString(),
            displayName = "message_${System.currentTimeMillis() % 10000}.txt",
            relativePath = "message_${System.currentTimeMillis() % 10000}.txt",
            size = bytes.size.toLong(),
            mimeType = "text/plain",
            lastModified = System.currentTimeMillis(),
            textContent = cleaned
        )
        _selectedSendFiles.update { it + item }
    }

    fun removeSelectedSendFile(id: String) {
        _selectedSendFiles.update { list -> list.filterNot { it.id == id } }
    }

    fun clearSelectedSendFiles() {
        _selectedSendFiles.value = emptyList()
    }

    fun sendToPeer(peer: PeerDevice) {
        val files = _selectedSendFiles.value
        if (files.isEmpty()) {
            _snackbarMessages.tryEmit("Select at least one file, folder, or text first")
            return
        }
        coordinator.startSendFiles(peer, files)
    }

    // --- Sync Tab Operations ---

    fun addSyncFolder(treeUri: Uri) {
        viewModelScope.launch {
            persistTreePermission(treeUri)
            val entity = coordinator.addSyncFolder(treeUri)
            _snackbarMessages.tryEmit("Added '${entity.displayName}' (${entity.cachedFileCount} files)")
        }
    }

    fun addPrivilegedSyncFolder(absolutePath: String) {
        viewModelScope.launch {
            val backendName = if (coordinator.rootFileManager.isReady()) "Root" else "Shizuku"
            val entity = coordinator.addPrivilegedSyncFolder(absolutePath)
            _snackbarMessages.tryEmit("Added '${entity.displayName}' via $backendName (${entity.cachedFileCount} files)")
        }
    }

    fun toggleSyncFolder(id: Long, enabled: Boolean) {
        viewModelScope.launch {
            coordinator.toggleSyncFolder(id, enabled)
        }
    }

    fun removeSyncFolder(id: Long) {
        viewModelScope.launch {
            coordinator.removeSyncFolder(id)
        }
    }

    fun rescanSyncFolders() {
        val current = syncFolders.value
        if (current.isEmpty()) return
        viewModelScope.launch {
            _isRescanningFolders.value = true
            try {
                coordinator.rescanSyncFolders(current)
            } finally {
                _isRescanningFolders.value = false
            }
        }
    }

    fun selectSyncPeer(fingerprint: String) {
        _selectedSyncPeerFingerprint.value = fingerprint
    }

    fun startSyncBackup() {
        val enabledFolders = syncFolders.value.filter { it.isEnabled }
        if (enabledFolders.isEmpty()) {
            _snackbarMessages.tryEmit("Add and select at least one folder to sync")
            return
        }
        val peerFp = _selectedSyncPeerFingerprint.value
        val targetPeer = discoveredPeers.value.firstOrNull { it.fingerprint == peerFp }
        if (targetPeer == null) {
            _snackbarMessages.tryEmit("Select a target peer device on your Wi-Fi network")
            return
        }
        coordinator.startFolderSync(targetPeer)
    }

    fun confirmSyncOverwrite(overwriteExisting: Boolean) {
        coordinator.confirmSyncOverwrite(overwriteExisting)
    }

    fun cancelOverwriteConfirmation() {
        coordinator.cancelOverwriteConfirmation()
    }

    // --- Shared Peer / Transfer Controls ---

    fun connectPeerByIp(ip: String, port: Int, selectForSync: Boolean = false) {
        viewModelScope.launch {
            val result = coordinator.connectByIp(ip, port)
            result.onSuccess { peer ->
                if (selectForSync) {
                    _selectedSyncPeerFingerprint.value = peer.fingerprint
                }
                _snackbarMessages.tryEmit("Connected to ${peer.alias} (${peer.ip})")
            }.onFailure { err ->
                _snackbarMessages.tryEmit(err.message ?: "Failed to connect to $ip:$port")
            }
        }
    }

    fun toggleFavoritePeer(peer: PeerDevice) {
        viewModelScope.launch {
            coordinator.toggleFavoritePeer(peer)
        }
    }

    fun removeFavoritePeer(fingerprint: String) {
        viewModelScope.launch {
            coordinator.removeFavoritePeer(fingerprint)
        }
    }

    fun respondToIncomingTransfer(action: IncomingAction) {
        coordinator.respondToIncomingTransfer(action)
    }

    fun cancelActiveTransfer() {
        coordinator.cancelActiveTransfer()
    }

    fun dismissTransferStatus() {
        coordinator.dismissTransferStatus()
    }

    fun clearHistory() {
        viewModelScope.launch {
            coordinator.clearHistory()
            _snackbarMessages.tryEmit("Transfer history cleared")
        }
    }

    private fun persistTreePermission(uri: Uri) {
        val flags = Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
        runCatching {
            appContext.contentResolver.takePersistableUriPermission(uri, flags)
        }.onFailure {
            runCatching {
                appContext.contentResolver.takePersistableUriPermission(
                    uri,
                    Intent.FLAG_GRANT_READ_URI_PERMISSION
                )
            }
        }
    }
}
