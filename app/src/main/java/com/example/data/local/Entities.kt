package com.example.data.local

import androidx.room.Entity
import androidx.room.Index
import androidx.room.PrimaryKey

@Entity(
    tableName = "sync_folders",
    indices = [Index(value = ["treeUri"], unique = true)]
)
data class SyncFolderEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0L,
    val treeUri: String,
    val displayName: String,
    val isEnabled: Boolean = true,
    val cachedFileCount: Int = 0,
    val cachedTotalBytes: Long = 0L,
    val lastSyncedAt: Long? = null
)

@Entity(tableName = "favorite_peers")
data class FavoritePeerEntity(
    @PrimaryKey val fingerprint: String,
    val alias: String,
    val ip: String,
    val port: Int,
    val protocol: String,
    val deviceModel: String?,
    val deviceType: String,
    val addedAt: Long = System.currentTimeMillis()
)

@Entity(tableName = "transfer_history")
data class TransferHistoryEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0L,
    val direction: String, // SEND | SYNC | RECEIVE
    val peerAlias: String,
    val peerIp: String,
    val fileCount: Int,
    val totalBytes: Long,
    val status: String, // COMPLETED | CANCELLED | FAILED
    val summary: String,
    val timestamp: Long = System.currentTimeMillis()
)
