package com.example.network

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.Uri
import com.example.data.model.DeviceInfoDto
import com.example.data.model.ErrorResponseDto
import com.example.data.model.FileMetadataDto
import com.example.data.model.FileMetadataExtraDto
import com.example.data.model.PeerDevice
import com.example.data.model.PrepareUploadRequestDto
import com.example.data.model.PrepareUploadResponseDto
import com.example.data.model.SelectedFileItem
import com.example.data.model.SyncCheckConflictDto
import com.example.data.model.SyncCheckFileItemDto
import com.example.data.model.SyncCheckRequestDto
import com.example.data.model.SyncCheckResponseDto
import com.example.shizuku.RootFileManager
import com.example.shizuku.ShizukuManager
import com.squareup.moshi.Moshi
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext
import okhttp3.MediaType
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import okio.BufferedSink
import java.io.ByteArrayInputStream
import java.io.EOFException
import java.io.IOException
import java.net.ConnectException
import java.net.InetAddress
import java.net.ProtocolException
import java.net.Socket
import java.net.SocketTimeoutException
import java.net.URLEncoder
import java.security.SecureRandom
import java.security.cert.X509Certificate
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.TimeUnit
import javax.net.SocketFactory
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLException
import javax.net.ssl.TrustManager
import javax.net.ssl.X509TrustManager

sealed class SyncConflictCheckResult {
    data class Supported(val conflicts: List<SyncCheckConflictDto>, val resolvedProtocol: String) : SyncConflictCheckResult()
    data class NotSupported(val resolvedProtocol: String) : SyncConflictCheckResult()
    data class Error(val message: String) : SyncConflictCheckResult()
}

sealed class PrepareUploadResult {
    data class Accepted(val response: PrepareUploadResponseDto, val resolvedProtocol: String) : PrepareUploadResult()
    data object NoFilesAccepted : PrepareUploadResult()
    data object RejectedByPeer : PrepareUploadResult()
    data class Error(val message: String) : PrepareUploadResult()
}

class LocalSendClient(
    private val context: Context,
    private val moshi: Moshi,
    private val shizukuManager: ShizukuManager? = null,
    private val rootFileManager: RootFileManager? = null
) {
    private val jsonMediaType = "application/json; charset=utf-8".toMediaType()
    private val octetStreamType = "application/octet-stream".toMediaType()

    private val deviceInfoAdapter = moshi.adapter(DeviceInfoDto::class.java)
    private val prepareReqAdapter = moshi.adapter(PrepareUploadRequestDto::class.java)
    private val prepareRespAdapter = moshi.adapter(PrepareUploadResponseDto::class.java)
    private val syncCheckReqAdapter = moshi.adapter(SyncCheckRequestDto::class.java)
    private val syncCheckRespAdapter = moshi.adapter(SyncCheckResponseDto::class.java)
    private val errorAdapter = moshi.adapter(ErrorResponseDto::class.java)

    private val wifiAwareSocketFactory: SocketFactory = WifiLanSocketFactory(context.applicationContext)

    // Standard LAN client: binds private LAN connections to the active Wi-Fi Network
    // (avoiding mobile-data / VPN misrouting) and accepts self-signed TLS certs used by LocalSend.
    private val transferClient: OkHttpClient = buildLanClient(
        connectTimeoutMs = 8_000L,
        readTimeoutMs = 180_000L,
        writeTimeoutMs = 180_000L
    )

    private val probeClient: OkHttpClient = buildLanClient(
        connectTimeoutMs = 500L,
        readTimeoutMs = 900L,
        writeTimeoutMs = 900L
    )

    private fun buildLanClient(
        connectTimeoutMs: Long,
        readTimeoutMs: Long,
        writeTimeoutMs: Long
    ): OkHttpClient {
        val builder = OkHttpClient.Builder()
            .socketFactory(wifiAwareSocketFactory)
            .connectTimeout(connectTimeoutMs, TimeUnit.MILLISECONDS)
            .readTimeout(readTimeoutMs, TimeUnit.MILLISECONDS)
            .writeTimeout(writeTimeoutMs, TimeUnit.MILLISECONDS)
            .retryOnConnectionFailure(true)

        try {
            val trustManager = object : X509TrustManager {
                override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) = Unit
                override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) = Unit
                override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
            }
            val sslContext = SSLContext.getInstance("TLS")
            sslContext.init(null, arrayOf<TrustManager>(trustManager), SecureRandom())
            builder.sslSocketFactory(sslContext.socketFactory, trustManager)
            builder.hostnameVerifier { _, _ -> true }
        } catch (_: Exception) {
            // Fall back to default socket factory if SSL init fails
        }
        return builder.build()
    }

    suspend fun registerPeer(
        ip: String,
        port: Int,
        protocol: String,
        myInfo: DeviceInfoDto,
        fastProbe: Boolean = false
    ): PeerDevice? = withContext(Dispatchers.IO) {
        val client = if (fastProbe) probeClient else transferClient
        val bodyJson = deviceInfoAdapter.toJson(myInfo)
        val url = "$protocol://$ip:$port/api/localsend/v2/register"
        val request = Request.Builder()
            .url(url)
            .post(bodyJson.toRequestBody(jsonMediaType))
            .build()

        runCatching {
            client.newCall(request).execute().use { response ->
                if (!response.isSuccessful) return@use null
                val raw = response.body?.string().orEmpty()
                val dto = deviceInfoAdapter.fromJson(raw) ?: return@use null
                if (dto.fingerprint == myInfo.fingerprint) return@use null
                PeerDevice(
                    fingerprint = dto.fingerprint,
                    alias = dto.alias,
                    deviceModel = dto.deviceModel,
                    deviceType = dto.deviceType,
                    ip = ip,
                    port = dto.port?.takeIf { it in 1..65535 } ?: port,
                    protocol = dto.protocol?.takeIf { it.isNotBlank() } ?: protocol,
                    lastSeenMs = System.currentTimeMillis()
                )
            }
        }.getOrNull()
    }

    suspend fun probePeerAnyProtocol(
        ip: String,
        port: Int,
        myInfo: DeviceInfoDto,
        fastProbe: Boolean = false
    ): PeerDevice? {
        return registerPeer(ip, port, "http", myInfo, fastProbe)
            ?: registerPeer(ip, port, "https", myInfo, fastProbe)
    }

    suspend fun checkSyncConflicts(
        peer: PeerDevice,
        files: List<SelectedFileItem>
    ): SyncConflictCheckResult = withContext(Dispatchers.IO) {
        val reqDto = SyncCheckRequestDto(
            files = files.map {
                SyncCheckFileItemDto(
                    id = it.id,
                    relativePath = it.relativePath,
                    size = it.size,
                    lastModified = it.lastModified
                )
            }
        )
        val jsonPayload = syncCheckReqAdapter.toJson(reqDto)
        val protocolsToTry = listOf(peer.protocol, alternateProtocol(peer.protocol)).distinct()
        var firstErrorMsg: String? = null

        for ((index, proto) in protocolsToTry.withIndex()) {
            val url = "$proto://${peer.ip}:${peer.port}/api/localsend/v2/sync/check-conflicts"
            val request = Request.Builder()
                .url(url)
                .post(jsonPayload.toRequestBody(jsonMediaType))
                .build()

            try {
                transferClient.newCall(request).execute().use { response ->
                    return@withContext when (response.code) {
                        200 -> {
                            val raw = response.body?.string().orEmpty()
                            val parsed = syncCheckRespAdapter.fromJson(raw)
                            if (parsed != null) {
                                SyncConflictCheckResult.Supported(parsed.conflicts, proto)
                            } else {
                                SyncConflictCheckResult.Error("Invalid response from ${peer.alias}")
                            }
                        }
                        404, 405 -> SyncConflictCheckResult.NotSupported(proto)
                        else -> SyncConflictCheckResult.Error("Peer returned HTTP ${response.code}")
                    }
                }
            } catch (e: Exception) {
                val formatted = formatConnectionError(peer, e)
                if (firstErrorMsg == null) firstErrorMsg = formatted
                if (index == 0 && shouldTryAlternateProtocol(proto, e)) {
                    continue
                }
                return@withContext SyncConflictCheckResult.Error(
                    if (index > 0 && e is SSLException) firstErrorMsg else formatted
                )
            }
        }

        SyncConflictCheckResult.Error(firstErrorMsg ?: "Unable to connect to ${peer.alias} (${peer.ip}:${peer.port})")
    }

    suspend fun prepareUpload(
        peer: PeerDevice,
        myInfo: DeviceInfoDto,
        files: List<SelectedFileItem>,
        isSyncMode: Boolean,
        overwriteConfirmed: Boolean
    ): PrepareUploadResult = withContext(Dispatchers.IO) {
        val isoFormatter = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", Locale.US).apply {
            timeZone = TimeZone.getTimeZone("UTC")
        }
        val filesMap = linkedMapOf<String, FileMetadataDto>()
        for (item in files) {
            val modifiedStr = if (item.lastModified > 0L) {
                isoFormatter.format(Date(item.lastModified))
            } else null
            filesMap[item.id] = FileMetadataDto(
                id = item.id,
                fileName = item.relativePath,
                size = item.size,
                fileType = item.mimeType,
                preview = item.textContent?.take(512),
                metadata = modifiedStr?.let { FileMetadataExtraDto(modified = it) }
            )
        }

        val payloadJson = prepareReqAdapter.toJson(PrepareUploadRequestDto(info = myInfo, files = filesMap))
        val querySuffix = if (isSyncMode) {
            "?syncMode=true&overwrite=$overwriteConfirmed"
        } else {
            ""
        }

        val protocolsToTry = listOf(peer.protocol, alternateProtocol(peer.protocol)).distinct()
        var firstErrorMsg: String? = null

        for ((index, proto) in protocolsToTry.withIndex()) {
            val url = "$proto://${peer.ip}:${peer.port}/api/localsend/v2/prepare-upload$querySuffix"
            val request = Request.Builder()
                .url(url)
                .post(payloadJson.toRequestBody(jsonMediaType))
                .build()

            try {
                transferClient.newCall(request).execute().use { response ->
                    return@withContext when (response.code) {
                        200 -> {
                            val raw = response.body?.string().orEmpty()
                            val parsed = prepareRespAdapter.fromJson(raw)
                                ?: return@withContext PrepareUploadResult.Error("Invalid prepare-upload response")
                            PrepareUploadResult.Accepted(parsed, proto)
                        }
                        204 -> PrepareUploadResult.NoFilesAccepted
                        403 -> PrepareUploadResult.RejectedByPeer
                        401 -> PrepareUploadResult.Error("Peer requires a PIN")
                        409 -> PrepareUploadResult.Error("Peer is busy with another transfer")
                        else -> PrepareUploadResult.Error("Peer declined or returned HTTP ${response.code}")
                    }
                }
            } catch (e: Exception) {
                val formatted = formatConnectionError(peer, e)
                if (firstErrorMsg == null) firstErrorMsg = formatted
                if (index == 0 && shouldTryAlternateProtocol(proto, e)) {
                    continue
                }
                return@withContext PrepareUploadResult.Error(
                    if (index > 0 && e is SSLException) firstErrorMsg else formatted
                )
            }
        }

        PrepareUploadResult.Error(firstErrorMsg ?: "Connection to ${peer.alias} (${peer.ip}:${peer.port}) failed")
    }

    suspend fun uploadFile(
        peer: PeerDevice,
        sessionId: String,
        fileId: String,
        token: String,
        item: SelectedFileItem,
        onBytesSent: (Long) -> Unit
    ): Result<Unit> = withContext(Dispatchers.IO) {
        val encodedSession = URLEncoder.encode(sessionId, "UTF-8")
        val encodedFileId = URLEncoder.encode(fileId, "UTF-8")
        val encodedToken = URLEncoder.encode(token, "UTF-8")
        val url = "${peer.baseUrl}/api/localsend/v2/upload?sessionId=$encodedSession&fileId=$encodedFileId&token=$encodedToken"

        val streamingBody = object : RequestBody() {
            override fun contentType(): MediaType = octetStreamType

            override fun contentLength(): Long = if (item.size >= 0L) item.size else -1L

            override fun writeTo(sink: BufferedSink) {
                val inputStream = when {
                    item.textContent != null -> ByteArrayInputStream(item.textContent.toByteArray(Charsets.UTF_8))
                    RootFileManager.isPrivilegedUri(item.uriString) -> {
                        val absPath = RootFileManager.extractAbsolutePath(item.uriString!!)
                        rootFileManager?.takeIf { it.isReady() }?.openInputStream(absPath)
                            ?: shizukuManager?.takeIf { it.isReady() }?.openInputStream(absPath)
                    }
                    item.uriString != null -> context.contentResolver.openInputStream(Uri.parse(item.uriString))
                    else -> null
                } ?: throw IOException("Cannot open file ${item.displayName}")

                inputStream.use { input ->
                    val buffer = ByteArray(64 * 1024)
                    var read: Int
                    while (input.read(buffer).also { read = it } != -1) {
                        if (!coroutineContext.isActive) {
                            throw IOException("Transfer cancelled")
                        }
                        sink.write(buffer, 0, read)
                        onBytesSent(read.toLong())
                    }
                    sink.flush()
                }
            }
        }

        val request = Request.Builder()
            .url(url)
            .post(streamingBody)
            .build()

        try {
            transferClient.newCall(request).execute().use { response ->
                if (response.isSuccessful) {
                    Result.success(Unit)
                } else {
                    val rawErr = response.body?.string().orEmpty()
                    val serverMsg = runCatching { errorAdapter.fromJson(rawErr)?.message }.getOrNull()
                    Result.failure(IOException(serverMsg ?: "Upload failed with HTTP ${response.code}"))
                }
            }
        } catch (e: Exception) {
            Result.failure(IOException(formatConnectionError(peer, e), e))
        }
    }

    suspend fun cancelSession(peer: PeerDevice, sessionId: String) = withContext(Dispatchers.IO) {
        val encodedSession = URLEncoder.encode(sessionId, "UTF-8")
        val url = "${peer.baseUrl}/api/localsend/v2/cancel?sessionId=$encodedSession"
        val request = Request.Builder()
            .url(url)
            .post(ByteArray(0).toRequestBody(null))
            .build()
        runCatching {
            transferClient.newCall(request).execute().close()
        }
    }

    private fun alternateProtocol(proto: String): String {
        return if (proto.equals("https", ignoreCase = true)) "http" else "https"
    }

    /**
     * Only switches HTTP <-> HTTPS when the exception actually indicates a protocol mismatch
     * (never on a socket timeout or connection refused, which would otherwise send TLS bytes
     * to a slow plain HTTP peer).
     */
    internal fun shouldTryAlternateProtocol(currentProto: String, e: Exception): Boolean {
        val chain = generateSequence<Throwable>(e) { it.cause }.toList()
        if (chain.any { it is SocketTimeoutException || it is ConnectException }) {
            return false
        }
        if (currentProto.equals("https", ignoreCase = true)) {
            return chain.any { it is SSLException || it is ProtocolException || it is EOFException }
        }
        // Plain HTTP sent to an HTTPS peer (such as official LocalSend on Windows/macOS/Linux)
        // typically fails with OkHttp's IOException("unexpected end of stream on ...", EOFException),
        // ProtocolException, or SocketException("Connection reset").
        val msg = chain.mapNotNull { it.message }.joinToString(" ")
        return chain.any { it is ProtocolException || it is EOFException } ||
            msg.contains("unexpected end of stream", ignoreCase = true) ||
            msg.contains("Connection reset", ignoreCase = true)
    }

    private fun formatConnectionError(peer: PeerDevice, e: Exception): String {
        if (e is SocketTimeoutException) {
            return "Timed out waiting for ${peer.alias} (${peer.ip}:${peer.port}) to respond."
        }
        val raw = e.message.orEmpty()
        return if (raw.contains("Failed to connect", ignoreCase = true) ||
            raw.contains("ECONNREFUSED", ignoreCase = true)
        ) {
            "Cannot reach ${peer.alias} (${peer.ip}:${peer.port}). Ensure SageLocalSend is open on the target device and shows 'Server Ready' on port ${peer.port}."
        } else {
            raw.ifBlank { "Connection to ${peer.alias} (${peer.ip}:${peer.port}) failed" }
        }
    }
}

/**
 * Routes private LAN IPv4 addresses (10.x.x.x, 192.168.x.x, 172.16-31.x.x) through the active
 * Wi-Fi Network's SocketFactory so Android doesn't misroute local transfers over cellular or VPN.
 */
private class WifiLanSocketFactory(private val appContext: Context) : SocketFactory() {
    private val defaultFactory: SocketFactory = getDefault()

    private fun pickFactory(host: String?): SocketFactory {
        if (host.isNullOrBlank() || host == "127.0.0.1" || host == "localhost") {
            return defaultFactory
        }
        val wifiNet = findActiveWifiNetwork() ?: return defaultFactory
        return wifiNet.socketFactory
    }

    private fun findActiveWifiNetwork(): Network? {
        return runCatching {
            val cm = appContext.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
                ?: return null
            @Suppress("DEPRECATION")
            cm.allNetworks.firstOrNull { network ->
                val caps = cm.getNetworkCapabilities(network)
                caps != null && caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)
            }
        }.getOrNull()
    }

    override fun createSocket(): Socket {
        return (findActiveWifiNetwork()?.socketFactory ?: defaultFactory).createSocket()
    }

    override fun createSocket(host: String?, port: Int): Socket {
        return try {
            pickFactory(host).createSocket(host, port)
        } catch (_: Exception) {
            defaultFactory.createSocket(host, port)
        }
    }

    override fun createSocket(host: String?, port: Int, localHost: InetAddress?, localPort: Int): Socket {
        return try {
            pickFactory(host).createSocket(host, port, localHost, localPort)
        } catch (_: Exception) {
            defaultFactory.createSocket(host, port, localHost, localPort)
        }
    }

    override fun createSocket(host: InetAddress?, port: Int): Socket {
        return try {
            pickFactory(host?.hostAddress).createSocket(host, port)
        } catch (_: Exception) {
            defaultFactory.createSocket(host, port)
        }
    }

    override fun createSocket(address: InetAddress?, port: Int, localAddress: InetAddress?, localPort: Int): Socket {
        return try {
            pickFactory(address?.hostAddress).createSocket(address, port, localAddress, localPort)
        } catch (_: Exception) {
            defaultFactory.createSocket(address, port, localAddress, localPort)
        }
    }
}
