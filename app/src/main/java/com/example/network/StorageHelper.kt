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

class StorageHelper(private val context: Context) {

    fun getFolderDisplayName(treeUri: Uri): String {
        val doc = DocumentFile.fromTreeUri(context, treeUri)
        val docName = doc?.name?.trim()
        if (!docName.isNullOrEmpty()) return docName

        val treeDocId = runCatching { DocumentsContract.getTreeDocumentId(treeUri) }.getOrNull()
        if (!treeDocId.isNullOrBlank()) {
            val cleaned = treeDocId.substringAfter(':').trimEnd('/')
            val lastSeg = cleaned.substringAfterLast('/')
            if (lastSeg.isNotBlank()) return lastSeg
        }
        return "Folder"
    }

    suspend fun scanFolderTree(treeUri: Uri): FolderScanResult = withContext(Dispatchers.IO) {
        val rootDoc = DocumentFile.fromTreeUri(context, treeUri)
            ?: return@withContext FolderScanResult(getFolderDisplayName(treeUri), emptyList(), 0L)
        val rootName = sanitizeSegment(rootDoc.name ?: getFolderDisplayName(treeUri))
        val results = mutableListOf<SelectedFileItem>()

        fun traverse(dir: DocumentFile, currentRelativeDir: String) {
            val children = try {
                dir.listFiles()
            } catch (_: Exception) {
                emptyArray()
            }
            for (child in children) {
                val rawName = child.name ?: continue
                if (rawName.startsWith(".trashed")) continue
                val childRelPath = "$currentRelativeDir/$rawName"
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

        traverse(rootDoc, rootName)
        FolderScanResult(
            folderName = rootName,
            files = results,
            totalBytes = results.sumOf { it.size }
        )
    }

    suspend fun inspectPickedUri(uri: Uri): SelectedFileItem? = withContext(Dispatchers.IO) {
        var name = "file_${System.currentTimeMillis()}"
        var size = 0L
        var lastModified = System.currentTimeMillis()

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

        // 1. If a SAF target root tree URI is configured, inspect inside that tree
        if (!targetRootTreeUriString.isNullOrBlank()) {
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

        // 2. Otherwise inspect the mapped public shared storage folder (MediaStore API 29+ or Files on API 24-28)
        val (baseRelativeDir, fileName) = resolvePublicRelativePath(segments, isSyncMode)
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
     * Opens an OutputStream for saving an incoming file at [relativePath].
     * When [overwrite] is true, replaces any existing file at the exact destination path.
     * When [overwrite] is false and a conflict exists, appends a unique suffix like ` (1)`.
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

        // 1. SAF Tree Root (Preferred when user selected a folder)
        if (!targetRootTreeUriString.isNullOrBlank()) {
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
                        // Truncate/overwrite existing file directly, or recreate if write fails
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

        // 2. Public Shared Storage via MediaStore (API 29+, zero broad permissions!)
        val (baseRelativeDir, rawFileName) = resolvePublicRelativePath(segments, isSyncMode)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val existingUri = findMediaStoreUri(baseRelativeDir, rawFileName)
            var finalFileName = rawFileName
            if (existingUri != null) {
                if (overwrite) {
                    // Delete existing entry owned by app or overwrite directly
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
            // Legacy API 24-28 fallback into app-specific external files directory (no WRITE_EXTERNAL_STORAGE required)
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

    private fun resolvePublicRelativePath(segments: List<String>, isSyncMode: Boolean): Pair<String, String> {
        val fileName = segments.last()
        val folderSegments = segments.dropLast(1)

        if (isSyncMode && folderSegments.isNotEmpty()) {
            val topFolder = folderSegments.first()
            val mappedPublicRoot = mapToPublicDirectory(topFolder)
            if (mappedPublicRoot != null) {
                val subPath = folderSegments.drop(1).joinToString("/")
                val fullRelDir = if (subPath.isEmpty()) "$mappedPublicRoot/" else "$mappedPublicRoot/$subPath/"
                return fullRelDir to fileName
            }
            // Custom folder name when no SAF root chosen -> Documents/<FolderName>/...
            val customRelDir = "${Environment.DIRECTORY_DOCUMENTS}/${folderSegments.joinToString("/")}/"
            return customRelDir to fileName
        }

        // Standard Receive mode -> Downloads/LocalSend/<subfolders>/
        val subPath = folderSegments.joinToString("/")
        val relDir = if (subPath.isEmpty()) {
            "${Environment.DIRECTORY_DOWNLOADS}/LocalSend/"
        } else {
            "${Environment.DIRECTORY_DOWNLOADS}/LocalSend/$subPath/"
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
