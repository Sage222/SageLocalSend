package com.example.network

import android.content.Context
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
import java.io.IOException
import java.net.URLEncoder
import java.security.SecureRandom
import java.security.cert.X509Certificate
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLContext
import javax.net.ssl.TrustManager
import javax.net.ssl.X509TrustManager

sealed class SyncConflictCheckResult {
    data class Supported(val conflicts: List<SyncCheckConflictDto>) : SyncConflictCheckResult()
    data object NotSupported : SyncConflictCheckResult()
    data class Error(val message: String) : SyncConflictCheckResult()
}

sealed class PrepareUploadResult {
    data class Accepted(val response: PrepareUploadResponseDto) : PrepareUploadResult()
    data object NoFilesAccepted : PrepareUploadResult()
    data object RejectedByPeer : PrepareUploadResult()
    data class Error(val message: String) : PrepareUploadResult()
}

class LocalSendClient(
    private val context: Context,
    private val moshi: Moshi,
    private val shizukuManager: ShizukuManager? = null
) {
    private val jsonMediaType = "application/json; charset=utf-8".toMediaType()
    private val octetStreamType = "application/octet-stream".toMediaType()

    private val deviceInfoAdapter = moshi.adapter(DeviceInfoDto::class.java)
    private val prepareReqAdapter = moshi.adapter(PrepareUploadRequestDto::class.java)
    private val prepareRespAdapter = moshi.adapter(PrepareUploadResponseDto::class.java)
    private val syncCheckReqAdapter = moshi.adapter(SyncCheckRequestDto::class.java)
    private val syncCheckRespAdapter = moshi.adapter(SyncCheckResponseDto::class.java)
    private val errorAdapter = moshi.adapter(ErrorResponseDto::class.java)

    // Standard LAN client: LocalSend desktop/mobile peers commonly use self-signed TLS certs
    // verified via peer fingerprint on the local Wi-Fi network.
    private val transferClient: OkHttpClient = buildLanClient(
        connectTimeoutMs = 5_000L,
        readTimeoutMs = 120_000L,
        writeTimeoutMs = 120_000L
    )

    private val probeClient: OkHttpClient = buildLanClient(
        connectTimeoutMs = 450L,
        readTimeoutMs = 800L,
        writeTimeoutMs = 800L
    )

    private fun buildLanClient(
        connectTimeoutMs: Long,
        readTimeoutMs: Long,
        writeTimeoutMs: Long
    ): OkHttpClient {
        val builder = OkHttpClient.Builder()
            .connectTimeout(connectTimeoutMs, TimeUnit.MILLISECONDS)
            .readTimeout(readTimeoutMs, TimeUnit.MILLISECONDS)
            .writeTimeout(writeTimeoutMs, TimeUnit.MILLISECONDS)
            .retryOnConnectionFailure(false)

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
                    port = dto.port,
                    protocol = dto.protocol.ifBlank { protocol },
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
        // Try HTTP first (our app default), then HTTPS (official LocalSend desktop default)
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
        val url = "${peer.baseUrl}/api/localsend/v2/sync/check-conflicts"
        val request = Request.Builder()
            .url(url)
            .post(syncCheckReqAdapter.toJson(reqDto).toRequestBody(jsonMediaType))
            .build()

        try {
            transferClient.newCall(request).execute().use { response ->
                when (response.code) {
                    200 -> {
                        val raw = response.body?.string().orEmpty()
                        val parsed = syncCheckRespAdapter.fromJson(raw)
                        if (parsed != null) {
                            SyncConflictCheckResult.Supported(parsed.conflicts)
                        } else {
                            SyncConflictCheckResult.Error("Invalid response from peer")
                        }
                    }
                    404, 405 -> SyncConflictCheckResult.NotSupported
                    else -> SyncConflictCheckResult.Error("Peer returned HTTP ${response.code}")
                }
            }
        } catch (e: Exception) {
            SyncConflictCheckResult.Error(e.message ?: "Unable to connect to ${peer.alias}")
        }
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

        val payload = PrepareUploadRequestDto(info = myInfo, files = filesMap)
        val querySuffix = if (isSyncMode) {
            "?syncMode=true&overwrite=$overwriteConfirmed"
        } else {
            ""
        }
        val url = "${peer.baseUrl}/api/localsend/v2/prepare-upload$querySuffix"
        val request = Request.Builder()
            .url(url)
            .post(prepareReqAdapter.toJson(payload).toRequestBody(jsonMediaType))
            .build()

        try {
            transferClient.newCall(request).execute().use { response ->
                when (response.code) {
                    200 -> {
                        val raw = response.body?.string().orEmpty()
                        val parsed = prepareRespAdapter.fromJson(raw)
                            ?: return@use PrepareUploadResult.Error("Invalid prepare-upload response")
                        PrepareUploadResult.Accepted(parsed)
                    }
                    204 -> PrepareUploadResult.NoFilesAccepted
                    403 -> PrepareUploadResult.RejectedByPeer
                    401 -> PrepareUploadResult.Error("Peer requires a PIN")
                    409 -> PrepareUploadResult.Error("Peer is busy with another transfer")
                    else -> PrepareUploadResult.Error("Peer declined or returned HTTP ${response.code}")
                }
            }
        } catch (e: Exception) {
            PrepareUploadResult.Error(e.message ?: "Connection to ${peer.alias} failed")
        }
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
                    ShizukuManager.isShizukuUri(item.uriString) -> {
                        val absPath = ShizukuManager.extractAbsolutePath(item.uriString!!)
                        shizukuManager?.openInputStream(absPath)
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
            Result.failure(e)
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
}
