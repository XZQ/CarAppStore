package com.xzq.appstore.data.datasource.remote

import com.xzq.appstore.core.downloader.DownloadSourcePolicy
import com.xzq.appstore.data.model.AppPlatform
import org.json.JSONArray
import org.json.JSONObject

/**
 * AppCatalogJsonParser 负责解析商店目录 JSON 文本。
 */
object AppCatalogJsonParser {
    /** 解析指定文本内容。 */
    fun parse(
        rawText: String,
        trustPolicy: AppCatalogTrustPolicy = AppCatalogTrustPolicy.STRICT,
    ): List<RemoteCatalogItem> {
        return parseResponse(rawText, trustPolicy).apps.map { it.toRemoteCatalogItem() }
    }

    /** 解析指定文本内容为目录响应。 */
    fun parseResponse(
        rawText: String,
        trustPolicy: AppCatalogTrustPolicy = AppCatalogTrustPolicy.STRICT,
    ): AppCatalogResponse {
        val root = JSONObject(rawText)
        val apps = requireNotNull(root.optJSONArray("apps")) { "目录 apps 必须是显式数组" }
        return AppCatalogResponse(
            apps = AppCatalogValidator.validate(
                List(apps.length()) { index -> parseItem(apps.getJSONObject(index)) },
                trustPolicy,
            ),
        )
    }

    /** 解析单个目录项。 */
    private fun parseItem(json: JSONObject): AppCatalogItemResponse {
        val appId = json.optString("appId")
        return AppCatalogItemResponse(
            appId = appId,
            packageName = json.optString("packageName"),
            supportedPlatforms = parseSupportedPlatforms(json),
            name = json.optString("name"),
            description = json.optString("description"),
            versionName = json.optString("versionName"),
            versionCode = json.optLong("versionCode", 0L),
            signerCertificateSha256 = parseSignerCertificateSha256(requireArray(json, "signerCertificateSha256")),
            category = json.optString("category"),
            editorialTag = json.optString("editorialTag"),
            iconText = json.optString("iconText", json.optString("name").take(1)),
            heroText = json.optString("heroText", json.optString("recommendedReason")),
            iconUrl = json.optString("iconUrl"),
            bannerUrl = json.optString("bannerUrl"),
            screenshotUrls = parseStringList(requireArray(json, "screenshotUrls")),
            recommendedReason = json.optString("recommendedReason"),
            searchKeywords = parseStringList(requireArray(json, "searchKeywords")),
            developerName = json.optString("developerName"),
            ratingText = json.optString("ratingText"),
            sizeText = json.optString("sizeText"),
            lastUpdatedText = json.optString("lastUpdatedText"),
            compatibilitySummary = json.optString("compatibilitySummary"),
            permissionsSummary = json.optString("permissionsSummary"),
            updateSummary = json.optString("updateSummary"),
            latestVersion = json.optString("latestVersion", json.optString("versionName")),
            apkUrl = json.optString("apkUrl"),
            checksumType = json.optString("checksumType").ifBlank { null },
            checksumValue = json.optString("checksumValue").ifBlank { null },
            sourcePolicy = parseSourcePolicy(json),
            listingState = parseListingState(json),
            rolloutPercent = json.optInt("rolloutPercent", 100),
            allowedChannels = parseStringList(requireArray(json, "allowedChannels")),
            blockedChannels = parseStringList(requireArray(json, "blockedChannels")),
            rollbackVersion = json.optString("rollbackVersion"),
            hasUpgrade = json.optBoolean("hasUpgrade"),
            changelog = json.optString("changelog"),
        )
    }

    /** 缺省字段返回 null；显式 null 或非数组属于无效目录。 */
    private fun requireArray(json: JSONObject, name: String): JSONArray? {
        if (!json.has(name)) {
            return null
        }
        return requireNotNull(json.optJSONArray(name)) { "$name 必须是显式数组" }
    }

    /** 把 JSON 数组转换成字符串列表，不将数字或布尔值强制转为字符串。 */
    private fun parseStringList(array: JSONArray?): List<String> {
        if (array == null) {
            return emptyList()
        }
        return List(array.length()) { index ->
            val value = array.get(index)
            require(value is String) { "数组元素必须是字符串" }
            value
        }.filter { it.isNotBlank() }
    }

    /**
     * 旧目录没有平台字段时保持 Android 兼容；显式字段中的未知平台会被忽略，
     * 且不会回退成 Android，避免旧客户端误下载未来平台的安装包。
     */
    private fun parseSupportedPlatforms(json: JSONObject): Set<AppPlatform> {
        if (!json.has("supportedPlatforms")) {
            return setOf(AppPlatform.ANDROID)
        }
        return parseStringList(requireArray(json, "supportedPlatforms"))
            .mapNotNull(AppPlatform::fromWireValue)
            .toSet()
    }

    /** 规范化证书摘要，避免大小写或重复值造成不一致。 */
    private fun parseSignerCertificateSha256(array: JSONArray?): List<String> {
        return parseStringList(array).map { it.trim().lowercase() }.distinct()
    }

    private fun parseSourcePolicy(json: JSONObject): DownloadSourcePolicy? {
        val raw = optionalString(json, "sourcePolicy")
        if (raw.isBlank()) {
            return null
        }
        return DownloadSourcePolicy.valueOf(raw.trim().uppercase())
    }

    private fun parseListingState(json: JSONObject): CatalogListingState {
        val raw = optionalString(json, "listingState")
        if (raw.isBlank()) {
            return CatalogListingState.ACTIVE
        }
        return CatalogListingState.valueOf(raw.trim().uppercase())
    }

    /** 缺省字段返回空字符串以保持旧目录兼容；显式错误类型不做强制转换。 */
    private fun optionalString(json: JSONObject, name: String): String {
        if (!json.has(name)) {
            return ""
        }
        val value = json.get(name)
        require(value is String) { "$name 必须是字符串" }
        return value
    }
}
