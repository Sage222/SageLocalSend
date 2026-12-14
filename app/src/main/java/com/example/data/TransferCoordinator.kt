package com.example.data

import android.content.Context
import android.net.Uri
import android.os.Build
import com.example.data.local.AppDatabase
import com.example.data.local.AppSettings
import com.example.data.local.FavoritePeerEntity
import com.example.data.local.SettingsRepository
import com.example.data.local.SyncFolderEntity
import com.example.data.local.TransferHistoryEntity
import com.example.data.model.ActiveTransferState
import com.example.data.model.DeviceInfoDto
import com.example.data.model.IncomingAction
import com.example.data.model.IncomingDecision
import com.example.data.model.IncomingTransferRequest
import com.example.data.model.PeerDevice
import com.example.data.model.SelectedFileItem
import com.example.data.model.ServerState
import com.example.data.model.SyncConflict
import com.example.data.model.TransferDirection
import com.example.data.model.TransferStatus
import com.example.network.DiscoveryManager
import com.example.network.FolderScanResult
import com.example.network.LocalSendClient
import com.example.network.LocalSendServer
import com.example.network.NetworkUtils
import com.example.network.PrepareUploadResult
import com.example.network.StorageHelper
import com.example.network.SyncConflictCheckResult
import com.example.service.SyncTransferService
import com.example.shizuku.PrivilegedBackend
import com.example.shizuku.RootFileManager
import com.example.shizuku.RootStatus
import com.example.shizuku.ShizukuFileEntry
import com.example.shizuku.ShizukuManager
import com.example.shizuku.ShizukuStatus
import com.squareup.moshi.Moshi
import com.squareup.moshi.kotlin.reflect.KotlinJsonAdapterFactory
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private data class PendingSyncContext(
    val peer: PeerDevice,
    val folderIds: List<Long>,
    val allFiles: List<SelectedFileItem>,
    val conflictingFileIds: Set<String>
)

class TransferCoordinator(private val context: Context) {

    private val appScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    val moshi: Moshi = Moshi.Builder()
        .addLast(KotlinJsonAdapterFactory())
        .build()

    val database: AppDatabase = AppDatabase.getInstance(context)
    val settingsRepository = SettingsRepository(context)
    val rootFileManager = RootFileManager()
    val shizukuManager = ShizukuManager(context)
    val storageHelper = StorageHelper(context, shizukuManager, rootFileManager)
    val client = LocalSendClient(context, moshi, shizukuManager, rootFileManager)
    val rootStatus: StateFlow<RootStatus> = rootFileManager.status
    val shizukuStatus: StateFlow<ShizukuStatus> = shizukuManager.status
    val privilegedBackend: StateFlow<PrivilegedBackend> = combine(rootStatus, shizukuStatus) { root, shizuku ->
        when {
            root == RootStatus.GRANTED -> PrivilegedBackend.ROOT
            shizuku == ShizukuStatus.READY -> PrivilegedBackend.SHIZUKU
            else -> PrivilegedBackend.NONE
        }
    }.stateIn(appScope, SharingStarted.Eagerly, PrivilegedBackend.NONE)

    private val _settings = MutableStateFlow(AppSettings())
    val settings: StateFlow<AppSettings> = _settings.asStateFlow()

    private val _localIp = MutableStateFlow(NetworkUtils.getPrimaryLocalIp())
    val localIp: StateFlow<String?> = _localIp.asStateFlow()

    private val _activeTransfer = MutableStateFlow(ActiveTransferState())
    val activeTransfer: StateFlow<ActiveTransferState> = _activeTransfer.asStateFlow()

    private val _incomingRequest = MutableStateFlow<IncomingTransferRequest?>(null)
    val incomingRequest: StateFlow<IncomingTransferRequest?> = _incomingRequest.asStateFlow()

    val syncFolders: Flow<List<SyncFolderEntity>> = database.syncFolderDao().observeAll()
    val favoritePeers: Flow<List<FavoritePeerEntity>> = database.favoritePeerDao().observeAll()
    val transferHistory: Flow<List<TransferHistoryEntity>> = database.transferHistoryDao().observeRecent()

    private var outgoingJob: Job? = null
    private var currentPeerForCancel: PeerDevice? = null
    private var currentSessionIdForCancel: String? = null
    private var pendingSyncContext: PendingSyncContext? = null

    val discoveryManager: DiscoveryManager = DiscoveryManager(
        context = context,
        moshi = moshi,
        client = client,
        myInfoProvider = { buildMyDeviceInfo() },
        isServerRunningProvider = { server.isHealthy() }
    )

    val server: LocalSendServer = LocalSendServer(
        moshi = moshi,
        storageHelper = storageHelper,
        myInfoProvider = { buildMyDeviceInfo() },
        quickSaveProvider = { _settings.value.quickSave },
        receiveFolderUriProvider = { _settings.value.receiveFolderUri },
        syncTargetRootUriProvider = { _settings.value.syncTargetRootUri },
        onPeerRegistered = { peer ->
            discoveryManager.registerDiscoveredPeer(peer)
        },
        onIncomingRequest = { req ->
            _incomingRequest.value = req
            if (req != null) {
                SyncTransferService.notifyIncomingRequest(
                    context = context,
                    senderAlias = req.sender.alias,
                    fileCount = req.files.size,
                    isSyncMode = req.isSyncMode
                )
            } else {
                SyncTransferService.clearIncomingNotification(context)
            }
        },
        onReceiveProgressChanged = { state ->
            _activeTransfer.value = state
            if (state.isActive) {
                SyncTransferService.start(context)
            }
        },
        onReceiveCompleted = { peerAlias, peerIp, isSync, fileCount, totalBytes, status, summary ->
            appScope.launch {
                database.transferHistoryDao().insert(
                    TransferHistoryEntity(
                        direction = if (isSync) "SYNC_IN" else "RECEIVE",
                        peerAlias = peerAlias,
                        peerIp = peerIp,
                        fileCount = fileCount,
                        totalBytes = totalBytes,
                        status = status.name,
                        summary = summary
                    )
                )
            }
        }
    )

    val discoveredPeers: StateFlow<List<PeerDevice>> = discoveryManager.peers
    val isScanning: StateFlow<Boolean> = discoveryManager.isScanning
    val serverState: StateFlow<ServerState> = server.serverState
    val boundPort: StateFlow<Int> = server.boundPort
    val serverError: StateFlow<String?> = server.lastError

    init {
        appScope.launch {
            launch { rootFileManager.checkRootAccess(forcePrompt = false) }
            val initialized = settingsRepository.ensureInitialized()
            _settings.value = initialized
            _localIp.value = NetworkUtils.getPrimaryLocalIp()
            startNetworking(initialized.serverPort)

            launch {
                settingsRepository.settingsFlow.collectLatest { updated ->
                    val portChanged = updated.serverPort != _settings.value.serverPort && _settings.value.fingerprint.isNotBlank()
                    _settings.value = updated
                    if (portChanged) {
                        startNetworking(updated.serverPort)
                    }
                }
            }

            launch {
                database.favoritePeerDao().observeAll().collectLatest { favs ->
                    val fpSet = favs.map { it.fingerprint }.toSet()
                    discoveryManager.markFavorites(fpSet)
                    // Seed saved favorites ONLY if not already discovered live (never overwrite fresh IP/port!)
                    favs.forEach { fav ->
                        discoveryManager.registerFavoriteSeed(
                            PeerDevice(
                                fingerprint = fav.fingerprint,
                                alias = fav.alias,
                                deviceModel = fav.deviceModel,
                                deviceType = fav.deviceType,
                                ip = fav.ip,
                                port = fav.port,
                                protocol = fav.protocol,
                                isFavorite = true
                            )
                        )
                    }
                }
            }
        }
    }

    fun buildMyDeviceInfo(): DeviceInfoDto {
        val current = _settings.value
        val activePort = if (server.isHealthy()) server.boundPort.value else current.serverPort
        return DeviceInfoDto(
            alias = current.deviceAlias.ifBlank { NetworkUtils.defaultDeviceAlias() },
            version = "2.1",
            deviceModel = Build.MODEL,
            deviceType = "mobile",
            fingerprint = current.fingerprint.ifBlank { NetworkUtils.generateFingerprint() },
            port = activePort,
            protocol = "http",
            download = false
        )
    }

    fun startNetworking(port: Int = _settings.value.serverPort) {
        _localIp.value = NetworkUtils.getPrimaryLocalIp()
        server.start(port) { _ ->
            appScope.launch {
                discoveryManager.sendMulticastAnnouncement(port)
            }
        }
        discoveryManager.start(port)
    }

    fun ensureServerRunningAndAnnounce() {
        _localIp.value = NetworkUtils.getPrimaryLocalIp()
        val configuredPort = _settings.value.serverPort
        if (!server.isHealthy()) {
            server.start(configuredPort) { _ ->
                appScope.launch {
                    discoveryManager.sendMulticastAnnouncement(configuredPort)
                }
            }
        } else {
            appScope.launch {
                discoveryManager.sendMulticastAnnouncement(configuredPort)
            }
        }
    }

    fun refreshNetworkAndScan() {
        _localIp.value = NetworkUtils.getPrimaryLocalIp()
        val configuredPort = _settings.value.serverPort
        if (!server.isHealthy()) {
            server.start(configuredPort) { _ ->
                appScope.launch {
                    discoveryManager.sendMulticastAnnouncement(configuredPort)
                }
            }
        }
        discoveryManager.triggerFullScan(configuredPort)
    }

    suspend fun connectByIp(ip: String, port: Int): Result<PeerDevice> {
        return discoveryManager.connectByIp(ip, port)
    }

    fun respondToIncomingTransfer(action: IncomingAction) {
        val req = _incomingRequest.value ?: return
        val ids = if (action == IncomingAction.DECLINE) emptySet() else req.files.map { it.id }.toSet()
        req.decision.complete(IncomingDecision(action = action, acceptedFileIds = ids))
        _incomingRequest.value = null
        SyncTransferService.clearIncomingNotification(context)
    }

    // --- Room Persistence Operations ---

    suspend fun addSyncFolder(treeUri: Uri): SyncFolderEntity = withContext(Dispatchers.IO) {
        val scan = storageHelper.scanFolderTree(treeUri)
        val entity = SyncFolderEntity(
            treeUri = treeUri.toString(),
            displayName = scan.folderName,
            isEnabled = true,
            cachedFileCount = scan.files.size,
            cachedTotalBytes = scan.totalBytes
        )
        val newId = database.syncFolderDao().insert(entity)
        entity.copy(id = newId)
    }

    fun toActivePrivilegedUri(absolutePath: String): String {
        return if (rootFileManager.isReady()) {
            RootFileManager.toRootUri(absolutePath)
        } else {
            ShizukuManager.toShizukuUri(absolutePath)
        }
    }

    suspend fun listPrivilegedDirectory(absolutePath: String): Result<List<ShizukuFileEntry>> {
        return when {
            rootFileManager.isReady() -> rootFileManager.listDirectory(absolutePath)
            shizukuManager.ensureConnected() -> shizukuManager.listDirectory(absolutePath)
            else -> Result.failure(IllegalStateException("Neither Root nor Shizuku is active"))
        }
    }

    suspend fun scanPrivilegedFolder(absolutePath: String): FolderScanResult {
        return when {
            rootFileManager.isReady() -> rootFileManager.scanFolderRecursive(absolutePath, storageHelper::guessMimeType)
            shizukuManager.ensureConnected() -> shizukuManager.scanFolderRecursive(absolutePath, storageHelper::guessMimeType)
            else -> FolderScanResult(
                folderName = ShizukuManager.relativePathFromAbsolute(absolutePath),
                files = emptyList(),
                totalBytes = 0L
            )
        }
    }

    suspend fun addPrivilegedSyncFolder(absolutePath: String): SyncFolderEntity = withContext(Dispatchers.IO) {
        val uri = Uri.parse(toActivePrivilegedUri(absolutePath))
        addSyncFolder(uri)
    }

    suspend fun addShizukuSyncFolder(absolutePath: String): SyncFolderEntity = addPrivilegedSyncFolder(absolutePath)

    suspend fun toggleSyncFolder(id: Long, enabled: Boolean) {
        database.syncFolderDao().setEnabled(id, enabled)
    }

    suspend fun removeSyncFolder(id: Long) {
        database.syncFolderDao().deleteById(id)
    }

    suspend fun rescanSyncFolders(folders: List<SyncFolderEntity>) = withContext(Dispatchers.IO) {
        for (folder in folders) {
            val scan = storageHelper.scanFolderTree(Uri.parse(folder.treeUri))
            database.syncFolderDao().updateStats(folder.id, scan.files.size, scan.totalBytes)
        }
    }

    suspend fun toggleFavoritePeer(peer: PeerDevice) {
        if (peer.isFavorite) {
            database.favoritePeerDao().deleteByFingerprint(peer.fingerprint)
        } else {
            database.favoritePeerDao().upsert(
                FavoritePeerEntity(
                    fingerprint = peer.fingerprint,
                    alias = peer.alias,
                    ip = peer.ip,
                    port = peer.port,
                    protocol = peer.protocol,
                    deviceModel = peer.deviceModel,
                    deviceType = peer.deviceType
                )
            )
        }
    }

    suspend fun removeFavoritePeer(fingerprint: String) {
        database.favoritePeerDao().deleteByFingerprint(fingerprint)
    }

    suspend fun clearHistory() {
        database.transferHistoryDao().clearAll()
    }

    // --- Standard LocalSend File Send Flow ---

    fun startSendFiles(peer: PeerDevice, files: List<SelectedFileItem>) {
        if (files.isEmpty() || _activeTransfer.value.isActive) return
        outgoingJob?.cancel()
        outgoingJob = appScope.launch {
            val latestPeer = discoveryManager.getLatestPeer(peer.fingerprint) ?: peer
            executeUploadSession(
                peer = latestPeer,
                filesToUpload = files,
                skippedCount = 0,
                direction = TransferDirection.SEND,
                overwriteConfirmed = false,
                syncedFolderIds = emptyList()
            )
        }
    }

    // --- Multi-Folder Sync Backup Flow ---

    fun startFolderSync(peer: PeerDevice) {
        if (_activeTransfer.value.isActive) return
        outgoingJob?.cancel()
        outgoingJob = appScope.launch {
            _activeTransfer.value = ActiveTransferState(
                direction = TransferDirection.SYNC,
                peerAlias = peer.alias,
                peerIp = peer.ip,
                status = TransferStatus.SCANNING,
                statusMessage = "Scanning selected folders…"
            )

            val enabledFolders = database.syncFolderDao().getEnabledFolders()
            if (enabledFolders.isEmpty()) {
                _activeTransfer.value = ActiveTransferState(
                    direction = TransferDirection.SYNC,
                    peerAlias = peer.alias,
                    peerIp = peer.ip,
                    status = TransferStatus.FAILED,
                    errorMessage = "No folders enabled for sync."
                )
                return@launch
            }

            val allFiles = mutableListOf<SelectedFileItem>()
            var disconnectedPrivilegedFolder: String? = null
            for (folder in enabledFolders) {
                val isPriv = RootFileManager.isPrivilegedUri(folder.treeUri)
                if (isPriv && !rootFileManager.isReady() && !shizukuManager.ensureConnected()) {
                    disconnectedPrivilegedFolder = folder.displayName
                    continue
                }
                val scan = storageHelper.scanFolderTree(Uri.parse(folder.treeUri))
                database.syncFolderDao().updateStats(folder.id, scan.files.size, scan.totalBytes)
                allFiles.addAll(scan.files)
            }

            if (allFiles.isEmpty()) {
                val msg = if (disconnectedPrivilegedFolder != null) {
                    "Cannot read '$disconnectedPrivilegedFolder'. Reconnect Shizuku or grant Root access, then try again."
                } else {
                    "Selected folders contain no files to back up."
                }
                _activeTransfer.value = ActiveTransferState(
                    direction = TransferDirection.SYNC,
                    peerAlias = peer.alias,
                    peerIp = peer.ip,
                    status = TransferStatus.FAILED,
                    errorMessage = msg
                )
                return@launch
            }

            _activeTransfer.update {
                it.copy(
                    status = TransferStatus.CHECKING_CONFLICTS,
                    totalFiles = allFiles.size,
                    totalBytes = allFiles.sumOf { f -> f.size },
                    statusMessage = "Checking ${peer.alias} for existing files…"
                )
            }

            val folderIds = enabledFolders.map { it.id }
            val latestPeer = discoveryManager.getLatestPeer(peer.fingerprint) ?: peer
            when (val checkResult = client.checkSyncConflicts(latestPeer, allFiles)) {
                is SyncConflictCheckResult.Supported -> {
                    val resolvedPeer = latestPeer.copy(protocol = checkResult.resolvedProtocol)
                    discoveryManager.registerDiscoveredPeer(resolvedPeer)
                    if (checkResult.conflicts.isNotEmpty()) {
                        val fileMap = allFiles.associateBy { it.id }
                        val conflicts = checkResult.conflicts.map { dto ->
                            val localFile = fileMap[dto.id]
                            SyncConflict(
                                fileId = dto.id,
                                relativePath = dto.relativePath,
                                localSize = localFile?.size ?: 0L,
                                remoteSize = dto.remoteSize,
                                remoteLastModified = dto.remoteLastModified
                            )
                        }
                        pendingSyncContext = PendingSyncContext(
                            peer = resolvedPeer,
                            folderIds = folderIds,
                            allFiles = allFiles,
                            conflictingFileIds = conflicts.map { it.fileId }.toSet()
                        )
                        _activeTransfer.update {
                            it.copy(
                                status = TransferStatus.AWAITING_OVERWRITE_CONFIRMATION,
                                pendingConflicts = conflicts,
                                targetPeerSupportsSyncCheck = true,
                                statusMessage = "${conflicts.size} file(s) already exist on ${resolvedPeer.alias}"
                            )
                        }
                    } else {
                        // Zero conflicts — begin sync immediately!
                        executeUploadSession(
                            peer = resolvedPeer,
                            filesToUpload = allFiles,
                            skippedCount = 0,
                            direction = TransferDirection.SYNC,
                            overwriteConfirmed = true,
                            syncedFolderIds = folderIds
                        )
                    }
                }

                is SyncConflictCheckResult.NotSupported -> {
                    val resolvedPeer = latestPeer.copy(protocol = checkResult.resolvedProtocol)
                    discoveryManager.registerDiscoveredPeer(resolvedPeer)
                    // Target is a standard LocalSend desktop/mobile peer without our pre-check API.
                    executeUploadSession(
                        peer = resolvedPeer,
                        filesToUpload = allFiles,
                        skippedCount = 0,
                        direction = TransferDirection.SYNC,
                        overwriteConfirmed = false,
                        syncedFolderIds = folderIds
                    )
                }

                is SyncConflictCheckResult.Error -> {
                    _activeTransfer.value = ActiveTransferState(
                        direction = TransferDirection.SYNC,
                        peerAlias = latestPeer.alias,
                        peerIp = latestPeer.ip,
                        status = TransferStatus.FAILED,
                        errorMessage = checkResult.message
                    )
                }
            }
        }
    }

    fun confirmSyncOverwrite(overwriteExisting: Boolean) {
        val ctx = pendingSyncContext ?: return
        pendingSyncContext = null

        val filesToUpload = if (overwriteExisting) {
            ctx.allFiles
        } else {
            ctx.allFiles.filterNot { it.id in ctx.conflictingFileIds }
        }
        val skippedCount = ctx.allFiles.size - filesToUpload.size

        if (filesToUpload.isEmpty()) {
            _activeTransfer.value = ActiveTransferState(
                direction = TransferDirection.SYNC,
                peerAlias = ctx.peer.alias,
                peerIp = ctx.peer.ip,
                status = TransferStatus.COMPLETED,
                totalFiles = ctx.allFiles.size,
                completedFiles = 0,
                skippedFiles = skippedCount,
                statusMessage = "All $skippedCount file(s) already exist on ${ctx.peer.alias} — nothing to upload."
            )
            return
        }

        outgoingJob?.cancel()
        outgoingJob = appScope.launch {
            executeUploadSession(
                peer = ctx.peer,
                filesToUpload = filesToUpload,
                skippedCount = skippedCount,
                direction = TransferDirection.SYNC,
                overwriteConfirmed = overwriteExisting,
                syncedFolderIds = ctx.folderIds
            )
        }
    }

    fun cancelOverwriteConfirmation() {
        pendingSyncContext = null
        _activeTransfer.value = ActiveTransferState()
    }

    fun cancelActiveTransfer() {
        val current = _activeTransfer.value
        val sessionId = currentSessionIdForCancel ?: current.sessionId
        val peer = currentPeerForCancel

        outgoingJob?.cancel()
        outgoingJob = null
        pendingSyncContext = null

        if (current.direction == TransferDirection.RECEIVE && sessionId != null) {
            server.cancelActiveReceive(sessionId)
        } else if (peer != null && sessionId != null) {
            appScope.launch {
                client.cancelSession(peer, sessionId)
            }
        }

        currentPeerForCancel = null
        currentSessionIdForCancel = null

        _activeTransfer.update {
            if (it.isActive || it.status == TransferStatus.AWAITING_OVERWRITE_CONFIRMATION) {
                it.copy(status = TransferStatus.CANCELLED, pendingConflicts = emptyList())
            } else {
                ActiveTransferState()
            }
        }
    }

    fun dismissTransferStatus() {
        if (!_activeTransfer.value.isActive) {
            _activeTransfer.value = ActiveTransferState()
        }
    }

    private suspend fun executeUploadSession(
        peer: PeerDevice,
        filesToUpload: List<SelectedFileItem>,
        skippedCount: Int,
        direction: TransferDirection,
        overwriteConfirmed: Boolean,
        syncedFolderIds: List<Long>
    ) {
        val totalBytes = filesToUpload.sumOf { it.size }
        currentPeerForCancel = peer
        currentSessionIdForCancel = null

        _activeTransfer.value = ActiveTransferState(
            direction = direction,
            peerAlias = peer.alias,
            peerIp = peer.ip,
            status = TransferStatus.WAITING_PEER_APPROVAL,
            totalFiles = filesToUpload.size,
            completedFiles = 0,
            skippedFiles = skippedCount,
            totalBytes = totalBytes,
            transferredBytes = 0L,
            currentFileName = filesToUpload.first().relativePath,
            statusMessage = "Waiting for ${peer.alias} to accept…"
        )
        // Start Foreground Service immediately so Android keeps Wi-Fi + CPU alive even if screen locks!
        SyncTransferService.start(context)

        val prepResult = client.prepareUpload(
            peer = peer,
            myInfo = buildMyDeviceInfo(),
            files = filesToUpload,
            isSyncMode = direction == TransferDirection.SYNC,
            overwriteConfirmed = overwriteConfirmed
        )

        when (prepResult) {
            is PrepareUploadResult.RejectedByPeer -> {
                finishOutgoingFailure(direction, peer, "Transfer declined by ${peer.alias}", filesToUpload.size, 0L)
                return
            }
            is PrepareUploadResult.NoFilesAccepted -> {
                _activeTransfer.update {
                    it.copy(
                        status = TransferStatus.COMPLETED,
                        statusMessage = "No new files needed on ${peer.alias}"
                    )
                }
                return
            }
            is PrepareUploadResult.Error -> {
                finishOutgoingFailure(direction, peer, prepResult.message, filesToUpload.size, 0L)
                return
            }
            is PrepareUploadResult.Accepted -> {
                val activePeer = peer.copy(protocol = prepResult.resolvedProtocol)
                currentPeerForCancel = activePeer
                val sessionId = prepResult.response.sessionId
                val fileTokens = prepResult.response.files
                currentSessionIdForCancel = sessionId

                val acceptedItems = filesToUpload.filter { fileTokens.containsKey(it.id) }
                val acceptedTotalBytes = acceptedItems.sumOf { it.size }
                val startTimeMs = System.currentTimeMillis()
                var totalSentBytes = 0L
                var completedCount = 0
                var lastProgressEmit = 0L

                _activeTransfer.update {
                    it.copy(
                        sessionId = sessionId,
                        status = TransferStatus.IN_PROGRESS,
                        totalFiles = acceptedItems.size,
                        totalBytes = acceptedTotalBytes,
                        statusMessage = null
                    )
                }

                try {
                    for (item in acceptedItems) {
                        if (!kotlinx.coroutines.currentCoroutineContext().isActive) {
                            throw CancellationException("Cancelled")
                        }
                        val token = fileTokens[item.id] ?: continue
                        _activeTransfer.update { it.copy(currentFileName = item.relativePath) }

                        val uploadResult = client.uploadFile(
                            peer = activePeer,
                            sessionId = sessionId,
                            fileId = item.id,
                            token = token,
                            item = item,
                            onBytesSent = { delta ->
                                totalSentBytes += delta
                                val now = System.currentTimeMillis()
                                if (now - lastProgressEmit >= 160L) {
                                    lastProgressEmit = now
                                    val elapsedSec = ((now - startTimeMs).coerceAtLeast(200L)) / 1000.0
                                    val speed = (totalSentBytes / elapsedSec).toLong()
                                    _activeTransfer.update {
                                        it.copy(
                                            transferredBytes = totalSentBytes,
                                            speedBytesPerSec = speed
                                        )
                                    }
                                }
                            }
                        )

                        if (uploadResult.isFailure) {
                            val err = uploadResult.exceptionOrNull()?.message ?: "Failed uploading ${item.displayName}"
                            finishOutgoingFailure(direction, peer, err, completedCount, totalSentBytes)
                            return
                        }

                        completedCount++
                        _activeTransfer.update {
                            it.copy(
                                completedFiles = completedCount,
                                transferredBytes = totalSentBytes
                            )
                        }
                    }

                    if (syncedFolderIds.isNotEmpty()) {
                        database.syncFolderDao().markSynced(syncedFolderIds, System.currentTimeMillis())
                    }

                    val summary = when (direction) {
                        TransferDirection.SYNC -> {
                            val skipNote = if (skippedCount > 0) " ($skippedCount skipped)" else ""
                            "Backed up $completedCount files$skipNote"
                        }
                        else -> "Sent $completedCount files"
                    }

                    database.transferHistoryDao().insert(
                        TransferHistoryEntity(
                            direction = direction.name,
                            peerAlias = peer.alias,
                            peerIp = peer.ip,
                            fileCount = completedCount,
                            totalBytes = totalSentBytes,
                            status = TransferStatus.COMPLETED.name,
                            summary = summary
                        )
                    )

                    _activeTransfer.update {
                        it.copy(
                            status = TransferStatus.COMPLETED,
                            completedFiles = completedCount,
                            transferredBytes = totalSentBytes,
                            statusMessage = summary
                        )
                    }
                } catch (_: CancellationException) {
                    client.cancelSession(peer, sessionId)
                    database.transferHistoryDao().insert(
                        TransferHistoryEntity(
                            direction = direction.name,
                            peerAlias = peer.alias,
                            peerIp = peer.ip,
                            fileCount = completedCount,
                            totalBytes = totalSentBytes,
                            status = TransferStatus.CANCELLED.name,
                            summary = "Cancelled after $completedCount/${acceptedItems.size} files"
                        )
                    )
                    _activeTransfer.update { it.copy(status = TransferStatus.CANCELLED) }
                } finally {
                    currentPeerForCancel = null
                    currentSessionIdForCancel = null
                }
            }
        }
    }

    private suspend fun finishOutgoingFailure(
        direction: TransferDirection,
        peer: PeerDevice,
        error: String,
        completedCount: Int,
        bytesSent: Long
    ) {
        currentPeerForCancel = null
        currentSessionIdForCancel = null
        database.transferHistoryDao().insert(
            TransferHistoryEntity(
                direction = direction.name,
                peerAlias = peer.alias,
                peerIp = peer.ip,
                fileCount = completedCount,
                totalBytes = bytesSent,
                status = TransferStatus.FAILED.name,
                summary = error
            )
        )
        _activeTransfer.update {
            it.copy(
                status = TransferStatus.FAILED,
                errorMessage = error
            )
        }
    }
}
