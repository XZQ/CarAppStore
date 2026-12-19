package com.xzq.appstore.data.datasource.remote

import org.json.JSONObject
import java.io.File
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption

/**
 * AppCatalogCacheMetadata 描述目录缓存关联的 HTTP 校验信息。
 */
data class AppCatalogCacheMetadata(
    /** 上次成功目录请求返回的 ETag。 */
    val eTag: String? = null,
    /** 上次成功目录请求返回的 Last-Modified。 */
    val lastModified: String? = null,
    /** 目录地址与实际配置请求头的摘要；不保存地址、灰度值或凭据原文。 */
    val requestFingerprint: String? = null,
    /** 缓存正文摘要，防止正文与校验信息分开写入后错配。 */
    val bodySha256: String? = null,
)

/**
 * AppCatalogCacheMetadataStore 负责读写目录缓存的校验元数据。
 */
object AppCatalogCacheMetadataStore {
    /** 从本地文件读取目录缓存元数据。 */
    fun read(file: File): AppCatalogCacheMetadata? {
        if (!file.exists()) {
            return null
        }
        val rawText = file.readText(Charsets.UTF_8)
        if (rawText.isBlank()) {
            return null
        }
        val json = JSONObject(rawText)
        return AppCatalogCacheMetadata(
            eTag = json.optString(KEY_ETAG).takeIf { it.isNotBlank() },
            lastModified = json.optString(KEY_LAST_MODIFIED).takeIf { it.isNotBlank() },
            requestFingerprint = json.optString(KEY_REQUEST_FINGERPRINT).takeIf { it.isNotBlank() },
            bodySha256 = json.optString(KEY_BODY_SHA256).takeIf { it.isNotBlank() },
        )
    }

    /**
     * 把目录缓存元数据原子写入本地文件。
     *
     * 与正文缓存的写法对齐：先写临时文件再同目录替换，中断写入最多留下可清理的临时文件，
     * 不会留下半截元数据让下一次启动把仍然有效的缓存正文判为失效。
     */
    fun write(file: File, metadata: AppCatalogCacheMetadata) {
        file.parentFile?.mkdirs()
        val json = JSONObject().apply {
            put(KEY_ETAG, metadata.eTag)
            put(KEY_LAST_MODIFIED, metadata.lastModified)
            put(KEY_REQUEST_FINGERPRINT, metadata.requestFingerprint)
            put(KEY_BODY_SHA256, metadata.bodySha256)
        }
        val temporaryFile = File(file.parentFile, file.name + TEMP_FILE_SUFFIX)
        try {
            temporaryFile.writeText(json.toString(), Charsets.UTF_8)
            try {
                Files.move(temporaryFile.toPath(), file.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
            } catch (_: AtomicMoveNotSupportedException) {
                Files.move(temporaryFile.toPath(), file.toPath(), StandardCopyOption.REPLACE_EXISTING)
            }
        } finally {
            Files.deleteIfExists(temporaryFile.toPath())
        }
    }

    private const val TEMP_FILE_SUFFIX = ".tmp"

    private const val KEY_ETAG = "etag"
    private const val KEY_LAST_MODIFIED = "lastModified"
    private const val KEY_REQUEST_FINGERPRINT = "requestFingerprint"
    private const val KEY_BODY_SHA256 = "bodySha256"
}
