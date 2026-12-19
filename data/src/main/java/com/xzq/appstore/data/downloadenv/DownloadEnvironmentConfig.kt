package com.xzq.appstore.data.downloadenv

import com.xzq.appstore.core.downloader.DownloadSourcePolicy
import com.xzq.appstore.data.BuildConfig

enum class DownloadEnvironment {
    /** 开发环境。 */
    DEV,

    /** 测试环境。 */
    TEST,

    /** 生产环境。 */
    PROD,

    /** 本地模拟环境：目录与 APK 均来自本机静态服务器，用于离线/无后端联调。 */
    LOCAL_SIM,
}

data class DownloadEnvironmentConfig(
    /** 当前选中的下载环境。 */
    val environment: DownloadEnvironment = DownloadEnvironment.DEV,
    /** 当前环境下默认采用的下载源策略。 */
    val defaultSourcePolicy: DownloadSourcePolicy = DownloadSourcePolicy.FALLBACK_SIMULATED,
    /** 当前环境是否允许模拟下载源。 */
    val allowMockSource: Boolean = true,
    /** 当前环境是否允许直连下载源。 */
    val allowDirectHttp: Boolean = true,
    /** 当前环境下商店目录接口地址。 */
    val catalogEndpointUrl: String? = null,
    /** 当前环境下商店目录附加请求头。 */
    val catalogRequestHeaders: Map<String, String> = emptyMap(),
    /** 当前环境下 APK/CDN 下载附加请求头；目录下发签名 URL 时保持为空。 */
    val downloadRequestHeaders: Map<String, String> = emptyMap(),
    /** 当前环境下 APK 下载基地址，用于构造未显式配置应用的默认下载 URL。 */
    val downloadBaseUrl: String = "https://example.com",
    val runtimeCatalogAuthentication: Boolean = false,
    val runtimeDownloadAuthentication: Boolean = false,
) {
    companion object {
        /** 目录请求里标识客户端渠道的请求头；渠道参与灰度可见性判断，改名必须同步 AppRemoteDataSource。 */
        const val HEADER_CLIENT_CHANNEL = "X-Client-Channel"

        /** 目录请求里标识客户端平台的请求头。 */
        const val HEADER_CLIENT_PLATFORM = "X-Client-Platform"

        /** 根据下载环境生成对应的能力配置。 */
        fun forEnvironment(environment: DownloadEnvironment): DownloadEnvironmentConfig {
            return when (environment) {
                DownloadEnvironment.DEV -> DownloadEnvironmentConfig(
                    environment = environment,
                    defaultSourcePolicy = DownloadSourcePolicy.FALLBACK_SIMULATED,
                    allowMockSource = true,
                    allowDirectHttp = true,
                    catalogEndpointUrl = configuredCatalogUrl(BuildConfig.CARAPPSTORE_CATALOG_DEV_URL, null),
                    catalogRequestHeaders = configuredCatalogHeaders("carappstore-dev"),
                    downloadBaseUrl = configuredDownloadBaseUrl(BuildConfig.CARAPPSTORE_DOWNLOAD_DEV_BASE_URL, "https://example.com"),
                )

                DownloadEnvironment.TEST -> DownloadEnvironmentConfig(
                    environment = environment,
                    defaultSourcePolicy = DownloadSourcePolicy.DIRECT_HTTP,
                    allowMockSource = true,
                    allowDirectHttp = true,
                    catalogEndpointUrl = configuredCatalogUrl(
                        BuildConfig.CARAPPSTORE_CATALOG_TEST_URL,
                        "https://test.example.org/carappstore/catalog.json",
                    ),
                    catalogRequestHeaders = configuredCatalogHeaders("carappstore-test"),
                    downloadBaseUrl = configuredDownloadBaseUrl(
                        BuildConfig.CARAPPSTORE_DOWNLOAD_TEST_BASE_URL,
                        "https://test-download.example.org",
                    ),
                )

                DownloadEnvironment.PROD -> DownloadEnvironmentConfig(
                    environment = environment,
                    defaultSourcePolicy = DownloadSourcePolicy.DIRECT_HTTP,
                    allowMockSource = false,
                    allowDirectHttp = true,
                    catalogEndpointUrl = configuredCatalogUrl(BuildConfig.CARAPPSTORE_CATALOG_PROD_URL, null),
                    catalogRequestHeaders = configuredCatalogHeaders("carappstore-prod"),
                    // 固定下载凭证已废弃：APK 请求只携带运行时短期凭证，这里不注入任何静态请求头。
                    downloadBaseUrl = configuredDownloadBaseUrl(BuildConfig.CARAPPSTORE_DOWNLOAD_PROD_BASE_URL, ""),
                    runtimeCatalogAuthentication = BuildConfig.CARAPPSTORE_CATALOG_AUTH_MODE.trim().equals("RUNTIME", ignoreCase = true),
                    runtimeDownloadAuthentication = BuildConfig.CARAPPSTORE_DOWNLOAD_AUTH_MODE.trim().equals("RUNTIME", ignoreCase = true),
                )

                DownloadEnvironment.LOCAL_SIM -> DownloadEnvironmentConfig(
                    environment = environment,
                    defaultSourcePolicy = DownloadSourcePolicy.DIRECT_HTTP,
                    allowMockSource = true,
                    allowDirectHttp = true,
                    catalogEndpointUrl = "http://10.0.2.2:8080/catalog.json",
                    catalogRequestHeaders = configuredCatalogHeaders("carappstore-local"),
                    downloadBaseUrl = "http://10.0.2.2:8080",
                )
            }
        }

        private fun configuredCatalogUrl(configured: String, fallback: String?): String? {
            return configured.trim().ifBlank { fallback }
        }

        private fun configuredDownloadBaseUrl(configured: String, fallback: String): String {
            return configured.trim().trimEnd('/').ifBlank { fallback }
        }

        private fun configuredCatalogHeaders(channel: String): Map<String, String> {
            return mapOf(HEADER_CLIENT_CHANNEL to channel, HEADER_CLIENT_PLATFORM to "android")
        }
    }
}
