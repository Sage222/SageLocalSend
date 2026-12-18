package com.example

import com.example.data.model.DeviceInfoDto
import com.example.data.model.IncomingAction
import com.example.data.model.IncomingDecision
import com.example.data.model.PeerDevice
import com.example.data.model.SelectedFileItem
import com.example.network.LocalSendClient
import com.example.network.LocalSendServer
import com.example.network.NetworkUtils
import com.example.network.PrepareUploadResult
import com.example.network.StorageHelper
import com.example.network.SyncConflictCheckResult
import com.example.shizuku.RootFileManager
import com.example.shizuku.ShizukuFileService
import com.example.shizuku.ShizukuManager
import com.squareup.moshi.Moshi
import com.squareup.moshi.kotlin.reflect.KotlinJsonAdapterFactory
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.EOFException
import java.io.File
import java.io.IOException
import java.net.ConnectException
import java.net.ServerSocket
import java.net.SocketException
import java.net.SocketTimeoutException

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class LocalSendProtocolTest {

    @Test
    fun `server and client perform register, sync conflict check, overwrite, and upload end to end`() = runBlocking {
        val context = RuntimeEnvironment.getApplication()
        val moshi = Moshi.Builder().addLast(KotlinJsonAdapterFactory()).build()
        val storageHelper = StorageHelper(context)
        val client = LocalSendClient(context, moshi)

        // Find a free ephemeral port
        val freePort = ServerSocket(0).use { it.localPort }

        val serverInfo = DeviceInfoDto(
            alias = "ReceiverPhone",
            version = "2.1",
            deviceModel = "Pixel",
            deviceType = "mobile",
            fingerprint = "server-fp-001",
            port = freePort,
            protocol = "http"
        )
        val senderInfo = DeviceInfoDto(
            alias = "SenderPhone",
            version = "2.1",
            deviceModel = "Pixel",
            deviceType = "mobile",
            fingerprint = "sender-fp-002",
            port = 53318,
            protocol = "http"
        )

        var lastCompletedCount = 0
        val server = LocalSendServer(
            moshi = moshi,
            storageHelper = storageHelper,
            myInfoProvider = { serverInfo },
            quickSaveProvider = { true },
            receiveFolderUriProvider = { null },
            syncTargetRootUriProvider = { null },
            onPeerRegistered = {},
            onIncomingRequest = { req ->
                req?.decision?.complete(
                    IncomingDecision(
                        action = IncomingAction.ACCEPT_OVERWRITE,
                        acceptedFileIds = req.files.map { it.id }.toSet()
                    )
                )
            },
            onReceiveProgressChanged = {},
            onReceiveCompleted = { _, _, _, count, _, _, _ ->
                lastCompletedCount = count
            }
        )

        server.start(freePort)
        delay(250)

        try {
            // 1. Register peer over HTTP
            val discovered = client.registerPeer("127.0.0.1", freePort, "http", senderInfo)
            assertEquals("ReceiverPhone", discovered?.alias)

            val peer = discovered ?: PeerDevice(
                fingerprint = serverInfo.fingerprint,
                alias = serverInfo.alias,
                deviceModel = serverInfo.deviceModel,
                deviceType = serverInfo.deviceType,
                ip = "127.0.0.1",
                port = freePort,
                protocol = "http"
            )

            // 2. Upload a file inside "Documents/notes.txt" in sync mode
            val payloadText = "Hello synced Documents folder!"
            val syncFile = SelectedFileItem(
                id = "doc-1",
                displayName = "notes.txt",
                relativePath = "Documents/notes.txt",
                size = payloadText.toByteArray().size.toLong(),
                mimeType = "text/plain",
                lastModified = System.currentTimeMillis(),
                textContent = payloadText
            )

            // Initial conflict check should report Supported
            val initialCheck = client.checkSyncConflicts(peer, listOf(syncFile))
            assertTrue(initialCheck is SyncConflictCheckResult.Supported)

            // Prepare upload
            val prep = client.prepareUpload(
                peer = peer,
                myInfo = senderInfo,
                files = listOf(syncFile),
                isSyncMode = true,
                overwriteConfirmed = true
            )
            assertTrue("Expected Accepted, got $prep", prep is PrepareUploadResult.Accepted)
            val accepted = prep as PrepareUploadResult.Accepted
            val token = accepted.response.files["doc-1"]!!

            var bytesSent = 0L
            val uploadRes = client.uploadFile(
                peer = peer,
                sessionId = accepted.response.sessionId,
                fileId = "doc-1",
                token = token,
                item = syncFile,
                onBytesSent = { bytesSent += it }
            )
            assertTrue("Upload failed: ${uploadRes.exceptionOrNull()}", uploadRes.isSuccess)
            assertEquals(payloadText.toByteArray().size.toLong(), bytesSent)
            assertEquals(1, lastCompletedCount)

            // Verify file was written to exact Documents/notes.txt path
            val baseDir = if (storageHelper.hasAllFilesAccess()) {
                android.os.Environment.getExternalStorageDirectory()
            } else {
                context.getExternalFilesDir(null)
            }
            val writtenFile = File(baseDir, "Documents/notes.txt")
            assertTrue("Expected file at ${writtenFile.absolutePath}", writtenFile.exists())
            assertEquals(payloadText, writtenFile.readText())

            // 3. Re-syncing the same file path must now detect a conflict on target device
            val updatedPayload = "Updated Documents content after overwrite confirmation!"
            val updatedFile = syncFile.copy(
                id = "doc-2",
                size = updatedPayload.toByteArray().size.toLong(),
                textContent = updatedPayload
            )
            val secondCheck = client.checkSyncConflicts(peer, listOf(updatedFile))
            assertTrue("Expected Supported check result", secondCheck is SyncConflictCheckResult.Supported)
            val conflicts = (secondCheck as SyncConflictCheckResult.Supported).conflicts
            assertEquals(1, conflicts.size)
            assertEquals("Documents/notes.txt", conflicts.first().relativePath)
            assertEquals(payloadText.toByteArray().size.toLong(), conflicts.first().remoteSize)

            // 4. Confirm overwrite and upload updated file -> target file is overwritten cleanly
            val prepOverwrite = client.prepareUpload(
                peer = peer,
                myInfo = senderInfo,
                files = listOf(updatedFile),
                isSyncMode = true,
                overwriteConfirmed = true
            )
            assertTrue(prepOverwrite is PrepareUploadResult.Accepted)
            val acceptedOverwrite = prepOverwrite as PrepareUploadResult.Accepted
            val overwriteUpload = client.uploadFile(
                peer = peer,
                sessionId = acceptedOverwrite.response.sessionId,
                fileId = "doc-2",
                token = acceptedOverwrite.response.files["doc-2"]!!,
                item = updatedFile,
                onBytesSent = {}
            )
            assertTrue(overwriteUpload.isSuccess)
            assertEquals(updatedPayload, writtenFile.readText())
        } finally {
            server.stop()
        }
    }

    @Test
    fun `formatBytes produces readable values`() {
        assertEquals("0 B", NetworkUtils.formatBytes(0))
        assertEquals("1.0 KB", NetworkUtils.formatBytes(1024))
        assertEquals("1.5 MB", NetworkUtils.formatBytes(1536 * 1024L))
    }

    @Test
    fun `SAF tree URI extraction preserves full nested relative path including hash character`() {
        val context = RuntimeEnvironment.getApplication()
        val storageHelper = StorageHelper(context)
        val safUri = android.net.Uri.parse("content://com.android.externalstorage.documents/tree/primary%3AMp3s%2F%2390s")
        val extracted = storageHelper.getFullRelativeFolderPath(safUri)
        assertEquals("Mp3s/#90s", extracted)
    }

    @Test
    fun `custom root folder Mp3s hash 90s is never redirected into Documents`() = runBlocking {
        val context = RuntimeEnvironment.getApplication()
        val storageHelper = StorageHelper(context)
        val (out, writtenPath) = storageHelper.openDestinationOutputStream(
            relativePath = "Mp3s/#90s/track01.mp3",
            mimeType = "audio/mpeg",
            targetRootTreeUriString = null,
            isSyncMode = true,
            overwrite = true
        )
        out.use { it.write("mp3-bytes".toByteArray()) }

        val baseDir = if (storageHelper.hasAllFilesAccess()) {
            android.os.Environment.getExternalStorageDirectory()
        } else {
            context.getExternalFilesDir(null)
        }
        val exactTarget = File(baseDir, "Mp3s/#90s/track01.mp3")
        val wrongDocumentsTarget = File(baseDir, "Documents/#90s/track01.mp3")
        assertTrue("Expected file at exact path ${exactTarget.absolutePath} (written to $writtenPath)", exactTarget.exists())
        assertTrue("Must NOT redirect into Documents/#90s", !wrongDocumentsTarget.exists())
    }

    @Test
    fun `server automatically falls back to next free port when preferred port is already in use`() = runBlocking {
        val context = RuntimeEnvironment.getApplication()
        val moshi = Moshi.Builder().addLast(KotlinJsonAdapterFactory()).build()
        val storageHelper = StorageHelper(context)

        // Hold an ephemeral port to simulate another LocalSend instance occupying 53317
        val blocker = ServerSocket(0)
        val occupiedPort = blocker.localPort
        val server = LocalSendServer(
            moshi = moshi,
            storageHelper = storageHelper,
            myInfoProvider = {
                DeviceInfoDto(
                    alias = "FallbackPhone",
                    fingerprint = "fp-fallback",
                    port = occupiedPort,
                    protocol = "http"
                )
            },
            quickSaveProvider = { true },
            receiveFolderUriProvider = { null },
            syncTargetRootUriProvider = { null },
            onPeerRegistered = {},
            onIncomingRequest = {},
            onReceiveProgressChanged = {},
            onReceiveCompleted = { _, _, _, _, _, _, _ -> }
        )

        try {
            server.start(occupiedPort)
            delay(300)
            assertTrue("Server should be healthy on fallback port", server.isHealthy())
            assertTrue("Bound port (${server.boundPort.value}) should differ from occupied port ($occupiedPort)", server.boundPort.value != occupiedPort)
        } finally {
            server.stop()
            blocker.close()
        }
    }

    @Test
    fun `RootFileManager shellQuote safely escapes spaces, hash, dollar, and single quotes`() {
        assertEquals("'/storage/emulated/0/Mp3s/#90s/rock n'\"'\"' roll \$1.mp3'",
            RootFileManager.shellQuote("/storage/emulated/0/Mp3s/#90s/rock n' roll \$1.mp3"))
        assertEquals("'/storage/emulated/0/Android/data/com.example.game/files'",
            RootFileManager.shellQuote("/storage/emulated/0/Android/data/com.example.game/files"))
    }

    @Test
    fun `RootFileManager and StorageHelper handle root and shizuku privileged URIs consistently`() {
        val context = RuntimeEnvironment.getApplication()
        val storageHelper = StorageHelper(context)
        val absPath = "${ShizukuManager.storageRootPath().trimEnd('/')}/Android/data/com.example.app/saves"
        val rootUriStr = RootFileManager.toRootUri(absPath)
        val shizukuUriStr = ShizukuManager.toShizukuUri(absPath)

        assertTrue(RootFileManager.isRootUri(rootUriStr))
        assertTrue(RootFileManager.isPrivilegedUri(rootUriStr))
        assertTrue(RootFileManager.isPrivilegedUri(shizukuUriStr))
        assertEquals(absPath, RootFileManager.extractAbsolutePath(rootUriStr))
        assertEquals(absPath, RootFileManager.extractAbsolutePath(shizukuUriStr))
        assertEquals("Android/data/com.example.app/saves", storageHelper.getFullRelativeFolderPath(android.net.Uri.parse(rootUriStr)))
        assertEquals("Android/data/com.example.app/saves", storageHelper.getFullRelativeFolderPath(android.net.Uri.parse(shizukuUriStr)))
    }

    @Test
    fun `ShizukuFileService recursively scans nested subfolders and sub-subfolders with no direct root files`() {
        val context = RuntimeEnvironment.getApplication()
        val tempRoot = File(context.cacheDir, "shizuku_nested_test_${System.currentTimeMillis()}")
        try {
            // No files directly inside tempRoot — only nested subfolders -> sub-subfolders -> files
            val subA1 = File(tempRoot, "subA/level2A")
            val subB2 = File(tempRoot, "subB/level2B/level3B")
            subA1.mkdirs()
            subB2.mkdirs()

            val f1 = File(subA1, "save1.dat").apply { writeText("save-one") }
            val f2 = File(subA1, "config.json").apply { writeText("{\"v\":1}") }
            val f3 = File(subB2, "deep_asset.bin").apply { writeBytes(ByteArray(128) { it.toByte() }) }

            val service = ShizukuFileService()
            val rawJson = service.scanRecursiveJson(tempRoot.absolutePath, "Android/data/com.test.game")
            val arr = JSONArray(rawJson)
            assertEquals(3, arr.length())

            val relPaths = (0 until arr.length()).map { arr.getJSONObject(it).getString("relativePath") }.toSet()
            assertTrue(relPaths.contains("Android/data/com.test.game/subA/level2A/save1.dat"))
            assertTrue(relPaths.contains("Android/data/com.test.game/subA/level2A/config.json"))
            assertTrue(relPaths.contains("Android/data/com.test.game/subB/level2B/level3B/deep_asset.bin"))

            val absPaths = (0 until arr.length()).map { arr.getJSONObject(it).getString("path") }.toSet()
            assertTrue(absPaths.contains(f1.absolutePath))
            assertTrue(absPaths.contains(f2.absolutePath))
            assertTrue(absPaths.contains(f3.absolutePath))
        } finally {
            tempRoot.deleteRecursively()
        }
    }

    @Test
    fun `official LocalSend register response omitting protocol and port preserves null so https is not clobbered`() {
        val moshi = Moshi.Builder().addLast(KotlinJsonAdapterFactory()).build()
        val adapter = moshi.adapter(DeviceInfoDto::class.java)
        val officialWindowsRegisterJson = """
            {
              "alias": "Windows-PC",
              "version": "2.1",
              "deviceModel": "Windows",
              "deviceType": "desktop",
              "fingerprint": "win-fp-123",
              "download": false
            }
        """.trimIndent()
        val dto = adapter.fromJson(officialWindowsRegisterJson)!!
        assertEquals("Windows-PC", dto.alias)
        assertNull("Omitted protocol must remain null so registerPeer keeps https", dto.protocol)
        assertNull("Omitted port must remain null so registerPeer keeps queried port", dto.port)
    }

    @Test
    fun `LocalSendClient retries https on unexpected end of stream from http but not on timeout`() {
        val context = RuntimeEnvironment.getApplication()
        val moshi = Moshi.Builder().addLast(KotlinJsonAdapterFactory()).build()
        val client = LocalSendClient(context, moshi)

        val okHttpUnexpectedEof = IOException("unexpected end of stream on http://10.0.0.49:53317/...", EOFException("\\n not found"))
        val okHttpUnexpectedEofNoCause = IOException("unexpected end of stream on http://10.0.0.49:53317/...")
        val resetEx = SocketException("Connection reset")
        val timeoutEx = SocketTimeoutException("timeout")
        val refusedEx = ConnectException("Failed to connect to /10.0.0.49:53317")

        assertTrue(client.shouldTryAlternateProtocol("http", okHttpUnexpectedEof))
        assertTrue(client.shouldTryAlternateProtocol("http", okHttpUnexpectedEofNoCause))
        assertTrue(client.shouldTryAlternateProtocol("http", resetEx))
        assertFalse(client.shouldTryAlternateProtocol("http", timeoutEx))
        assertFalse(client.shouldTryAlternateProtocol("http", refusedEx))
    }
}
