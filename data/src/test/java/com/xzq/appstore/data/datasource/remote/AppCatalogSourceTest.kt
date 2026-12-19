package com.xzq.appstore.data.datasource.remote

import com.xzq.appstore.common.grayscale.GrayscaleHeaderStore
import com.xzq.appstore.core.logger.AppLogger
import com.xzq.appstore.data.model.AppDetail
import com.xzq.appstore.data.model.AppInfo
import com.xzq.appstore.data.model.UpgradeInfo
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.io.File
import java.nio.file.Files

class AppCatalogSourceTest {

    @Test
    fun `load 未配置灰度提供者时不注入灰度请求头`() = runBlocking {
        val workDir = Files.createTempDirectory("catalog-source-default-grayscale").toFile()
        val httpClient = RecordingHttpClient(AppCatalogHttpResponse(statusCode = 200, body = TEST_HTTP_RESPONSE))
        val source = ResilientAppCatalogSource(
            loader = FakeCatalogLoader(parsedCatalog = listOf(TEST_ITEM)),
            endpointUrl = "https://example.com/catalog.json",
            requestHeaders = mapOf("X-Client-Channel" to "carappstore-test"),
            httpClient = httpClient,
            cacheFile = File(workDir, "catalog.json"),
            cacheMetadataFile = File(workDir, "catalog.meta.json"),
            fallbackSource = FakeCatalogSource(listOf(FALLBACK_ITEM)),
            logger = QuietLogger(),
        )

        source.load()

        assertEquals("carappstore-test", httpClient.lastRequest?.headers?.get("X-Client-Channel"))
        assertNull(httpClient.lastRequest?.headers?.get(GrayscaleHeaderStore.HEADER_NAME))
    }

    @Test
    fun `load 在 HTTP 成功时返回远端目录并写入缓存`() = runBlocking {
        val workDir = Files.createTempDirectory("catalog-source-http").toFile()
        val cacheFile = File(workDir, "catalog.json")
        val source = ResilientAppCatalogSource(
            loader = FakeCatalogLoader(parsedCatalog = listOf(TEST_ITEM)),
            endpointUrl = "https://example.com/catalog.json",
            requestHeaders = emptyMap(),
            httpClient = FakeHttpClient(
                AppCatalogHttpResponse(statusCode = 200, body = TEST_HTTP_RESPONSE, eTag = "etag-v1", lastModified = "Fri, 11 Apr 2026 09:00:00 GMT")
            ),
            cacheFile = cacheFile,
            cacheMetadataFile = File(workDir, "catalog.meta.json"),
            fallbackSource = FakeCatalogSource(listOf(FALLBACK_ITEM)),
            logger = QuietLogger(),
        )

        val result = source.load()

        assertEquals(listOf(TEST_ITEM), result)
        assertEquals(TEST_HTTP_RESPONSE, cacheFile.readText(Charsets.UTF_8))
    }

    @Test
    fun `load 在 HTTP 失败时回退到缓存`() = runBlocking {
        val workDir = Files.createTempDirectory("catalog-source-cache").toFile()
        val cacheFile = File(workDir, "catalog.json").apply {
            writeText(TEST_CACHE_RESPONSE, Charsets.UTF_8)
        }
        val source = ResilientAppCatalogSource(
            loader = FakeCatalogLoader(parsedCatalogByText = mapOf(TEST_CACHE_RESPONSE to listOf(CACHE_ITEM))),
            endpointUrl = "https://example.com/catalog.json",
            requestHeaders = emptyMap(),
            httpClient = FailingHttpClient(),
            cacheFile = cacheFile,
            cacheMetadataFile = File(workDir, "catalog.meta.json").apply {
                AppCatalogCacheMetadataStore.write(this, metadataFor(TEST_CACHE_RESPONSE))
            },
            fallbackSource = FakeCatalogSource(listOf(FALLBACK_ITEM)),
            logger = QuietLogger(),
        )

        val result = source.load()

        assertEquals(listOf(CACHE_ITEM), result)
    }

    @Test
    fun `load 在 HTTP 和缓存都失败时回退到资源目录`() = runBlocking {
        val workDir = Files.createTempDirectory("catalog-source-fallback").toFile()
        val cacheFile = File(workDir, "catalog.json").apply {
            writeText("broken-cache", Charsets.UTF_8)
        }
        val source = ResilientAppCatalogSource(
            loader = FakeCatalogLoader(),
            endpointUrl = "https://example.com/catalog.json",
            requestHeaders = emptyMap(),
            httpClient = FailingHttpClient(),
            cacheFile = cacheFile,
            cacheMetadataFile = File(workDir, "catalog.meta.json"),
            fallbackSource = FakeCatalogSource(listOf(FALLBACK_ITEM)),
            logger = QuietLogger(),
        )

        val result = source.load()

        assertEquals(listOf(FALLBACK_ITEM), result)
    }

    @Test
    fun `load 在 304 时复用缓存并携带条件请求头`() = runBlocking {
        val workDir = Files.createTempDirectory("catalog-source-not-modified").toFile()
        val cacheFile = File(workDir, "catalog.json").apply {
            writeText(TEST_CACHE_RESPONSE, Charsets.UTF_8)
        }
        val cacheMetadataFile = File(workDir, "catalog.meta.json").apply {
            AppCatalogCacheMetadataStore.write(this, metadataFor(TEST_CACHE_RESPONSE, mapOf("X-Client-Channel" to "carappstore-test")))
        }
        val httpClient = RecordingHttpClient(AppCatalogHttpResponse(statusCode = 304, notModified = true, eTag = "etag-v2"))
        val source = ResilientAppCatalogSource(
            loader = FakeCatalogLoader(parsedCatalogByText = mapOf(TEST_CACHE_RESPONSE to listOf(CACHE_ITEM))),
            endpointUrl = "https://example.com/catalog.json",
            requestHeaders = mapOf("X-Client-Channel" to "carappstore-test"),
            httpClient = httpClient,
            cacheFile = cacheFile,
            cacheMetadataFile = cacheMetadataFile,
            fallbackSource = FakeCatalogSource(listOf(FALLBACK_ITEM)),
            logger = QuietLogger(),
        )

        val bodyLastModified = cacheFile.lastModified()
        val result = source.load()

        assertEquals(listOf(CACHE_ITEM), result)
        assertEquals("etag-v1", httpClient.lastRequest?.eTag)
        assertEquals("Fri, 11 Apr 2026 09:00:00 GMT", httpClient.lastRequest?.lastModified)
        assertEquals("carappstore-test", httpClient.lastRequest?.headers?.get("X-Client-Channel"))
        // 304 带回的新校验值只写进元数据；正文原样保留（修改时间不变），也不留下临时文件。
        assertEquals("etag-v2", AppCatalogCacheMetadataStore.read(cacheMetadataFile)?.eTag)
        assertEquals(TEST_CACHE_RESPONSE, cacheFile.readText(Charsets.UTF_8))
        assertEquals("304 不得重写正文", bodyLastModified, cacheFile.lastModified())
        assertEquals(listOf("catalog.json", "catalog.meta.json"), workDir.list()!!.sorted())
    }

    private class FakeCatalogLoader(
        /** 默认解析结果。 */
        private val parsedCatalog: List<RemoteCatalogItem> = emptyList(),
        /** 按原始文本返回的解析结果。 */
        private val parsedCatalogByText: Map<String, List<RemoteCatalogItem>> = emptyMap(),
    ) : AppCatalogLoader {
        override fun loadFromResource(): List<RemoteCatalogItem> = parsedCatalog

        override fun parse(rawText: String): List<RemoteCatalogItem> {
            return parsedCatalogByText[rawText] ?: parsedCatalog.takeIf { rawText == TEST_HTTP_RESPONSE } ?: error("unexpected raw text: $rawText")
        }
    }

    private class FakeCatalogSource(
        /** 兜底目录结果。 */
        private val catalog: List<RemoteCatalogItem>,
    ) : AppCatalogSource {
        override suspend fun load(): List<RemoteCatalogItem> = catalog
    }

    private class FakeHttpClient(
        /** 固定返回的目录响应。 */
        private val response: AppCatalogHttpResponse,
    ) : AppCatalogHttpClient {
        override suspend fun fetch(request: AppCatalogHttpRequest): AppCatalogHttpResponse = response
    }

    private class FailingHttpClient : AppCatalogHttpClient {
        override suspend fun fetch(request: AppCatalogHttpRequest): AppCatalogHttpResponse = error("http unavailable")
    }

    private class RecordingHttpClient(
        /** 固定返回的目录响应。 */
        private val response: AppCatalogHttpResponse,
    ) : AppCatalogHttpClient {
        /** 最近一次收到的请求。 */
        var lastRequest: AppCatalogHttpRequest? = null

        override suspend fun fetch(request: AppCatalogHttpRequest): AppCatalogHttpResponse {
            lastRequest = request
            return response
        }
    }

    private class QuietLogger : AppLogger() {
        override fun d(tag: String, message: String) = Unit
    }

    private companion object {
        /** HTTP 返回的目录文本。 */
        const val TEST_HTTP_RESPONSE = "remote-catalog"

        /** 缓存中的目录文本。 */
        const val TEST_CACHE_RESPONSE = "cache-catalog"

        /** HTTP 目录项。 */
        val TEST_ITEM = createItem("remote.app", "Remote App")

        /** 缓存目录项。 */
        val CACHE_ITEM = createItem("cache.app", "Cache App")

        /** 资源兜底目录项。 */
        val FALLBACK_ITEM = createItem("fallback.app", "Fallback App")

        /** 构造测试目录项。 */
        fun createItem(appId: String, name: String): RemoteCatalogItem {
            return RemoteCatalogItem(
                appId = appId,
                appInfo = AppInfo(appId = appId, packageName = "com.nio.$appId", name = name, description = "$name description", versionName = "1.0.0"),
                appDetail = AppDetail(
                    appId = appId,
                    packageName = "com.nio.$appId",
                    name = name,
                    description = "$name detail",
                    versionName = "1.0.0",
                    apkUrl = "",
                ),
                upgradeInfo = UpgradeInfo(appId = appId, latestVersion = "1.0.1", apkUrl = "", hasUpgrade = true),
            )
        }

        fun metadataFor(body: String, headers: Map<String, String> = emptyMap()): AppCatalogCacheMetadata = AppCatalogCacheMetadata(
            eTag = "etag-v1",
            lastModified = "Fri, 11 Apr 2026 09:00:00 GMT",
            requestFingerprint = AppCatalogCacheIdentity.requestFingerprint(AppCatalogHttpRequest("https://example.com/catalog.json", headers)),
            bodySha256 = AppCatalogCacheIdentity.bodySha256(body),
        )
    }
}
