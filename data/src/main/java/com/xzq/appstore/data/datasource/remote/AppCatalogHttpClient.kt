package com.xzq.appstore.data.datasource.remote

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL

/**
 * AppCatalogHttpRequest 描述一次远端目录请求。
 */
data class AppCatalogHttpRequest(
    /** 本次请求使用的目录地址。 */
    val endpointUrl: String,
    /** 本次请求附带的自定义请求头。 */
    val headers: Map<String, String> = emptyMap(),
    /** 本地缓存命中的 ETag，用于条件请求。 */
    val eTag: String? = null,
    /** 本地缓存命中的 Last-Modified，用于条件请求。 */
    val lastModified: String? = null,
)

/**
 * AppCatalogHttpResponse 描述远端目录接口返回结果。
 */
data class AppCatalogHttpResponse(
    /** HTTP 状态码。 */
    val statusCode: Int,
    /** 目录原始响应体，304 时允许为空。 */
    val body: String? = null,
    /** 服务端返回的 ETag。 */
    val eTag: String? = null,
    /** 服务端返回的 Last-Modified。 */
    val lastModified: String? = null,
    /** 当前响应是否命中 304。 */
    val notModified: Boolean = false,
)

/**
 * AppCatalogHttpClient 定义远端目录请求客户端。
 */
interface AppCatalogHttpClient {
    /** 请求目录接口并返回响应体与缓存校验信息。 */
    suspend fun fetch(request: AppCatalogHttpRequest): AppCatalogHttpResponse
}

/**
 * HttpUrlConnectionAppCatalogHttpClient 使用 HttpURLConnection 请求目录接口。
 */
class HttpUrlConnectionAppCatalogHttpClient(
    private val requestHeadersProvider: (String) -> Map<String, String> = { emptyMap() },
) : AppCatalogHttpClient {
    /** 请求目录接口并返回响应体；协程被取消时立即断开连接，而不是干等超时占用 IO 线程。 */
    override suspend fun fetch(request: AppCatalogHttpRequest): AppCatalogHttpResponse = withContext(Dispatchers.IO) {
        val connection = openConnection(request)
        try {
            // 取消回调同步注册在 continuation 上，由协程机制保证取消时必然执行。
            // 不能用 launch 哨兵 + awaitCancellation：哨兵若在启动前就被取消，其 finally 不会运行，
            // 阻塞读会干等满 readTimeout（实测偶发 15s）。invokeOnCancellation 不受启动时序影响。
            suspendCancellableCoroutine { continuation ->
                continuation.invokeOnCancellation { connection.disconnect() }
                // 阻塞请求放到独立子协程，让 continuation 先挂起，取消才能被及时处理；
                // 取消回调断开连接后阻塞读立即以 IOException 结束，子协程随之收尾。
                launch {
                    continuation.resumeWith(runCatching { executeRequest(connection) })
                }
            }
        } catch (failure: IOException) {
            // 非取消的真实 IO 故障按原样上抛；取消本身以 CancellationException 传播，不会落到这里。
            coroutineContext.ensureActive()
            throw failure
        } finally {
            connection.disconnect()
        }
    }

    /** 打开并配置目录连接；此时尚未发起网络请求。 */
    private fun openConnection(request: AppCatalogHttpRequest): HttpURLConnection {
        val headers = request.headers + requestHeadersProvider(request.endpointUrl)
        require(headers.keys.all(HTTP_HEADER_NAME_PATTERN::matches) &&
            headers.values.none { it.contains('\r') || it.contains('\n') }) { "Invalid runtime request headers" }
        return (URL(request.endpointUrl).openConnection() as HttpURLConnection).apply {
            connectTimeout = CONNECT_TIMEOUT_MILLIS
            readTimeout = READ_TIMEOUT_MILLIS
            requestMethod = METHOD_GET
            doInput = true
            // 目录请求可能携带认证头；禁止自动跨主机重定向，避免凭据泄漏到非预期目标。
            instanceFollowRedirects = false
            setRequestProperty(HEADER_ACCEPT, MIME_JSON)
            headers.forEach { (name, value) ->
                if (name.isNotBlank() && value.isNotBlank()) {
                    setRequestProperty(name, value)
                }
            }
            request.eTag?.takeIf { it.isNotBlank() }?.let { setRequestProperty(HEADER_IF_NONE_MATCH, it) }
            request.lastModified?.takeIf { it.isNotBlank() }?.let { setRequestProperty(HEADER_IF_MODIFIED_SINCE, it) }
        }
    }

    /** 执行请求并读取响应；连接由调用方负责释放。 */
    private fun executeRequest(connection: HttpURLConnection): AppCatalogHttpResponse {
        val code = connection.responseCode
        if (code == HTTP_NOT_MODIFIED) {
            return AppCatalogHttpResponse(
                statusCode = code,
                eTag = connection.getHeaderField(HEADER_ETAG),
                lastModified = connection.getHeaderField(HEADER_LAST_MODIFIED),
                notModified = true,
            )
        }
        require(code in SUCCESS_CODE_RANGE) { buildFailureMessage(code) }
        // 预检声明长度，超限直接失败；chunked（-1）放行后由有界读取兜底。
        require(connection.getHeaderFieldLong(HEADER_CONTENT_LENGTH, -1L) <= MAX_CATALOG_BODY_BYTES) {
            "catalog response exceeds size limit"
        }
        return AppCatalogHttpResponse(
            statusCode = code,
            body = connection.inputStream.use { readBoundedBody(it) },
            eTag = connection.getHeaderField(HEADER_ETAG),
            lastModified = connection.getHeaderField(HEADER_LAST_MODIFIED),
        )
    }

    /**
     * 有界读取响应体：按字节累计并在超过上限时失败，避免被入侵的目录端点用超大响应打 OOM。
     * 先累计字节再一次性解码，保证多字节 UTF-8 字符不被分块边界截断。
     */
    private fun readBoundedBody(input: java.io.InputStream): String {
        val out = java.io.ByteArrayOutputStream()
        val buffer = ByteArray(READ_BUFFER_BYTES)
        var total = 0
        while (true) {
            val read = input.read(buffer)
            if (read < 0) break
            total += read
            require(total <= MAX_CATALOG_BODY_BYTES) { "catalog response exceeds size limit" }
            out.write(buffer, 0, read)
        }
        return out.toString(Charsets.UTF_8.name())
    }

    /** 组装非成功状态码的异常文案，区分客户端错误、服务端错误与其他，便于上游诊断。 */
    private fun buildFailureMessage(code: Int): String {
        val category = when {
            code in HTTP_CLIENT_ERROR_RANGE -> "client_error"
            code >= HTTP_SERVER_ERROR_THRESHOLD -> "server_error"
            else -> "non_success"
        }
        val base = "catalog request failed category=$category code=$code"
        // 服务端错误正文可能回显请求凭据，诊断只保留类别和状态码。
        return base
    }

    private companion object {
        val HTTP_HEADER_NAME_PATTERN = Regex("^[!#$%&'*+.^_`|~0-9A-Za-z-]+$")
        private const val METHOD_GET = "GET"
        private const val MIME_JSON = "application/json"
        private const val HEADER_ACCEPT = "Accept"
        private const val HEADER_IF_NONE_MATCH = "If-None-Match"
        private const val HEADER_IF_MODIFIED_SINCE = "If-Modified-Since"
        private const val HEADER_ETAG = "ETag"
        private const val HEADER_LAST_MODIFIED = "Last-Modified"
        private const val HEADER_CONTENT_LENGTH = "Content-Length"
        private const val HTTP_NOT_MODIFIED = 304

        /** 目录响应体上限 4MB：正常目录远小于此，超限按失败降级，防止超大响应打 OOM。 */
        private const val MAX_CATALOG_BODY_BYTES = 4L * 1024L * 1024L
        private const val READ_BUFFER_BYTES = 8 * 1024

        // 车机弱网下 1.5s 几乎必超时，导致 HTTP 缓存形同虚设；放宽到 8s/15s。
        private const val CONNECT_TIMEOUT_MILLIS = 8_000
        private const val READ_TIMEOUT_MILLIS = 15_000
        private const val HTTP_SERVER_ERROR_THRESHOLD = 500
        private val HTTP_CLIENT_ERROR_RANGE = 400..499
        private val SUCCESS_CODE_RANGE = 200..299
    }
}
