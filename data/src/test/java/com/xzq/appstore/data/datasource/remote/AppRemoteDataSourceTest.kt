package com.xzq.appstore.data.datasource.remote

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.xzq.appstore.common.grayscale.GrayscaleHeaderStore
import com.xzq.appstore.data.downloadenv.DownloadEnvironmentConfig
import com.xzq.appstore.data.model.AppInfo
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.IOException

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class AppRemoteDataSourceTest {
    @Test
    fun `单调时钟回退时目录缓存会失效并重新加载`() = runTest {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val httpClient = SequencedCatalogHttpClient(
            listOf(catalogJson("Catalog A"), catalogJson("Catalog B")),
        )
        var nowNanos = 1_000_000_000L
        val source = AppRemoteDataSource(
            context = context,
            sourceCatalog = DownloadSourceCatalog(DownloadEnvironmentConfig()),
            catalogEndpointUrl = "https://catalog.example.com/catalog.json",
            httpClient = httpClient,
            monotonicClockNanos = { nowNanos },
        )

        assertEquals("Catalog A", source.getHomeApps().single().name)
        nowNanos -= 1L
        assertEquals("Catalog B", source.getHomeApps().single().name)
        assertEquals(2, httpClient.fetchCount)
    }

    @Test
    fun `灰度分组切换后立即失效目录内存缓存`() = runTest {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val httpClient = SequencedCatalogHttpClient(
            listOf(catalogJson("Catalog A"), catalogJson("Catalog B")),
        )
        val source = AppRemoteDataSource(
            context = context,
            sourceCatalog = DownloadSourceCatalog(DownloadEnvironmentConfig()),
            catalogEndpointUrl = "https://catalog.example.com/catalog.json",
            httpClient = httpClient,
            monotonicClockNanos = { 1_000_000_000L },
        )
        GrayscaleHeaderStore.save(context, enabled = true, tag = "group-a")
        assertEquals("Catalog A", source.getHomeApps().single().name)

        // 同一时钟、同一 TTL 窗口内切换灰度分组：必须重新请求，不能复用旧目录。
        GrayscaleHeaderStore.save(context, enabled = true, tag = "group-b")
        assertEquals("Catalog B", source.getHomeApps().single().name)
        assertEquals(2, httpClient.fetchCount)
    }

    @Test
    fun `失败回退目录只做短期合流而不是固定缓存 30 秒`() = runTest {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val httpClient = FlakyCatalogHttpClient(failures = 1, body = catalogJson("Catalog B"))
        var nowNanos = 1_000_000_000L
        val source = AppRemoteDataSource(
            context = context,
            sourceCatalog = DownloadSourceCatalog(DownloadEnvironmentConfig()),
            catalogEndpointUrl = "https://catalog.example.com/catalog.json",
            httpClient = httpClient,
            monotonicClockNanos = { nowNanos },
        )

        source.getHomeApps()
        assertEquals(1, httpClient.fetchCount)

        // 降级结果在 3s 内仍可用于合并同一屏的并发查询。
        nowNanos += 1_000_000_000L
        source.getHomeApps()
        assertEquals(1, httpClient.fetchCount)

        // 超过降级 TTL 后网络已恢复：必须重新请求远端，而不是继续返回兜底目录。
        nowNanos += 3_000_000_000L
        assertEquals("Catalog B", source.getHomeApps().single().name)
        assertEquals(2, httpClient.fetchCount)
    }

    @Test
    fun `降级目录的 TTL 从加载结束时刻起算`() = runTest {
        val context = ApplicationProvider.getApplicationContext<Context>()
        var nowNanos = 1_000_000_000L
        // 请求要等满连接超时才失败，期间时钟已经走过降级 TTL 的时长。
        val httpClient = FlakyCatalogHttpClient(failures = 1, body = catalogJson("Catalog B"), onFetch = {
            nowNanos += 8_000_000_000L
        })
        val source = AppRemoteDataSource(
            context = context,
            sourceCatalog = DownloadSourceCatalog(DownloadEnvironmentConfig()),
            catalogEndpointUrl = "https://catalog.example.com/catalog.json",
            httpClient = httpClient,
            monotonicClockNanos = { nowNanos },
        )

        source.getHomeApps()
        assertEquals(1, httpClient.fetchCount)

        // 降级结果必须从返回时刻起享受完整的短 TTL，否则同一屏的后续查询会各自再等一次超时。
        nowNanos += 1_000_000_000L
        source.getHomeApps()
        assertEquals(1, httpClient.fetchCount)
    }

    @Test
    fun `并发目录请求共享一次网络加载`() = runTest {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val httpClient = GatedCatalogHttpClient()
        val source = AppRemoteDataSource(
            context = context,
            sourceCatalog = DownloadSourceCatalog(DownloadEnvironmentConfig()),
            catalogEndpointUrl = "https://catalog.example.com/catalog.json",
            httpClient = httpClient,
            monotonicClockNanos = { 1_000_000_000L },
        )

        val first = launch { source.getHomeApps() }
        httpClient.started.await()
        val second = launch { source.getHomeApps() }
        runCurrent()

        // 第二个调用者必须加入同一次加载，而不是各自发起网络请求。
        assertEquals(1, httpClient.fetchCount)
        httpClient.release.complete(Unit)
        first.join()
        second.join()
        assertEquals("Shared Catalog", source.getHomeApps().single().name)
        assertEquals(1, httpClient.fetchCount)
    }

    @Test
    fun `加载者被取消后等待者接管重新加载`() = runTest {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val httpClient = RelayCatalogHttpClient()
        val source = AppRemoteDataSource(
            context = context,
            sourceCatalog = DownloadSourceCatalog(DownloadEnvironmentConfig()),
            catalogEndpointUrl = "https://catalog.example.com/catalog.json",
            httpClient = httpClient,
            monotonicClockNanos = { 1_000_000_000L },
        )
        val waiterResult = CompletableDeferred<List<AppInfo>>()

        val loader = launch { source.getHomeApps() }
        httpClient.firstStarted.await()
        val waiter = launch { waiterResult.complete(source.getHomeApps()) }
        runCurrent()
        assertEquals(1, httpClient.fetchCount)

        loader.cancelAndJoin()

        // 加载者中断后等待者必须重新发起加载并拿到结果，而不是悬挂等待。
        httpClient.secondStarted.await()
        waiter.join()
        assertEquals("Catalog B", waiterResult.await().single().name)
        assertEquals(2, httpClient.fetchCount)
    }

    /** 首次请求挂起直到放行，用于验证并发共享一次加载。 */
    private class GatedCatalogHttpClient : AppCatalogHttpClient {
        val started = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        var fetchCount: Int = 0
            private set

        override suspend fun fetch(request: AppCatalogHttpRequest): AppCatalogHttpResponse {
            fetchCount += 1
            started.complete(Unit)
            release.await()
            return AppCatalogHttpResponse(statusCode = 200, body = catalogJson("Shared Catalog"))
        }
    }

    /** 首次请求挂起直到被取消，第二次立即返回，用于验证等待者接管。 */
    private class RelayCatalogHttpClient : AppCatalogHttpClient {
        val firstStarted = CompletableDeferred<Unit>()
        val secondStarted = CompletableDeferred<Unit>()
        var fetchCount: Int = 0
            private set

        override suspend fun fetch(request: AppCatalogHttpRequest): AppCatalogHttpResponse {
            fetchCount += 1
            return if (fetchCount == 1) {
                firstStarted.complete(Unit)
                awaitCancellation()
            } else {
                secondStarted.complete(Unit)
                AppCatalogHttpResponse(statusCode = 200, body = catalogJson("Catalog B"))
            }
        }
    }

    private class FlakyCatalogHttpClient(
        private val failures: Int,
        private val body: String,
        /** 每次发起请求时的附加动作，用于推进测试时钟。 */
        private val onFetch: () -> Unit = {},
    ) : AppCatalogHttpClient {
        /** 实际发起的目录请求次数。 */
        var fetchCount: Int = 0
            private set

        override suspend fun fetch(request: AppCatalogHttpRequest): AppCatalogHttpResponse {
            fetchCount += 1
            onFetch()
            if (fetchCount <= failures) {
                throw IOException("catalog endpoint unavailable")
            }
            return AppCatalogHttpResponse(statusCode = 200, body = body)
        }
    }

    private class SequencedCatalogHttpClient(bodies: List<String>) : AppCatalogHttpClient {
        private val responseBodies = bodies.iterator()

        /** 实际发起的目录请求次数。 */
        var fetchCount: Int = 0
            private set

        override suspend fun fetch(request: AppCatalogHttpRequest): AppCatalogHttpResponse {
            fetchCount += 1
            return AppCatalogHttpResponse(statusCode = 200, body = responseBodies.next())
        }
    }

    private companion object {
        fun catalogJson(name: String): String = """
            {
              "apps": [
                {
                  "appId": "test_app",
                  "packageName": "com.example.test",
                  "name": "$name",
                  "versionName": "1.0.0",
                  "versionCode": 1,
                  "signerCertificateSha256": ["AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA"]
                }
              ]
            }
        """.trimIndent()
    }
}
