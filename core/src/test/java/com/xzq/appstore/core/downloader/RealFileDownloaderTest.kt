package com.xzq.appstore.core.downloader

import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.json.JSONObject
import java.io.BufferedReader
import java.io.File
import java.io.IOException
import java.io.OutputStream
import java.net.ServerSocket
import java.net.Socket
import java.nio.file.Files
import java.security.MessageDigest
import java.util.Collections
import java.util.concurrent.atomic.AtomicBoolean

class RealFileDownloaderTest {
    @Test
    fun `every HTTP request resolves current runtime headers`() = runBlocking {
        val calls = java.util.concurrent.atomic.AtomicInteger()
        TestFixture(0, 0, ByteArray(TEST_TOTAL_BYTES.toInt()), requestHeadersProvider = {
            mapOf("X-Test-Runtime" to "test-only-${calls.incrementAndGet()}")
        }).use { fixture ->
            val events = mutableListOf<DownloadEvent>()
            fixture.downloader.download(fixture.request, DownloadExecutionControl()) { events += it }
            assertTrue(events.last() is DownloadEvent.Completed)
            val observed = fixture.server.receivedHeaderValues("X-Test-Runtime")
            assertTrue(observed.size >= 2)
            assertEquals(observed.size, observed.toSet().size)
        }
    }

    @Test
    fun `携带鉴权头时同源重定向被跟随且逐跳重新携带凭证`() = runBlocking {
        // 使用中性自定义头，避免 JDK HttpURLConnection 对 Authorization 的特殊处理影响断言。
        TestFixture(0, 0, ByteArray(TEST_TOTAL_BYTES.toInt()), requestHeaders = mapOf("X-Test-Download-Proof" to "Bearer test-token")).use { fixture ->
            fixture.server.redirectPathToLocation = "/demo.apk" to fixture.server.urlForPath("/final.apk")
            val events = mutableListOf<DownloadEvent>()
            fixture.downloader.download(fixture.request, DownloadExecutionControl()) { events += it }
            assertTrue("expected download to complete after same-origin redirect, got $events", events.last() is DownloadEvent.Completed)
            val authHeaders = fixture.server.receivedHeaderValues("X-Test-Download-Proof")
            assertTrue("credential must be attached on the original request and every redirect hop", authHeaders.size >= 2)
            assertTrue(authHeaders.all { it == "Bearer test-token" })
        }
    }

    @Test
    fun `跨 origin 重定向不会转发短期凭证`() = runBlocking {
        TestFixture(0, 0, ByteArray(TEST_TOTAL_BYTES.toInt()), requestHeadersProvider = { url ->
            if (url.contains("127.0.0.1")) {
                mapOf("X-Test-Scoped-Token" to "Bearer scoped-token")
            } else {
                throw IOException("Request origin is not authorized")
            }
        }).use { fixture ->
            fixture.server.redirectPathToLocation = "/demo.apk" to "http://10.255.255.1:1/evil.apk"
            val events = mutableListOf<DownloadEvent>()
            fixture.downloader.download(fixture.request, DownloadExecutionControl()) { events += it }
            val failure = events.last() as DownloadEvent.Failed
            assertEquals(DownloadFailureCode.NETWORK_INTERRUPTED, failure.code)
            assertTrue("cross-origin redirect must fail instead of forwarding credentials, got ${failure.message}",
                failure.message.contains("not authorized"))
        }
    }

    @Test
    fun `重定向次数超过上限时失败而不是死循环`() = runBlocking {
        TestFixture(0, 0, ByteArray(TEST_TOTAL_BYTES.toInt()), requestHeaders = mapOf("X-Test-Download-Proof" to "Bearer test-token")).use { fixture ->
            fixture.server.redirectPathToLocation = "/demo.apk" to fixture.server.url
            val events = mutableListOf<DownloadEvent>()
            fixture.downloader.download(fixture.request, DownloadExecutionControl()) { events += it }
            val failure = events.last() as DownloadEvent.Failed
            assertEquals(DownloadFailureCode.NETWORK_INTERRUPTED, failure.code)
            assertTrue(failure.message.contains("Too many redirects"))
        }
    }

    @Test
    fun `分片写盘失败归类为 STORAGE_IO 而不是网络错误`() = runBlocking {
        // 通过写前钩子注入磁盘故障：预置目录会被 preparePlannedSegments 的 clearSegments 清掉，
        // 无法稳定复现，因此使用与 beforeMergeHook 同风格的可控注入点。
        TestFixture(
            0, 0, ByteArray(TEST_TOTAL_BYTES.toInt()),
            supportRangeHeader = false,
            beforeSegmentWriteHook = { throw IOException("simulated disk write failure") },
        ).use { fixture ->
            val events = mutableListOf<DownloadEvent>()
            fixture.downloader.download(fixture.request, DownloadExecutionControl()) { events += it }
            val failure = events.last() as? DownloadEvent.Failed
            assertEquals("expected STORAGE_IO but got $events", DownloadFailureCode.STORAGE_IO, failure?.code)
        }
    }


    @Test
    fun `HEAD 探测后不会遗留只握手不发送请求的连接`() = runBlocking {
        TestFixture(0, 0, ByteArray(TEST_TOTAL_BYTES.toInt())).use { fixture ->
            val events = mutableListOf<DownloadEvent>()
            fixture.downloader.download(fixture.request, DownloadExecutionControl()) { events += it }
            assertTrue(events.last().toString(), events.last() is DownloadEvent.Completed)
            // 每条被接受的连接都必须承载恰好一个请求：HEAD 探测之后若留下「只握手、不发请求头」
            // 的悬空连接，单线程 accept 的服务端会被它永久占住，后续分片 GET 只能等到读超时。
            val accepted = fixture.server.acceptedSocketCount()
            assertTrue("expected HEAD plus at least one GET but was $accepted", accepted >= 2)
            assertEquals(fixture.server.receivedRequestCount(), accepted)
        }
    }

    @Test
    fun `insufficient space rejects known package before any body transfer`() = runBlocking {
        TestFixture(0, 0, ByteArray(64 * 1024), availableSpace = { com.xzq.appstore.core.policy.StorageBudget.RESERVE_BYTES + 128 * 1024 - 1 }).use { fixture ->
            val events = mutableListOf<DownloadEvent>()
            fixture.downloader.download(fixture.request, DownloadExecutionControl()) { events += it }
            assertEquals(DownloadFailureCode.STORAGE_INSUFFICIENT, (events.last() as DownloadEvent.Failed).code)
            assertTrue(events.none { it is DownloadEvent.Running })
            assertEquals(0L, fixture.request.targetFile.length())
        }
    }

    @Test
    fun `unknown length stream rechecks space and preserves recoverable parts`() = runBlocking {
        var available = Long.MAX_VALUE
        TestFixture(0, 0, ByteArray(3 * 1024 * 1024), supportRangeHeader = false, headContentLength = -1,
            availableSpace = { available }).use { fixture ->
            val events = mutableListOf<DownloadEvent>()
            fixture.downloader.download(fixture.request, DownloadExecutionControl()) {
                events += it
                if (it is DownloadEvent.Running) available = 0
            }
            assertEquals(DownloadFailureCode.STORAGE_INSUFFICIENT, (events.last() as DownloadEvent.Failed).code)
            val size = File(fixture.store.readSegments(TEST_TASK_ID).single().tmpFilePath).length()
            // 复查按累计读取 1MB 触发，触发前最后一个成功写入的读块（最多一个缓冲区）可能已越过边界，
            // 因此上界放宽一个读块缓冲；仍可捕获「保留过多」或「保留为零」的回归。
            assertTrue(size in 1..(1024L * 1024 + TEST_CHUNK_BYTES))
        }
    }

    @Test
    fun `download sends configured request header on probe and content requests`() = runBlocking {
        val fixture = TestFixture(
            headDelayMs = 0L,
            bodyChunkDelayMs = 0L,
            payload = ByteArray(TEST_TOTAL_BYTES.toInt()) { 23 },
            requestHeaders = mapOf("X-Test-Download-Proof" to "expected-header-value"),
        )

        fixture.use {
            fixture.downloader.download(fixture.request, DownloadExecutionControl()) {}

            val headerValues = fixture.server.receivedHeaderValues("X-Test-Download-Proof")
            assertTrue(headerValues.size >= 2)
            assertTrue(headerValues.all { it == "expected-header-value" })
        }
    }

    @Test
    fun `download 会对 Running 事件按间隔节流且不影响完成`() = runBlocking {
        val fixture = TestFixture(
            headDelayMs = 0L,
            bodyChunkDelayMs = 0L,
            payload = ByteArray(TEST_TOTAL_BYTES.toInt()) { 13 },
            runningEventIntervalMs = THROTTLED_EVENT_INTERVAL_MS,
        )

        fixture.use {
            val events = Collections.synchronizedList(mutableListOf<DownloadEvent>())

            fixture.downloader.download(fixture.request, DownloadExecutionControl()) { event ->
                events += event
            }

            // 首个 Running 事件总是发射，后续在节流窗口内被抑制。
            assertEquals(1, events.count { it is DownloadEvent.Running })
            val completed = events.last() as DownloadEvent.Completed
            assertEquals(TEST_TOTAL_BYTES, completed.totalBytes)
            // 任务终止后内存分片缓存必须被释放，否则随任务数无限累积。
            assertEquals(0, fixture.downloader.cachedSegmentTaskCount())
        }
    }

    @Test
    fun `download 以失败终止后会释放内存分片缓存但保留已刷盘分片`() = runBlocking {
        val fixture = TestFixture(
            headDelayMs = 0L,
            bodyChunkDelayMs = 0L,
            payload = ByteArray(TEST_TOTAL_BYTES.toInt()) { 3 },
            stallAfterFirstChunkMs = SOCKET_TIMEOUT_MS.toLong() + EXTRA_STALL_BUFFER_MS,
        )

        fixture.use {
            val events = Collections.synchronizedList(mutableListOf<DownloadEvent>())

            fixture.downloader.download(fixture.request, DownloadExecutionControl()) { event ->
                events += event
            }

            assertTrue(events.last() is DownloadEvent.Failed)
            // 内存缓存释放，但终态分片已先刷入存储，断点续传数据不受影响。
            assertEquals(0, fixture.downloader.cachedSegmentTaskCount())
            assertTrue(fixture.store.readSegments(fixture.request.taskId).isNotEmpty())
        }
    }

    @Test
    fun `download 在进入分片下载前收到取消后会快速停止`() = runBlocking {
        val fixture = TestFixture(
            headDelayMs = SLOW_HEAD_DELAY_MS,
            bodyChunkDelayMs = 0L,
            payload = ByteArray(TEST_TOTAL_BYTES.toInt()) { 7 },
        )

        fixture.use {
            val events = Collections.synchronizedList(mutableListOf<DownloadEvent>())
            val control = DownloadExecutionControl()

            val job = async {
                fixture.downloader.download(fixture.request, control) { event ->
                    events += event
                }
            }

            delay(PROBE_SETTLE_DELAY_MS)
            control.requestCancel()

            withTimeout(FAST_STOP_TIMEOUT_MS) {
                job.await()
            }

            assertFalse(events.any { it is DownloadEvent.Running })
            val stopped = events.last() as DownloadEvent.Stopped
            assertEquals(DownloadStopReason.CANCELED, stopped.reason)
            assertEquals(0L, stopped.downloadedBytes)
            assertTrue(fixture.store.readSegments(fixture.request.taskId).isEmpty())
        }
    }

    @Test
    fun `download 在响应体读取阶段收到取消后会输出取消停止事件并标记分片`() = runBlocking {
        val fixture = TestFixture(
            headDelayMs = 0L,
            bodyChunkDelayMs = SLOW_BODY_DELAY_MS,
            payload = ByteArray(TEST_TOTAL_BYTES.toInt()) { index -> (index % 97).toByte() },
        )

        fixture.use {
            val events = Collections.synchronizedList(mutableListOf<DownloadEvent>())
            val control = DownloadExecutionControl()
            val canceled = AtomicBoolean(false)

            fixture.downloader.download(fixture.request, control) { event ->
                events += event
                if (event is DownloadEvent.Running && canceled.compareAndSet(false, true)) {
                    control.requestCancel()
                }
            }

            val stopped = events.last() as DownloadEvent.Stopped
            assertEquals(DownloadStopReason.CANCELED, stopped.reason)
            assertTrue(stopped.downloadedBytes > 0L)
            assertFalse(events.any { it is DownloadEvent.Completed })
            val segments = fixture.store.readSegments(fixture.request.taskId)
            assertTrue(segments.isNotEmpty())
            assertTrue(segments.any { it.status == DownloaderText.STATUS_CANCELED })
        }
    }

    @Test
    fun `download 在读取超时失败时会保留已下载分片进度`() = runBlocking {
        val fixture = TestFixture(
            headDelayMs = 0L,
            bodyChunkDelayMs = 0L,
            payload = ByteArray(TEST_TOTAL_BYTES.toInt()) { 3 },
            stallAfterFirstChunkMs = SOCKET_TIMEOUT_MS.toLong() + EXTRA_STALL_BUFFER_MS,
        )

        fixture.use {
            val events = Collections.synchronizedList(mutableListOf<DownloadEvent>())

            fixture.downloader.download(fixture.request, DownloadExecutionControl()) { event ->
                events += event
            }

            val failed = events.last() as DownloadEvent.Failed
            assertEquals(DownloadFailureCode.NETWORK_TIMEOUT, failed.code)
            val segments = fixture.store.readSegments(fixture.request.taskId)
            assertTrue(segments.isNotEmpty())
            val segment = segments.first()
            assertEquals(DownloaderText.STATUS_FAILED_TIMEOUT, segment.status)
            assertEquals(SERVER_WRITE_CHUNK_BYTES.toLong(), segment.downloadedBytes)
        }
    }

    @Test
    fun `download 在响应体提前结束时会保留已下载分片进度`() = runBlocking {
        val fixture = TestFixture(
            headDelayMs = 0L,
            bodyChunkDelayMs = 0L,
            payload = ByteArray(TEST_TOTAL_BYTES.toInt()) { 5 },
            closeAfterFirstChunk = true,
        )

        fixture.use {
            val events = Collections.synchronizedList(mutableListOf<DownloadEvent>())

            fixture.downloader.download(fixture.request, DownloadExecutionControl()) { event ->
                events += event
            }

            val failed = events.last() as DownloadEvent.Failed
            assertEquals(DownloadFailureCode.FILE_INCOMPLETE, failed.code)
            val segments = fixture.store.readSegments(fixture.request.taskId)
            assertTrue(segments.isNotEmpty())
            val segment = segments.first()
            assertEquals(DownloaderText.STATUS_FAILED_INCOMPLETE, segment.status)
            assertEquals(SERVER_WRITE_CHUNK_BYTES.toLong(), segment.downloadedBytes)
            // 分片未合并前不得留下空目标文件：业务层按「目标文件存在则其大小即进度」做冷启动恢复。
            assertFalse("target file must not exist before segments are merged", fixture.request.targetFile.exists())
        }
    }

    @Test
    fun `download 在服务端返回 4xx 时会归类为 HTTP_4XX`() = runBlocking {
        val fixture = TestFixture(
            headDelayMs = 0L,
            bodyChunkDelayMs = 0L,
            payload = ByteArray(TEST_TOTAL_BYTES.toInt()) { 9 },
            getStatusCode = 404,
        )

        fixture.use {
            val events = Collections.synchronizedList(mutableListOf<DownloadEvent>())
            fixture.downloader.download(fixture.request, DownloadExecutionControl()) { event ->
                events += event
            }
            val failed = events.last() as DownloadEvent.Failed
            assertEquals(DownloadFailureCode.HTTP_4XX, failed.code)
        }
    }

    @Test
    fun `download 在服务端返回 5xx 时会归类为 HTTP_5XX`() = runBlocking {
        val fixture = TestFixture(
            headDelayMs = 0L,
            bodyChunkDelayMs = 0L,
            payload = ByteArray(TEST_TOTAL_BYTES.toInt()) { 11 },
            getStatusCode = 503,
        )

        fixture.use {
            val events = Collections.synchronizedList(mutableListOf<DownloadEvent>())
            fixture.downloader.download(fixture.request, DownloadExecutionControl()) { event ->
                events += event
            }
            val failed = events.last() as DownloadEvent.Failed
            assertEquals(DownloadFailureCode.HTTP_5XX, failed.code)
        }
    }

    @Test
    fun `download 在续传时服务器忽略 Range 会清理分片并完整重下`() = runBlocking {
        val fixture = TestFixture(
            headDelayMs = 0L,
            bodyChunkDelayMs = 0L,
            payload = ByteArray(TEST_TOTAL_BYTES.toInt()) { 13 },
            ignoreRangeRequest = true,
            requestDownloadedBytes = PARTIAL_DOWNLOADED_BYTES,
            requestTotalBytes = TEST_TOTAL_BYTES,
        )

        fixture.use {
            fixture.primePartialSegment(PARTIAL_DOWNLOADED_BYTES, TEST_TOTAL_BYTES)
            val events = Collections.synchronizedList(mutableListOf<DownloadEvent>())
            fixture.downloader.download(fixture.request, DownloadExecutionControl()) { event ->
                events += event
            }
            assertTrue(events.last().toString(), events.last() is DownloadEvent.Completed)
            assertArrayEquals(ByteArray(TEST_TOTAL_BYTES.toInt()) { 13 }, fixture.request.targetFile.readBytes())
        }
    }

    @Test
    fun `download 在文件校验不匹配时会归类为 CHECKSUM_MISMATCH`() = runBlocking {
        val fixture = TestFixture(
            headDelayMs = 0L,
            bodyChunkDelayMs = 0L,
            payload = ByteArray(TEST_TOTAL_BYTES.toInt()) { 17 },
            requestChecksumType = "SHA-256",
            requestChecksumValue = sha256(ByteArray(TEST_TOTAL_BYTES.toInt()) { 99 }),
        )

        fixture.use {
            val events = Collections.synchronizedList(mutableListOf<DownloadEvent>())
            fixture.downloader.download(fixture.request, DownloadExecutionControl()) { event ->
                events += event
            }
            val failed = events.last() as DownloadEvent.Failed
            assertEquals(DownloadFailureCode.CHECKSUM_MISMATCH, failed.code)
            // 校验失败的产物必须删除，避免存在性复用反复指向同一份坏文件。
            assertFalse(fixture.request.targetFile.exists())
        }
    }

    @Test
    fun `download 在 ETag 不一致时会归类为 REMOTE_FILE_CHANGED`() = runBlocking {
        val fixture = TestFixture(
            headDelayMs = 0L,
            bodyChunkDelayMs = 0L,
            payload = ByteArray(TEST_TOTAL_BYTES.toInt()) { 19 },
            requestETag = "etag-old",
            headETag = "etag-new",
        )

        fixture.use {
            val events = Collections.synchronizedList(mutableListOf<DownloadEvent>())
            fixture.downloader.download(fixture.request, DownloadExecutionControl()) { event ->
                events += event
            }
            val failed = events.last() as DownloadEvent.Failed
            assertEquals(DownloadFailureCode.REMOTE_FILE_CHANGED, failed.code)
            assertFalse(events.any { it is DownloadEvent.Running })
        }
    }

    @Test
    fun `download 在 Last-Modified 不一致时会归类为 REMOTE_FILE_CHANGED`() = runBlocking {
        val fixture = TestFixture(
            headDelayMs = 0L,
            bodyChunkDelayMs = 0L,
            payload = ByteArray(TEST_TOTAL_BYTES.toInt()) { 23 },
            requestLastModified = "Mon, 01 Jan 2024 00:00:00 GMT",
            headLastModified = "Tue, 02 Jan 2024 00:00:00 GMT",
        )

        fixture.use {
            val events = Collections.synchronizedList(mutableListOf<DownloadEvent>())
            fixture.downloader.download(fixture.request, DownloadExecutionControl()) { event ->
                events += event
            }
            val failed = events.last() as DownloadEvent.Failed
            assertEquals(DownloadFailureCode.REMOTE_FILE_CHANGED, failed.code)
            assertFalse(events.any { it is DownloadEvent.Running })
        }
    }

    @Test
    fun `download 在服务端提前结束响应体时会归类为 FILE_INCOMPLETE`() = runBlocking {
        val fixture = TestFixture(
            headDelayMs = 0L,
            bodyChunkDelayMs = 0L,
            payload = ByteArray(INCOMPLETE_BODY_BYTES.toInt()) { 29 },
            headContentLength = TEST_TOTAL_BYTES,
            supportRangeHeader = false,
        )

        fixture.use {
            val events = Collections.synchronizedList(mutableListOf<DownloadEvent>())
            fixture.downloader.download(fixture.request, DownloadExecutionControl()) { event ->
                events += event
            }
            val failed = events.last() as DownloadEvent.Failed
            assertEquals(DownloadFailureCode.FILE_INCOMPLETE, failed.code)
            val segments = fixture.store.readSegments(fixture.request.taskId)
            assertTrue(segments.isNotEmpty())
            assertEquals(DownloaderText.STATUS_FAILED_INCOMPLETE, segments.first().status)
        }
    }

    @Test
    fun `download 在合并前分片文件丢失时会归类为 MERGE_FAILED`() = runBlocking {
        val fixture = TestFixture(
            headDelayMs = 0L,
            bodyChunkDelayMs = 0L,
            payload = ByteArray(MERGE_TEST_TOTAL_BYTES.toInt()) { 31 },
            beforeMergeHook = { segments, _ ->
                File(segments.first().tmpFilePath).delete()
            },
        )

        fixture.use {
            val events = Collections.synchronizedList(mutableListOf<DownloadEvent>())
            fixture.downloader.download(fixture.request, DownloadExecutionControl()) { event ->
                events += event
            }
            val failed = events.last() as DownloadEvent.Failed
            assertEquals(DownloadFailureCode.MERGE_FAILED, failed.code)
        }
    }

    @Test
    fun `eight MiB multipart download requests byte zero and preserves all bytes`() = runBlocking {
        val payload = ByteArray(8 * 1024 * 1024) { (it % 251).toByte() }
        TestFixture(0, 0, payload).use { fixture ->
            val events = mutableListOf<DownloadEvent>()
            fixture.downloader.download(fixture.request, DownloadExecutionControl()) { events += it }
            assertTrue(events.last().toString(), events.last() is DownloadEvent.Completed)
            assertEquals(listOf("bytes=0-4194303", "bytes=4194304-8388607"), fixture.server.receivedHeaderValues("Range"))
            assertArrayEquals(payload, fixture.request.targetFile.readBytes())
        }
    }

    @Test
    fun `large download without Range support uses one complete response`() = runBlocking {
        val payload = ByteArray(8 * 1024 * 1024) { (it % 127).toByte() }
        TestFixture(0, 0, payload, supportRangeHeader = false).use { fixture ->
            val events = mutableListOf<DownloadEvent>()
            fixture.downloader.download(fixture.request, DownloadExecutionControl()) { events += it }
            assertTrue(events.last().toString(), events.last() is DownloadEvent.Completed)
            assertTrue(fixture.server.receivedHeaderValues("Range").isEmpty())
            assertTrue(fixture.store.readSegments(TEST_TASK_ID).isEmpty())
            assertTrue(fixture.store.getTaskTempDir(TEST_TASK_ID).listFiles().orEmpty().none { it.name.endsWith(".tmp") })
            assertArrayEquals(payload, fixture.request.targetFile.readBytes())
        }
    }

    @Test
    fun `completed segment recovery skips content request`() = runBlocking {
        val payload = ByteArray(TEST_TOTAL_BYTES.toInt()) { 1 }
        TestFixture(0, 0, payload).use { fixture ->
            fixture.primePartialSegment(TEST_TOTAL_BYTES, TEST_TOTAL_BYTES)
            val events = mutableListOf<DownloadEvent>()
            fixture.downloader.download(fixture.request, DownloadExecutionControl()) { events += it }
            assertTrue(events.last().toString(), events.last() is DownloadEvent.Completed)
            assertTrue(fixture.server.receivedHeaderValues("Range").isEmpty())
            assertArrayEquals(payload, fixture.request.targetFile.readBytes())
        }
    }

    @Test
    fun `incorrect Content-Range is rejected before writing`() = runBlocking {
        TestFixture(0, 0, ByteArray(TEST_TOTAL_BYTES.toInt()), contentRangeOverride = "bytes 1-65535/65536").use { fixture ->
            val events = mutableListOf<DownloadEvent>()
            fixture.downloader.download(fixture.request, DownloadExecutionControl()) { events += it }
            assertEquals(DownloadFailureCode.REMOTE_FILE_CHANGED, (events.last() as DownloadEvent.Failed).code)
            assertEquals(0, File(fixture.store.readSegments(TEST_TASK_ID).single().tmpFilePath).length())
        }
    }

    @Test
    fun `Content-Range total must match the probed resource`() = runBlocking {
        TestFixture(0, 0, ByteArray(TEST_TOTAL_BYTES.toInt()), contentRangeOverride = "bytes 0-65535/65537").use { fixture ->
            val events = mutableListOf<DownloadEvent>()
            fixture.downloader.download(fixture.request) { events += it }
            assertEquals(DownloadFailureCode.REMOTE_FILE_CHANGED, (events.last() as DownloadEvent.Failed).code)
            assertEquals(0L, File(fixture.store.readSegments(TEST_TASK_ID).single().tmpFilePath).length())
        }
    }

    @Test
    fun `GET validator change after HEAD rejects a resumed response before writing`() = runBlocking {
        TestFixture(0, 0, ByteArray(TEST_TOTAL_BYTES.toInt()) { 2 }, getETagProvider = { "\"changed\"" }).use { fixture ->
            fixture.primePartialSegment(PARTIAL_DOWNLOADED_BYTES, TEST_TOTAL_BYTES)
            val events = mutableListOf<DownloadEvent>()
            fixture.downloader.download(fixture.request) { events += it }
            assertEquals(DownloadFailureCode.REMOTE_FILE_CHANGED, (events.last() as DownloadEvent.Failed).code)
            assertEquals(listOf(TEST_ETAG), fixture.server.receivedHeaderValues("If-Range"))
            assertEquals(PARTIAL_DOWNLOADED_BYTES, File(fixture.store.readSegments(TEST_TASK_ID).single().tmpFilePath).length())
            assertTrue(events.none { it is DownloadEvent.Completed })
        }
    }

    @Test
    fun `multipart responses with different validators never complete a mixed file`() = runBlocking {
        val response = java.util.concurrent.atomic.AtomicInteger()
        TestFixture(0, 0, ByteArray(8 * 1024 * 1024), getETagProvider = {
            if (response.incrementAndGet() == 1) TEST_ETAG else "\"changed\""
        }).use { fixture ->
            val events = mutableListOf<DownloadEvent>()
            fixture.downloader.download(fixture.request) { events += it }
            assertEquals(DownloadFailureCode.REMOTE_FILE_CHANGED, (events.last() as DownloadEvent.Failed).code)
            assertEquals(listOf(TEST_ETAG, TEST_ETAG), fixture.server.receivedHeaderValues("If-Range"))
            assertEquals(0L, File(fixture.store.readSegments(TEST_TASK_ID).last().tmpFilePath).length())
        }
    }

    @Test
    fun `weak or missing ETag restarts cached bytes with one full response`() = runBlocking {
        listOf(null, "W/\"weak\"").forEach { eTag ->
            val payload = ByteArray(TEST_TOTAL_BYTES.toInt()) { 2 }
            TestFixture(0, 0, payload, headETag = eTag).use { fixture ->
                fixture.primePartialSegment(PARTIAL_DOWNLOADED_BYTES, TEST_TOTAL_BYTES)
                val events = mutableListOf<DownloadEvent>()
                fixture.downloader.download(fixture.request) { events += it }
                assertTrue(events.last().toString(), events.last() is DownloadEvent.Completed)
                assertTrue(fixture.server.receivedHeaderValues("Range").isEmpty())
                assertArrayEquals(payload, fixture.request.targetFile.readBytes())
            }
        }
    }

    @Test
    fun `cached validators are checked even when a recovered request omitted them`() = runBlocking {
        TestFixture(0, 0, ByteArray(TEST_TOTAL_BYTES.toInt())).use { fixture ->
            fixture.primePartialSegment(PARTIAL_DOWNLOADED_BYTES, TEST_TOTAL_BYTES)
            fixture.store.saveMeta(TEST_TASK_ID, DownloadRemoteMeta(TEST_TOTAL_BYTES, eTag = "\"old\"", supportsRange = true))
            val events = mutableListOf<DownloadEvent>()
            fixture.downloader.download(fixture.request) { events += it }
            assertEquals(DownloadFailureCode.REMOTE_FILE_CHANGED, (events.last() as DownloadEvent.Failed).code)
            assertTrue(fixture.store.readSegments(TEST_TASK_ID).isEmpty())
            assertTrue(fixture.server.receivedHeaderValues("Range").isEmpty())
        }
    }

    @Test
    fun `a disappeared cached ETag cannot authorize old segment reuse`() = runBlocking {
        TestFixture(0, 0, ByteArray(TEST_TOTAL_BYTES.toInt()), headETag = null).use { fixture ->
            fixture.primePartialSegment(PARTIAL_DOWNLOADED_BYTES, TEST_TOTAL_BYTES)
            fixture.store.saveMeta(TEST_TASK_ID, DownloadRemoteMeta(TEST_TOTAL_BYTES, eTag = TEST_ETAG, supportsRange = true))
            val events = mutableListOf<DownloadEvent>()
            fixture.downloader.download(fixture.request) { events += it }
            assertEquals(DownloadFailureCode.REMOTE_FILE_CHANGED, (events.last() as DownloadEvent.Failed).code)
            assertTrue(fixture.store.readSegments(TEST_TASK_ID).isEmpty())
            assertTrue(fixture.server.receivedHeaderValues("Range").isEmpty())
        }
    }

    @Test
    fun `tampered disk path cannot overwrite or merge an external file`() = runBlocking {
        val payload = ByteArray(TEST_TOTAL_BYTES.toInt()) { 2 }
        TestFixture(0, 0, payload).use { fixture ->
            fixture.primePartialSegment(PARTIAL_DOWNLOADED_BYTES, TEST_TOTAL_BYTES)
            val outside = File(fixture.request.targetFile.parentFile, "outside.txt").apply { writeText("preserve this file") }
            val metaFile = fixture.store.getTaskMetaFile(TEST_TASK_ID)
            val root = JSONObject(metaFile.readText())
            root.getJSONArray("segments").getJSONObject(0).put("tmpFilePath", outside.absolutePath)
            metaFile.writeText(root.toString())
            val events = mutableListOf<DownloadEvent>()
            fixture.downloader.download(fixture.request) { events += it }
            assertTrue(events.last().toString(), events.last() is DownloadEvent.Completed)
            assertEquals("preserve this file", outside.readText())
            assertArrayEquals(payload, fixture.request.targetFile.readBytes())
        }
    }

    @Test
    fun `unsupported HEAD probes one byte and uses GET resource metadata`() = runBlocking {
        listOf(405, 501).forEach { status ->
            val payload = ByteArray(TEST_TOTAL_BYTES.toInt()) { 3 }
            TestFixture(0, 0, payload, headStatusCode = status, headContentLength = 123).use { fixture ->
                val events = mutableListOf<DownloadEvent>()
                fixture.downloader.download(fixture.request) { events += it }
                assertTrue(events.last().toString(), events.last() is DownloadEvent.Completed)
                assertEquals(TEST_TOTAL_BYTES, events.filterIsInstance<DownloadEvent.MetaReady>().single().meta.contentLength)
                assertEquals(listOf("bytes=0-0", "bytes=0-65535"), fixture.server.receivedHeaderValues("Range"))
                assertArrayEquals(payload, fixture.request.targetFile.readBytes())
            }
        }
    }

    @Test
    fun `GET probe ignored Range closes probe and then downloads one full response`() = runBlocking {
        val payload = ByteArray(TEST_TOTAL_BYTES.toInt()) { 3 }
        TestFixture(0, 0, payload, headStatusCode = 405, ignoreRangeRequest = true).use { fixture ->
            val events = mutableListOf<DownloadEvent>()
            fixture.downloader.download(fixture.request) { events += it }
            assertTrue(events.last().toString(), events.last() is DownloadEvent.Completed)
            assertEquals(listOf("bytes=0-0"), fixture.server.receivedHeaderValues("Range"))
            assertArrayEquals(payload, fixture.request.targetFile.readBytes())
        }
    }

    @Test
    fun `failed HEAD is classified without persisting error page metadata`() = runBlocking {
        listOf(401 to DownloadFailureCode.HTTP_4XX, 500 to DownloadFailureCode.HTTP_5XX).forEach { (status, failureCode) ->
            TestFixture(0, 0, ByteArray(TEST_TOTAL_BYTES.toInt()), headStatusCode = status, headContentLength = 123).use { fixture ->
                val events = mutableListOf<DownloadEvent>()
                fixture.downloader.download(fixture.request) { events += it }
                assertEquals(failureCode, (events.last() as DownloadEvent.Failed).code)
                assertTrue(events.none { it is DownloadEvent.MetaReady })
                assertEquals(null, fixture.store.readMeta(TEST_TASK_ID))
                assertTrue(fixture.server.receivedHeaderValues("Range").isEmpty())
            }
        }
    }

    @Test
    fun `Range 416 downgrades once and does not retry the invalid range`() = runBlocking {
        val payload = ByteArray(TEST_TOTAL_BYTES.toInt()) { 3 }
        TestFixture(0, 0, payload, rangeStatusCode = 416).use { fixture ->
            fixture.primePartialSegment(PARTIAL_DOWNLOADED_BYTES, TEST_TOTAL_BYTES)
            val events = mutableListOf<DownloadEvent>()
            fixture.downloader.download(fixture.request) { events += it }
            assertTrue(events.last().toString(), events.last() is DownloadEvent.Completed)
            assertEquals(listOf("bytes=8192-65535"), fixture.server.receivedHeaderValues("Range"))
            assertArrayEquals(payload, fixture.request.targetFile.readBytes())
        }
    }

    /** 下载器测试专用的依赖集合。 */
    private class TestFixture(
        /** HEAD 请求的响应延迟。 */
        headDelayMs: Long,
        /** GET 响应每个分块之间的延迟。 */
        bodyChunkDelayMs: Long,
        /** 服务器返回的 APK 内容。 */
        payload: ByteArray,
        /** 首个分块写出后额外停顿的时长。 */
        stallAfterFirstChunkMs: Long = 0L,
        /** 首个分块写出后是否立刻断开连接。 */
        closeAfterFirstChunk: Boolean = false,
        /** GET 请求固定返回的状态码。 */
        getStatusCode: Int = 200,
        /** 是否在 HEAD 中声明支持 Range。 */
        supportRangeHeader: Boolean = true,
        /** 收到 Range 请求后是否故意忽略并返回完整内容。 */
        ignoreRangeRequest: Boolean = false,
        /** HEAD 中声明的内容长度。 */
        headContentLength: Long = payload.size.toLong(),
        /** HEAD 中返回的 ETag。 */
        headETag: String? = TEST_ETAG,
        /** HEAD 中返回的 Last-Modified。 */
        headLastModified: String? = null,
        /** 请求中声明的已下载字节数。 */
        requestDownloadedBytes: Long = 0L,
        /** 请求中声明的总字节数。 */
        requestTotalBytes: Long = 0L,
        /** 请求中声明的校验算法。 */
        requestChecksumType: String? = null,
        /** 请求中声明的校验值。 */
        requestChecksumValue: String? = null,
        /** 请求中声明的 ETag。 */
        requestETag: String? = null,
        /** 请求中声明的 Last-Modified。 */
        requestLastModified: String? = null,
        /** 合并前测试钩子。 */
        beforeMergeHook: ((segments: List<DownloadSegmentRecord>, finalFile: File) -> Unit)? = null,
        /** 注入到 HEAD/GET 请求的测试鉴权头。 */
        requestHeaders: Map<String, String> = emptyMap(),
        /** Running 事件发射节流间隔；默认 0 关闭节流，保持既有用例逐块断言的确定性。 */
        runningEventIntervalMs: Long = 0L,
        contentRangeOverride: String? = null,
        availableSpace: (File) -> Long = { Long.MAX_VALUE },
        requestHeadersProvider: (String) -> Map<String, String> = { emptyMap() },
        headStatusCode: Int = 200,
        rangeStatusCode: Int? = null,
        getETagProvider: () -> String? = { headETag },
        /** 注入分片写盘失败，用于验证磁盘 IO 与网络错误的分类边界。 */
        beforeSegmentWriteHook: (() -> Unit)? = null,
    ) : AutoCloseable {
        /** 测试工作目录。 */
        private val workDir = Files.createTempDirectory("real-file-downloader-test").toFile()

        /** 下载元数据与分片存储。 */
        val store = DownloadStore(workDir)

        /** 本地 HTTP 测试服务器。 */
        val server = TestHttpServer(
            headDelayMs = headDelayMs,
            bodyChunkDelayMs = bodyChunkDelayMs,
            payload = payload,
            stallAfterFirstChunkMs = stallAfterFirstChunkMs,
            closeAfterFirstChunk = closeAfterFirstChunk,
            getStatusCode = getStatusCode,
            supportRangeHeader = supportRangeHeader,
            ignoreRangeRequest = ignoreRangeRequest,
            headContentLength = headContentLength,
            headETag = headETag,
            headLastModified = headLastModified,
            contentRangeOverride = contentRangeOverride,
            headStatusCode = headStatusCode,
            rangeStatusCode = rangeStatusCode,
            getETagProvider = getETagProvider,
        )

        private val cachedMeta = DownloadRemoteMeta(headContentLength, headETag, headLastModified, supportRangeHeader)

        /** 被测下载器实例。 */
        val downloader = RealFileDownloader(
            store = store,
            sourceResolver = DownloadSourceResolver(
                DownloadSourceResolverConfig(defaultSourcePolicy = DownloadSourcePolicy.DIRECT_HTTP, allowMockSource = false, allowDirectHttp = true),
            ),
            connectTimeoutMs = SOCKET_TIMEOUT_MS,
            readTimeoutMs = SOCKET_TIMEOUT_MS,
            chunkBytes = TEST_CHUNK_BYTES,
            maxParallelSegments = 1,
            maxSegmentRetryCount = 0,
            beforeMergeHook = beforeMergeHook,
            requestHeaders = requestHeaders,
            runningEventIntervalMs = runningEventIntervalMs,
            availableSpace = availableSpace,
            requestHeadersProvider = requestHeadersProvider,
            beforeSegmentWriteHook = beforeSegmentWriteHook,
        )

        /** 当前测试下载请求。 */
        val request = DownloadRequest(
            taskId = TEST_TASK_ID,
            appId = TEST_APP_ID,
            url = server.url,
            targetFile = store.getFinalDir().resolve("demo.apk"),
            downloadedBytes = requestDownloadedBytes,
            totalBytes = requestTotalBytes,
            checksumType = requestChecksumType,
            checksumValue = requestChecksumValue,
            eTag = requestETag,
            lastModified = requestLastModified,
            sourcePolicy = DownloadSourcePolicy.DIRECT_HTTP,
        )

        /** 为续传测试预置已有分片和临时文件。 */
        fun primePartialSegment(downloadedBytes: Long, totalBytes: Long) {
            val tempDir = store.getTaskTempDir(TEST_TASK_ID)
            val now = System.currentTimeMillis()
            val partFile = File(tempDir, "part-0.tmp").apply {
                parentFile?.mkdirs()
                writeBytes(ByteArray(downloadedBytes.toInt()) { 1 })
            }
            store.saveMeta(TEST_TASK_ID, cachedMeta.copy(contentLength = totalBytes))
            store.saveSegments(
                TEST_TASK_ID,
                listOf(
                    DownloadSegmentRecord(
                        segmentId = "segment-0",
                        taskId = TEST_TASK_ID,
                        index = 0,
                        startByte = 0L,
                        endByte = totalBytes - 1L,
                        downloadedBytes = downloadedBytes,
                        status = DownloaderText.STATUS_RUNNING,
                        tmpFilePath = partFile.absolutePath,
                        retryCount = 0,
                        createdAt = now,
                        updatedAt = now,
                    ),
                ),
            )
        }

        override fun close() {
            server.close()
            workDir.deleteRecursively()
        }
    }

    /** 慢速响应场景使用的本地 HTTP 服务。 */
    private class TestHttpServer(
        /** HEAD 请求的响应延迟。 */
        private val headDelayMs: Long,
        /** GET 响应每个分块之间的延迟。 */
        private val bodyChunkDelayMs: Long,
        /** 返回给客户端的文件内容。 */
        private val payload: ByteArray,
        /** 首个分块写出后额外停顿的时长。 */
        private val stallAfterFirstChunkMs: Long,
        /** 首个分块写出后是否立刻断开连接。 */
        private val closeAfterFirstChunk: Boolean,
        /** GET 请求固定返回的状态码。 */
        private val getStatusCode: Int,
        /** 是否在 HEAD 中声明支持 Range。 */
        private val supportRangeHeader: Boolean,
        /** 收到 Range 请求后是否故意忽略并返回完整内容。 */
        private val ignoreRangeRequest: Boolean,
        /** HEAD 中声明的内容长度。 */
        private val headContentLength: Long,
        /** HEAD 中返回的 ETag。 */
        private val headETag: String?,
        /** HEAD 中返回的 Last-Modified。 */
        private val headLastModified: String?,
        private val contentRangeOverride: String?,
        private val headStatusCode: Int,
        private val rangeStatusCode: Int?,
        private val getETagProvider: () -> String?,
    ) : AutoCloseable {
        /** 测试服务端监听 socket。 */
        private val serverSocket = ServerSocket(0)

        /** 已接受的连接数；与请求数不一致说明存在「只握手、不发请求」的悬空连接。 */
        private val acceptedSocketCount = java.util.concurrent.atomic.AtomicInteger(0)

        /** 后台接受连接的线程。 */
        private val acceptThread = Thread {
            while (!serverSocket.isClosed) {
                try {
                    val socket = serverSocket.accept()
                    acceptedSocketCount.incrementAndGet()
                    handle(socket)
                } catch (_: IOException) {
                    if (serverSocket.isClosed) {
                        return@Thread
                    }
                }
            }
        }

        /** 当前服务地址。 */
        val url: String = "http://127.0.0.1:${serverSocket.localPort}/demo.apk"

        /** 非空时：命中指定路径的请求会以 302 重定向到目标地址，用于验证手动跟随逻辑。 */
        var redirectPathToLocation: Pair<String, String>? = null

        /** 服务端收到的每组请求头。 */
        private val receivedRequestHeaders = Collections.synchronizedList(mutableListOf<Map<String, String>>())

        init {
            acceptThread.isDaemon = true
            acceptThread.start()
        }

        override fun close() {
            serverSocket.close()
            acceptThread.join(1_000L)
        }

        /** 按端口构造同源 URL。 */
        fun urlForPath(path: String): String = "http://127.0.0.1:${serverSocket.localPort}$path"

        /** 统一处理 HEAD 和 GET 请求。 */
        private fun handle(socket: Socket) {
            socket.use { client ->
                val reader = client.getInputStream().bufferedReader()
                val requestLine = reader.readLine() ?: return
                val headers = readHeaders(reader)
                receivedRequestHeaders += headers.toMap()
                val requestPath = requestLine.split(' ').getOrNull(1).orEmpty()
                val redirectTarget = redirectPathToLocation?.takeIf { it.first == requestPath }?.second
                if (redirectTarget != null) {
                    writeHeaders(
                        output = client.getOutputStream(),
                        statusLine = "HTTP/1.1 302 Found",
                        headers = mapOf("Location" to redirectTarget, "Content-Length" to "0"),
                    )
                    return
                }
                when (requestLine.substringBefore(' ').uppercase()) {
                    "HEAD" -> handleHead(client.getOutputStream())
                    "GET" -> handleGet(client.getOutputStream(), headers["Range"])
                    else -> writeHeaders(
                        output = client.getOutputStream(),
                        statusLine = "HTTP/1.1 405 Method Not Allowed",
                        headers = mapOf("Content-Length" to "0"),
                    )
                }
            }
        }

        /** 返回指定请求头在所有请求中的取值，匹配时忽略大小写。 */
        fun receivedHeaderValues(name: String): List<String> = synchronized(receivedRequestHeaders) {
            receivedRequestHeaders.mapNotNull { headers ->
                headers.entries.firstOrNull { it.key.equals(name, ignoreCase = true) }?.value
            }
        }

        /** 服务端已接受的连接数。 */
        fun acceptedSocketCount(): Int = acceptedSocketCount.get()

        /** 服务端实际读到的请求数。 */
        fun receivedRequestCount(): Int = synchronized(receivedRequestHeaders) { receivedRequestHeaders.size }

        /** 模拟带延迟的元数据探测响应。 */
        private fun handleHead(output: OutputStream) {
            if (headDelayMs > 0L) Thread.sleep(headDelayMs)
            writeHeaders(
                output = output,
                statusLine = "HTTP/1.1 $headStatusCode Response",
                headers = buildMap {
                    put("Content-Length", headContentLength.toString())
                    put("Content-Type", "application/vnd.android.package-archive")
                    if (supportRangeHeader) {
                        put("Accept-Ranges", "bytes")
                    }
                    headETag?.let { put("ETag", it) }
                    headLastModified?.let { put("Last-Modified", it) }
                },
            )
        }

        /** 模拟支持 Range 且可慢速输出的文件下载响应。 */
        private fun handleGet(output: OutputStream, rangeHeader: String?) {
            if (headDelayMs > 0L) Thread.sleep(headDelayMs)
            val responseCode = if (rangeHeader != null) rangeStatusCode ?: getStatusCode else getStatusCode
            if (responseCode !in 200..206) {
                writeHeaders(output = output, statusLine = "HTTP/1.1 $responseCode Error", headers = mapOf("Content-Length" to "0"))
                return
            }
            val effectiveRangeHeader = rangeHeader?.takeUnless { ignoreRangeRequest }
            val range = parseRange(effectiveRangeHeader, payload.size.toLong())
            val body = payload.copyOfRange(range.first.toInt(), range.last.toInt() + 1)
            writeHeaders(
                output = output,
                statusLine = if (effectiveRangeHeader != null) "HTTP/1.1 206 Partial Content" else "HTTP/1.1 200 OK",
                headers = buildMap {
                    put("Accept-Ranges", "bytes")
                    put("Content-Type", "application/vnd.android.package-archive")
                    put("Content-Length", body.size.toString())
                    getETagProvider()?.let { put("ETag", it) }
                    headLastModified?.let { put("Last-Modified", it) }
                    if (effectiveRangeHeader != null) {
                        put("Content-Range", contentRangeOverride ?: "bytes ${range.first}-${range.last}/${payload.size}")
                    }
                },
            )
            try {
                var offset = 0
                while (offset < body.size) {
                    val nextOffset = minOf(offset + SERVER_WRITE_CHUNK_BYTES, body.size)
                    output.write(body, offset, nextOffset - offset)
                    output.flush()
                    offset = nextOffset
                    if (offset == nextOffset && offset == SERVER_WRITE_CHUNK_BYTES) {
                        if (stallAfterFirstChunkMs > 0L) {
                            Thread.sleep(stallAfterFirstChunkMs)
                        }
                        if (closeAfterFirstChunk) {
                            return
                        }
                    }
                    if (offset < body.size && bodyChunkDelayMs > 0L) {
                        Thread.sleep(bodyChunkDelayMs)
                    }
                }
            } catch (_: IOException) {
                // 客户端主动断开连接属于测试期望路径，这里不额外抛出。
            }
        }

        /** 读取 HTTP 请求头。 */
        private fun readHeaders(reader: BufferedReader): Map<String, String> {
            val headers = linkedMapOf<String, String>()
            while (true) {
                val line = reader.readLine() ?: break
                if (line.isBlank()) {
                    break
                }
                val separatorIndex = line.indexOf(':')
                if (separatorIndex <= 0) {
                    continue
                }
                val key = line.substring(0, separatorIndex).trim()
                val value = line.substring(separatorIndex + 1).trim()
                headers[key] = value
            }
            return headers
        }

        /** 输出简单的 HTTP 响应头。 */
        private fun writeHeaders(output: OutputStream, statusLine: String, headers: Map<String, String>) {
            val rawHeaders = buildString {
                append(statusLine).append("\r\n")
                headers.forEach { (key, value) ->
                    append(key).append(": ").append(value).append("\r\n")
                }
                append("Connection: close\r\n")
                append("\r\n")
            }
            output.write(rawHeaders.toByteArray())
            output.flush()
        }

        /** 解析单段 Range 请求头。 */
        private fun parseRange(header: String?, totalBytes: Long): LongRange {
            if (header.isNullOrBlank()) {
                return 0L..(totalBytes - 1L)
            }
            val rawValue = header.removePrefix("bytes=").trim()
            val parts = rawValue.split("-", limit = 2)
            val start = parts.firstOrNull()?.toLongOrNull() ?: 0L
            val end = parts.getOrNull(1)?.toLongOrNull() ?: (totalBytes - 1L)
            return start..minOf(end, totalBytes - 1L)
        }
    }

    private companion object {
        /** 测试应用标识。 */
        const val TEST_APP_ID = "demo.app"

        /** 测试任务标识。 */
        const val TEST_TASK_ID = "download-demo-app"

        const val TEST_ETAG = "\"fixture-etag\""

        /** 测试文件总大小。 */
        const val TEST_TOTAL_BYTES = 64 * 1024L

        /** 合并失败测试使用的双分片文件大小。 */
        const val MERGE_TEST_TOTAL_BYTES = 1_024 * 1_024L

        /** 续传场景使用的已下载字节数。 */
        const val PARTIAL_DOWNLOADED_BYTES = 8 * 1024L

        /** 提前结束响应体场景使用的实际输出长度。 */
        const val INCOMPLETE_BODY_BYTES = 16 * 1024L

        /** 下载器每次读取的缓冲区大小。 */
        const val TEST_CHUNK_BYTES = 1024

        /** 服务端每次写出的分块大小。 */
        const val SERVER_WRITE_CHUNK_BYTES = 1024

        /** HEAD 延迟场景下服务端的阻塞时间。 */
        const val SLOW_HEAD_DELAY_MS = 3_000L

        /** GET 慢速输出场景下每个分块的延迟。 */
        const val SLOW_BODY_DELAY_MS = 80L

        /** 下载器 socket 超时配置。 */
        const val SOCKET_TIMEOUT_MS = 5_000

        /** 取消后期望的快速停止超时时间。 */
        const val FAST_STOP_TIMEOUT_MS = 1_500L

        /** 取消前留给 HEAD 探测进入阻塞区的等待时间。 */
        const val PROBE_SETTLE_DELAY_MS = 200L

        /** 超长节流窗口，用于确定性验证 Running 事件只发射首个。 */
        const val THROTTLED_EVENT_INTERVAL_MS = 10 * 60 * 1000L

        /** 让读取超时测试稳定命中的额外等待缓冲。 */
        const val EXTRA_STALL_BUFFER_MS = 300

        /** 计算测试用 SHA-256 值。 */
        fun sha256(bytes: ByteArray): String {
            val digest = MessageDigest.getInstance("SHA-256")
            return digest.digest(bytes).joinToString("") { "%02x".format(it) }
        }
    }
}
