package com.example.shizuku

import com.example.data.model.SelectedFileItem
import com.example.network.ExistingFileInfo
import com.example.network.FolderScanResult
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import java.io.BufferedReader
import java.io.File
import java.io.FilterInputStream
import java.io.FilterOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.InputStreamReader
import java.io.OutputStream
import java.util.UUID
import java.util.concurrent.TimeUnit

enum class RootStatus {
    UNKNOWN,
    CHECKING,
    GRANTED,
    NOT_ROOTED
}

enum class PrivilegedBackend {
    NONE,
    ROOT,
    SHIZUKU
}

class RootFileManager {

    companion object {
        const val ROOT_URI_PREFIX = "root://"

        private val SU_BINARY_CANDIDATES = listOf(
            "/system/bin/su",
            "/system/xbin/su",
            "/sbin/su",
            "/su/bin/su",
            "/vendor/bin/su",
            "/data/adb/magisk/su",
            "/data/adb/ksu/bin/su",
            "/data/adb/ap/bin/su"
        )

        fun toRootUri(absolutePath: String): String = "$ROOT_URI_PREFIX$absolutePath"

        fun isRootUri(uriString: String?): Boolean {
            return uriString != null && uriString.startsWith(ROOT_URI_PREFIX)
        }

        fun isPrivilegedUri(uriString: String?): Boolean {
            return isRootUri(uriString) || ShizukuManager.isShizukuUri(uriString)
        }

        fun extractAbsolutePath(privilegedUri: String): String {
            return when {
                privilegedUri.startsWith(ROOT_URI_PREFIX) -> privilegedUri.removePrefix(ROOT_URI_PREFIX)
                privilegedUri.startsWith(ShizukuManager.SHIZUKU_URI_PREFIX) -> privilegedUri.removePrefix(ShizukuManager.SHIZUKU_URI_PREFIX)
                else -> privilegedUri
            }
        }

        /**
         * Safely single-quotes an arbitrary file path for POSIX shell execution,
         * preventing injection and preserving spaces, '#', quotes, '$', and parentheses.
         */
        fun shellQuote(value: String): String {
            return "'" + value.replace("'", "'\"'\"'") + "'"
        }
    }

    private val _status = MutableStateFlow(RootStatus.UNKNOWN)
    val status: StateFlow<RootStatus> = _status.asStateFlow()

    fun isReady(): Boolean = _status.value == RootStatus.GRANTED

    fun hasSuBinaryOnSystem(): Boolean {
        if (SU_BINARY_CANDIDATES.any { runCatching { File(it).exists() }.getOrDefault(false) }) {
            return true
        }
        val pathEnv = System.getenv("PATH").orEmpty()
        return pathEnv.split(":").any { dir ->
            dir.isNotBlank() && runCatching { File(dir, "su").exists() }.getOrDefault(false)
        }
    }

    /**
     * Checks whether the device has working root (`uid=0`) access.
     * When [forcePrompt] is false, skips invoking `su` if no `su` binary exists on the device
     * so non-rooted phones never lag or fail awkwardly on startup.
     */
    suspend fun checkRootAccess(forcePrompt: Boolean = false): Boolean = withContext(Dispatchers.IO) {
        if (!forcePrompt && !hasSuBinaryOnSystem()) {
            _status.value = RootStatus.NOT_ROOTED
            return@withContext false
        }
        _status.value = RootStatus.CHECKING
        val granted = runCatching {
            val process = ProcessBuilder("su", "-c", "id").redirectErrorStream(true).start()
            val finished = process.waitFor(5, TimeUnit.SECONDS)
            if (!finished) {
                process.destroyForcibly()
                false
            } else {
                val out = process.inputStream.bufferedReader().use { it.readText() }
                process.exitValue() == 0 && out.contains("uid=0")
            }
        }.getOrDefault(false)

        _status.value = if (granted) RootStatus.GRANTED else RootStatus.NOT_ROOTED
        granted
    }

    suspend fun listDirectory(absolutePath: String): Result<List<ShizukuFileEntry>> = withContext(Dispatchers.IO) {
        if (!isReady()) {
            return@withContext Result.failure(IllegalStateException("Root access is not granted"))
        }
        runCatching {
            val quotedDir = shellQuote(absolutePath)
            val script = """
                dir=$quotedDir
                if [ ! -d "${'$'}dir" ]; then exit 2; fi
                for f in "${'$'}dir"/* "${'$'}dir"/.*; do
                  base="${'$'}{f##*/}"
                  [ "${'$'}base" = "." ] || [ "${'$'}base" = ".." ] || [ ! -e "${'$'}f" ] && continue
                  if [ -d "${'$'}f" ]; then
                    printf 'D\t0\t0\t%s\t%s\n' "${'$'}base" "${'$'}f"
                  elif [ -f "${'$'}f" ]; then
                    sz=${'$'}(stat -c '%s' "${'$'}f" 2>/dev/null || wc -c < "${'$'}f" 2>/dev/null || echo 0)
                    mt=${'$'}(stat -c '%Y' "${'$'}f" 2>/dev/null || echo 0)
                    printf 'F\t%s\t%s\t%s\t%s\n' "${'$'}sz" "${'$'}mt" "${'$'}base" "${'$'}f"
                  fi
                done
            """.trimIndent()

            val lines = runSuCommandLines(script)
            val entries = mutableListOf<ShizukuFileEntry>()
            for (line in lines) {
                val parts = line.split('\t', limit = 5)
                if (parts.size < 5) continue
                val type = parts[0]
                val size = parts[1].trim().toLongOrNull() ?: 0L
                val modSec = parts[2].trim().toLongOrNull() ?: 0L
                val name = parts[3]
                val fullPath = parts[4]
                if (name.startsWith(".trashed")) continue
                entries.add(
                    ShizukuFileEntry(
                        name = name,
                        absolutePath = fullPath,
                        isDirectory = type == "D",
                        size = size,
                        lastModified = modSec * 1000L
                    )
                )
            }
            entries.sortedWith(compareByDescending<ShizukuFileEntry> { it.isDirectory }.thenBy { it.name.lowercase() })
        }
    }

    suspend fun scanFolderRecursive(
        absolutePath: String,
        mimeGuesser: (String) -> String
    ): FolderScanResult = withContext(Dispatchers.IO) {
        val relPrefix = ShizukuManager.relativePathFromAbsolute(absolutePath).ifBlank {
            absolutePath.substringAfterLast('/')
        }
        if (!isReady()) {
            return@withContext FolderScanResult(relPrefix, emptyList(), 0L)
        }
        val files = mutableListOf<SelectedFileItem>()
        runCatching {
            val quotedRoot = shellQuote(absolutePath.trimEnd('/'))
            val cleanPrefix = relPrefix.trim('/')
            val quotedPrefix = shellQuote(cleanPrefix)
            val script = """
                walk() {
                  local dir="${'$'}1"
                  local rel="${'$'}2"
                  for f in "${'$'}dir"/* "${'$'}dir"/.*; do
                    local base="${'$'}{f##*/}"
                    [ "${'$'}base" = "." ] || [ "${'$'}base" = ".." ] || [ ! -e "${'$'}f" ] && continue
                    case "${'$'}base" in .trashed*) continue ;; esac
                    local next_rel
                    if [ -z "${'$'}rel" ]; then next_rel="${'$'}base"; else next_rel="${'$'}rel/${'$'}base"; fi
                    if [ -d "${'$'}f" ] && [ ! -L "${'$'}f" ]; then
                      walk "${'$'}f" "${'$'}next_rel"
                    elif [ -f "${'$'}f" ]; then
                      local sz=${'$'}(stat -c '%s' "${'$'}f" 2>/dev/null || wc -c < "${'$'}f" 2>/dev/null || echo 0)
                      local mt=${'$'}(stat -c '%Y' "${'$'}f" 2>/dev/null || echo 0)
                      printf '%s\t%s\t%s\t%s\t%s\n' "${'$'}sz" "${'$'}mt" "${'$'}base" "${'$'}next_rel" "${'$'}f"
                    fi
                  done
                }
                root=$quotedRoot
                if [ -f "${'$'}root" ]; then
                  base="${'$'}{root##*/}"
                  sz=${'$'}(stat -c '%s' "${'$'}root" 2>/dev/null || wc -c < "${'$'}root" 2>/dev/null || echo 0)
                  mt=${'$'}(stat -c '%Y' "${'$'}root" 2>/dev/null || echo 0)
                  printf '%s\t%s\t%s\t%s\t%s\n' "${'$'}sz" "${'$'}mt" "${'$'}base" $quotedPrefix "${'$'}root"
                elif [ -d "${'$'}root" ]; then
                  walk "${'$'}root" $quotedPrefix
                fi
            """.trimIndent()

            val lines = runSuCommandLines(script, timeoutSec = 120)
            for (line in lines) {
                val parts = line.split('\t', limit = 5)
                if (parts.size < 5) continue
                val size = parts[0].trim().toLongOrNull() ?: 0L
                val modSec = parts[1].trim().toLongOrNull() ?: 0L
                val name = parts[2]
                val relPath = parts[3]
                val absPath = parts[4]
                files.add(
                    SelectedFileItem(
                        id = UUID.randomUUID().toString(),
                        uriString = toRootUri(absPath),
                        displayName = name,
                        relativePath = relPath,
                        size = size,
                        mimeType = mimeGuesser(name),
                        lastModified = modSec * 1000L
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
        if (!isReady()) return ExistingFileInfo(false)
        return runCatching {
            val q = shellQuote(absolutePath)
            val script = """
                f=$q
                if [ -f "${'$'}f" ]; then
                  sz=${'$'}(stat -c '%s' "${'$'}f" 2>/dev/null || wc -c < "${'$'}f" 2>/dev/null || echo 0)
                  mt=${'$'}(stat -c '%Y' "${'$'}f" 2>/dev/null || echo 0)
                  printf '1\t%s\t%s\n' "${'$'}sz" "${'$'}mt"
                else
                  printf '0\t0\t0\n'
                fi
            """.trimIndent()
            val firstLine = runSuCommandLines(script, timeoutSec = 8).firstOrNull() ?: return ExistingFileInfo(false)
            val parts = firstLine.split('\t')
            if (parts.size >= 3 && parts[0].trim() == "1") {
                ExistingFileInfo(
                    exists = true,
                    size = parts[1].trim().toLongOrNull() ?: 0L,
                    lastModified = (parts[2].trim().toLongOrNull() ?: 0L) * 1000L
                )
            } else {
                ExistingFileInfo(false)
            }
        }.getOrDefault(ExistingFileInfo(false))
    }

    fun openInputStream(absolutePath: String): InputStream? {
        if (!isReady()) return null
        return runCatching {
            val cmd = "cat -- ${shellQuote(absolutePath)}"
            val process = ProcessBuilder("su", "-c", cmd).start()
            ProcessBackedInputStream(process)
        }.getOrNull()
    }

    fun openOutputStream(absolutePath: String, overwrite: Boolean): OutputStream? {
        if (!isReady()) return null
        return runCatching {
            val targetPath = if (overwrite) {
                absolutePath
            } else {
                resolveUniqueTargetPath(absolutePath)
            }
            val parentDir = targetPath.substringBeforeLast('/', "")
            val quotedParent = shellQuote(parentDir)
            val quotedTarget = shellQuote(targetPath)
            val cmd = if (parentDir.isNotBlank()) {
                "mkdir -p -- $quotedParent && cat > $quotedTarget"
            } else {
                "cat > $quotedTarget"
            }
            val process = ProcessBuilder("su", "-c", cmd).start()
            ProcessBackedOutputStream(process, targetPath)
        }.getOrNull()
    }

    private fun resolveUniqueTargetPath(absolutePath: String): String {
        if (!statFile(absolutePath).exists) return absolutePath
        val parent = absolutePath.substringBeforeLast('/', "")
        val fileName = absolutePath.substringAfterLast('/')
        val dot = fileName.lastIndexOf('.')
        val base = if (dot > 0 && dot < fileName.lastIndex) fileName.substring(0, dot) else fileName
        val ext = if (dot > 0 && dot < fileName.lastIndex) fileName.substring(dot + 1) else ""
        for (counter in 1..999) {
            val candidateName = if (ext.isEmpty()) "$base ($counter)" else "$base ($counter).$ext"
            val candidatePath = if (parent.isBlank()) candidateName else "$parent/$candidateName"
            if (!statFile(candidatePath).exists) return candidatePath
        }
        val tsName = "${base}_${System.currentTimeMillis()}${if (ext.isEmpty()) "" else ".$ext"}"
        return if (parent.isBlank()) tsName else "$parent/$tsName"
    }

    private fun runSuCommandLines(script: String, timeoutSec: Long = 15): List<String> {
        val process = ProcessBuilder("su", "-c", script).start()
        val lines = mutableListOf<String>()
        BufferedReader(InputStreamReader(process.inputStream, Charsets.UTF_8)).use { reader ->
            while (true) {
                val line = reader.readLine() ?: break
                if (line.isNotEmpty()) lines.add(line)
            }
        }
        val completed = process.waitFor(timeoutSec, TimeUnit.SECONDS)
        if (!completed) {
            process.destroyForcibly()
        }
        return lines
    }
}

private class ProcessBackedInputStream(private val process: Process) : FilterInputStream(process.inputStream) {
    override fun close() {
        try {
            super.close()
        } finally {
            runCatching { process.errorStream.close() }
            runCatching { process.outputStream.close() }
            runCatching {
                if (!process.waitFor(2, TimeUnit.SECONDS)) {
                    process.destroyForcibly()
                }
            }
        }
    }
}

private class ProcessBackedOutputStream(
    private val process: Process,
    private val targetPath: String
) : FilterOutputStream(process.outputStream) {
    private var closed = false

    override fun write(b: ByteArray, off: Int, len: Int) {
        out.write(b, off, len)
    }

    override fun close() {
        if (closed) return
        closed = true
        try {
            out.flush()
            out.close()
            val finished = process.waitFor(15, TimeUnit.SECONDS)
            if (!finished) {
                process.destroyForcibly()
                throw IOException("Root write timed out for $targetPath")
            }
            if (process.exitValue() != 0) {
                val errMsg = runCatching {
                    process.errorStream.bufferedReader().use { it.readText().trim() }
                }.getOrDefault("")
                throw IOException(errMsg.ifBlank { "Root write failed (exit ${process.exitValue()}) for $targetPath" })
            }
        } finally {
            runCatching { process.inputStream.close() }
            runCatching { process.errorStream.close() }
        }
    }
}
