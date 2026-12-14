package com.example.shizuku

import android.content.ComponentName
import android.content.Context
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.os.Environment
import android.os.IBinder
import android.os.ParcelFileDescriptor
import com.example.BuildConfig
import com.example.data.model.SelectedFileItem
import com.example.network.ExistingFileInfo
import com.example.network.FolderScanResult
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import rikka.shizuku.Shizuku
import java.io.InputStream
import java.io.OutputStream
import java.util.UUID

enum class ShizukuStatus {
    NOT_RUNNING,
    PERMISSION_REQUIRED,
    CONNECTING,
    READY
}

data class ShizukuFileEntry(
    val name: String,
    val absolutePath: String,
    val isDirectory: Boolean,
    val size: Long,
    val lastModified: Long
)

class ShizukuManager(private val context: Context) {

    companion object {
        const val SHIZUKU_URI_PREFIX = "shizuku://"
        private const val REQUEST_CODE_SHIZUKU = 53320

        fun storageRootPath(): String {
            return runCatching {
                Environment.getExternalStorageDirectory().absolutePath
            }.getOrDefault("/storage/emulated/0")
        }

        fun androidDataPath(): String = "${storageRootPath()}/Android/data"
        fun androidObbPath(): String = "${storageRootPath()}/Android/obb"

        fun toShizukuUri(absolutePath: String): String = "$SHIZUKU_URI_PREFIX$absolutePath"

        fun isShizukuUri(uriString: String?): Boolean {
            return uriString != null && uriString.startsWith(SHIZUKU_URI_PREFIX)
        }

        fun extractAbsolutePath(shizukuUri: String): String {
            return shizukuUri.removePrefix(SHIZUKU_URI_PREFIX)
        }

        fun relativePathFromAbsolute(absolutePath: String): String {
            val root = storageRootPath().trimEnd('/')
            val normalized = absolutePath.trimEnd('/')
            return when {
                normalized.equals(root, ignoreCase = true) -> ""
                normalized.startsWith("$root/") -> normalized.removePrefix("$root/")
                normalized.startsWith("/sdcard/") -> normalized.removePrefix("/sdcard/")
                else -> normalized.trimStart('/')
            }
        }
    }

    private val _status = MutableStateFlow(ShizukuStatus.NOT_RUNNING)
    val status: StateFlow<ShizukuStatus> = _status.asStateFlow()

    @Volatile
    private var fileService: IShizukuFileService? = null

    private val userServiceArgs: Shizuku.UserServiceArgs by lazy {
        Shizuku.UserServiceArgs(ComponentName(context.packageName, ShizukuFileService::class.java.name))
            .daemon(false)
            .debuggable(BuildConfig.DEBUG)
            .processNameSuffix("shizuku_fs")
            .version(BuildConfig.VERSION_CODE)
    }

    private val serviceConnection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
            if (service != null && service.pingBinder()) {
                fileService = IShizukuFileService.Stub.asInterface(service)
                _status.value = ShizukuStatus.READY
            } else {
                fileService = null
                refreshStatus()
            }
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            fileService = null
            refreshStatus()
        }
    }

    private val binderReceivedListener = Shizuku.OnBinderReceivedListener {
        refreshStatus()
        if (_status.value == ShizukuStatus.CONNECTING || hasShizukuPermission()) {
            bindServiceIfPermitted()
        }
    }

    private val binderDeadListener = Shizuku.OnBinderDeadListener {
        fileService = null
        _status.value = ShizukuStatus.NOT_RUNNING
    }

    private val permissionResultListener = Shizuku.OnRequestPermissionResultListener { requestCode, grantResult ->
        if (requestCode == REQUEST_CODE_SHIZUKU) {
            if (grantResult == PackageManager.PERMISSION_GRANTED) {
                bindServiceIfPermitted()
            } else {
                _status.value = ShizukuStatus.PERMISSION_REQUIRED
            }
        }
    }

    init {
        runCatching {
            Shizuku.addBinderReceivedListenerSticky(binderReceivedListener)
            Shizuku.addBinderDeadListener(binderDeadListener)
            Shizuku.addRequestPermissionResultListener(permissionResultListener)
        }
        refreshStatus()
    }

    fun isReady(): Boolean = _status.value == ShizukuStatus.READY && fileService?.asBinder()?.pingBinder() == true

    fun refreshStatus() {
        val binderAlive = runCatching { Shizuku.pingBinder() }.getOrDefault(false)
        if (!binderAlive) {
            fileService = null
            _status.value = ShizukuStatus.NOT_RUNNING
            return
        }
        if (isReady()) return

        if (hasShizukuPermission()) {
            bindServiceIfPermitted()
        } else {
            _status.value = ShizukuStatus.PERMISSION_REQUIRED
        }
    }

    fun hasShizukuPermission(): Boolean {
        return runCatching {
            if (!Shizuku.pingBinder()) return false
            if (Shizuku.isPreV11()) return false
            Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED
        }.getOrDefault(false)
    }

    fun requestPermissionOrConnect(): Boolean {
        val binderAlive = runCatching { Shizuku.pingBinder() }.getOrDefault(false)
        if (!binderAlive) {
            _status.value = ShizukuStatus.NOT_RUNNING
            return false
        }
        if (hasShizukuPermission()) {
            bindServiceIfPermitted()
            return true
        }
        return runCatching {
            Shizuku.requestPermission(REQUEST_CODE_SHIZUKU)
            true
        }.getOrDefault(false)
    }

    private fun bindServiceIfPermitted() {
        if (isReady()) return
        if (!hasShizukuPermission()) {
            _status.value = ShizukuStatus.PERMISSION_REQUIRED
            return
        }
        _status.value = ShizukuStatus.CONNECTING
        runCatching {
            Shizuku.bindUserService(userServiceArgs, serviceConnection)
        }.onFailure {
            fileService = null
            _status.value = ShizukuStatus.NOT_RUNNING
        }
    }

    suspend fun listDirectory(absolutePath: String): Result<List<ShizukuFileEntry>> = withContext(Dispatchers.IO) {
        val svc = fileService ?: return@withContext Result.failure(IllegalStateException("Shizuku service is not connected"))
        runCatching {
            val raw = svc.listDirectoryJson(absolutePath)
            val arr = JSONArray(raw)
            val list = ArrayList<ShizukuFileEntry>(arr.length())
            for (i in 0 until arr.length()) {
                val obj = arr.getJSONObject(i)
                list.add(
                    ShizukuFileEntry(
                        name = obj.getString("name"),
                        absolutePath = obj.getString("path"),
                        isDirectory = obj.getBoolean("isDirectory"),
                        size = obj.optLong("size", 0L),
                        lastModified = obj.optLong("lastModified", 0L)
                    )
                )
            }
            list
        }
    }

    suspend fun scanFolderRecursive(
        absolutePath: String,
        mimeGuesser: (String) -> String
    ): FolderScanResult = withContext(Dispatchers.IO) {
        val relPrefix = relativePathFromAbsolute(absolutePath).ifBlank {
            absolutePath.substringAfterLast('/')
        }
        val svc = fileService ?: return@withContext FolderScanResult(relPrefix, emptyList(), 0L)
        val files = mutableListOf<SelectedFileItem>()
        runCatching {
            val raw = svc.scanRecursiveJson(absolutePath, relPrefix)
            val arr = JSONArray(raw)
            for (i in 0 until arr.length()) {
                val obj = arr.getJSONObject(i)
                val name = obj.getString("name")
                val absPath = obj.getString("path")
                val relPath = obj.getString("relativePath")
                val size = obj.optLong("size", 0L)
                val lastMod = obj.optLong("lastModified", 0L)
                files.add(
                    SelectedFileItem(
                        id = UUID.randomUUID().toString(),
                        uriString = toShizukuUri(absPath),
                        displayName = name,
                        relativePath = relPath,
                        size = size,
                        mimeType = mimeGuesser(name),
                        lastModified = lastMod
                    )
                )
            }
        }
        FolderScanResult(
            folderName = relPrefix,
            files = files,
            totalBytes = files.sumOf { it.size }
        )
    }

    fun statFile(absolutePath: String): ExistingFileInfo {
        val svc = fileService ?: return ExistingFileInfo(false)
        return runCatching {
            val obj = JSONObject(svc.statFileJson(absolutePath))
            ExistingFileInfo(
                exists = obj.optBoolean("exists", false),
                size = obj.optLong("size", 0L),
                lastModified = obj.optLong("lastModified", 0L)
            )
        }.getOrDefault(ExistingFileInfo(false))
    }

    fun openInputStream(absolutePath: String): InputStream? {
        val svc = fileService ?: return null
        return runCatching {
            val pfd = svc.openFileRead(absolutePath) ?: return null
            ParcelFileDescriptor.AutoCloseInputStream(pfd)
        }.getOrNull()
    }

    fun openOutputStream(absolutePath: String, overwrite: Boolean): OutputStream? {
        val svc = fileService ?: return null
        return runCatching {
            val pfd = svc.openFileWrite(absolutePath, overwrite) ?: return null
            ParcelFileDescriptor.AutoCloseOutputStream(pfd)
        }.getOrNull()
    }
}
