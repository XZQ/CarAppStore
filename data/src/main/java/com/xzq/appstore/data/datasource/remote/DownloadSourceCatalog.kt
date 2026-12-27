package com.xzq.appstore.data.datasource.remote

import com.xzq.appstore.core.downloader.DownloadSourcePolicy
import com.xzq.appstore.data.downloadenv.DownloadEnvironmentConfig

data class DownloadSourceEntry(
    /** 稳定的应用标识。 */
    val appId: String,
    /** 当前应用使用的下载地址。 */
    val apkUrl: String,
    /** 文件校验使用的可选算法。 */
    val checksumType: String? = null,
    /** 文件校验使用的可选校验值。 */
    val checksumValue: String? = null,
    /** 当前环境下该应用优先采用的下载源策略。 */
    val sourcePolicy: DownloadSourcePolicy = DownloadSourcePolicy.FALLBACK_SIMULATED,
)

class DownloadSourceCatalog(
    /** 当前生效的环境配置，包含下载基地址和环境标识。 */
    private val config: DownloadEnvironmentConfig,
) {
    /** 读取指定应用在当前环境下的默认下载源配置，地址与策略统一从环境配置派生。 */
    fun get(appId: String): DownloadSourceEntry = DownloadSourceEntry(
        appId = appId,
        apkUrl = buildApkUrl("$appId.apk"),
        checksumType = "SHA-256",
        sourcePolicy = config.defaultSourcePolicy,
    )

    /** 使用已配置的下载基地址生成 APK URL；生产地址缺失时保持为空并由下载链拒绝。 */
    private fun buildApkUrl(fileName: String): String = config.downloadBaseUrl.trimEnd('/').takeIf { it.isNotBlank() }?.let { "$it/$fileName" }.orEmpty()
}
