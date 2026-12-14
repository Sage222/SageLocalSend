package com.example.data.model

import kotlinx.coroutines.CompletableDeferred

enum class TransferDirection {
    SEND,
    SYNC,
    RECEIVE
}

enum class TransferStatus {
    IDLE,
    SCANNING,
    CHECKING_CONFLICTS,
    AWAITING_OVERWRITE_CONFIRMATION,
    WAITING_PEER_APPROVAL,
    IN_PROGRESS,
    COMPLETED,
    CANCELLED,
    FAILED
}

data class SelectedFileItem(
    val id: String,
    val uriString: String? = null,
    val displayName: String,
    val relativePath: String,
    val size: Long,
    val mimeType: String,
    val lastModified: Long = 0L,
    val textContent: String? = null
)

data class SyncConflict(
    val fileId: String,
    val relativePath: String,
    val localSize: Long,
    val remoteSize: Long,
    val remoteLastModified: Long
)

enum class IncomingAction {
    ACCEPT_OVERWRITE,
    ACCEPT_SKIP_EXISTING,
    DECLINE
}

data class IncomingDecision(
    val action: IncomingAction,
    val acceptedFileIds: Set<String> = emptySet()
)

data class IncomingTransferRequest(
    val sessionId: String,
    val sender: PeerDevice,
    val files: List<FileMetadataDto>,
    val isSyncMode: Boolean,
    val overwriteAlreadyConfirmedBySender: Boolean,
    val conflictingPaths: List<String>,
    val decision: CompletableDeferred<IncomingDecision>
) {
    val totalSize: Long
        get() = files.sumOf { it.size }
}

data class ActiveTransferState(
    val sessionId: String? = null,
    val direction: TransferDirection = TransferDirection.SEND,
    val peerAlias: String = "",
    val peerIp: String = "",
    val status: TransferStatus = TransferStatus.IDLE,
    val totalFiles: Int = 0,
    val completedFiles: Int = 0,
    val skippedFiles: Int = 0,
    val totalBytes: Long = 0L,
    val transferredBytes: Long = 0L,
    val currentFileName: String = "",
    val speedBytesPerSec: Long = 0L,
    val statusMessage: String? = null,
    val errorMessage: String? = null,
    val pendingConflicts: List<SyncConflict> = emptyList(),
    val targetPeerSupportsSyncCheck: Boolean = true
) {
    val isActive: Boolean
        get() = status == TransferStatus.SCANNING ||
            status == TransferStatus.CHECKING_CONFLICTS ||
            status == TransferStatus.WAITING_PEER_APPROVAL ||
            status == TransferStatus.IN_PROGRESS

    val progressFraction: Float
        get() = when {
            status == TransferStatus.COMPLETED -> 1f
            totalBytes > 0L -> (transferredBytes.toFloat() / totalBytes.toFloat()).coerceIn(0f, 1f)
            totalFiles > 0 -> ((completedFiles + skippedFiles).toFloat() / totalFiles.toFloat()).coerceIn(0f, 1f)
            else -> 0f
        }
}

enum class ServerState {
    STARTING,
    RUNNING,
    STOPPED,
    ERROR
}
