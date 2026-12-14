package com.example.shizuku

import android.os.Build
import android.os.ParcelFileDescriptor
import androidx.annotation.Keep
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedWriter
import java.io.File
import java.io.OutputStreamWriter
import java.nio.file.Files
import kotlin.system.exitProcess

@Keep
class ShizukuFileService : IShizukuFileService.Stub() {

    override fun destroy() {
        exitProcess(0)
    }

    override fun listDirectoryJson(absolutePath: String): String {
        val array = JSONArray()
        for (child in listSortedChildren(File(absolutePath))) {
            array.put(entryToJson(child))
        }
        return array.toString()
    }

    override fun listDirectoryStream(absolutePath: String): ParcelFileDescriptor? {
        val pipe = runCatching { ParcelFileDescriptor.createPipe() }.getOrNull() ?: return null
        val readSide = pipe[0]
        val writeSide = pipe[1]

        Thread({
            try {
                BufferedWriter(
                    OutputStreamWriter(
                        ParcelFileDescriptor.AutoCloseOutputStream(writeSide),
                        Charsets.UTF_8
                    ),
                    32 * 1024
                ).use { writer ->
                    for (child in listSortedChildren(File(absolutePath))) {
                        writer.write(entryToJson(child).toString())
                        writer.newLine()
                    }
                    writer.flush()
                }
            } catch (_: Throwable) {
                runCatching { writeSide.close() }
            }
        }, "ShizukuListPipe").apply {
            isDaemon = true
            start()
        }

        return readSide
    }

    override fun scanRecursiveJson(rootAbsolutePath: String, relativePrefix: String): String {
        val array = JSONArray()
        walkIterative(File(rootAbsolutePath), relativePrefix.trim('/')) { file, relPath ->
            array.put(scannedFileToJson(file, relPath))
        }
        return array.toString()
    }

    override fun scanRecursiveStream(rootAbsolutePath: String, relativePrefix: String): ParcelFileDescriptor? {
        val pipe = runCatching { ParcelFileDescriptor.createPipe() }.getOrNull() ?: return null
        val readSide = pipe[0]
        val writeSide = pipe[1]

        Thread({
            try {
                BufferedWriter(
                    OutputStreamWriter(
                        ParcelFileDescriptor.AutoCloseOutputStream(writeSide),
                        Charsets.UTF_8
                    ),
                    64 * 1024
                ).use { writer ->
                    walkIterative(File(rootAbsolutePath), relativePrefix.trim('/')) { file, relPath ->
                        writer.write(scannedFileToJson(file, relPath).toString())
                        writer.newLine()
                    }
                    writer.flush()
                }
            } catch (_: Throwable) {
                runCatching { writeSide.close() }
            }
        }, "ShizukuScanPipe").apply {
            isDaemon = true
            start()
        }

        return readSide
    }

    override fun statFileJson(absolutePath: String): String {
        val file = File(absolutePath)
        val exists = runCatching { file.exists() && file.isFile }.getOrDefault(false)
        return JSONObject().apply {
            put("exists", exists)
            put("size", if (exists) runCatching { file.length().coerceAtLeast(0L) }.getOrDefault(0L) else 0L)
            put("lastModified", if (exists) runCatching { file.lastModified() }.getOrDefault(0L) else 0L)
        }.toString()
    }

    override fun openFileRead(absolutePath: String): ParcelFileDescriptor? {
        val file = File(absolutePath)
        if (!file.exists() || !file.isFile) return null
        return ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)
    }

    override fun openFileWrite(absolutePath: String, overwrite: Boolean): ParcelFileDescriptor? {
        var target = File(absolutePath)
        val parent = target.parentFile
        if (parent != null && !parent.exists()) {
            parent.mkdirs()
        }
        if (target.exists() && !overwrite) {
            target = findUniqueFile(parent ?: File("/"), target.name)
        } else if (target.exists() && overwrite) {
            // Ensure clean truncation on overwrite
            target.delete()
        }
        if (!target.exists()) {
            target.createNewFile()
        }
        return ParcelFileDescriptor.open(
            target,
            ParcelFileDescriptor.MODE_CREATE or
                ParcelFileDescriptor.MODE_WRITE_ONLY or
                ParcelFileDescriptor.MODE_TRUNCATE
        )
    }

    private fun listSortedChildren(dir: File): List<File> {
        return listChildrenSafe(dir)
            .filter { child ->
                val name = child.name
                name.isNotEmpty() && name != "." && name != ".." && !name.startsWith(".trashed")
            }
            .sortedWith(
                compareByDescending<File> { runCatching { it.isDirectory }.getOrDefault(false) }
                    .thenBy { it.name.lowercase() }
            )
    }

    /**
     * Resilient directory listing that falls back across Java File.listFiles(), File.list(),
     * and java.nio.file.Files.newDirectoryStream() to handle Android FUSE / Android/data quirks.
     */
    private fun listChildrenSafe(dir: File): List<File> {
        val direct = runCatching { dir.listFiles()?.toList() }.getOrNull()
        if (direct != null) return direct

        val names = runCatching { dir.list()?.map { File(dir, it) } }.getOrNull()
        if (names != null) return names

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val nioList = runCatching {
                val out = ArrayList<File>()
                Files.newDirectoryStream(dir.toPath()).use { stream ->
                    for (path in stream) {
                        out.add(path.toFile())
                    }
                }
                out
            }.getOrNull()
            if (nioList != null) return nioList
        }

        return emptyList()
    }

    /**
     * Iterative BFS traversal across all nested subfolders and files with symlink-loop protection
     * and per-entry error isolation so an unreadable cache folder never aborts the entire scan.
     */
    private fun walkIterative(
        root: File,
        cleanPrefix: String,
        onFile: (File, String) -> Unit
    ) {
        if (!runCatching { root.exists() }.getOrDefault(false)) return

        if (runCatching { root.isFile }.getOrDefault(false)) {
            val rel = if (cleanPrefix.isEmpty()) root.name else cleanPrefix
            onFile(root, rel)
            return
        }

        val visitedDirs = HashSet<String>()
        val queue = ArrayDeque<Pair<File, String>>()

        val rootKey = runCatching { root.canonicalPath }.getOrElse { root.absolutePath }
        visitedDirs.add(rootKey)
        queue.addLast(root to cleanPrefix)

        while (queue.isNotEmpty()) {
            val (currentDir, currentRel) = queue.removeFirst()
            val children = listChildrenSafe(currentDir)
            for (child in children) {
                runCatching {
                    val name = child.name
                    if (name.isEmpty() || name == "." || name == ".." || name.startsWith(".trashed")) {
                        return@runCatching
                    }
                    val nextRel = if (currentRel.isEmpty()) name else "$currentRel/$name"
                    when {
                        child.isDirectory -> {
                            val canon = runCatching { child.canonicalPath }.getOrElse { child.absolutePath }
                            if (visitedDirs.add(canon)) {
                                queue.addLast(child to nextRel)
                            }
                        }
                        child.isFile -> {
                            onFile(child, nextRel)
                        }
                    }
                }
            }
        }
    }

    private fun entryToJson(child: File): JSONObject {
        val isDir = runCatching { child.isDirectory }.getOrDefault(false)
        val isFile = !isDir && runCatching { child.isFile }.getOrDefault(false)
        return JSONObject().apply {
            put("name", child.name)
            put("path", child.absolutePath)
            put("isDirectory", isDir)
            put("size", if (isFile) runCatching { child.length().coerceAtLeast(0L) }.getOrDefault(0L) else 0L)
            put("lastModified", runCatching { child.lastModified() }.getOrDefault(0L))
        }
    }

    private fun scannedFileToJson(file: File, relPath: String): JSONObject {
        return JSONObject().apply {
            put("name", file.name)
            put("path", file.absolutePath)
            put("relativePath", relPath)
            put("size", runCatching { file.length().coerceAtLeast(0L) }.getOrDefault(0L))
            put("lastModified", runCatching { file.lastModified() }.getOrDefault(0L))
        }
    }

    private fun findUniqueFile(dir: File, fileName: String): File {
        val dot = fileName.lastIndexOf('.')
        val base = if (dot > 0 && dot < fileName.lastIndex) fileName.substring(0, dot) else fileName
        val ext = if (dot > 0 && dot < fileName.lastIndex) fileName.substring(dot + 1) else ""
        var counter = 1
        while (counter < 1000) {
            val candidate = File(dir, if (ext.isEmpty()) "$base ($counter)" else "$base ($counter).$ext")
            if (!candidate.exists()) return candidate
            counter++
        }
        return File(dir, "${base}_${System.currentTimeMillis()}${if (ext.isEmpty()) "" else ".$ext"}")
    }
}
