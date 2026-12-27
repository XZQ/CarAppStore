package com.xzq.appstore.data.downloadenv

import com.xzq.appstore.core.downloader.DownloadSourcePolicy
import com.xzq.appstore.data.datasource.remote.DownloadSourceCatalog
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * DownloadEnvironmentConfigTest 验证生产配置不会静默回退到示例或本地模拟地址。
 */
class DownloadEnvironmentConfigTest {
    /** 未注入生产变量时不再生成 example 域名。 */
    @Test
    fun `production config never falls back to example endpoints`() {
        val config = DownloadEnvironmentConfig.forEnvironment(DownloadEnvironment.PROD)

        assertFalse(config.catalogEndpointUrl.orEmpty().contains("example", ignoreCase = true))
        assertFalse(config.downloadBaseUrl.contains("example", ignoreCase = true))
        assertEquals("android", config.catalogRequestHeaders["X-Client-Platform"])
        if (config.catalogEndpointUrl.isNullOrBlank()) {
            assertNull(config.catalogEndpointUrl)
        }
    }

    /** 下载基地址为空时不拼出可被误认为有效地址的相对路径。 */
    @Test
    fun `catalog keeps apk url empty when production base url is missing`() {
        val config = DownloadEnvironmentConfig(
            environment = DownloadEnvironment.PROD,
            defaultSourcePolicy = DownloadSourcePolicy.DIRECT_HTTP,
            allowMockSource = false,
            downloadBaseUrl = "",
        )

        assertEquals("", DownloadSourceCatalog(config).get("sample_app").apkUrl)
    }

    /** 下载源目录不再对历史演示 appId 做硬编码特判，统一从环境默认策略派生。 */
    @Test
    fun `catalog derives source policy uniformly from environment config`() {
        val config = DownloadEnvironmentConfig(
            environment = DownloadEnvironment.LOCAL_SIM,
            defaultSourcePolicy = DownloadSourcePolicy.DIRECT_HTTP,
            allowMockSource = true,
            downloadBaseUrl = "http://10.0.2.2:8080",
        )

        val entry = DownloadSourceCatalog(config).get("qq_music")
        assertEquals("http://10.0.2.2:8080/qq_music.apk", entry.apkUrl)
        assertEquals(DownloadSourcePolicy.DIRECT_HTTP, entry.sourcePolicy)
    }
}
