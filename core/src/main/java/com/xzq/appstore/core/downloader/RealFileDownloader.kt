package com.xzq.appstore.core.downloader

import com.xzq.appstore.core.logger.AppLogger
import com.xzq.appstore.core.policy.StorageBudget
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.net.HttpURLConnection
import java.net.SocketTimeoutException
import java.net.URL

class RealFileDownloader(
    /** 下载元数据与分片状态存储。 */
    private val store: DownloadStore,
    /** 下载源决策器，负责决定是否走真实 HTTP 或兜底实现。 */
    private val sourceResolver: DownloadSourceResolver,
    /** 分片规划器，负责根据文件大小生成分片方案。 */
    private val segmentPlanner: SegmentPlanner = SegmentPlanner(),
    /** 当下载源不允许真实 HTTP 时使用的兜底下载器。 */
    private val fallbackDownloader: FileDownloader? = null,
    /** 每次 HEAD/GET 请求都携带的 CDN 鉴权头；签名 URL 模式保持为空。 */
    private val requestHeaders: Map<String, String> = emptyMap(),
    /** 建立连接的超时时间。 */
    private val connectTimeoutMs: Int = DEFAULT_CONNECT_TIMEOUT_MS,
    /** 读取响应体的超时时间。 */
    private val readTimeoutMs: Int = DEFAULT_READ_TIMEOUT_MS,
    /** 单次从输入流读取的缓冲区大小。 */
    private val chunkBytes: Int = DEFAULT_CHUNK_BYTES,
    /** 单个下载任务允许同时执行的最大分片数。 */
    private val maxParallelSegments: Int = DEFAULT_MAX_PARALLEL_SEGMENTS,
    /** 单个分片的最大重试次数。 */
    private val maxSegmentRetryCount: Int = DEFAULT_MAX_SEGMENT_RETRY_COUNT,
    /** 运行态刷盘节流间隔，避免每 32KB 一次全量重写。 */
    private val runningFlushIntervalMs: Long = DEFAULT_RUNNING_FLUSH_INTERVAL_MS,
    /** Running 事件发射节流间隔，避免每 32KB 一次事件风暴；0 表示不节流。 */
    private val runningEventIntervalMs: Long = DEFAULT_RUNNING_EVENT_INTERVAL_MS,
    /** 合并前测试钩子，供测试场景注入分片文件扰动。 */
    private val beforeMergeHook: ((segments: List<DownloadSegmentRecord>, finalFile: File) -> Unit)? = null,
    /** 由平台适配器按目标目录提供可写空间；同时检查分片和最终产物所在目录。 */
    private val availableSpace: (File) -> Long,
    private val logger: AppLogger = AppLogger(),
    /** 每次 HEAD/GET/Range 请求读取最新的短期凭证。 */
    private val requestHeadersProvider: (String) -> Map<String, String> = { emptyMap() },
    /** 分片写盘前测试钩子，用于注入磁盘写失败并验证错误归类；生产环境保持为空。 */
    private val beforeSegmentWriteHook: (() -> Unit)? = null,
) : FileDownloader {
    override suspend fun clearTaskCache(taskId: String) = withContext(Dispatchers.IO) {
        store.clearTask(taskId)
        releaseTaskCache(taskId)
    }

    init {
        require(requestHeaders.keys.all(HTTP_HEADER_NAME_PATTERN::matches)) {
            "download request contains an invalid HTTP header name"
        }
        require(requestHeaders.values.none { it.contains('\r') || it.contains('\n') }) {
            "download request contains an invalid HTTP header value"
        }
    }

    /** 分片内存缓存：taskId -> (segmentId -> record)，避免每 32KB 触发全量 JSON 读写。 */
    private val segmentCache: MutableMap<String, MutableMap<String, DownloadSegmentRecord>> = mutableMapOf()

    /** 上次运行态刷盘时间（纳秒，单调钟），用于节流。 */
    private val lastFlushNanos: MutableMap<String, Long> = mutableMapOf()

    /** 上次 Running 事件发射时间（纳秒，单调钟，按任务），用于节流高频进度事件。 */
    private val runningEventLastEmitNanos: MutableMap<String, Long> = mutableMapOf()

    /** 保护 segmentCache / 节流时间戳的锁。 */
    private val segmentCacheLock = Any()

    /**
     * 执行真实文件下载。
     *
     * 流程包括下载源决策、远端元数据探测、分片规划、分片下载、合并和文件校验。
     */
    override suspend fun download(
        request: DownloadRequest,
        control: DownloadExecutionControl,
        onEvent: suspend (DownloadEvent) -> Unit,
    ) = withContext(Dispatchers.IO) {
        // 先决定当前请求是否允许走真实 HTTP；不允许时直接回退到兜底实现。
        val sourceDecision = sourceResolver.resolve(request.sourcePolicy, request.url)
        // 环境禁止模拟且真实下载不可用时拒绝：绝不能交给兜底实现产出假 APK 并报「完成」。
        if (sourceDecision.policy == DownloadSourcePolicy.REJECTED) {
            onEvent(DownloadEvent.Failed(DownloadFailureCode.UNKNOWN, sourceDecision.reason))
            return@withContext
        }
        if (sourceDecision.policy != DownloadSourcePolicy.DIRECT_HTTP) {
            fallbackDownloader?.download(request, control, onEvent) ?: onEvent(DownloadEvent.Failed(DownloadFailureCode.UNKNOWN, sourceDecision.reason))
            return@withContext
        }

        val probeResult = probeAndResolveTotalBytes(request, control, onEvent) ?: return@withContext
        val (meta, totalBytes) = probeResult
        downloadSegments(request, meta, totalBytes, control, onEvent)
    }

    /** Range 被服务端忽略时，清理分片并最多降级一次完整下载。 */
    private suspend fun downloadSegments(
        request: DownloadRequest,
        meta: DownloadRemoteMeta,
        totalBytes: Long,
        control: DownloadExecutionControl,
        onEvent: suspend (DownloadEvent) -> Unit,
    ) {
        request.targetFile.parentFile?.mkdirs()
        if (!StorageBudget.fits(availableSpace(requireNotNull(request.targetFile.parentFile)), totalBytes.coerceAtLeast(0))) {
            onEvent(DownloadEvent.Failed(DownloadFailureCode.STORAGE_INSUFFICIENT, DownloaderText.FAILURE_STORAGE_INSUFFICIENT))
            return
        }
        val plannedSegments = preparePlannedSegments(request, totalBytes, meta.supportsRange)
        try {
            if (!hasDownloadSpace(request, totalBytes)) {
                onEvent(DownloadEvent.Failed(DownloadFailureCode.STORAGE_INSUFFICIENT, DownloaderText.FAILURE_STORAGE_INSUFFICIENT))
                return
            }
            val batchResult = executeBatches(request, meta, plannedSegments, totalBytes, control, onEvent)
            if (meta.supportsRange && batchResult.failedResult?.code == DownloadFailureCode.RANGE_NOT_SUPPORTED &&
                batchResult.stoppedReason == null && !control.isStopRequested()
            ) {
                downloadSegments(request, meta.copy(supportsRange = false), totalBytes, control, onEvent)
                return
            }
            if (dispatchBatchOutcome(request, batchResult, totalBytes, control, onEvent)) {
                return
            }

            finalizeDownload(request, plannedSegments, batchResult.segmentResults, totalBytes, control, onEvent)
        } finally {
            // 本次执行无论以哪种方式终止（完成/停止/失败/异常），都释放该任务的内存缓存；
            // 终态分片在此之前已刷盘，恢复或重试时由 preparePlannedSegments 从存储重建。
            releaseTaskCache(request.taskId)
        }
    }

    /** 基于元数据与历史分片记录生成本次下载的分片方案，并落盘。 */
    private fun preparePlannedSegments(request: DownloadRequest, totalBytes: Long, supportsRange: Boolean): List<DownloadSegmentRecord> {
        request.targetFile.parentFile?.mkdirs()
        val taskTempDir = store.getTaskTempDir(request.taskId)
        // 分片阶段只确认目标目录可写，不创建空目标文件：业务层冷启动恢复按「目标文件存在则其大小即进度」
        // 判断，空占位会把已落盘的分片进度误判为 0。
        if (request.targetFile.parentFile?.canWrite() != true) {
            throw IOException(DownloaderText.FAILURE_STORAGE_IO)
        }
        if (!supportsRange) store.clearSegments(request.taskId)
        var existingSegments = store.readSegments(request.taskId)
        if (existingSegments.isEmpty() || !DownloadSegmentValidator.isValid(request.taskId, taskTempDir, existingSegments, totalBytes)) {
            store.clearSegments(request.taskId)
            existingSegments = emptyList()
        }
        val plannedSegments = segmentPlanner.plan(
            taskId = request.taskId,
            tempDir = taskTempDir,
            totalBytes = totalBytes,
            requestedSegmentCount = REQUESTED_SEGMENT_COUNT,
            existingSegments = existingSegments,
            allowRanges = supportsRange,
        ).sortedBy { it.index }
        store.saveSegments(request.taskId, plannedSegments)
        // 同步加载内存缓存，后续 saveSegmentRecord 走缓存层，避免热路径全量 JSON 读写。
        synchronized(segmentCacheLock) {
            segmentCache[request.taskId] = plannedSegments.associateBy { it.segmentId }.toMutableMap()
            lastFlushNanos[request.taskId] = System.nanoTime()
        }
        return plannedSegments
    }

    /** 把批次结果归一化为停止/失败事件；返回 true 表示已发出终止事件，调用方应直接返回。 */
    private suspend fun dispatchBatchOutcome(
        request: DownloadRequest,
        batchResult: BatchResult,
        totalBytes: Long,
        control: DownloadExecutionControl,
        onEvent: suspend (DownloadEvent) -> Unit,
    ): Boolean {
        if (batchResult.stoppedReason != null) {
            onEvent(
                DownloadEvent.Stopped(
                    reason = requireNotNull(batchResult.stoppedReason),
                    downloadedBytes = calculateAggregateDownloaded(request.taskId),
                    totalBytes = totalBytes,
                ),
            )
            return true
        }
        if (emitStoppedIfRequested(request, control, onEvent, totalBytes)) {
            return true
        }
        batchResult.failedResult?.let { failure ->
            onEvent(
                DownloadEvent.Failed(
                    code = failure.code ?: DownloadFailureCode.UNKNOWN,
                    message = failure.message ?: (failure.code?.displayText ?: DownloaderText.UNKNOWN_DOWNLOAD_FAILURE),
                    retryable = failure.code?.retryable ?: true,
                ),
            )
            return true
        }
        return false
    }

    /** 探测远端元数据、校验 ETag/Last-Modified 并解析总字节数。返回 null 表示已发送终止事件。 */
    private suspend fun probeAndResolveTotalBytes(
        request: DownloadRequest,
        control: DownloadExecutionControl,
        onEvent: suspend (DownloadEvent) -> Unit,
    ): Pair<DownloadRemoteMeta, Long>? {
        if (emitStoppedIfRequested(request, control, onEvent, request.totalBytes)) {
            return null
        }
        onEvent(DownloadEvent.Waiting)
        val previousMeta = store.readMeta(request.taskId)
        val meta = try {
            probeRemoteMeta(request.url, control)
        } catch (e: HttpProbeException) {
            if (!emitStoppedIfRequested(request, control, onEvent, request.totalBytes)) {
                onEvent(DownloadEvent.Failed(e.failureCode, e.message ?: e.failureCode.displayText))
            }
            return null
        } catch (e: SocketTimeoutException) {
            if (emitStoppedIfRequested(request, control, onEvent, request.totalBytes)) {
                return null
            }
            onEvent(DownloadEvent.Failed(DownloadFailureCode.NETWORK_TIMEOUT, e.message ?: DownloadFailureCode.NETWORK_TIMEOUT.displayText))
            return null
        } catch (e: IOException) {
            if (emitStoppedIfRequested(request, control, onEvent, request.totalBytes)) {
                return null
            }
            onEvent(DownloadEvent.Failed(DownloadFailureCode.NETWORK_INTERRUPTED, e.message ?: DownloadFailureCode.NETWORK_INTERRUPTED.displayText))
            return null
        }
        val effectiveMeta = meta.copy(supportsRange = meta.supportsRange && rangeValidator(meta) != null &&
            (meta.contentLength > 0L || request.totalBytes > 0L))
        store.saveMeta(request.taskId, effectiveMeta)
        onEvent(DownloadEvent.MetaReady(effectiveMeta))

        // 如果远端文件已经变化，就终止当前续传，避免把不同版本文件拼到一起。
        if (remoteIdentityChanged(request.eTag, request.lastModified, request.totalBytes, meta) ||
            (store.readSegments(request.taskId).isNotEmpty() && previousMeta != null &&
                remoteIdentityChanged(previousMeta.eTag, previousMeta.lastModified, previousMeta.contentLength, meta))) {
            store.clearSegments(request.taskId)
            onEvent(DownloadEvent.Failed(DownloadFailureCode.REMOTE_FILE_CHANGED, DownloaderText.REMOTE_FILE_CHANGED_REDOWNLOAD, false))
            return null
        }
        if (store.readSegments(request.taskId).isNotEmpty() &&
            (previousMeta == null || rangeValidator(previousMeta) == null || rangeValidator(meta) == null)) {
            store.clearSegments(request.taskId)
        }

        val totalBytes = when {
            request.totalBytes > 0L -> request.totalBytes
            meta.contentLength > 0L -> meta.contentLength
            else -> 0L
        }
        if (emitStoppedIfRequested(request, control, onEvent, totalBytes)) {
            return null
        }
        return Pair(effectiveMeta, totalBytes)
    }

    /** 续传身份必须同时满足已有 validator 和已知长度；validator 消失也属于身份变化。 */
    private fun remoteIdentityChanged(eTag: String?, lastModified: String?, contentLength: Long, meta: DownloadRemoteMeta): Boolean =
        (eTag != null && eTag != meta.eTag) || (lastModified != null && lastModified != meta.lastModified) ||
            (contentLength > 0L && meta.contentLength > 0L && contentLength != meta.contentLength)

    /** If-Range 仅使用强 ETag；无法证明 Last-Modified 为强 validator 时采用单次完整响应。 */
    private fun rangeValidator(meta: DownloadRemoteMeta): String? =
        meta.eTag?.takeIf { it.length >= 2 && it.startsWith('"') && it.endsWith('"') &&
            it.substring(1, it.lastIndex).all { char -> char == '!' || char in '#'..'~' || char in '\u0080'..'\u00ff' } }

    /** 分批执行分片下载，受 maxParallelSegments 控制并发度。 */
    private suspend fun executeBatches(
        request: DownloadRequest,
        meta: DownloadRemoteMeta,
        plannedSegments: List<DownloadSegmentRecord>,
        totalBytes: Long,
        control: DownloadExecutionControl,
        onEvent: suspend (DownloadEvent) -> Unit,
    ): BatchResult {
        val eventMutex = Mutex()
        val segmentResults = mutableListOf<SegmentResult>()
        var failedResult: SegmentResult? = null
        var stoppedReason: DownloadStopReason? = null

        coroutineScope {
            for (batch in plannedSegments.chunked(maxParallelSegments.coerceAtLeast(1))) {
                val results = batch.map { segment ->
                    async(Dispatchers.IO) {
                        downloadSegmentWithRetry(request, meta, segment, control) { speed ->
                            eventMutex.withLock {
                                if (control.isStopRequested()) {
                                    return@withLock
                                }
                                // Running 事件按任务节流：终止事件自带最终字节数，中间精度损失无影响。
                                if (!shouldEmitRunningEvent(request.taskId)) {
                                    return@withLock
                                }
                                onEvent(
                                    DownloadEvent.Running(
                                        downloadedBytes = calculateAggregateDownloaded(request.taskId),
                                        totalBytes = totalBytes,
                                        speedBytesPerSec = speed,
                                    ),
                                )
                            }
                        }
                    }
                }.awaitAll()

                val firstStopped = results.firstOrNull { it.stopReason != null }
                if (firstStopped != null) {
                    stoppedReason = firstStopped.stopReason
                    break
                }
                val firstFailure = results.firstOrNull { !it.success }
                if (firstFailure != null) {
                    failedResult = firstFailure
                    break
                }
                segmentResults += results
            }
        }
        return BatchResult(segmentResults, failedResult, stoppedReason)
    }

    /** 合并分片、校验文件并收口完成事件。 */
    private suspend fun finalizeDownload(
        request: DownloadRequest,
        plannedSegments: List<DownloadSegmentRecord>,
        segmentResults: List<SegmentResult>,
        totalBytes: Long,
        control: DownloadExecutionControl,
        onEvent: suspend (DownloadEvent) -> Unit,
    ) {
        // 合并是整包级 IO，进入前先响应停止请求，避免已经收到暂停/取消还白写一遍完整文件。
        if (emitStoppedIfRequested(request, control, onEvent, totalBytes)) {
            return
        }
        val finalFile = request.targetFile
        if (finalFile.exists()) finalFile.delete()
        if (!StorageBudget.fits(availableSpace(requireNotNull(finalFile.parentFile)), calculateAggregateDownloaded(request.taskId))) {
            onEvent(DownloadEvent.Failed(DownloadFailureCode.STORAGE_INSUFFICIENT, DownloaderText.FAILURE_STORAGE_INSUFFICIENT))
            return
        }
        // 合并前预留测试钩子，便于验证分片文件被破坏时的收口行为。
        beforeMergeHook?.invoke(plannedSegments, finalFile)
        val mergeError = DownloadFileHelper.mergeSegments(plannedSegments, finalFile)
        if (emitStoppedIfRequested(request, control, onEvent, totalBytes)) {
            // 合并期间收到停止：删除未经长度与校验值验证的合并产物，避免被误认为可用 APK；
            // 分片全部保留，恢复后无需重新下载即可重新合并。
            finalFile.delete()
            return
        }
        if (mergeError != null) {
            // 合并失败留下的半成品不可信，删除以免被存在性复用误判为可用产物；保留诊断信息。
            finalFile.delete()
            onEvent(DownloadEvent.Failed(DownloadFailureCode.MERGE_FAILED, mergeError, false))
            return
        }

        // 合并完成后做长度和校验值验证，确保最终产物可信。
        val finalSize = finalFile.length()
        val verification = DownloadFileHelper.verifyFile(finalFile, totalBytes, request.checksumType, request.checksumValue)
        if (!verification.ok) {
            // 校验失败的产物同样删除：留着会让「已完成」的存在性复用反复指向同一份坏文件。
            finalFile.delete()
            onEvent(DownloadEvent.Failed(verification.code, verification.message, verification.code.retryable))
            return
        }

        // 最终成功后把所有分片状态统一收口为已完成。
        plannedSegments.forEach { seg ->
            saveSegmentRecord(
                request = request,
                segment = seg,
                downloadedBytes = File(seg.tmpFilePath).takeIf { it.exists() }?.length() ?: seg.downloadedBytes,
                status = DownloaderText.STATUS_COMPLETED,
                retryCount = segmentResults.firstOrNull { it.segmentId == seg.segmentId }?.attempts ?: request.attempt,
            )
        }
        // 成功产物不因缓存清理失败变成下载失败，保留堆栈供诊断。
        try {
            store.clearTask(request.taskId)
        } catch (failure: Exception) {
            logger.w("FileDownloader", "Unable to clear completed task cache", failure)
        }
        onEvent(DownloadEvent.Completed(finalFile, if (totalBytes > 0L) totalBytes else finalSize))
    }

    /** 带重试策略地下载单个分片。 */
    private suspend fun downloadSegmentWithRetry(
        request: DownloadRequest,
        meta: DownloadRemoteMeta,
        segment: DownloadSegmentRecord,
        control: DownloadExecutionControl,
        onProgress: suspend (speedBytesPerSec: Long) -> Unit,
    ): SegmentResult {
        var attempt = 0
        while (attempt <= maxSegmentRetryCount) {
            control.currentStopReason()?.let { reason ->
                return SegmentResult(segment.segmentId, false, stopReason = reason, attempts = attempt)
            }
            val result = downloadSingleSegment(request, meta, segment, control, attempt, onProgress)
            if (result.success) {
                return result
            }
            if (result.stopReason != null) {
                return result
            }
            if (!(result.code?.retryable ?: false) || attempt >= maxSegmentRetryCount) {
                return result
            }
            attempt++
        }
        return SegmentResult(
            segment.segmentId,
            false,
            code = DownloadFailureCode.UNKNOWN,
            message = DownloaderText.SEGMENT_DOWNLOAD_FAILED,
            attempts = maxSegmentRetryCount,
        )
    }

    /** 下载单个分片，并在下载过程中持续写入分片状态。 */
    private suspend fun downloadSingleSegment(
        request: DownloadRequest,
        meta: DownloadRemoteMeta,
        segment: DownloadSegmentRecord,
        control: DownloadExecutionControl,
        attempt: Int,
        onProgress: suspend (speedBytesPerSec: Long) -> Unit,
    ): SegmentResult {
        val partFile = File(segment.tmpFilePath)
        if (!partFile.exists()) {
            try {
                partFile.createNewFile()
            } catch (createFailure: IOException) {
                return handleSegmentError(SegmentWriteIOException(createFailure), 0L, partFile, request, segment, attempt, control)
            }
        }

        // 通过已有文件大小和历史记录计算续传起点。
        val expectedLength = if (segment.endByte >= segment.startByte) segment.endByte - segment.startByte + 1 else -1L
        if (!meta.supportsRange || (expectedLength > 0 && partFile.length() > expectedLength)) {
            try {
                RandomAccessFile(partFile, "rw").use { it.setLength(0) }
            } catch (truncateFailure: IOException) {
                return handleSegmentError(SegmentWriteIOException(truncateFailure), 0L, partFile, request, segment, attempt, control)
            }
        }
        val existingBytes = partFile.length()
        val resumeOffset = if (existingBytes > 0L) segment.startByte + existingBytes else segment.startByte

        control.currentStopReason()?.let { reason ->
            saveSegmentRecord(request, segment, existingBytes, stopStatus(reason), retryCount = attempt)
            return SegmentResult(segment.segmentId, false, stopReason = reason, attempts = attempt)
        }

        if (expectedLength > 0 && existingBytes == expectedLength) {
            saveSegmentRecord(request, segment, existingBytes, DownloaderText.STATUS_COMPLETED, attempt)
            return SegmentResult(segment.segmentId, true, attempts = attempt)
        }

        saveSegmentRecord(
            request,
            segment,
            existingBytes,
            if (existingBytes > 0L) DownloaderText.STATUS_RESUMING else DownloaderText.STATUS_WAITING,
            retryCount = attempt,
        )

        // 根据分片起止字节发起 Range 请求。建连与重定向阶段的失败与传输阶段同等归类，
        // 不能逃逸到编排层被误报为未知错误。
        val connection = try {
            openConnection(
                request.url,
                rangeStart = if (meta.supportsRange) resumeOffset else null,
                rangeEnd = if (segment.endByte >= segment.startByte) segment.endByte else null,
                ifRange = if (meta.supportsRange) rangeValidator(meta) else null,
                control = control,
            )
        } catch (connectFailure: IOException) {
            return handleSegmentError(connectFailure, existingBytes, partFile, request, segment, attempt, control)
        }
        val removeInterrupt = control.registerInterrupt { connection.disconnect() }

        return try {
            transferSegmentBytes(connection, partFile, existingBytes, request, segment, attempt, control, meta, onProgress)
        } catch (e: SocketTimeoutException) {
            handleSegmentError(e, existingBytes, partFile, request, segment, attempt, control)
        } catch (e: IOException) {
            handleSegmentError(e, existingBytes, partFile, request, segment, attempt, control)
        } finally {
            removeInterrupt()
            connection.disconnect()
        }
    }

    /** 在已建立连接的分片上完成响应码校验、流式写入与完整性校验。 */
    private suspend fun transferSegmentBytes(
        connection: HttpURLConnection,
        partFile: File,
        existingBytes: Long,
        request: DownloadRequest,
        segment: DownloadSegmentRecord,
        attempt: Int,
        control: DownloadExecutionControl,
        meta: DownloadRemoteMeta,
        onProgress: suspend (speedBytesPerSec: Long) -> Unit,
    ): SegmentResult {
        control.currentStopReason()?.let { reason ->
            saveSegmentRecord(request, segment, existingBytes, stopStatus(reason), retryCount = attempt)
            return SegmentResult(segment.segmentId, false, stopReason = reason, attempts = attempt)
        }
        val codeError = interpretResponseCode(connection.responseCode, segment, attempt, meta.supportsRange)
        if (codeError != null) {
            return codeError
        }
        if (meta.supportsRange) {
            val rangeError = validateRangeResponse(connection, existingBytes, segment, attempt,
                meta.copy(contentLength = meta.contentLength.takeIf { it > 0L } ?: request.totalBytes))
            if (rangeError != null) return rangeError
        } else if (connection.responseCode != HttpURLConnection.HTTP_OK) {
            return SegmentResult(segment.segmentId, false, code = DownloadFailureCode.RANGE_NOT_SUPPORTED, message = DownloaderText.RANGE_RESPONSE_INVALID, attempts = attempt)
        }

        // 从输入流写入分片文件，实时上报进度。打开与定位失败属于磁盘故障，不能误判为网络中断。
        val out = try {
            RandomAccessFile(partFile, "rw").also { raf ->
                if (existingBytes > 0L) raf.seek(existingBytes) else raf.setLength(0L)
            }
        } catch (openFailure: IOException) {
            throw SegmentWriteIOException(openFailure)
        }
        out.use { raf ->
            connection.inputStream.use { input ->
                val writeResult = writeSegmentToFile(input, raf, existingBytes, request, segment, attempt, control, onProgress)
                if (writeResult != null) {
                    return writeResult
                }
            }
        }

        val completionError = checkSegmentCompletion(partFile, existingBytes, segment, request, attempt)
        if (completionError != null) {
            return completionError
        }
        return SegmentResult(segment.segmentId, true, attempts = attempt)
    }

    /** 按响应码归一化失败原因，返回 null 表示响应正常可以继续下载。 */
    private fun interpretResponseCode(code: Int, segment: DownloadSegmentRecord, attempt: Int, requestedRange: Boolean): SegmentResult? = when {
        code in HTTP_SUCCESS_RANGE -> null

        // Range 416 进入上层至多一次完整下载降级，避免继续发送同一个无效范围。
        code == HTTP_RANGE_NOT_SATISFIABLE -> {
            SegmentResult(
                segment.segmentId,
                false,
                code = if (requestedRange) DownloadFailureCode.RANGE_NOT_SUPPORTED else DownloadFailureCode.HTTP_4XX,
                message = "HTTP 416 range not satisfiable",
                attempts = attempt,
            )
        }

        code in HTTP_CLIENT_ERROR_RANGE -> SegmentResult(
            segment.segmentId,
            false,
            code = DownloadFailureCode.HTTP_4XX,
            message = "HTTP $code",
            attempts = attempt,
        )

        code >= HTTP_SERVER_ERROR_THRESHOLD -> SegmentResult(
            segment.segmentId,
            false,
            code = DownloadFailureCode.HTTP_5XX,
            message = "HTTP $code",
            attempts = attempt,
        )

        else -> SegmentResult(segment.segmentId, false, code = DownloadFailureCode.HTTP_4XX, message = "Unexpected HTTP $code", attempts = attempt)
    }

    /** 校验服务器实际返回的字节区间，避免把错位数据拼入 APK。 */
    private fun validateRangeResponse(connection: HttpURLConnection, existingBytes: Long, segment: DownloadSegmentRecord, attempt: Int, meta: DownloadRemoteMeta): SegmentResult? {
        if (connection.responseCode == HttpURLConnection.HTTP_OK) {
            return SegmentResult(segment.segmentId, false, code = DownloadFailureCode.RANGE_NOT_SUPPORTED, message = DownloaderText.RANGE_RESPONSE_INVALID, attempts = attempt)
        }
        val range = CONTENT_RANGE_PATTERN.matchEntire(connection.getHeaderField("Content-Range").orEmpty())
        val start = range?.groupValues?.get(1)?.toLongOrNull()
        val end = range?.groupValues?.get(2)?.toLongOrNull()
        val total = range?.groupValues?.get(3)?.toLongOrNull()
        val valid = connection.responseCode == HttpURLConnection.HTTP_PARTIAL && start == segment.startByte + existingBytes &&
            end != null && end >= start && (segment.endByte < segment.startByte || end == segment.endByte) &&
            total != null && total > end && (meta.contentLength <= 0L || total == meta.contentLength) &&
            (meta.eTag == null || connection.getHeaderField("ETag") == meta.eTag)
        return if (valid) null else SegmentResult(segment.segmentId, false, code = DownloadFailureCode.REMOTE_FILE_CHANGED, message = DownloaderText.RANGE_RESPONSE_INVALID, attempts = attempt)
    }

    /** 从输入流持续写入分片文件，遇到停止请求时提前返回失败结果。 */
    private suspend fun writeSegmentToFile(
        input: java.io.InputStream,
        out: RandomAccessFile,
        existingBytes: Long,
        request: DownloadRequest,
        segment: DownloadSegmentRecord,
        attempt: Int,
        control: DownloadExecutionControl,
        onProgress: suspend (speedBytesPerSec: Long) -> Unit,
    ): SegmentResult? {
        val buffer = ByteArray(chunkBytes)
        var segmentDownloaded = existingBytes
        var bytesUntilSpaceCheck = 0L
        val startedAt = System.currentTimeMillis()
        var read = input.read(buffer)
        while (read >= 0) {
            control.currentStopReason()?.let { reason ->
                saveSegmentRecord(request, segment, segmentDownloaded, stopStatus(reason), retryCount = attempt)
                return SegmentResult(segment.segmentId, false, stopReason = reason, attempts = attempt)
            }
            val expectedLength = segment.endByte - segment.startByte + 1
            if (segment.endByte >= segment.startByte && read.toLong() > expectedLength - segmentDownloaded) {
                return SegmentResult(segment.segmentId, false, code = DownloadFailureCode.FILE_INCOMPLETE, message = "Segment response exceeds requested length", attempts = attempt)
            }
            if (bytesUntilSpaceCheck <= 0L) {
                val total = synchronized(segmentCacheLock) {
                    segmentCache[request.taskId]?.values?.maxOfOrNull { it.endByte + 1 } ?: 0L
                }
                if (!hasDownloadSpace(request, total)) {
                    saveSegmentRecord(request, segment, segmentDownloaded, DownloaderText.STATUS_FAILED_IO, retryCount = attempt)
                    return SegmentResult(segment.segmentId, false, code = DownloadFailureCode.STORAGE_INSUFFICIENT,
                        message = DownloaderText.FAILURE_STORAGE_INSUFFICIENT, attempts = attempt)
                }
                bytesUntilSpaceCheck = StorageBudget.CHECK_INTERVAL_BYTES
            }
            try {
                beforeSegmentWriteHook?.invoke()
                out.write(buffer, 0, read)
            } catch (writeFailure: IOException) {
                // 写盘失败（ENOSPC、只读文件系统等）必须与网络读失败区分归类。
                throw SegmentWriteIOException(writeFailure)
            }
            bytesUntilSpaceCheck -= read
            segmentDownloaded += read
            saveSegmentRecord(request, segment, segmentDownloaded, DownloaderText.STATUS_RUNNING, retryCount = attempt)
            val elapsedMs = (System.currentTimeMillis() - startedAt).coerceAtLeast(1L)
            val speed = ((segmentDownloaded - existingBytes).coerceAtLeast(1L) * SPEED_CALCULATION_BASE / elapsedMs).coerceAtLeast(1L)
            onProgress(speed)
            read = input.read(buffer)
        }
        return null
    }

    private fun hasDownloadSpace(request: DownloadRequest, total: Long): Boolean {
        val available = minOf(availableSpace(store.getTaskTempDir(request.taskId)), availableSpace(requireNotNull(request.targetFile.parentFile)))
        val paths = synchronized(segmentCacheLock) { segmentCache[request.taskId]?.values?.map { it.tmpFilePath }.orEmpty() }
        return StorageBudget.canDownload(available, total, paths.sumOf { File(it).length() })
    }

    /** 校验分片下载完整性，返回 null 表示通过。 */
    private fun checkSegmentCompletion(
        partFile: File,
        existingBytes: Long,
        segment: DownloadSegmentRecord,
        request: DownloadRequest,
        attempt: Int,
    ): SegmentResult? {
        val finalDownloaded = maxOf(existingBytes, partFile.length())
        val expectedLength = if (segment.endByte >= segment.startByte) (segment.endByte - segment.startByte + 1L) else finalDownloaded
        if (expectedLength > 0L && finalDownloaded < expectedLength) {
            saveSegmentRecord(request, segment, finalDownloaded, DownloaderText.STATUS_FAILED_INCOMPLETE, retryCount = attempt)
            return SegmentResult(
                segment.segmentId,
                false,
                code = DownloadFailureCode.FILE_INCOMPLETE,
                message = DownloaderText.SEGMENT_FILE_INCOMPLETE,
                attempts = attempt,
            )
        }
        saveSegmentRecord(request, segment, finalDownloaded, DownloaderText.STATUS_COMPLETED, retryCount = attempt)
        return null
    }

    /** 统一处理分片下载过程中的超时和 IO 异常。 */
    private fun handleSegmentError(
        e: Throwable,
        existingBytes: Long,
        partFile: File,
        request: DownloadRequest,
        segment: DownloadSegmentRecord,
        attempt: Int,
        control: DownloadExecutionControl,
    ): SegmentResult {
        val downloadedBytes = maxOf(existingBytes, partFile.takeIf { it.exists() }?.length() ?: 0L)
        val stopReason = control.currentStopReason()
        if (stopReason != null) {
            saveSegmentRecord(request, segment, downloadedBytes, stopStatus(stopReason), retryCount = attempt)
            return SegmentResult(segment.segmentId, false, stopReason = stopReason, attempts = attempt)
        }
        return when (e) {
            is SocketTimeoutException -> {
                saveSegmentRecord(request, segment, downloadedBytes, DownloaderText.STATUS_FAILED_TIMEOUT, retryCount = attempt)
                SegmentResult(
                    segment.segmentId,
                    false,
                    code = DownloadFailureCode.NETWORK_TIMEOUT,
                    message = e.message ?: DownloadFailureCode.NETWORK_TIMEOUT.displayText,
                    attempts = attempt,
                )
            }

            // 磁盘写失败单独归类：写满（ENOSPC）不可重试，其余磁盘故障按可重试 STORAGE_IO 上报，
            // 避免把永久性磁盘问题当作网络抖动无限重试。
            is SegmentWriteIOException -> {
                val spaceExhausted = isSpaceExhausted(e)
                saveSegmentRecord(request, segment, downloadedBytes, DownloaderText.STATUS_FAILED_IO, retryCount = attempt)
                SegmentResult(
                    segment.segmentId,
                    false,
                    code = if (spaceExhausted) DownloadFailureCode.STORAGE_INSUFFICIENT else DownloadFailureCode.STORAGE_IO,
                    message = if (spaceExhausted) DownloaderText.FAILURE_STORAGE_INSUFFICIENT else e.message ?: DownloadFailureCode.STORAGE_IO.displayText,
                    attempts = attempt,
                )
            }

            else -> {
                saveSegmentRecord(request, segment, downloadedBytes, DownloaderText.STATUS_FAILED_IO, retryCount = attempt)
                SegmentResult(
                    segment.segmentId,
                    false,
                    code = DownloadFailureCode.NETWORK_INTERRUPTED,
                    message = e.message ?: DownloadFailureCode.NETWORK_INTERRUPTED.displayText,
                    attempts = attempt,
                )
            }
        }
    }

    /** 分片写盘失败专用异常，用于在统一异常出口区分磁盘故障与网络故障。 */
    private class SegmentWriteIOException(cause: IOException) : IOException(cause.message, cause)

    /** 通过异常消息链识别磁盘写满，区分需要用户清理空间的硬故障与可重试的瞬时 IO 错误。 */
    private fun isSpaceExhausted(error: Throwable): Boolean {
        val messages = generateSequence(error) { it.cause }.mapNotNull { it.message }.joinToString(" ")
        return messages.contains("ENOSPC", ignoreCase = true) || messages.contains("No space left", ignoreCase = true)
    }

    /** 聚合所有分片的已下载字节数，用于计算任务级进度。优先读内存缓存，避免热路径磁盘 IO。 */
    private fun calculateAggregateDownloaded(taskId: String): Long {
        // 锁内只取内存快照；缓存未命中时的磁盘读放到锁外，避免慢 IO 阻塞所有并发分片的进度写入与停止响应。
        val cached = synchronized(segmentCacheLock) { segmentCache[taskId]?.values?.toList() }
        val segments = cached ?: store.readSegments(taskId)
        return segments.sumOf { seg ->
            maxOf(seg.downloadedBytes, File(seg.tmpFilePath).takeIf { it.exists() }?.length() ?: 0L)
        }
    }

    /**
     * 保存单个分片的最新状态。
     *
     * 写入内存缓存，并按节流策略决定是否同步刷盘：
     * - 非运行态（完成/失败/暂停/取消等）立即刷盘；
     * - 运行态按 [runningFlushIntervalMs] 节流，避免每 32KB 一次全量 JSON 重写。
     */
    private fun saveSegmentRecord(request: DownloadRequest, segment: DownloadSegmentRecord, downloadedBytes: Long, status: String, retryCount: Int) {
        // updatedAt 是记录字段用墙钟；节流间隔必须用单调钟，墙钟被 NTP/GPS 回拨时会长时间误判"未到间隔"。
        val now = System.currentTimeMillis()
        val nowNanos = System.nanoTime()
        val updated = segment.copy(downloadedBytes = downloadedBytes, status = status, retryCount = retryCount, updatedAt = now)
        val shouldFlush = synchronized(segmentCacheLock) {
            val taskCache = segmentCache.getOrPut(request.taskId) { mutableMapOf() }
            taskCache[segment.segmentId] = updated
            val isRunning = status == DownloaderText.STATUS_RUNNING
            if (!isRunning) {
                lastFlushNanos[request.taskId] = nowNanos
                true
            } else {
                val last = lastFlushNanos[request.taskId] ?: 0L
                if (nowNanos - last >= runningFlushIntervalMs * NANOS_PER_MS) {
                    lastFlushNanos[request.taskId] = nowNanos
                    true
                } else {
                    false
                }
            }
        }
        if (shouldFlush) flushSegmentCache(request.taskId)
    }

    /** 把内存缓存中的分片状态同步刷盘。 */
    private fun flushSegmentCache(taskId: String) {
        val snapshot = synchronized(segmentCacheLock) {
            segmentCache[taskId]?.values?.sortedBy { it.index } ?: return
        }
        try {
            store.saveSegments(taskId, snapshot)
        } catch (failure: IOException) {
            // 进度刷盘失败不中断传输：分片字节已在盘上，恢复时以文件实际长度为准。
            // 就地记磁盘故障日志，避免异常逃逸到分片出口被误归类为网络中断。
            logger.w("FileDownloader", "Unable to flush segment progress: $taskId", failure)
        }
    }

    /** 任务执行终止后释放其分片缓存与节流时间戳，避免随任务数无限累积。 */
    private fun releaseTaskCache(taskId: String) {
        synchronized(segmentCacheLock) {
            segmentCache.remove(taskId)
            lastFlushNanos.remove(taskId)
            runningEventLastEmitNanos.remove(taskId)
        }
    }

    /** 当前仍在内存中持有分片缓存的任务数；供测试与内存观测使用。 */
    internal fun cachedSegmentTaskCount(): Int = synchronized(segmentCacheLock) { segmentCache.size }

    /**
     * 判断当前任务是否应发射 Running 事件。
     *
     * 按任务维度做时间节流，首个事件总是发射；[runningEventIntervalMs] 为 0 时关闭节流。
     */
    private fun shouldEmitRunningEvent(taskId: String): Boolean {
        if (runningEventIntervalMs <= 0L) {
            return true
        }
        val now = System.nanoTime()
        return synchronized(segmentCacheLock) {
            val last = runningEventLastEmitNanos[taskId]
            if (last == null || now - last >= runningEventIntervalMs * NANOS_PER_MS) {
                runningEventLastEmitNanos[taskId] = now
                true
            } else {
                false
            }
        }
    }

    /** 单个分片下载完成后的归一化结果。 */
    private data class SegmentResult(
        /** 分片唯一标识。 */
        val segmentId: String,
        /** 当前分片是否下载成功。 */
        val success: Boolean,
        /** 分片是否是因为业务层主动暂停或取消而终止。 */
        val stopReason: DownloadStopReason? = null,
        /** 分片失败时对应的失败码。 */
        val code: DownloadFailureCode? = null,
        /** 分片失败时的错误文案。 */
        val message: String? = null,
        /** 当前分片已经消耗的尝试次数。 */
        val attempts: Int = 0,
    )

    /** 分批执行后的聚合结果。 */
    private data class BatchResult(
        /** 本批次成功下载的分片结果列表。 */
        val segmentResults: List<SegmentResult>,
        /** 本批次首个失败的分片结果。 */
        val failedResult: SegmentResult?,
        /** 本批次因停止请求而终止的原因。 */
        val stoppedReason: DownloadStopReason?,
    )

    /** 在关键阶段检查当前任务是否已经收到停止请求。 */
    private suspend fun emitStoppedIfRequested(
        request: DownloadRequest,
        control: DownloadExecutionControl,
        onEvent: suspend (DownloadEvent) -> Unit,
        totalBytes: Long,
    ): Boolean {
        val reason = control.currentStopReason() ?: return false
        onEvent(DownloadEvent.Stopped(reason = reason, downloadedBytes = calculateKnownDownloadedBytes(request), totalBytes = totalBytes))
        return true
    }

    /** 计算当前任务已知的下载字节数，优先读取最新分片落盘结果。 */
    private fun calculateKnownDownloadedBytes(request: DownloadRequest): Long {
        val aggregateDownloaded = calculateAggregateDownloaded(request.taskId)
        return if (aggregateDownloaded > 0L) aggregateDownloaded else request.downloadedBytes
    }

    /** 将停止原因映射为分片持久化状态。 */
    private fun stopStatus(reason: DownloadStopReason): String = when (reason) {
        DownloadStopReason.PAUSED -> DownloaderText.STATUS_PAUSED
        DownloadStopReason.CANCELED -> DownloaderText.STATUS_CANCELED
    }

    /** 通过 HEAD 请求探测远端文件元数据。 */
    private fun probeRemoteMeta(url: String, control: DownloadExecutionControl): DownloadRemoteMeta {
        // openConnection 已经完成建连并读完响应头，这里【不能】再调用 connect()：
        // JDK 在响应已缓存（cachedResponse）时的 connect() 会另建一条「只握手、不发请求头」的连接，
        // 服务端会在读请求行时永久阻塞。单线程 accept 的服务端会因此堵死后续所有请求，
        // 表现为后续 GET 分片请求全部 readTimeout。
        val headConnection = openConnection(url, head = true, control = control)
        val removeInterrupt = control.registerInterrupt { headConnection.disconnect() }
        return try {
            if (control.isStopRequested()) {
                throw IOException("download stopped before probe connect")
            }
            when (headConnection.responseCode) {
                HttpURLConnection.HTTP_OK -> readRemoteMeta(headConnection)
                HttpURLConnection.HTTP_BAD_METHOD, HttpURLConnection.HTTP_NOT_IMPLEMENTED -> probeMetaUsingGet(url, control)
                else -> throw probeFailure(headConnection.responseCode)
            }
        } finally {
            removeInterrupt()
            headConnection.disconnect()
        }
    }

    /** 不支持 HEAD 时仅请求一个字节，并在读取响应头后关闭连接，不把错误页当成包体元数据。 */
    private fun probeMetaUsingGet(url: String, control: DownloadExecutionControl): DownloadRemoteMeta {
        val connection = openConnection(url, rangeStart = 0L, rangeEnd = 0L, control = control)
        val removeInterrupt = control.registerInterrupt { connection.disconnect() }
        return try {
            if (control.isStopRequested()) throw IOException("download stopped before GET probe")
            when (connection.responseCode) {
                HttpURLConnection.HTTP_OK -> readRemoteMeta(connection).copy(supportsRange = false)
                HttpURLConnection.HTTP_PARTIAL -> {
                    val range = CONTENT_RANGE_PATTERN.matchEntire(connection.getHeaderField("Content-Range").orEmpty())
                    val total = range?.groupValues?.get(3)?.toLongOrNull()
                    if (range?.groupValues?.get(1) != "0" || range?.groupValues?.get(2) != "0" || total == null || total <= 0L) {
                        throw HttpProbeException(DownloadFailureCode.REMOTE_FILE_CHANGED, DownloaderText.RANGE_RESPONSE_INVALID)
                    }
                    readRemoteMeta(connection).copy(contentLength = total, supportsRange = true)
                }
                else -> throw probeFailure(connection.responseCode)
            }
        } finally {
            removeInterrupt()
            connection.disconnect()
        }
    }

    /** 仅由已经确认成功的探测响应读取远端元数据。 */
    private fun readRemoteMeta(connection: HttpURLConnection): DownloadRemoteMeta = DownloadRemoteMeta(
        contentLength = connection.getHeaderFieldLong("Content-Length", -1L),
        eTag = connection.getHeaderField("ETag"),
        lastModified = connection.getHeaderField("Last-Modified"),
        supportsRange = connection.getHeaderField("Accept-Ranges")?.contains("bytes", ignoreCase = true) == true,
        mimeType = connection.contentType,
    )

    private fun probeFailure(status: Int): HttpProbeException = HttpProbeException(
        if (status >= HTTP_SERVER_ERROR_THRESHOLD) DownloadFailureCode.HTTP_5XX else DownloadFailureCode.HTTP_4XX,
        "HTTP $status",
    )

    private class HttpProbeException(val failureCode: DownloadFailureCode, message: String) : IOException(message)

    /**
     * 按需构建 HTTP 连接，并在存在续传需求时补齐 Range 请求头。
     *
     * 所有请求统一禁用 JDK 自动重定向、改为手动逐跳跟随，保证任意一跳都受跳数上限、
     * Location 校验和停止请求约束：固定头只在同源跳发送，动态凭证每跳经
     * [requestHeadersProvider] 重新计算并由提供器自行拒绝跨 origin，杜绝把凭证转发到
     * 非预期主机；超过 [MAX_REDIRECT_FOLLOW_LIMIT] 次或收到非法 Location 时按失败处理。
     *
     * 返回的连接**已完成建连并读完响应头**，调用方直接使用 [HttpURLConnection.getResponseCode]
     * 与 [HttpURLConnection.getInputStream] 即可；**不得再调用 [HttpURLConnection.connect]**——
     * JDK 在响应已缓存时的 connect() 会另建一条只握手不发送请求的连接，占用服务端连接槽位。
     */
    private fun openConnection(
        url: String,
        head: Boolean = false,
        rangeStart: Long? = null,
        rangeEnd: Long? = null,
        ifRange: String? = null,
        control: DownloadExecutionControl? = null,
    ): HttpURLConnection {
        var currentUrl = url
        var redirectsRemaining = MAX_REDIRECT_FOLLOW_LIMIT
        while (true) {
            if (control?.isStopRequested() == true) {
                throw IOException("download stopped during redirect")
            }
            val headers = resolveRequestHeaders(currentUrl, originalUrl = url)
            val connection = openSingleConnection(currentUrl, headers, head, rangeStart, rangeEnd, ifRange)
            // 等待响应头期间同样要能被停止指令打断：readTimeout 最长可达十几秒，
            // 期间没有中断钩子会让「收到取消」迟迟不生效。
            val removeInterrupt = control?.registerInterrupt { connection.disconnect() }
            val statusCode = try {
                connection.responseCode
            } catch (failure: IOException) {
                connection.disconnect()
                throw failure
            } finally {
                removeInterrupt?.invoke()
            }
            if (statusCode !in REDIRECT_STATUS_CODES) {
                return connection
            }
            if (redirectsRemaining <= 0) {
                connection.disconnect()
                throw IOException("Too many redirects while downloading")
            }
            val location = connection.getHeaderField("Location")
            val target = location?.let { rawLocation ->
                runCatching { URL(URL(currentUrl), rawLocation) }.getOrNull()
            }
            connection.disconnect()
            if (target == null || (!target.protocol.equals("http", ignoreCase = true) && !target.protocol.equals("https", ignoreCase = true))) {
                throw IOException("Invalid redirect location: ${location.orEmpty()}")
            }
            // 禁止 https 原始请求经重定向降级到 http：降级后传输内容可被中间人篡改，
            // 凭证虽已按 origin 绑定不会转发，但包体完整性仍会被破坏。
            if (url.startsWith("https://", ignoreCase = true) && target.protocol.equals("http", ignoreCase = true)) {
                throw IOException("Redirect downgrades HTTPS to HTTP: ${location.orEmpty()}")
            }
            redirectsRemaining--
            currentUrl = target.toString()
        }
    }

    /**
     * 合并固定头与按 URL 动态计算的短期凭证头，并校验注入安全。
     *
     * 固定头只随与原始请求同源的跳发送；动态凭证由提供器按目标 URL 自行判断是否下发。
     */
    private fun resolveRequestHeaders(url: String, originalUrl: String): Map<String, String> {
        val staticHeaders = if (sameOrigin(url, originalUrl)) requestHeaders else emptyMap()
        val headers = staticHeaders + requestHeadersProvider(url)
        require(headers.keys.all(HTTP_HEADER_NAME_PATTERN::matches) &&
            headers.values.none { it.contains('\r') || it.contains('\n') }) { "Invalid runtime request headers" }
        return headers
    }

    /** 判断两个 URL 是否同源（协议、主机、端口一致）。 */
    private fun sameOrigin(first: String, second: String): Boolean {
        val firstUrl = runCatching { URL(first) }.getOrNull() ?: return false
        val secondUrl = runCatching { URL(second) }.getOrNull() ?: return false
        return firstUrl.protocol.equals(secondUrl.protocol, ignoreCase = true) &&
            firstUrl.host.equals(secondUrl.host, ignoreCase = true) &&
            effectivePort(firstUrl) == effectivePort(secondUrl)
    }

    /** 未显式声明端口时按协议取默认端口。 */
    private fun effectivePort(url: URL): Int = when {
        url.port != -1 -> url.port
        url.protocol.equals("https", ignoreCase = true) -> 443
        else -> 80
    }

    /** 构建单次 HTTP 连接；禁用自动重定向，由外层 openConnection 统一手动逐跳跟随。 */
    private fun openSingleConnection(
        url: String,
        headers: Map<String, String>,
        head: Boolean,
        rangeStart: Long?,
        rangeEnd: Long?,
        ifRange: String?,
    ): HttpURLConnection {
        val connection = URL(url).openConnection() as HttpURLConnection
        connection.connectTimeout = connectTimeoutMs
        connection.readTimeout = readTimeoutMs
        connection.requestMethod = if (head) "HEAD" else "GET"
        headers.forEach(connection::setRequestProperty)
        connection.setRequestProperty("Accept", "*/*")
        if (rangeStart != null) {
            val value = if (rangeEnd != null && rangeEnd >= rangeStart) {
                "bytes=$rangeStart-$rangeEnd"
            } else {
                "bytes=$rangeStart-"
            }
            connection.setRequestProperty("Range", value)
            if (ifRange != null) connection.setRequestProperty("If-Range", ifRange)
        }
        // 统一禁用 JDK 自动重定向，由 openConnection 逐跳校验并重新计算请求头，
        // 避免认证信息被自动转发到非预期主机，也避免绕过跳数上限与停止检查。
        connection.instanceFollowRedirects = false
        connection.doInput = true
        return connection
    }

    private companion object {
        val CONTENT_RANGE_PATTERN = Regex("bytes (\\d+)-(\\d+)/(\\d+|\\*)", RegexOption.IGNORE_CASE)
        /** 默认连接超时时间。 */
        const val DEFAULT_CONNECT_TIMEOUT_MS = 10_000

        /** 默认读取超时时间。 */
        const val DEFAULT_READ_TIMEOUT_MS = 15_000

        /** 默认缓冲区大小。 */
        const val DEFAULT_CHUNK_BYTES = 32 * 1024

        /** 默认最大并行分片数。 */
        const val DEFAULT_MAX_PARALLEL_SEGMENTS = 2

        /** 默认最大分片重试次数。 */
        const val DEFAULT_MAX_SEGMENT_RETRY_COUNT = 2

        /** 运行态默认刷盘节流间隔：500ms，避免 32KB buffer 触发的全量 JSON 重写。 */
        const val DEFAULT_RUNNING_FLUSH_INTERVAL_MS = 500L

        /** Running 事件默认发射节流间隔：200ms，避免每 32KB 触发的事件风暴。 */
        const val DEFAULT_RUNNING_EVENT_INTERVAL_MS = 200L

        /** 把毫秒间隔换算成纳秒，与单调钟时间戳比较。 */
        const val NANOS_PER_MS = 1_000_000L

        /** RFC 9110 token 字符集合，用于拒绝非法或可注入的 header 名称。 */
        val HTTP_HEADER_NAME_PATTERN = Regex("""^[!#$%&'*+.^_`|~0-9A-Za-z-]+$""")

        /** 请求的分段并发数。 */
        const val REQUESTED_SEGMENT_COUNT = 2

        /** HTTP 成功响应码范围。 */
        val HTTP_SUCCESS_RANGE = 200..206

        /** HTTP 客户端错误响应码范围。 */
        val HTTP_CLIENT_ERROR_RANGE = 400..499

        /** HTTP 服务端错误响应码起始值。 */
        const val HTTP_SERVER_ERROR_THRESHOLD = 500

        /** HTTP 416 Range Not Satisfiable，续传 offset 越界专用。 */
        const val HTTP_RANGE_NOT_SATISFIABLE = 416

        /** 携带鉴权头时允许手动跟随的 3xx 响应码。 */
        val REDIRECT_STATUS_CODES = setOf(301, 302, 303, 307, 308)

        /** 携带鉴权头时单个请求最多跟随的重定向次数。 */
        const val MAX_REDIRECT_FOLLOW_LIMIT = 5

        /** 速度计算基准毫秒数。 */
        const val SPEED_CALCULATION_BASE = 1000L
    }
}
