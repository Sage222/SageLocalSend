package com.example.data.model

import com.squareup.moshi.Json
import com.squareup.moshi.JsonClass

@JsonClass(generateAdapter = true)
data class DeviceInfoDto(
    @Json(name = "alias") val alias: String,
    @Json(name = "version") val version: String = "2.1",
    @Json(name = "deviceModel") val deviceModel: String? = null,
    @Json(name = "deviceType") val deviceType: String = "mobile",
    @Json(name = "fingerprint") val fingerprint: String,
    @Json(name = "port") val port: Int = 53317,
    @Json(name = "protocol") val protocol: String = "http",
    @Json(name = "download") val download: Boolean = false,
    @Json(name = "announce") val announce: Boolean? = null
)

@JsonClass(generateAdapter = true)
data class FileMetadataExtraDto(
    @Json(name = "modified") val modified: String? = null,
    @Json(name = "accessed") val accessed: String? = null
)

@JsonClass(generateAdapter = true)
data class FileMetadataDto(
    @Json(name = "id") val id: String,
    @Json(name = "fileName") val fileName: String,
    @Json(name = "size") val size: Long,
    @Json(name = "fileType") val fileType: String,
    @Json(name = "sha256") val sha256: String? = null,
    @Json(name = "preview") val preview: String? = null,
    @Json(name = "metadata") val metadata: FileMetadataExtraDto? = null
)

@JsonClass(generateAdapter = true)
data class PrepareUploadRequestDto(
    @Json(name = "info") val info: DeviceInfoDto,
    @Json(name = "files") val files: Map<String, FileMetadataDto>
)

@JsonClass(generateAdapter = true)
data class PrepareUploadResponseDto(
    @Json(name = "sessionId") val sessionId: String,
    @Json(name = "files") val files: Map<String, String>
)

@JsonClass(generateAdapter = true)
data class SyncCheckFileItemDto(
    @Json(name = "id") val id: String,
    @Json(name = "relativePath") val relativePath: String,
    @Json(name = "size") val size: Long,
    @Json(name = "lastModified") val lastModified: Long = 0L
)

@JsonClass(generateAdapter = true)
data class SyncCheckRequestDto(
    @Json(name = "files") val files: List<SyncCheckFileItemDto>
)

@JsonClass(generateAdapter = true)
data class SyncCheckConflictDto(
    @Json(name = "id") val id: String,
    @Json(name = "relativePath") val relativePath: String,
    @Json(name = "remoteSize") val remoteSize: Long,
    @Json(name = "remoteLastModified") val remoteLastModified: Long = 0L
)

@JsonClass(generateAdapter = true)
data class SyncCheckResponseDto(
    @Json(name = "conflicts") val conflicts: List<SyncCheckConflictDto>
)

@JsonClass(generateAdapter = true)
data class ErrorResponseDto(
    @Json(name = "message") val message: String
)

data class PeerDevice(
    val fingerprint: String,
    val alias: String,
    val deviceModel: String?,
    val deviceType: String,
    val ip: String,
    val port: Int,
    val protocol: String,
    val lastSeenMs: Long = System.currentTimeMillis(),
    val isFavorite: Boolean = false
) {
    val baseUrl: String
        get() = "$protocol://$ip:$port"
}
