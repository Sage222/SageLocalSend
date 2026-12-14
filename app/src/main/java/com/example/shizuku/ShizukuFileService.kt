package com.example.shizuku

import android.os.ParcelFileDescriptor
import androidx.annotation.Keep
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import kotlin.system.exitProcess

@Keep
class ShizukuFileService : IShizukuFileService.Stub() {

    override fun destroy() {
        exitProcess(0)
    }

    override fun listDirectoryJson(absolutePath: String): String {
        val dir = File(absolutePath)
        val array = JSONArray()
        val children = dir.listFiles() ?: return array.toString()
        val sorted = children.sortedWith(
            compareByDescending<File> { it.isDirectory }.thenBy { it.name.lowercase() }
        )
        for (child in sorted) {
            if (child.name.startsWith(".trashed")) continue
            val obj = JSONObject().apply {
                put("name", child.name)
                put("path", child.absolutePath)
                put("isDirectory", child.isDirectory)
                put("size", if (child.isFile) child.length().coerceAtLeast(0L) else 0L)
                put("lastModified", child.lastModified())
            }
            array.put(obj)
        }
        return array.toString()
    }

    override fun scanRecursiveJson(rootAbsolutePath: String, relativePrefix: String): String {
        val root = File(rootAbsolutePath)
        val array = JSONArray()
        if (!root.exists()) return array.toString()

        val cleanPrefix = relativePrefix.trim('/')

        fun walk(current: File, currentRel: String) {
            val children = current.listFiles() ?: return
            for (child in children) {
                val name = child.name
                if (name.startsWith(".trashed")) continue
                val nextRel = if (currentRel.isEmpty()) name else "$currentRel/$name"
                if (child.isDirectory) {
                    walk(child, nextRel)
                } else if (child.isFile) {
                    val obj = JSONObject().apply {
                        put("name", name)
                        put("path", child.absolutePath)
                        put("relativePath", nextRel)
                        put("size", child.length().coerceAtLeast(0L))
                        put("lastModified", child.lastModified())
                    }
                    array.put(obj)
                }
            }
        }

        if (root.isFile) {
            val rel = if (cleanPrefix.isEmpty()) root.name else cleanPrefix
            array.put(
                JSONObject().apply {
                    put("name", root.name)
                    put("path", root.absolutePath)
                    put("relativePath", rel)
                    put("size", root.length().coerceAtLeast(0L))
                    put("lastModified", root.lastModified())
                }
            )
        } else {
            walk(root, cleanPrefix)
        }
        return array.toString()
    }

    override fun statFileJson(absolutePath: String): String {
        val file = File(absolutePath)
        val exists = file.exists() && file.isFile
        return JSONObject().apply {
            put("exists", exists)
            put("size", if (exists) file.length().coerceAtLeast(0L) else 0L)
            put("lastModified", if (exists) file.lastModified() else 0L)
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
