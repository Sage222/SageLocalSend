package com.example.data.local

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Update
import kotlinx.coroutines.flow.Flow

@Dao
interface SyncFolderDao {
    @Query("SELECT * FROM sync_folders ORDER BY displayName ASC")
    fun observeAll(): Flow<List<SyncFolderEntity>>

    @Query("SELECT * FROM sync_folders WHERE isEnabled = 1 ORDER BY displayName ASC")
    suspend fun getEnabledFolders(): List<SyncFolderEntity>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insert(folder: SyncFolderEntity): Long

    @Update
    suspend fun update(folder: SyncFolderEntity)

    @Query("UPDATE sync_folders SET isEnabled = :enabled WHERE id = :id")
    suspend fun setEnabled(id: Long, enabled: Boolean)

    @Query("UPDATE sync_folders SET cachedFileCount = :count, cachedTotalBytes = :bytes WHERE id = :id")
    suspend fun updateStats(id: Long, count: Int, bytes: Long)

    @Query("UPDATE sync_folders SET lastSyncedAt = :timestamp WHERE id IN (:ids)")
    suspend fun markSynced(ids: List<Long>, timestamp: Long)

    @Query("DELETE FROM sync_folders WHERE id = :id")
    suspend fun deleteById(id: Long)
}

@Dao
interface FavoritePeerDao {
    @Query("SELECT * FROM favorite_peers ORDER BY alias ASC")
    fun observeAll(): Flow<List<FavoritePeerEntity>>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(peer: FavoritePeerEntity)

    @Query("DELETE FROM favorite_peers WHERE fingerprint = :fingerprint")
    suspend fun deleteByFingerprint(fingerprint: String)
}

@Dao
interface TransferHistoryDao {
    @Query("SELECT * FROM transfer_history ORDER BY timestamp DESC LIMIT 100")
    fun observeRecent(): Flow<List<TransferHistoryEntity>>

    @Insert
    suspend fun insert(entry: TransferHistoryEntity)

    @Query("DELETE FROM transfer_history")
    suspend fun clearAll()
}
