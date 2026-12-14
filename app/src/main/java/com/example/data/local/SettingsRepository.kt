package com.example.data.local

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import com.example.network.NetworkUtils
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map

private val Context.dataStore: DataStore<Preferences> by preferencesDataStore(name = "localsend_settings")

data class AppSettings(
    val deviceAlias: String = NetworkUtils.defaultDeviceAlias(),
    val fingerprint: String = "",
    val serverPort: Int = NetworkUtils.DEFAULT_PORT,
    val quickSave: Boolean = false,
    val receiveFolderUri: String? = null,
    val receiveFolderName: String? = null,
    val syncTargetRootUri: String? = null,
    val syncTargetRootName: String? = null
)

class SettingsRepository(private val context: Context) {

    private object Keys {
        val DEVICE_ALIAS = stringPreferencesKey("device_alias")
        val FINGERPRINT = stringPreferencesKey("fingerprint")
        val SERVER_PORT = intPreferencesKey("server_port")
        val QUICK_SAVE = booleanPreferencesKey("quick_save")
        val RECEIVE_FOLDER_URI = stringPreferencesKey("receive_folder_uri")
        val RECEIVE_FOLDER_NAME = stringPreferencesKey("receive_folder_name")
        val SYNC_TARGET_ROOT_URI = stringPreferencesKey("sync_target_root_uri")
        val SYNC_TARGET_ROOT_NAME = stringPreferencesKey("sync_target_root_name")
    }

    val settingsFlow: Flow<AppSettings> = context.dataStore.data.map { prefs ->
        AppSettings(
            deviceAlias = prefs[Keys.DEVICE_ALIAS] ?: NetworkUtils.defaultDeviceAlias(),
            fingerprint = prefs[Keys.FINGERPRINT].orEmpty(),
            serverPort = prefs[Keys.SERVER_PORT] ?: NetworkUtils.DEFAULT_PORT,
            quickSave = prefs[Keys.QUICK_SAVE] ?: false,
            receiveFolderUri = prefs[Keys.RECEIVE_FOLDER_URI],
            receiveFolderName = prefs[Keys.RECEIVE_FOLDER_NAME],
            syncTargetRootUri = prefs[Keys.SYNC_TARGET_ROOT_URI],
            syncTargetRootName = prefs[Keys.SYNC_TARGET_ROOT_NAME]
        )
    }

    suspend fun ensureInitialized(): AppSettings {
        val current = settingsFlow.first()
        if (current.fingerprint.isBlank()) {
            val generated = NetworkUtils.generateFingerprint()
            context.dataStore.edit { prefs ->
                prefs[Keys.FINGERPRINT] = generated
                if (prefs[Keys.DEVICE_ALIAS].isNullOrBlank()) {
                    prefs[Keys.DEVICE_ALIAS] = NetworkUtils.defaultDeviceAlias()
                }
            }
            return current.copy(fingerprint = generated)
        }
        return current
    }

    suspend fun setDeviceAlias(alias: String) {
        val cleaned = alias.trim().ifBlank { NetworkUtils.defaultDeviceAlias() }
        context.dataStore.edit { it[Keys.DEVICE_ALIAS] = cleaned }
    }

    suspend fun setServerPort(port: Int) {
        val safePort = port.coerceIn(1024, 65535)
        context.dataStore.edit { it[Keys.SERVER_PORT] = safePort }
    }

    suspend fun setQuickSave(enabled: Boolean) {
        context.dataStore.edit { it[Keys.QUICK_SAVE] = enabled }
    }

    suspend fun setReceiveFolder(uri: String?, displayName: String?) {
        context.dataStore.edit { prefs ->
            if (uri == null) {
                prefs.remove(Keys.RECEIVE_FOLDER_URI)
                prefs.remove(Keys.RECEIVE_FOLDER_NAME)
            } else {
                prefs[Keys.RECEIVE_FOLDER_URI] = uri
                if (displayName != null) prefs[Keys.RECEIVE_FOLDER_NAME] = displayName
            }
        }
    }

    suspend fun setSyncTargetRoot(uri: String?, displayName: String?) {
        context.dataStore.edit { prefs ->
            if (uri == null) {
                prefs.remove(Keys.SYNC_TARGET_ROOT_URI)
                prefs.remove(Keys.SYNC_TARGET_ROOT_NAME)
            } else {
                prefs[Keys.SYNC_TARGET_ROOT_URI] = uri
                if (displayName != null) prefs[Keys.SYNC_TARGET_ROOT_NAME] = displayName
            }
        }
    }
}
