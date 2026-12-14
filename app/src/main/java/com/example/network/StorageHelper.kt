package com.example.network

import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.DocumentsContract
import android.provider.MediaStore
import android.provider.OpenableColumns
import android.webkit.MimeTypeMap
import androidx.documentfile.provider.DocumentFile
import com.example.data.model.SelectedFileItem
import com.example.shizuku.RootFileManager
import com.example.shizuku.ShizukuManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream
import java.io.OutputStream
import java.util.UUID

data class FolderScanResult(
    val folderName: String,
    val files: List<SelectedFileItem>,
    val totalBytes: Long
)

data class ExistingFileInfo(
    val exists: Boolean,
    val size: Long = 0L,
    val lastModified: Long = 0L
)

class StorageHelper(
    private val context: Context,
    private val shizukuManager: ShizukuManager? = null,
    private val rootFileManager: RootFileManager? = null
) {

    fun hasPrivilegedAccess(): Boolean {
        return rootFileManager?.isReady() == true || shizukuManager?.isReady() == true
    }

    suspend fun ensurePrivilegedReady(): Boolean {
        if (rootFileManager?.isReady() == true) return true
        return shizukuManager?.ensureConnected() == true
    }

    private fun statPrivileged(absPath: String): ExistingFileInfo? {
        return when {
            rootFileManager?.isReady() == true -> rootFileManager.statFile(absPath)
            shizukuManager?.isReady() == true -> shizukuManager.statFile(absPath)
            else -> null
        }
    }

    private fun openPrivilegedOutputStream(absPath: String, overwrite: Boolean): Pair<OutputStream, String>? {
        return when {
            rootFileManager?.isReady() == true -> {
                val os = rootFileManager.openOutputStream(absPath, overwrite)
                    ?: throw IllegalStateException("Root could not open $absPath for writing")
                os to absPath
            }
            shizukuManager?.isReady() == true -> {
                val os = shizukuManager.openOutputStream(absPath, overwrite)
                    ?: throw IllegalStateException("Shizuku could not open $absPath for writing")
                os to absPath
            }
            else -> null
        }
    }

    fun hasAllFilesAccess(): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            Environment.isExternalStorageManager()
        } else {
            runCatching { Environment.getExternalStorageDirectory().canWrite() }.getOrDefault(false)
        }
    }

    /**
     * Extracts the full relative folder path from storage root for SAF tree URIs
     * (e.g. "primary:Mp3s/#90s" -> "Mp3s/#90s") and privileged Root / Shizuku URIs
     * (e.g. "root:///storage/emulated/0/Android/data/com.app" -> "Android/data/com.app").
     */
    fun getFullRelativeFolderPath(treeUri: Uri): String {
        val rawStr = treeUri.toString()
        if (RootFileManager.isPrivilegedUri(rawStr)) {
            val absPath = RootFileManager.extractAbsolutePath(rawStr)
            return sanitizeRelativePath(ShizukuManager.relativePathFromAbsolute(absPath))
                .ifBlank { absPath.substringAfterLast('/').ifBlank { "Folder" } }
        }

        val treeDocId = runCatching { DocumentsContract.getTreeDocumentId(treeUri) }.getOrNull()
        if (!treeDocId.isNullOrBlank()) {
            val extracted = when {
                treeDocId.startsWith("raw:", ignoreCase = true) -> {
                    val abs = treeDocId.substringAfter(':')
                    ShizukuManager.relativePathFromAbsolute(abs)
                }
                treeDocId.contains(':') -> {
                    treeDocId.substringAfter(':').trim('/')
                }
                else -> treeDocId.trim('/')
            }
            val cleaned = sanitizeRelativePath(extracted)
            if (cleaned.isNotBlank()) return cleaned
        }

        val doc = DocumentFile.fromTreeUri(context, treeUri)
        val docName = doc?.name?.trim()
        if (!docName.isNullOrEmpty()) return sanitizeSegment(docName)
        return "Folder"
    }

    fun getFolderDisplayName(treeUri: Uri): String = getFullRelativeFolderPath(treeUri)

    suspend fun scanFolderTree(treeUri: Uri): FolderScanResult = withContext(Dispatchers.IO) {
        val rawStr = treeUri.toString()
        if (RootFileManager.isPrivilegedUri(rawStr)) {
            val absPath = RootFileManager.extractAbsolutePath(rawStr)
            val rootSvc = rootFileManager
            if (rootSvc != null && rootSvc.isReady()) {
                return@withContext rootSvc.scanFolderRecursive(absPath, ::guessMimeType)
            }
            val shizukuSvc = shizukuManager
            if (shizukuSvc != null && shizukuSvc.ensureConnected()) {
                return@withContext shizukuSvc.scanFolderRecursive(absPath, ::guessMimeType)
            }
            return@withContext FolderScanResult(
                folderName = getFullRelativeFolderPath(treeUri),
                files = emptyList(),
                totalBytes = 0L
            )
        }

        val fullRootRelPath = getFullRelativeFolderPath(treeUri)
        val rootDoc = DocumentFile.fromTreeUri(context, treeUri)
        val results = mutableListOf<SelectedFileItem>()

        if (rootDoc != null) {
            fun traverse(dir: DocumentFile, currentRelativeDir: String) {
                val children = try {
                    dir.listFiles()
                } catch (_: Exception) {
                    emptyArray()
                }
                for (child in children) {
                    val rawName = child.name ?: continue
                    if (rawName.startsWith(".trashed")) continue
                    val childRelPath = if (currentRelativeDir.isEmpty()) rawName else "$currentRelativeDir/$rawName"
                    if (child.isDirectory) {
                        traverse(child, childRelPath)
                    } else if (child.isFile) {
                        val mime = child.type ?: guessMimeType(rawName)
                        results.add(
                            SelectedFileItem(
                                id = UUID.randomUUID().toString(),
                                uriString = child.uri.toString(),
                                displayName = rawName,
                                relativePath = childRelPath,
                                size = child.length().coerceAtLeast(0L),
                                mimeType = mime,
                                lastModified = child.lastModified()
                            )
                        )
                    }
                }
            }
            traverse(rootDoc, fullRootRelPath)
        }

        // If a SAF URI points inside restricted Android/data or Android/obb and SAF returned nothing,
        // automatically fall back to Root or Shizuku privileged scanning.
        if (results.isEmpty() && isRestrictedAndroidDataPath(fullRootRelPath)) {
            val absPath = "${ShizukuManager.storageRootPath().trimEnd('/')}/$fullRootRelPath"
            val rootSvc = rootFileManager
            if (rootSvc != null && rootSvc.isReady()) {
                return@withContext rootSvc.scanFolderRecursive(absPath, ::guessMimeType)
            }
            val shizukuSvc = shizukuManager
            if (shizukuSvc != null && shizukuSvc.ensureConnected()) {
                return@withContext shizukuSvc.scanFolderRecursive(absPath, ::guessMimeType)
            }
        }

        FolderScanResult(
            folderName = fullRootRelPath,
            files = results,
            totalBytes = results.sumOf { it.size }
        )
    }

    suspend fun inspectPickedUri(uri: Uri): SelectedFileItem? = withContext(Dispatchers.IO) {
        var name = "file_${System.currentTimeMillis()}"
        var size = 0L
        val lastModified = System.currentTimeMillis()

        context.contentResolver.query(uri, null, null, null, null)?.use { cursor ->
            if (cursor.moveToFirst()) {
                val nameIndex = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                val sizeIndex = cursor.getColumnIndex(OpenableColumns.SIZE)
                if (nameIndex >= 0 && !cursor.isNull(nameIndex)) {
                    name = cursor.getString(nameIndex)
                }
                if (sizeIndex >= 0 && !cursor.isNull(sizeIndex)) {
                    size = cursor.getLong(sizeIndex).coerceAtLeast(0L)
                }
            }
        }

        if (size == 0L) {
            runCatching {
                context.contentResolver.openAssetFileDescriptor(uri, "r")?.use { afd ->
                    if (afd.length >= 0) size = afd.length
                }
            }
        }

        val mime = context.contentResolver.getType(uri) ?: guessMimeType(name)
        SelectedFileItem(
            id = UUID.randomUUID().toString(),
            uriString = uri.toString(),
            displayName = name,
            relativePath = name,
            size = size,
            mimeType = mime,
            lastModified = lastModified
        )
    }

    fun checkFileExists(
        relativePath: String,
        targetRootTreeUriString: String?,
        isSyncMode: Boolean
    ): ExistingFileInfo {
        val sanitized = sanitizeRelativePath(relativePath)
        val segments = sanitized.split("/").filter { it.isNotBlank() }
        if (segments.isEmpty()) return ExistingFileInfo(false)

        val isRestrictedAndroidPath = isRestrictedAndroidDataPath(sanitized)

        // 1. Android/data or Android/obb target path via Root (preferred) or Shizuku
        if (isRestrictedAndroidPath && hasPrivilegedAccess()) {
            val absTarget = "${ShizukuManager.storageRootPath().trimEnd('/')}/$sanitized"
            statPrivileged(absTarget)?.let { return it }
        }

        // 2. Explicit custom target root (SAF tree, Root, or Shizuku root)
        if (!targetRootTreeUriString.isNullOrBlank()) {
            if (RootFileManager.isPrivilegedUri(targetRootTreeUriString) && hasPrivilegedAccess()) {
                val base = RootFileManager.extractAbsolutePath(targetRootTreeUriString).trimEnd('/')
                statPrivileged("$base/$sanitized")?.let { return it }
            }
            val rootUri = Uri.parse(targetRootTreeUriString)
            val rootDoc = DocumentFile.fromTreeUri(context, rootUri)
            if (rootDoc != null && rootDoc.exists()) {
                var current: DocumentFile? = rootDoc
                for (i in 0 until segments.lastIndex) {
                    current = current?.findFile(segments[i])
                    if (current == null || !current.isDirectory) {
                        return ExistingFileInfo(false)
                    }
                }
                val fileDoc = current?.findFile(segments.last())
                if (fileDoc != null && fileDoc.isFile && fileDoc.exists()) {
                    return ExistingFileInfo(
                        exists = true,
                        size = fileDoc.length(),
                        lastModified = fileDoc.lastModified()
                    )
                }
                return ExistingFileInfo(false)
            }
        }

        // 3. Exact storage root path via All Files Access (e.g. /storage/emulated/0/Mp3s/#90s/song.mp3)
        if (isSyncMode && hasAllFilesAccess()) {
            val targetFile = File(Environment.getExternalStorageDirectory(), sanitized)
            return if (targetFile.exists() && targetFile.isFile) {
                ExistingFileInfo(true, targetFile.length(), targetFile.lastModified())
            } else {
                ExistingFileInfo(false)
            }
        }

        // 4. Exact storage root path via Root or Shizuku when All Files Access isn't granted
        if (isSyncMode && hasPrivilegedAccess()) {
            val absTarget = "${ShizukuManager.storageRootPath().trimEnd('/')}/$sanitized"
            statPrivileged(absTarget)?.let { return it }
        }

        // 5. Fallback for standard Android public folders (MediaStore API 29+ or local dir on API 24-28)
        val resolved = resolvePublicRelativePath(segments, isSyncMode) ?: return ExistingFileInfo(false)
        val (baseRelativeDir, fileName) = resolved
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            return queryMediaStoreFile(baseRelativeDir, fileName)
        } else {
            val appBase = context.getExternalFilesDir(null) ?: context.filesDir
            val targetFile = File(File(appBase, baseRelativeDir), fileName)
            return if (targetFile.exists() && targetFile.isFile) {
                ExistingFileInfo(true, targetFile.length(), targetFile.lastModified())
            } else {
                ExistingFileInfo(false)
            }
        }
    }

    /**
     * Opens an OutputStream for saving an incoming file at the exact [relativePath].
     * Preserves identical source-to-target full paths (e.g., "Mp3s/#90s/song.mp3" -> "/storage/emulated/0/Mp3s/#90s/song.mp3").
     */
    fun openDestinationOutputStream(
        relativePath: String,
        mimeType: String,
        targetRootTreeUriString: String?,
        isSyncMode: Boolean,
        overwrite: Boolean
    ): Pair<OutputStream, String> {
        val sanitized = sanitizeRelativePath(relativePath)
        val segments = sanitized.split("/").filter { it.isNotBlank() }
            .ifEmpty { listOf("received_${System.currentTimeMillis()}") }

        val isRestrictedAndroidPath = isRestrictedAndroidDataPath(sanitized)

        // 1. Restricted Android/data or Android/obb target path via Root (preferred) or Shizuku
        if (isRestrictedAndroidPath) {
            val absTarget = "${ShizukuManager.storageRootPath().trimEnd('/')}/$sanitized"
            openPrivilegedOutputStream(absTarget, overwrite)?.let { return it }
            if (isSyncMode) {
                throw IllegalStateException("Grant Root access or connect Shizuku on the receiving device to write into $sanitized")
            }
        }

        // 2. Custom SAF / Root / Shizuku Sync Target Root when explicitly chosen
        if (!targetRootTreeUriString.isNullOrBlank()) {
            if (RootFileManager.isPrivilegedUri(targetRootTreeUriString) && hasPrivilegedAccess()) {
                val base = RootFileManager.extractAbsolutePath(targetRootTreeUriString).trimEnd('/')
                val absTarget = "$base/$sanitized"
                openPrivilegedOutputStream(absTarget, overwrite)?.let { return it }
            }
            val rootUri = Uri.parse(targetRootTreeUriString)
            val rootDoc = DocumentFile.fromTreeUri(context, rootUri)
            if (rootDoc != null && rootDoc.canWrite()) {
                var currentDir: DocumentFile = rootDoc
                for (i in 0 until segments.lastIndex) {
                    val folderName = segments[i]
                    val existingDir = currentDir.findFile(folderName)
                    currentDir = if (existingDir != null && existingDir.isDirectory) {
                        existingDir
                    } else {
                        currentDir.createDirectory(folderName)
                            ?: throw IllegalStateException("Cannot create folder $folderName")
                    }
                }
                val rawFileName = segments.last()
                val existingFile = currentDir.findFile(rawFileName)
                val targetDoc: DocumentFile = if (existingFile != null && existingFile.isFile) {
                    if (overwrite) {
                        val os = runCatching {
                            context.contentResolver.openOutputStream(existingFile.uri, "wt")
                        }.getOrNull()
                        if (os != null) {
                            return os to sanitized
                        }
                        existingFile.delete()
                        currentDir.createFile(mimeType.ifBlank { "application/octet-stream" }, rawFileName)
                            ?: throw IllegalStateException("Cannot recreate file $rawFileName")
                    } else {
                        val uniqueName = findUniqueSafFileName(currentDir, rawFileName)
                        currentDir.createFile(mimeType.ifBlank { "application/octet-stream" }, uniqueName)
                            ?: throw IllegalStateException("Cannot create file $uniqueName")
                    }
                } else {
                    currentDir.createFile(mimeType.ifBlank { "application/octet-stream" }, rawFileName)
                        ?: throw IllegalStateException("Cannot create file $rawFileName")
                }

                val outStream = context.contentResolver.openOutputStream(targetDoc.uri, "wt")
                    ?: context.contentResolver.openOutputStream(targetDoc.uri)
                    ?: throw IllegalStateException("Cannot open output stream for ${targetDoc.uri}")
                return outStream to sanitized
            }
        }

        // 3. Exact storage root path via All Files Access (writes directly to /storage/emulated/0/Mp3s/#90s/...)
        if (isSyncMode && hasAllFilesAccess()) {
            val storageRoot = Environment.getExternalStorageDirectory()
            var targetFile = File(storageRoot, sanitized)
            val parent = targetFile.parentFile
            if (parent != null && !parent.exists()) {
                if (!parent.mkdirs() && !parent.exists()) {
                    throw IllegalStateException("Could not create folder ${parent.absolutePath}")
                }
            }
            if (targetFile.exists() && !overwrite) {
                targetFile = findUniqueJavaFile(parent ?: storageRoot, targetFile.name)
            }
            return FileOutputStream(targetFile, false) to targetFile.absolutePath
        }

        // 4. Exact storage root path via Root or Shizuku (even if All Files Access is not toggled)
        if (isSyncMode && hasPrivilegedAccess()) {
            val absTarget = "${ShizukuManager.storageRootPath().trimEnd('/')}/$sanitized"
            openPrivilegedOutputStream(absTarget, overwrite)?.let { return it }
        }

        // 5. Public MediaStore (standard root directories ONLY; never silently reroute custom folders into Documents!)
        val resolved = resolvePublicRelativePath(segments, isSyncMode)
        if (resolved == null) {
            // Custom top-level folder (like "Mp3s/#90s") without Root, All Files Access, Shizuku, or SAF Root
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                throw IllegalStateException(
                    "Target device needs Root, 'All Files Access', or Shizuku enabled in SageLocalSend to create exact folder '/${segments.first()}/'."
                )
            } else {
                val appBase = context.getExternalFilesDir(null) ?: context.filesDir
                val folder = File(appBase, segments.dropLast(1).joinToString("/"))
                if (!folder.exists()) folder.mkdirs()
                var targetFile = File(folder, segments.last())
                if (targetFile.exists() && !overwrite) {
                    targetFile = findUniqueJavaFile(folder, segments.last())
                }
                return FileOutputStream(targetFile, false) to targetFile.absolutePath
            }
        }

        val (baseRelativeDir, rawFileName) = resolved
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val existingUri = findMediaStoreUri(baseRelativeDir, rawFileName)
            var finalFileName = rawFileName
            if (existingUri != null) {
                if (overwrite) {
                    val overwrittenStream = runCatching {
                        context.contentResolver.openOutputStream(existingUri, "wt")
                    }.getOrNull()
                    if (overwrittenStream != null) {
                        return overwrittenStream to "$baseRelativeDir$rawFileName"
                    }
                    runCatching { context.contentResolver.delete(existingUri, null, null) }
                } else {
                    finalFileName = findUniqueMediaStoreName(baseRelativeDir, rawFileName)
                }
            }

            val collection = selectMediaStoreCollection(baseRelativeDir)
            val values = ContentValues().apply {
                put(MediaStore.MediaColumns.DISPLAY_NAME, finalFileName)
                put(MediaStore.MediaColumns.MIME_TYPE, mimeType.ifBlank { guessMimeType(finalFileName) })
                put(MediaStore.MediaColumns.RELATIVE_PATH, baseRelativeDir)
            }
            val insertedUri = context.contentResolver.insert(collection, values)
                ?: throw IllegalStateException("MediaStore failed to create $baseRelativeDir$finalFileName")
            val outStream = context.contentResolver.openOutputStream(insertedUri, "wt")
                ?: context.contentResolver.openOutputStream(insertedUri)
                ?: throw IllegalStateException("Cannot open MediaStore stream for $insertedUri")
            return outStream to "$baseRelativeDir$finalFileName"
        } else {
            val appBase = context.getExternalFilesDir(null) ?: context.filesDir
            val folder = File(appBase, baseRelativeDir)
            if (!folder.exists()) folder.mkdirs()
            var targetFile = File(folder, rawFileName)
            if (targetFile.exists() && !overwrite) {
                targetFile = findUniqueJavaFile(folder, rawFileName)
            }
            return FileOutputStream(targetFile, false) to targetFile.absolutePath
        }
    }

    private fun isRestrictedAndroidDataPath(sanitizedRelativePath: String): Boolean {
        val lower = sanitizedRelativePath.lowercase()
        return lower.startsWith("android/data/") ||
            lower == "android/data" ||
            lower.startsWith("android/obb/") ||
            lower == "android/obb"
    }

    private fun resolvePublicRelativePath(segments: List<String>, isSyncMode: Boolean): Pair<String, String>? {
        val fileName = segments.last()
        val folderSegments = segments.dropLast(1)

        if (isSyncMode && folderSegments.isNotEmpty()) {
            val topFolder = folderSegments.first()
            val mappedPublicRoot = mapToPublicDirectory(topFolder) ?: return null
            val subPath = folderSegments.drop(1).joinToString("/")
            val fullRelDir = if (subPath.isEmpty()) "$mappedPublicRoot/" else "$mappedPublicRoot/$subPath/"
            return fullRelDir to fileName
        }

        // Standard Receive mode -> Downloads/LocalSend/<subfolders>/
        val subPath = folderSegments.joinToString("/")
        val relDir = if (subPath.isEmpty()) {
            "${Environment.DIRECTORY_DOWNLOADS}/SageLocalSend/"
        } else {
            "${Environment.DIRECTORY_DOWNLOADS}/SageLocalSend/$subPath/"
        }
        return relDir to fileName
    }

    private fun mapToPublicDirectory(folderName: String): String? {
        return when (folderName.lowercase()) {
            "documents", "document" -> Environment.DIRECTORY_DOCUMENTS
            "downloads", "download" -> Environment.DIRECTORY_DOWNLOADS
            "pictures", "picture" -> Environment.DIRECTORY_PICTURES
            "dcim" -> Environment.DIRECTORY_DCIM
            "music" -> Environment.DIRECTORY_MUSIC
            "movies", "videos" -> Environment.DIRECTORY_MOVIES
            "podcasts" -> Environment.DIRECTORY_PODCASTS
            "audiobooks" -> if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) Environment.DIRECTORY_AUDIOBOOKS else Environment.DIRECTORY_DOCUMENTS
            else -> null
        }
    }

    private fun selectMediaStoreCollection(relativeDir: String): Uri {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            when {
                relativeDir.startsWith(Environment.DIRECTORY_DOWNLOADS, ignoreCase = true) ->
                    MediaStore.Downloads.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
                else ->
                    MediaStore.Files.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
            }
        } else {
            MediaStore.Files.getContentUri("external")
        }
    }

    private fun queryMediaStoreFile(relativeDir: String, fileName: String): ExistingFileInfo {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return ExistingFileInfo(false)
        val collection = MediaStore.Files.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
        val projection = arrayOf(
            MediaStore.MediaColumns._ID,
            MediaStore.MediaColumns.SIZE,
            MediaStore.MediaColumns.DATE_MODIFIED
        )
        val selection = "${MediaStore.MediaColumns.RELATIVE_PATH} = ? AND ${MediaStore.MediaColumns.DISPLAY_NAME} = ?"
        val args = arrayOf(relativeDir, fileName)
        runCatching {
            context.contentResolver.query(collection, projection, selection, args, null)?.use { cursor ->
                if (cursor.moveToFirst()) {
                    val size = cursor.getLong(1)
                    val modifiedSec = cursor.getLong(2)
                    return ExistingFileInfo(
                        exists = true,
                        size = size,
                        lastModified = modifiedSec * 1000L
                    )
                }
            }
        }
        return ExistingFileInfo(false)
    }

    private fun findMediaStoreUri(relativeDir: String, fileName: String): Uri? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return null
        val collection = MediaStore.Files.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
        val projection = arrayOf(MediaStore.MediaColumns._ID)
        val selection = "${MediaStore.MediaColumns.RELATIVE_PATH} = ? AND ${MediaStore.MediaColumns.DISPLAY_NAME} = ?"
        val args = arrayOf(relativeDir, fileName)
        runCatching {
            context.contentResolver.query(collection, projection, selection, args, null)?.use { cursor ->
                if (cursor.moveToFirst()) {
                    val id = cursor.getLong(0)
                    return ContentUris.withAppendedId(collection, id)
                }
            }
        }
        return null
    }

    private fun findUniqueMediaStoreName(relativeDir: String, fileName: String): String {
        val (base, ext) = splitNameAndExtension(fileName)
        var counter = 1
        while (counter < 1000) {
            val candidate = if (ext.isEmpty()) "$base ($counter)" else "$base ($counter).$ext"
            if (!queryMediaStoreFile(relativeDir, candidate).exists) return candidate
            counter++
        }
        return "${base}_${System.currentTimeMillis()}${if (ext.isEmpty()) "" else ".$ext"}"
    }

    private fun findUniqueSafFileName(dir: DocumentFile, fileName: String): String {
        val (base, ext) = splitNameAndExtension(fileName)
        var counter = 1
        while (counter < 1000) {
            val candidate = if (ext.isEmpty()) "$base ($counter)" else "$base ($counter).$ext"
            if (dir.findFile(candidate) == null) return candidate
            counter++
        }
        return "${base}_${System.currentTimeMillis()}${if (ext.isEmpty()) "" else ".$ext"}"
    }

    private fun findUniqueJavaFile(dir: File, fileName: String): File {
        val (base, ext) = splitNameAndExtension(fileName)
        var counter = 1
        while (counter < 1000) {
            val candidate = File(dir, if (ext.isEmpty()) "$base ($counter)" else "$base ($counter).$ext")
            if (!candidate.exists()) return candidate
            counter++
        }
        return File(dir, "${base}_${System.currentTimeMillis()}${if (ext.isEmpty()) "" else ".$ext"}")
    }

    private fun splitNameAndExtension(fileName: String): Pair<String, String> {
        val dot = fileName.lastIndexOf('.')
        return if (dot > 0 && dot < fileName.lastIndex) {
            fileName.substring(0, dot) to fileName.substring(dot + 1)
        } else {
            fileName to ""
        }
    }

    fun sanitizeRelativePath(path: String): String {
        return path
            .replace('\\', '/')
            .split('/')
            .map { sanitizeSegment(it) }
            .filter { it.isNotBlank() && it != "." && it != ".." }
            .joinToString("/")
    }

    private fun sanitizeSegment(segment: String): String {
        return segment
            .trim()
            .replace(Regex("[<>:\"|?*\\x00-\\x1F]"), "_")
    }

    fun guessMimeType(fileName: String): String {
        val ext = fileName.substringAfterLast('.', "").lowercase()
        return if (ext.isNotEmpty()) {
            MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext) ?: "application/octet-stream"
        } else {
            "application/octet-stream"
        }
    }
}
