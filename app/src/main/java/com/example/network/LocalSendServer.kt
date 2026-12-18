package com.example.network

import com.example.data.model.ActiveTransferState
import com.example.data.model.DeviceInfoDto
import com.example.data.model.ErrorResponseDto
import com.example.data.model.FileMetadataDto
import com.example.data.model.IncomingAction
import com.example.data.model.IncomingDecision
import com.example.data.model.IncomingTransferRequest
import com.example.data.model.PeerDevice
import com.example.data.model.PrepareUploadRequestDto
import com.example.data.model.PrepareUploadResponseDto
import com.example.data.model.ServerState
import com.example.data.model.SyncCheckConflictDto
import com.example.data.model.SyncCheckRequestDto
import com.example.data.model.SyncCheckResponseDto
import com.example.data.model.TransferDirection
import com.example.data.model.TransferStatus
import com.squareup.moshi.Moshi
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URLDecoder
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

private data class ActiveReceiveSession(
    val sessionId: String,
    val sender: PeerDevice,
    val isSyncMode: Boolean,
    val overwriteExisting: Boolean,
    val files: Map<String, FileMetadataDto>,
    val tokens: Map<String, String>,
    val targetRootUri: String?,
    val completedCount: AtomicInteger = AtomicInteger(0),
    val transferredBytes: AtomicLong = AtomicLong(0L),
    val totalBytes: Long = files.values.sumOf { it.size },
    val startTimeMs: Long = System.currentTimeMillis(),
    @Volatile var cancelled: Boolean = false
)

class LocalSendServer(
    private val moshi: Moshi,
    private val storageHelper: StorageHelper,
    private val myInfoProvider: () -> DeviceInfoDto,
    private val quickSaveProvider: () -> Boolean,
    private val receiveFolderUriProvider: () -> String?,
    private val syncTargetRootUriProvider: () -> String?,
    private val onPeerRegistered: (PeerDevice) -> Unit,
    private val onIncomingRequest: (IncomingTransferRequest?) -> Unit,
    private val onReceiveProgressChanged: (ActiveTransferState) -> Unit,
    private val onReceiveCompleted: (peerAlias: String, peerIp: String, isSync: Boolean, fileCount: Int, totalBytes: Long, status: TransferStatus, summary: String) -> Unit
) {
    private val deviceInfoAdapter = moshi.adapter(DeviceInfoDto::class.java)
    private val prepareReqAdapter = moshi.adapter(PrepareUploadRequestDto::class.java)
    private val prepareRespAdapter = moshi.adapter(PrepareUploadResponseDto::class.java)
    private val syncCheckReqAdapter = moshi.adapter(SyncCheckRequestDto::class.java)
    private val syncCheckRespAdapter = moshi.adapter(SyncCheckResponseDto::class.java)
    private val errorAdapter = moshi.adapter(ErrorResponseDto::class.java)

    private val _serverState = MutableStateFlow(ServerState.STOPPED)
    val serverState: StateFlow<ServerState> = _serverState.asStateFlow()

    private val _boundPort = MutableStateFlow(NetworkUtils.DEFAULT_PORT)
    val boundPort: StateFlow<Int> = _boundPort.asStateFlow()

    private val _lastError = MutableStateFlow<String?>(null)
    val lastError: StateFlow<String?> = _lastError.asStateFlow()

    private val sessions = ConcurrentHashMap<String, ActiveReceiveSession>()
    private var serverSocket: ServerSocket? = null
    private var acceptJob: Job? = null
    private var serverScope: CoroutineScope? = null

    fun isHealthy(): Boolean {
        val sock = serverSocket
        return _serverState.value == ServerState.RUNNING && sock != null && !sock.isClosed && sock.isBound
    }

    fun start(port: Int, onStarted: ((Int) -> Unit)? = null) {
        stop()
        _lastError.value = null
        _serverState.value = ServerState.STARTING
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        serverScope = scope
        acceptJob = scope.launch {
            try {
                val socket = bindWithFallback(port)
                val actualPort = socket.localPort
                serverSocket = socket
                _boundPort.value = actualPort
                _serverState.value = ServerState.RUNNING
                onStarted?.invoke(actualPort)

                while (isActive && !socket.isClosed) {
                    val clientSocket = try {
                        socket.accept()
                    } catch (_: Exception) {
                        if (isActive && !socket.isClosed) {
                            continue
                        }
                        break
                    }
                    launch {
                        handleClient(clientSocket)
                    }
                }
            } catch (e: Exception) {
                _lastError.value = e.message ?: "Failed to bind server socket"
                _serverState.value = ServerState.ERROR
            }
        }
    }

    private fun bindWithFallback(preferredPort: Int): ServerSocket {
        var lastException: Exception? = null
        // Try preferred port first, then next 20 ports if another app (e.g., official LocalSend) holds 53317
        for (candidate in preferredPort..(preferredPort + 20).coerceAtMost(65535)) {
            val sock = ServerSocket()
            try {
                sock.reuseAddress = true
                sock.bind(InetSocketAddress("0.0.0.0", candidate), 50)
                return sock
            } catch (e: Exception) {
                runCatching { sock.close() }
                lastException = e
            }
        }
        throw lastException ?: IllegalStateException("No available TCP port near $preferredPort")
    }

    fun stop() {
        runCatching { serverSocket?.close() }
        serverSocket = null
        acceptJob?.cancel()
        acceptJob = null
        serverScope?.cancel()
        serverScope = null
        sessions.clear()
        _serverState.value = ServerState.STOPPED
    }

    fun cancelActiveReceive(sessionId: String) {
        val session = sessions.remove(sessionId) ?: return
        session.cancelled = true
        onReceiveProgressChanged(
            ActiveTransferState(
                sessionId = sessionId,
                direction = if (session.isSyncMode) TransferDirection.SYNC else TransferDirection.RECEIVE,
                peerAlias = session.sender.alias,
                peerIp = session.sender.ip,
                status = TransferStatus.CANCELLED,
                totalFiles = session.files.size,
                completedFiles = session.completedCount.get(),
                totalBytes = session.totalBytes,
                transferredBytes = session.transferredBytes.get()
            )
        )
    }

    private suspend fun handleClient(socket: Socket) {
        socket.soTimeout = 180_000
        try {
            socket.use { sock ->
                val remoteIp = sock.inetAddress?.hostAddress.orEmpty()
                val input = BufferedInputStream(sock.getInputStream(), 64 * 1024)
                val output = sock.getOutputStream()

                val requestLine = readAsciiLine(input) ?: return
                val parts = requestLine.split(" ")
                if (parts.size < 2) {
                    writeJsonResponse(output, 400, errorAdapter.toJson(ErrorResponseDto("Malformed request")))
                    return
                }
                val method = parts[0].uppercase()
                val rawTarget = parts[1]
                val path = rawTarget.substringBefore('?')
                val queryParams = parseQueryParams(rawTarget.substringAfter('?', ""))

                val headers = mutableMapOf<String, String>()
                while (true) {
                    val line = readAsciiLine(input) ?: break
                    if (line.isEmpty()) break
                    val colonIdx = line.indexOf(':')
                    if (colonIdx > 0) {
                        val key = line.substring(0, colonIdx).trim().lowercase()
                        val value = line.substring(colonIdx + 1).trim()
                        headers[key] = value
                    }
                }

                // Handle Expect: 100-continue before reading body
                if (headers["expect"]?.equals("100-continue", ignoreCase = true) == true) {
                    output.write("HTTP/1.1 100 Continue\r\n\r\n".toByteArray(Charsets.US_ASCII))
                    output.flush()
                }

                val contentLength = headers["content-length"]?.toLongOrNull() ?: -1L
                val isChunked = headers["transfer-encoding"]?.contains("chunked", ignoreCase = true) == true

                when {
                    method == "GET" && path == "/api/localsend/v2/info" -> {
                        writeJsonResponse(output, 200, deviceInfoAdapter.toJson(myInfoProvider()))
                    }

                    method == "POST" && path == "/api/localsend/v2/register" -> {
                        val bodyBytes = readBodyBytes(input, contentLength, isChunked, maxBytes = 64 * 1024)
                        val bodyStr = bodyBytes.toString(Charsets.UTF_8)
                        val dto = runCatching { deviceInfoAdapter.fromJson(bodyStr) }.getOrNull()
                        if (dto != null && dto.fingerprint != myInfoProvider().fingerprint) {
                            onPeerRegistered(
                                PeerDevice(
                                    fingerprint = dto.fingerprint,
                                    alias = dto.alias,
                                    deviceModel = dto.deviceModel,
                                    deviceType = dto.deviceType,
                                    ip = remoteIp,
                                    port = dto.port?.takeIf { it in 1..65535 } ?: NetworkUtils.DEFAULT_PORT,
                                    protocol = dto.protocol?.takeIf { it.isNotBlank() } ?: "https",
                                    lastSeenMs = System.currentTimeMillis()
                                )
                            )
                        }
                        writeJsonResponse(output, 200, deviceInfoAdapter.toJson(myInfoProvider()))
                    }

                    method == "POST" && path == "/api/localsend/v2/sync/check-conflicts" -> {
                        val bodyBytes = readBodyBytes(input, contentLength, isChunked, maxBytes = 8 * 1024 * 1024)
                        val req = runCatching {
                            syncCheckReqAdapter.fromJson(bodyBytes.toString(Charsets.UTF_8))
                        }.getOrNull()
                        if (req == null) {
                            writeJsonResponse(output, 400, errorAdapter.toJson(ErrorResponseDto("Invalid sync check body")))
                            return
                        }
                        val syncRootUri = syncTargetRootUriProvider()
                        val conflicts = mutableListOf<SyncCheckConflictDto>()
                        for (file in req.files) {
                            val existing = storageHelper.checkFileExists(
                                relativePath = file.relativePath,
                                targetRootTreeUriString = syncRootUri,
                                isSyncMode = true
                            )
                            if (existing.exists) {
                                conflicts.add(
                                    SyncCheckConflictDto(
                                        id = file.id,
                                        relativePath = file.relativePath,
                                        remoteSize = existing.size,
                                        remoteLastModified = existing.lastModified
                                    )
                                )
                            }
                        }
                        writeJsonResponse(output, 200, syncCheckRespAdapter.toJson(SyncCheckResponseDto(conflicts)))
                    }

                    method == "POST" && path == "/api/localsend/v2/prepare-upload" -> {
                        val bodyBytes = readBodyBytes(input, contentLength, isChunked, maxBytes = 32 * 1024 * 1024)
                        val req = runCatching {
                            prepareReqAdapter.fromJson(bodyBytes.toString(Charsets.UTF_8))
                        }.getOrNull()
                        if (req == null || req.files.isEmpty()) {
                            writeJsonResponse(output, 400, errorAdapter.toJson(ErrorResponseDto("Invalid prepare-upload payload")))
                            return
                        }

                        val isSyncMode = queryParams["syncMode"]?.equals("true", ignoreCase = true) == true
                        val senderOverwriteConfirmed = queryParams["overwrite"]?.equals("true", ignoreCase = true) == true
                        val targetRootUri = if (isSyncMode) syncTargetRootUriProvider() else receiveFolderUriProvider()

                        val senderPeer = PeerDevice(
                            fingerprint = req.info.fingerprint,
                            alias = req.info.alias,
                            deviceModel = req.info.deviceModel,
                            deviceType = req.info.deviceType,
                            ip = remoteIp,
                            port = req.info.port?.takeIf { it in 1..65535 } ?: NetworkUtils.DEFAULT_PORT,
                            protocol = req.info.protocol?.takeIf { it.isNotBlank() } ?: "https"
                        )
                        onPeerRegistered(senderPeer)

                        // If any incoming file targets Android/data or Android/obb, make sure Shizuku is connected on receiver
                        val needsPrivilegedWrite = req.files.values.any { meta ->
                            val lower = meta.fileName.replace('\\', '/').trimStart('/').lowercase()
                            lower.startsWith("android/data/") || lower.startsWith("android/obb/")
                        }
                        if (needsPrivilegedWrite) {
                            storageHelper.ensurePrivilegedReady()
                        }

                        // Sync mode always overwrites existing files directly without slow per-file stat checks
                        val conflictingPaths = if (isSyncMode || senderOverwriteConfirmed) {
                            emptyList()
                        } else if (req.files.size <= 50) {
                            req.files.values.mapNotNull { meta ->
                                val check = storageHelper.checkFileExists(
                                    relativePath = meta.fileName,
                                    targetRootTreeUriString = targetRootUri,
                                    isSyncMode = false
                                )
                                if (check.exists) meta.fileName else null
                            }
                        } else {
                            emptyList()
                        }

                        val sessionId = UUID.randomUUID().toString()
                        val decision: IncomingDecision = if (quickSaveProvider() && (conflictingPaths.isEmpty() || senderOverwriteConfirmed || isSyncMode)) {
                            IncomingDecision(
                                action = if (senderOverwriteConfirmed || isSyncMode) IncomingAction.ACCEPT_OVERWRITE else IncomingAction.ACCEPT_SKIP_EXISTING,
                                acceptedFileIds = req.files.keys
                            )
                        } else {
                            val deferred = CompletableDeferred<IncomingDecision>()
                            val incomingReq = IncomingTransferRequest(
                                sessionId = sessionId,
                                sender = senderPeer,
                                files = req.files.values.toList(),
                                isSyncMode = isSyncMode,
                                overwriteAlreadyConfirmedBySender = senderOverwriteConfirmed,
                                conflictingPaths = conflictingPaths,
                                decision = deferred
                            )
                            onIncomingRequest(incomingReq)
                            val result = withTimeoutOrNull(90_000L) { deferred.await() }
                            onIncomingRequest(null)
                            result ?: IncomingDecision(IncomingAction.DECLINE)
                        }

                        if (decision.action == IncomingAction.DECLINE) {
                            writeJsonResponse(output, 403, errorAdapter.toJson(ErrorResponseDto("Rejected by receiver")))
                            return
                        }

                        val overwriteFlag = isSyncMode || senderOverwriteConfirmed || decision.action == IncomingAction.ACCEPT_OVERWRITE
                        val acceptedFiles = req.files.filter { (id, meta) ->
                            val selected = decision.acceptedFileIds.isEmpty() || id in decision.acceptedFileIds
                            if (!selected) return@filter false
                            if (decision.action == IncomingAction.ACCEPT_SKIP_EXISTING && meta.fileName in conflictingPaths) {
                                false
                            } else {
                                true
                            }
                        }

                        if (acceptedFiles.isEmpty()) {
                            writeEmptyResponse(output, 204)
                            return
                        }

                        val tokens = acceptedFiles.keys.associateWith { UUID.randomUUID().toString().replace("-", "") }
                        val session = ActiveReceiveSession(
                            sessionId = sessionId,
                            sender = senderPeer,
                            isSyncMode = isSyncMode,
                            overwriteExisting = overwriteFlag,
                            files = acceptedFiles,
                            tokens = tokens,
                            targetRootUri = targetRootUri
                        )
                        sessions[sessionId] = session
                        onReceiveProgressChanged(
                            ActiveTransferState(
                                sessionId = sessionId,
                                direction = TransferDirection.RECEIVE,
                                peerAlias = senderPeer.alias,
                                peerIp = senderPeer.ip,
                                status = TransferStatus.IN_PROGRESS,
                                totalFiles = acceptedFiles.size,
                                completedFiles = 0,
                                totalBytes = session.totalBytes,
                                transferredBytes = 0L,
                                currentFileName = acceptedFiles.values.firstOrNull()?.fileName.orEmpty(),
                                statusMessage = if (isSyncMode) "Receiving folder sync…" else "Receiving files…"
                            )
                        )
                        writeJsonResponse(
                            output,
                            200,
                            prepareRespAdapter.toJson(PrepareUploadResponseDto(sessionId = sessionId, files = tokens))
                        )
                    }

                    method == "POST" && path == "/api/localsend/v2/upload" -> {
                        val sessionId = queryParams["sessionId"].orEmpty()
                        val fileId = queryParams["fileId"].orEmpty()
                        val token = queryParams["token"].orEmpty()

                        val session = sessions[sessionId]
                        if (session == null || session.cancelled) {
                            writeJsonResponse(output, 403, errorAdapter.toJson(ErrorResponseDto("Invalid or cancelled session")))
                            return
                        }
                        if (session.tokens[fileId] != token) {
                            writeJsonResponse(output, 403, errorAdapter.toJson(ErrorResponseDto("Invalid file token")))
                            return
                        }
                        val meta = session.files[fileId]
                        if (meta == null) {
                            writeJsonResponse(output, 400, errorAdapter.toJson(ErrorResponseDto("Unknown fileId")))
                            return
                        }

                        try {
                            val (destStream, _) = storageHelper.openDestinationOutputStream(
                                relativePath = meta.fileName,
                                mimeType = meta.fileType,
                                targetRootTreeUriString = session.targetRootUri,
                                isSyncMode = session.isSyncMode,
                                overwrite = session.overwriteExisting
                            )
                            var lastEmitMs = 0L
                            destStream.use { fileOut ->
                                streamRequestBody(input, fileOut, contentLength, isChunked) { chunkBytes ->
                                    if (session.cancelled) throw IllegalStateException("Cancelled")
                                    val totalSoFar = session.transferredBytes.addAndGet(chunkBytes)
                                    val now = System.currentTimeMillis()
                                    if (now - lastEmitMs >= 180L) {
                                        lastEmitMs = now
                                        val elapsedSec = ((now - session.startTimeMs).coerceAtLeast(200L)) / 1000.0
                                        val speed = (totalSoFar / elapsedSec).toLong()
                                        onReceiveProgressChanged(
                                            ActiveTransferState(
                                                sessionId = sessionId,
                                                direction = TransferDirection.RECEIVE,
                                                peerAlias = session.sender.alias,
                                                peerIp = session.sender.ip,
                                                status = TransferStatus.IN_PROGRESS,
                                                totalFiles = session.files.size,
                                                completedFiles = session.completedCount.get(),
                                                totalBytes = session.totalBytes,
                                                transferredBytes = totalSoFar,
                                                currentFileName = meta.fileName,
                                                speedBytesPerSec = speed
                                            )
                                        )
                                    }
                                }
                            }

                            val doneCount = session.completedCount.incrementAndGet()
                            writeEmptyResponse(output, 200)

                            if (doneCount >= session.files.size) {
                                sessions.remove(sessionId)
                                val totalBytes = session.transferredBytes.get()
                                onReceiveProgressChanged(
                                    ActiveTransferState(
                                        sessionId = sessionId,
                                        direction = TransferDirection.RECEIVE,
                                        peerAlias = session.sender.alias,
                                        peerIp = session.sender.ip,
                                        status = TransferStatus.COMPLETED,
                                        totalFiles = session.files.size,
                                        completedFiles = doneCount,
                                        totalBytes = session.totalBytes,
                                        transferredBytes = totalBytes,
                                        currentFileName = meta.fileName
                                    )
                                )
                                onReceiveCompleted(
                                    session.sender.alias,
                                    session.sender.ip,
                                    session.isSyncMode,
                                    doneCount,
                                    totalBytes,
                                    TransferStatus.COMPLETED,
                                    if (session.isSyncMode) "Synced $doneCount files" else "Received $doneCount files"
                                )
                            } else {
                                onReceiveProgressChanged(
                                    ActiveTransferState(
                                        sessionId = sessionId,
                                        direction = TransferDirection.RECEIVE,
                                        peerAlias = session.sender.alias,
                                        peerIp = session.sender.ip,
                                        status = TransferStatus.IN_PROGRESS,
                                        totalFiles = session.files.size,
                                        completedFiles = doneCount,
                                        totalBytes = session.totalBytes,
                                        transferredBytes = session.transferredBytes.get(),
                                        currentFileName = meta.fileName
                                    )
                                )
                            }
                        } catch (e: Exception) {
                            writeJsonResponse(output, 500, errorAdapter.toJson(ErrorResponseDto(e.message ?: "Write error")))
                        }
                    }

                    method == "POST" && path == "/api/localsend/v2/cancel" -> {
                        val sessionId = queryParams["sessionId"].orEmpty()
                        cancelActiveReceive(sessionId)
                        writeEmptyResponse(output, 200)
                    }

                    else -> {
                        writeJsonResponse(output, 404, errorAdapter.toJson(ErrorResponseDto("Endpoint not found")))
                    }
                }
            }
        } catch (_: Exception) {
            // Connection dropped by peer
        }
    }

    private fun readAsciiLine(input: InputStream): String? {
        val baos = ByteArrayOutputStream()
        var prev = -1
        while (true) {
            val b = input.read()
            if (b == -1) {
                return if (baos.size() == 0) null else baos.toString("US-ASCII")
            }
            if (b == '\n'.code) {
                val bytes = baos.toByteArray()
                val len = if (prev == '\r'.code && bytes.isNotEmpty()) bytes.size - 1 else bytes.size
                return String(bytes, 0, len, Charsets.US_ASCII)
            }
            baos.write(b)
            prev = b
        }
    }

    private fun readBodyBytes(
        input: InputStream,
        contentLength: Long,
        isChunked: Boolean,
        maxBytes: Int
    ): ByteArray {
        val out = ByteArrayOutputStream()
        var total = 0L
        streamRequestBody(input, out, contentLength, isChunked) { n ->
            total += n
            if (total > maxBytes) throw IllegalStateException("Request body too large")
        }
        return out.toByteArray()
    }

    private fun streamRequestBody(
        input: InputStream,
        output: OutputStream,
        contentLength: Long,
        isChunked: Boolean,
        onChunk: (Long) -> Unit
    ) {
        val buffer = ByteArray(64 * 1024)
        if (isChunked) {
            while (true) {
                val sizeLine = readAsciiLine(input)?.trim()?.substringBefore(';') ?: break
                val chunkSize = sizeLine.toLongOrNull(16) ?: break
                if (chunkSize == 0L) {
                    // Consume trailing CRLF/headers
                    while (true) {
                        val trailer = readAsciiLine(input)
                        if (trailer.isNullOrEmpty()) break
                    }
                    break
                }
                var remaining = chunkSize
                while (remaining > 0L) {
                    val toRead = minOf(buffer.size.toLong(), remaining).toInt()
                    val read = input.read(buffer, 0, toRead)
                    if (read == -1) break
                    output.write(buffer, 0, read)
                    remaining -= read
                    onChunk(read.toLong())
                }
                readAsciiLine(input) // consume CRLF after chunk
            }
        } else if (contentLength >= 0L) {
            var remaining = contentLength
            while (remaining > 0L) {
                val toRead = minOf(buffer.size.toLong(), remaining).toInt()
                val read = input.read(buffer, 0, toRead)
                if (read == -1) break
                output.write(buffer, 0, read)
                remaining -= read
                onChunk(read.toLong())
            }
        } else {
            while (true) {
                val read = input.read(buffer)
                if (read == -1) break
                output.write(buffer, 0, read)
                onChunk(read.toLong())
            }
        }
        output.flush()
    }

    private fun parseQueryParams(query: String): Map<String, String> {
        if (query.isBlank()) return emptyMap()
        val result = mutableMapOf<String, String>()
        for (pair in query.split("&")) {
            if (pair.isBlank()) continue
            val idx = pair.indexOf('=')
            if (idx > 0) {
                val key = runCatching { URLDecoder.decode(pair.substring(0, idx), "UTF-8") }.getOrDefault(pair.substring(0, idx))
                val value = runCatching { URLDecoder.decode(pair.substring(idx + 1), "UTF-8") }.getOrDefault(pair.substring(idx + 1))
                result[key] = value
            }
        }
        return result
    }

    private fun writeJsonResponse(output: OutputStream, statusCode: Int, jsonBody: String) {
        val bodyBytes = jsonBody.toByteArray(Charsets.UTF_8)
        val header = buildString {
            append("HTTP/1.1 $statusCode ${statusText(statusCode)}\r\n")
            append("Content-Type: application/json; charset=utf-8\r\n")
            append("Content-Length: ${bodyBytes.size}\r\n")
            append("Connection: close\r\n")
            append("\r\n")
        }
        output.write(header.toByteArray(Charsets.US_ASCII))
        output.write(bodyBytes)
        output.flush()
    }

    private fun writeEmptyResponse(output: OutputStream, statusCode: Int) {
        val header = buildString {
            append("HTTP/1.1 $statusCode ${statusText(statusCode)}\r\n")
            append("Content-Length: 0\r\n")
            append("Connection: close\r\n")
            append("\r\n")
        }
        output.write(header.toByteArray(Charsets.US_ASCII))
        output.flush()
    }

    private fun statusText(code: Int): String = when (code) {
        200 -> "OK"
        204 -> "No Content"
        400 -> "Bad Request"
        401 -> "Unauthorized"
        403 -> "Forbidden"
        404 -> "Not Found"
        409 -> "Conflict"
        else -> "Internal Server Error"
    }
}
