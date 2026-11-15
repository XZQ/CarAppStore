package com.xzq.appstore.data.datasource.remote

import java.net.ServerSocket
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertTrue
import org.junit.Test

class HttpUrlConnectionAppCatalogHttpClientTest {
    @Test
    fun `cancelled fetch disconnects promptly instead of waiting for read timeout`() = runBlocking {
        ServerSocket(0, 1, java.net.InetAddress.getByName("127.0.0.1")).use { server ->
            val worker = Executors.newSingleThreadExecutor()
            try {
                // 接受连接但永不响应：客户端发送请求后会一直阻塞在响应读取上。
                val socketFuture = worker.submit<java.net.Socket> { server.accept() }
                val client = HttpUrlConnectionAppCatalogHttpClient()
                val request = AppCatalogHttpRequest("http://127.0.0.1:${server.localPort}/catalog")
                // runBlocking 的事件循环会被下面的 get 阻塞，请求必须跑在独立调度器上。
                val job = launch(Dispatchers.IO) { client.fetch(request) }
                val socket = socketFuture.get(5, TimeUnit.SECONDS)

                // 取消后必须立即断开连接打断读取；若依赖 15s 读超时，join 会阻塞到超时。
                val startedAt = System.nanoTime()
                job.cancelAndJoin()
                val elapsedMillis = (System.nanoTime() - startedAt) / 1_000_000
                assertTrue("cancel must disconnect promptly, took ${elapsedMillis}ms", elapsedMillis < 5_000)
                socket.close()
            } finally {
                worker.shutdownNow()
            }
        }
    }
}
