package com.xzq.appstore.domain.download

import com.xzq.appstore.core.downloader.DownloadEvent
import com.xzq.appstore.core.downloader.DownloadExecutionControl
import com.xzq.appstore.core.downloader.DownloadFailureCode
import com.xzq.appstore.core.downloader.DownloadRequest
import com.xzq.appstore.core.downloader.DownloadStopReason
import com.xzq.appstore.core.downloader.FileDownloader
import com.xzq.appstore.core.logger.AppLogger
import com.xzq.appstore.core.tracker.EventTracker
import com.xzq.appstore.data.model.AppDetail
import com.xzq.appstore.data.model.ClientPlatformCapabilities
import com.xzq.appstore.data.model.DownloadPreferences
import com.xzq.appstore.data.model.DownloadTaskRecord
import com.xzq.appstore.data.repository.AppRepository
import com.xzq.appstore.domain.policy.PolicyCenter
import com.xzq.appstore.domain.install.ApkArtifactAccess
import com.xzq.appstore.domain.state.DownloadStatus
import com.xzq.appstore.domain.state.InstallFailureRetry
import com.xzq.appstore.domain.state.InstallStatus
import com.xzq.appstore.domain.state.StateCenter
import com.xzq.appstore.domain.text.BusinessText
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import java.io.File
import java.util.concurrent.ConcurrentHashMap

class DefaultDownloadManager(
    /** 统一数据入口，负责下载任务、分片和 APK 路径持久化。 */
    private val repository: AppRepository,
    /** 运行态状态中心，负责向页面同步下载状态。 */
    private val stateCenter: StateCenter,
    /** 下载前置策略中心，负责 Wi‑Fi、存储空间等限制判断。 */
    private val policyCenter: PolicyCenter,
    /** 真正执行文件下载的底层实现。 */
    private val fileDownloader: FileDownloader,
    /** 下载链路日志器。 */
    private val logger: AppLogger,
    /** 下载链路打点器。 */
    private val tracker: EventTracker,
    /** 下载任务后台协程使用的调度器，测试时可注入 TestDispatcher 让异步任务确定性执行。 */
    private val dispatcher: CoroutineDispatcher = Dispatchers.IO,
    /** 同时进行的 APK 下载任务上限，默认 3（用户要求「最多同时下载 3 个 apk」）。 */
    private val maxConcurrentDownloads: Int = DEFAULT_MAX_CONCURRENT_DOWNLOADS,
    /** 当前客户端平台能力，用于阻止下载其他平台安装包。 */
    private val platformCapabilities: ClientPlatformCapabilities = ClientPlatformCapabilities(),
    private val executionHost: DownloadExecutionHost = DownloadExecutionHost.InProcess,
    private val artifactAccess: ApkArtifactAccess = ApkArtifactAccess(),
) : DownloadManager {
    /** 用于冷启动恢复下载任务的后台协程作用域。 */
    private val scope = CoroutineScope(SupervisorJob() + dispatcher)

    /**
     * 下载并发信号量：同一时刻最多 [maxConcurrentDownloads] 个 APK 真正进入下载。
     * 超额任务会阻塞在 WAITING 态，待有槽位空出后再开始下载，避免一次性拉满带宽与连接。
     */
    private val downloadConcurrencySemaphore = Semaphore(maxConcurrentDownloads)

    /** 保护活动下载任务注册表的并发访问。 */
    private val executionMutex = Mutex()

    /** 串行化下载偏好的读取、变换与落盘，避免并发开关互相覆盖。 */
    private val preferencesMutex = Mutex()

    /** 当前仍在执行中的下载任务。 */
    private val activeExecutions = mutableMapOf<String, ActiveDownloadExecution>()
    /** 同一应用的用户命令串行执行，防止准备与暂停/删除互相覆盖。 */
    private val commandLocks = ConcurrentHashMap<String, Mutex>()
    private val restorationComplete = CompletableDeferred<Unit>()
    private val interruptedOnRestore = ConcurrentHashMap.newKeySet<String>()
    @Volatile private var closed = false

    /** RUNNING 态落盘节流标记：记录每个应用最近一次落盘的进度与时间。 */
    private data class RunningPersistMark(val progress: Int, val atNanos: Long)

    /** 每个应用最近一次 RUNNING 态落盘标记，用于跳过无实质变化的全量 JSON 读写。 */
    private val runningPersistMarks = ConcurrentHashMap<String, RunningPersistMark>()

    /** 活动下载任务在业务层保存的运行句柄。 */
    private data class ActiveDownloadExecution(
        /** 控制底层下载停止的控制器。 */
        val control: DownloadExecutionControl,
        /** 当前下载任务对应的后台协程。 */
        val job: Job,
        /** 由 executionMutex 保护，只有取得下载名额后才置 true。 */
        var enteredSlot: Boolean = false,
        var hostAcquired: Boolean = false,
    )

    init {
        // 下载管理器初始化时立即恢复上次持久化任务，保证冷启动后状态连续。
        scope.launch {
            try {
                restorePersistedTasks()
            } catch (canceled: CancellationException) {
                throw canceled
            } catch (failure: Exception) {
                logger.w("DownloadManager", "Unable to restore download tasks", failure)
            } finally {
                restorationComplete.complete(Unit)
            }
        }
        scope.launch {
            restorationComplete.await()
            policyCenter.observeSettings().collect { settings ->
                if (!settings.wifiConnected || settings.lowStorageMode) {
                    try {
                        pauseAllDownloads()
                    } catch (canceled: CancellationException) {
                        throw canceled
                    } catch (failure: Exception) {
                        logger.w("DownloadManager", "Unable to pause downloads after policy change", failure)
                    }
                }
            }
        }
    }

    /**
     * 启动指定应用的下载流程。
     *
     * 当前实现会先注册活动任务，再在后台协程中执行真正的下载流程。
     */
    override suspend fun startDownload(appId: String) = withCommandLock(appId) { enqueueDownload(appId) }

    private suspend fun withCommandLock(appId: String, command: suspend () -> Unit) {
        require(appId.isNotBlank()) { "appId 不能为空" }
        restorationComplete.await()
        commandLocks.computeIfAbsent(appId) { Mutex() }.withLock {
            check(!closed) { "Download manager is closed" }
            artifactAccess.tryUse(appId, command)
        }
    }

    private suspend fun enqueueDownload(appId: String) {
        if (closed) return
        getActiveExecution(appId) // 清理尚未执行 finally 就被取消的旧排队任务租约。
        require(appId.isNotBlank()) { "appId 不能为空" }
        val control = DownloadExecutionControl()
        lateinit var prepared: Triple<AppDetail, File, DownloadTaskRecord>
        val job = scope.launch(start = CoroutineStart.LAZY) {
            try {
                executeDownload(appId, control, prepared)
            } catch (canceled: CancellationException) {
                throw canceled
            } catch (failure: Exception) {
                if (!control.isStopRequested()) reportExecutionFailure(appId, failure)
            } finally {
                withContext(NonCancellable) {
                    try {
                        persistRequestedStop(appId, control)
                    } catch (failure: Exception) {
                        reportExecutionFailure(appId, failure)
                    } finally {
                        unregisterExecution(appId, control)
                    }
                }
            }
        }
        val execution = ActiveDownloadExecution(control = control, job = job)
        val registered = registerExecution(appId, execution)
        if (!registered) {
            job.cancel()
            logger.d("DownloadManager", "ignore duplicate start: $appId")
            return
        }
        try {
            // 创建并持久化 WAITING 记录后才进入并发队列，进程退出也能恢复任务。
            val preparation = prepareDownloadRecord(appId)
            if (preparation == null) {
                job.cancel()
                unregisterExecution(appId, control)
                return
            }
            prepared = preparation
            executionHost.acquire(appId)
            execution.hostAcquired = true
            job.start()
        } catch (canceled: CancellationException) {
            job.cancel()
            withContext(NonCancellable) { unregisterExecution(appId, control) }
            throw canceled
        } catch (failure: Exception) {
            job.cancel()
            unregisterExecution(appId, control)
            reportExecutionFailure(appId, failure)
        }
    }

    /** 将指定下载任务切换为暂停状态。 */
    override suspend fun pauseDownload(appId: String) = withCommandLock(appId) { pauseDownloadInternal(appId) }

    private suspend fun pauseDownloadInternal(appId: String) {
        interruptedOnRestore.remove(appId)
        require(appId.isNotBlank()) { "appId 不能为空" }
        val execution = requestStop(appId, DownloadStopReason.PAUSED)
        if (execution != null) {
            if (!execution.enteredSlot) {
                execution.job.join()
                persistRequestedStop(appId, execution.control)
                unregisterExecution(appId, execution.control)
                return
            }
            val currentRecord = repository.getDownloadTask(appId)
            val progress = currentRecord?.progress ?: stateCenter.snapshot(appId).progress
            stateCenter.updateDownload(appId, DownloadStatus.PAUSED, progress = progress)
            return
        }
        val record = repository.getDownloadTask(appId) ?: return
        saveRecord(record.copy(status = DownloadStatus.PAUSED, speedBytesPerSec = 0L, updatedAt = System.currentTimeMillis()))
        stateCenter.updateDownload(appId, DownloadStatus.PAUSED, progress = record.progress)
    }

    /** 恢复处于暂停、失败或取消状态的下载任务。 */
    override suspend fun resumeDownload(appId: String) = withCommandLock(appId) { resumeDownloadInternal(appId) }

    override suspend fun pauseAllDownloads() {
        restorationComplete.await()
        val appIds = executionMutex.withLock { activeExecutions.keys.sorted() }
        val locks = mutableListOf<Mutex>()
        try {
            appIds.forEach { appId ->
                commandLocks.computeIfAbsent(appId) { Mutex() }.also { it.lock(); locks += it }
            }
            // 先停止所有控制器，再等待 IO，避免第一个任务释放名额时排队任务又开始传输。
            val executions = appIds.mapNotNull { appId -> requestStop(appId, DownloadStopReason.PAUSED)?.let { appId to it } }
            executions.forEach { (appId, execution) ->
                execution.job.join()
                persistRequestedStop(appId, execution.control)
                unregisterExecution(appId, execution.control)
            }
            interruptedOnRestore.removeAll(appIds.toSet())
        } finally {
            locks.asReversed().forEach { it.unlock() }
        }
    }

    override suspend fun resumeInterruptedDownloads() {
        restorationComplete.await()
        interruptedOnRestore.toList().forEach { appId ->
            withCommandLock(appId) {
                if (interruptedOnRestore.remove(appId) && repository.getDownloadTask(appId)?.status == DownloadStatus.PAUSED) {
                    enqueueDownload(appId)
                }
            }
        }
    }

    override suspend fun close() {
        closed = true
        pauseAllDownloads()
        scope.cancel()
    }

    private suspend fun resumeDownloadInternal(appId: String) {
        require(appId.isNotBlank()) { "appId 不能为空" }
        val execution = getActiveExecution(appId)
        if (execution != null) {
            // 用户在暂停刚落盘后立即恢复时，先等待旧协程彻底收尾，避免被活动任务注册表误判为重复启动。
            if (execution.control.currentStopReason() == DownloadStopReason.PAUSED) {
                execution.job.join()
            } else {
                return
            }
        }
        val record = repository.getDownloadTask(appId)
        if (record == null || record.status == DownloadStatus.PAUSED || record.status == DownloadStatus.FAILED || record.status == DownloadStatus.CANCELED) {
            enqueueDownload(appId)
        }
    }

    /** 取消下载任务，并清理 APK 路径与分片信息。 */
    override suspend fun cancelDownload(appId: String) = withCommandLock(appId) { cancelDownloadInternal(appId) }

    private suspend fun cancelDownloadInternal(appId: String) {
        if (stateCenter.snapshot(appId).installStatus in ACTIVE_INSTALL_STATUSES) return
        interruptedOnRestore.remove(appId)
        require(appId.isNotBlank()) { "appId 不能为空" }
        val execution = requestStop(appId, DownloadStopReason.CANCELED)
        if (execution != null) {
            if (!execution.enteredSlot) {
                execution.job.join()
                persistRequestedStop(appId, execution.control)
                unregisterExecution(appId, execution.control)
                return
            }
            stateCenter.updateDownload(
                appId = appId,
                status = DownloadStatus.CANCELED,
                progress = 0,
                localApkPath = null,
                errorMessage = DownloadFailureCode.USER_CANCELED.displayText,
                errorCode = DownloadFailureCode.USER_CANCELED.name,
            )
            return
        }
        val record = repository.getDownloadTask(appId) ?: return
        // 取消语义要求本地产物和分片缓存都失效，避免后续误用旧文件。
        clearCoreCache(record.taskId)
        repository.clearDownloadedApk(appId)
        repository.saveDownloadSegments(appId, emptyList())
        saveRecord(
            record.copy(
                status = DownloadStatus.CANCELED,
                progress = 0,
                downloadedBytes = 0L,
                totalBytes = 0L,
                speedBytesPerSec = 0L,
                failureCode = DownloadFailureCode.USER_CANCELED.name,
                failureMessage = DownloadFailureCode.USER_CANCELED.displayText,
                updatedAt = System.currentTimeMillis(),
            ),
        )
        stateCenter.updateDownload(
            appId = appId,
            status = DownloadStatus.CANCELED,
            progress = 0,
            localApkPath = null,
            errorMessage = DownloadFailureCode.USER_CANCELED.displayText,
            errorCode = DownloadFailureCode.USER_CANCELED.name,
        )
    }

    /** 删除下载任务，并根据参数决定是否一起删除本地文件。 */
    override suspend fun removeTask(appId: String, clearFile: Boolean) = withCommandLock(appId) {
        removeTaskInternal(appId, clearFile)
    }

    private suspend fun removeTaskInternal(appId: String, clearFile: Boolean) {
        if (stateCenter.snapshot(appId).installStatus in ACTIVE_INSTALL_STATUSES) return
        interruptedOnRestore.remove(appId)
        require(appId.isNotBlank()) { "appId 不能为空" }
        val active = requestStop(appId, if (clearFile) DownloadStopReason.CANCELED else DownloadStopReason.PAUSED)
        active?.job?.join()
        if (active != null) unregisterExecution(appId, active.control)
        val snapshot = stateCenter.snapshot(appId)
        repository.getDownloadTask(appId)?.let { clearCoreCache(it.taskId) }
        if (clearFile) {
            repository.clearDownloadedApk(appId)
        }
        repository.saveDownloadSegments(appId, emptyList())
        repository.removeDownloadTask(appId)
        // 删除任务后统一把下载运行态复位，避免页面继续展示孤立状态。
        stateCenter.updateDownload(appId = appId, status = DownloadStatus.IDLE, progress = 0, localApkPath = null, errorMessage = null, errorCode = null)
        if (clearFile && snapshot.installStatus != InstallStatus.INSTALLED) {
            // 如果 APK 也被删掉了且目标应用没有安装，需要把安装态一起复位。
            stateCenter.updateInstall(appId = appId, status = InstallStatus.NOT_INSTALLED, versionName = null, errorMessage = null, errorCode = null)
        }
    }

    /** 清理所有已完成或已取消的下载任务。 */
    override suspend fun clearCompletedTasks(): Int {
        val completedTasks = repository.getAllDownloadTasks().filter {
            it.status == DownloadStatus.COMPLETED || it.status == DownloadStatus.CANCELED
        }
        var count = 0
        completedTasks.forEach { task ->
            withCommandLock(task.appId) {
                val current = repository.getDownloadTask(task.appId)
                if (current?.status in setOf(DownloadStatus.COMPLETED, DownloadStatus.CANCELED) &&
                    stateCenter.snapshot(task.appId).installStatus !in ACTIVE_INSTALL_STATUSES) {
                    removeTaskInternal(task.appId, clearFile = true)
                    count++
                }
            }
        }
        return count
    }

    override suspend fun getDownloadedCacheBytes(): Long = repository.getAllDownloadTasks()
        .filter { it.status == DownloadStatus.COMPLETED }
        .mapNotNull { repository.getDownloadedApk(it.appId) }
        .distinct().sumOf { File(it).length() }

    /**
     * 判断失败码是否意味着本地产物字节不可信，重试前必须丢弃引擎分片缓存。
     *
     * 下载侧的校验/合并/远端身份失败与安装侧的产物终态失败共用此判定；
     * 安装侧分类直接复用 [InstallFailureRetry.requiresFreshArtifact]，与主动作归约保持同一口径。
     */
    private fun requiresFreshArtifact(failureCode: String?): Boolean =
        failureCode in DOWNLOAD_ARTIFACT_FAILURE_CODES || InstallFailureRetry.requiresFreshArtifact(failureCode)

    private suspend fun clearCoreCache(taskId: String) {
        try {
            fileDownloader.clearTaskCache(taskId)
        } catch (canceled: CancellationException) {
            throw canceled
        } catch (failure: Exception) {
            logger.w("DownloadManager", "Unable to clear task cache: $taskId", failure)
        }
    }

    /** 重试所有失败或已取消的下载任务。 */
    override suspend fun retryFailedTasks(): Int {
        val failedTasks = repository.getAllDownloadTasks().filter {
            it.status == DownloadStatus.FAILED || it.status == DownloadStatus.CANCELED
        }
        failedTasks.forEach { startDownload(it.appId) }
        return failedTasks.size
    }

    /** 读取下载偏好配置。 */
    override suspend fun getPreferences(): DownloadPreferences = preferencesMutex.withLock {
        repository.getDownloadPreferences()
    }

    /** 持久化新的下载偏好配置。 */
    override suspend fun updatePreferences(preferences: DownloadPreferences) {
        preferencesMutex.withLock {
            repository.saveDownloadPreferences(preferences)
        }
    }

    /** 在锁内基于最新偏好执行变换并落盘，保证快速连续切换不会丢失更新。 */
    override suspend fun updatePreferences(update: (DownloadPreferences) -> DownloadPreferences) {
        preferencesMutex.withLock {
            repository.saveDownloadPreferences(update(repository.getDownloadPreferences()))
        }
    }

    /** 在后台协程中真正执行一次下载流程，编排准备、请求构建和事件消费三个阶段。 */
    private suspend fun executeDownload(appId: String, control: DownloadExecutionControl, preparation: Triple<AppDetail, File, DownloadTaskRecord>) {
        // 先争用并发槽位：未取得许可的任务保持在 WAITING 态排队，直到有下载槽位空出。
        downloadConcurrencySemaphore.acquire()
        try {
            val entered = executionMutex.withLock {
                if (control.isStopRequested()) false else {
                    activeExecutions[appId]?.enteredSlot = true
                    true
                }
            }
            if (!entered) {
                return
            }
            val (detail, targetFile, prepared) = preparation
            val policy = policyCenter.canDownload(appId)
            if (!policy.allow) {
                markFailed(appId, prepared, DownloadFailureCode.UNKNOWN.name, BusinessText.downloadRestricted(policy.reason))
                return
            }
            val request = buildDownloadRequest(prepared, detail, targetFile)
            fileDownloader.download(request, control) { event ->
                handleDownloadEvent(appId, prepared, control, event)
            }
        } finally {
            downloadConcurrencySemaphore.release()
        }
    }

    /** 排队停止直接取消可挂起的名额等待，运行中的任务由下载器检查点收尾。 */
    private suspend fun requestStop(appId: String, reason: DownloadStopReason): ActiveDownloadExecution? = executionMutex.withLock {
        activeExecutions[appId]?.also { execution ->
            if (reason == DownloadStopReason.PAUSED) execution.control.requestPause() else execution.control.requestCancel()
            if (!execution.enteredSlot) execution.job.cancel()
        }
    }

    private suspend fun persistRequestedStop(appId: String, control: DownloadExecutionControl) {
        val reason = control.currentStopReason() ?: return
        val record = repository.getDownloadTask(appId) ?: return
        when (reason) {
            DownloadStopReason.PAUSED -> if (record.status != DownloadStatus.PAUSED && record.status != DownloadStatus.COMPLETED) {
                markPaused(appId, record, record.downloadedBytes, record.totalBytes)
            }
            DownloadStopReason.CANCELED -> if (record.status != DownloadStatus.CANCELED) markCanceled(appId, record)
        }
    }

    /** 覆盖策略、目录、文件准备及执行异常；持久化故障仍须终止页面等待态。 */
    private suspend fun reportExecutionFailure(appId: String, failure: Exception) {
        logger.w("DownloadManager", "Download execution failed: $appId", failure)
        val message = failure.message ?: DownloadFailureCode.UNKNOWN.displayText
        try {
            markFailed(appId, repository.getDownloadTask(appId), DownloadFailureCode.UNKNOWN.name, message)
        } catch (canceled: CancellationException) {
            throw canceled
        } catch (persistenceFailure: Exception) {
            logger.w("DownloadManager", "Unable to persist failed download: $appId", persistenceFailure)
            stateCenter.updateDownload(appId, DownloadStatus.FAILED, progress = stateCenter.snapshot(appId).progress,
                localApkPath = null, errorMessage = message, errorCode = DownloadFailureCode.UNKNOWN.name)
        }
    }

    /** 策略判断 + 读取详情 + 准备下载记录 + 保存初始状态。策略拒绝时返回 null。 */
    private suspend fun prepareDownloadRecord(appId: String): Triple<AppDetail, File, DownloadTaskRecord>? {
        val policy = policyCenter.canDownload(appId)
        if (!policy.allow) {
            markFailed(
                appId = appId,
                record = repository.getDownloadTask(appId),
                errorCode = DownloadFailureCode.UNKNOWN.name,
                errorMessage = BusinessText.downloadRestricted(policy.reason),
            )
            return null
        }
        // 读取应用详情和目标文件路径，并基于历史任务记录准备新的下载快照。
        val detail = repository.getAppDetail(appId)
        if (!platformCapabilities.supports(detail.supportedPlatforms)) {
            markFailed(
                appId = appId,
                record = repository.getDownloadTask(appId),
                errorCode = PLATFORM_UNSUPPORTED_ERROR_CODE,
                errorMessage = BusinessText.STATUS_PLATFORM_UNSUPPORTED,
            )
            return null
        }
        val targetFile = repository.getOrCreateDownloadFile(appId)
        val current = repository.getDownloadTask(appId)
        // 产物级失败后的重试必须重新拉取字节：引擎会直接复用已完成的分片（续传优化），
        // 不清缓存会让「重新下载」零网络请求原样合并出同一份坏产物，陷入必然失败的重试循环。
        // 与 StateReducer 的 RETRY_DOWNLOAD 判定共用同一分类；网络类失败不在此列，
        // 分片字节本身可信，续传才是正确行为。
        if (current != null && requiresFreshArtifact(current.failureCode)) {
            clearCoreCache(current.taskId)
        }
        val now = System.currentTimeMillis()
        val prepared = (current ?: newRecord(appId, detail, targetFile.absolutePath, now)).copy(
            status = DownloadStatus.WAITING,
            targetFilePath = targetFile.absolutePath,
            downloadUrl = detail.apkUrl,
            checksumType = detail.checksumType,
            checksumValue = detail.checksumValue,
            updatedAt = now,
            failureCode = null,
            failureMessage = null,
        )
        // 下载器启动前先把等待态写入持久化和状态中心，保证页面立即看到任务。
        repository.saveDownloadTask(prepared)
        val snapshot = stateCenter.snapshot(appId)
        if (snapshot.installStatus == InstallStatus.FAILED) {
            stateCenter.updateInstall(appId, if (snapshot.installedVersion != null) InstallStatus.INSTALLED else InstallStatus.NOT_INSTALLED)
        }
        stateCenter.resetError(appId)
        stateCenter.updateDownload(
            appId = appId,
            status = DownloadStatus.WAITING,
            progress = prepared.progress,
            localApkPath = null,
            errorMessage = null,
            errorCode = null,
        )
        tracker.track("download_start_$appId")
        return Triple(detail, targetFile, prepared)
    }

    /** 将业务层下载记录转换为底层下载请求。 */
    private fun buildDownloadRequest(prepared: DownloadTaskRecord, detail: AppDetail, targetFile: File): DownloadRequest = DownloadRequest(
        taskId = prepared.taskId,
        appId = prepared.appId,
        url = detail.apkUrl,
        targetFile = targetFile,
        downloadedBytes = prepared.downloadedBytes,
        totalBytes = prepared.totalBytes,
        attempt = prepared.retryCount,
        eTag = prepared.eTag,
        lastModified = prepared.lastModified,
        supportsRange = prepared.supportsRange,
        checksumType = detail.checksumType,
        checksumValue = detail.checksumValue,
        sourcePolicy = detail.sourcePolicy,
    )

    /** 消费单个下载事件，根据事件类型更新持久化和状态中心。 */
    private suspend fun handleDownloadEvent(appId: String, prepared: DownloadTaskRecord, control: DownloadExecutionControl, event: DownloadEvent) {
        when (event) {
            DownloadEvent.Waiting -> {
                if (control.isStopRequested()) {
                    return
                }
                // 进入等待态时刷新更新时间，避免列表里继续展示旧状态。
                saveRecord(prepared.copy(status = DownloadStatus.WAITING, updatedAt = System.currentTimeMillis()))
                stateCenter.updateDownload(appId, DownloadStatus.WAITING, progress = prepared.progress)
            }

            is DownloadEvent.MetaReady -> {
                if (control.isStopRequested()) {
                    return
                }
                // 元数据就绪后记录总大小、ETag 和 Range 能力，供恢复和校验使用。
                val updated = repository.getDownloadTask(appId)?.copy(
                    totalBytes = event.meta.contentLength.takeIf { it > 0L } ?: prepared.totalBytes,
                    eTag = event.meta.eTag,
                    lastModified = event.meta.lastModified,
                    supportsRange = event.meta.supportsRange,
                    updatedAt = System.currentTimeMillis(),
                ) ?: prepared
                saveRecord(updated)
            }

            is DownloadEvent.Running -> handleRunningEvent(appId, prepared, event, control)

            is DownloadEvent.Stopped -> handleStoppedEvent(appId, prepared, event)

            is DownloadEvent.Completed -> handleCompletedEvent(appId, prepared, event, control)

            is DownloadEvent.Failed -> {
                if (control.isStopRequested()) {
                    return
                }
                // 底层失败统一在这里归一化，避免页面直接感知下载器内部细节。
                markFailed(appId = appId, record = repository.getDownloadTask(appId) ?: prepared, errorCode = event.code.name, errorMessage = event.message)
            }
        }
    }

    /** 处理下载运行中事件，同步字节进度和速度到持久化与状态中心。 */
    private suspend fun handleRunningEvent(appId: String, prepared: DownloadTaskRecord, event: DownloadEvent.Running, control: DownloadExecutionControl) {
        if (control.isStopRequested()) {
            return
        }
        // 下载过程中把字节进度映射成页面进度，并同步速度等运行态信息。
        val progress = calculateProgress(event.downloadedBytes, event.totalBytes)
        if (!shouldPersistRunningProgress(appId, progress)) {
            // 进度百分比未变化且未到落盘间隔时，只同步内存运行态；StateFlow 内容相等会自动去重，不产生页面风暴。
            stateCenter.updateDownload(
                appId = appId,
                status = DownloadStatus.RUNNING,
                progress = progress,
                localApkPath = null,
                errorMessage = null,
                errorCode = null,
            )
            return
        }
        val updated = repository.getDownloadTask(appId)?.copy(
            status = DownloadStatus.RUNNING,
            progress = progress,
            downloadedBytes = event.downloadedBytes,
            totalBytes = event.totalBytes,
            speedBytesPerSec = event.speedBytesPerSec,
            updatedAt = System.currentTimeMillis(),
            failureCode = null,
            failureMessage = null,
        ) ?: prepared.copy(
            status = DownloadStatus.RUNNING,
            progress = progress,
            downloadedBytes = event.downloadedBytes,
            totalBytes = event.totalBytes,
            speedBytesPerSec = event.speedBytesPerSec,
            updatedAt = System.currentTimeMillis(),
        )
        saveRecord(updated)
        stateCenter.updateDownload(
            appId = appId,
            status = DownloadStatus.RUNNING,
            progress = progress,
            localApkPath = null,
            errorMessage = null,
            errorCode = null,
        )
    }

    /** 处理下载停止事件，根据停止原因回写暂停或取消状态。 */
    private suspend fun handleStoppedEvent(appId: String, prepared: DownloadTaskRecord, event: DownloadEvent.Stopped) {
        // 底层已经按请求停下时，再统一回写暂停或取消状态，避免只停留在 UI 假状态。
        when (event.reason) {
            DownloadStopReason.PAUSED -> markPaused(
                appId = appId,
                record = repository.getDownloadTask(appId) ?: prepared,
                downloadedBytes = event.downloadedBytes,
                totalBytes = event.totalBytes,
            )

            DownloadStopReason.CANCELED -> markCanceled(appId = appId, record = repository.getDownloadTask(appId) ?: prepared)
        }
    }

    /** 处理下载完成事件，收口 APK 路径、清空分片并切换到完成态。 */
    private suspend fun handleCompletedEvent(appId: String, prepared: DownloadTaskRecord, event: DownloadEvent.Completed, control: DownloadExecutionControl) {
        runningPersistMarks.remove(appId)
        if (control.isStopRequested()) {
            return
        }
        // 下载完成后同时收口 APK 路径、清空分片记录，并把任务切换到完成态。
        repository.saveDownloadedApk(appId, event.file.absolutePath)
        repository.saveDownloadSegments(appId, emptyList())
        val updated = repository.getDownloadTask(appId)?.copy(
            status = DownloadStatus.COMPLETED,
            progress = 100,
            downloadedBytes = event.totalBytes,
            totalBytes = event.totalBytes,
            speedBytesPerSec = 0L,
            targetFilePath = event.file.absolutePath,
            updatedAt = System.currentTimeMillis(),
            failureCode = null,
            failureMessage = null,
        ) ?: prepared.copy(
            status = DownloadStatus.COMPLETED,
            progress = 100,
            downloadedBytes = event.totalBytes,
            totalBytes = event.totalBytes,
            speedBytesPerSec = 0L,
            targetFilePath = event.file.absolutePath,
            updatedAt = System.currentTimeMillis(),
        )
        saveRecord(updated)
        stateCenter.updateDownload(
            appId = appId,
            status = DownloadStatus.COMPLETED,
            progress = 100,
            localApkPath = event.file.absolutePath,
            errorMessage = null,
            errorCode = null,
        )
        tracker.track("download_success_$appId")
    }

    /** 冷启动时恢复持久化任务，并根据用户偏好决定是否自动恢复或自动重试。 */
    private suspend fun restorePersistedTasks() {
        val preferences = repository.getDownloadPreferences()
        val normalizedTasks = repository.getAllDownloadTasks().map { task ->
            if (task.status == DownloadStatus.RUNNING || task.status == DownloadStatus.WAITING) interruptedOnRestore += task.appId
            // 先把上次异常中断的任务规范化，确保页面和持久化状态一致。
            val normalized = normalizeRecoveredTask(task)
            if (normalized != task) {
                saveRecord(normalized)
            }
            syncState(normalized)
            normalized
        }
        normalizedTasks.forEach { task ->
            when {
                shouldAutoResume(task, preferences) -> {
                    // 自动恢复用于处理上次中断但仍可续传的任务。
                    logger.d("DownloadManager", "auto resume download: ${task.appId}")
                    enqueueDownload(task.appId)
                }

                shouldAutoRetry(task, preferences) -> {
                    // 自动重试用于处理可重试失败态，避免用户每次冷启动都手动操作。
                    logger.d("DownloadManager", "auto retry download: ${task.appId}")
                    enqueueDownload(task.appId)
                }
            }
        }
    }

    /** 将失败态同时回写到持久化记录和状态中心。 */
    private suspend fun markFailed(appId: String, record: DownloadTaskRecord?, errorCode: String, errorMessage: String) {
        runningPersistMarks.remove(appId)
        val now = System.currentTimeMillis()
        val failedRecord = record?.copy(
            status = DownloadStatus.FAILED,
            speedBytesPerSec = 0L,
            retryCount = record.retryCount + 1,
            updatedAt = now,
            failureCode = errorCode,
            failureMessage = errorMessage,
        )
        if (failedRecord != null) {
            saveRecord(failedRecord)
        }
        stateCenter.updateDownload(
            appId = appId,
            status = DownloadStatus.FAILED,
            progress = record?.progress ?: 0,
            localApkPath = null,
            errorMessage = errorMessage,
            errorCode = errorCode,
        )
        tracker.track("download_fail_${errorCode.lowercase()}_$appId")
    }

    /** 将暂停态同时回写到持久化记录和状态中心。 */
    private suspend fun markPaused(appId: String, record: DownloadTaskRecord, downloadedBytes: Long, totalBytes: Long) {
        runningPersistMarks.remove(appId)
        val normalizedTotalBytes = totalBytes.takeIf { it > 0L } ?: record.totalBytes
        val progress = calculateProgress(downloadedBytes, normalizedTotalBytes)
        val pausedRecord = record.copy(
            status = DownloadStatus.PAUSED,
            progress = progress,
            downloadedBytes = downloadedBytes,
            totalBytes = normalizedTotalBytes,
            speedBytesPerSec = 0L,
            failureCode = null,
            failureMessage = null,
            updatedAt = System.currentTimeMillis(),
        )
        saveRecord(pausedRecord)
        stateCenter.updateDownload(
            appId = appId,
            status = DownloadStatus.PAUSED,
            progress = progress,
            localApkPath = null,
            errorMessage = null,
            errorCode = null,
        )
    }

    /** 将取消态同时回写到持久化记录和状态中心。 */
    private suspend fun markCanceled(appId: String, record: DownloadTaskRecord) {
        runningPersistMarks.remove(appId)
        clearCoreCache(record.taskId)
        repository.clearDownloadedApk(appId)
        repository.saveDownloadSegments(appId, emptyList())
        saveRecord(
            record.copy(
                status = DownloadStatus.CANCELED,
                progress = 0,
                downloadedBytes = 0L,
                totalBytes = 0L,
                speedBytesPerSec = 0L,
                failureCode = DownloadFailureCode.USER_CANCELED.name,
                failureMessage = DownloadFailureCode.USER_CANCELED.displayText,
                updatedAt = System.currentTimeMillis(),
            ),
        )
        stateCenter.updateDownload(
            appId = appId,
            status = DownloadStatus.CANCELED,
            progress = 0,
            localApkPath = null,
            errorMessage = DownloadFailureCode.USER_CANCELED.displayText,
            errorCode = DownloadFailureCode.USER_CANCELED.name,
        )
    }

    /** 保存下载任务记录。 */
    private suspend fun saveRecord(record: DownloadTaskRecord) {
        repository.saveDownloadTask(record)
    }

    /**
     * 判断 RUNNING 事件是否需要落盘。
     *
     * 进度百分比变化时立即落盘；百分比未变化时按 [RUNNING_PERSIST_INTERVAL_MS] 节流，
     * 避免高频进度事件触发全量 JSON 读写与 fsync。
     */
    private fun shouldPersistRunningProgress(appId: String, progress: Int): Boolean {
        // 用单调钟测间隔：墙钟被 NTP/GPS 回拨时按墙钟算出的间隔为负，会长时间误判"未到落盘间隔"。
        val now = System.nanoTime()
        val mark = runningPersistMarks[appId]
        val shouldPersist = mark == null || mark.progress != progress || now - mark.atNanos >= RUNNING_PERSIST_INTERVAL_MS * NANOS_PER_MS
        if (shouldPersist) {
            runningPersistMarks[appId] = RunningPersistMark(progress, now)
        }
        return shouldPersist
    }

    /** 注册新的活动下载任务，若已存在则拒绝重复启动。 */
    private suspend fun registerExecution(appId: String, execution: ActiveDownloadExecution): Boolean = executionMutex.withLock {
        val current = activeExecutions[appId]
        if (closed || (current != null && !current.job.isCompleted)) {
            false
        } else {
            activeExecutions[appId] = execution
            true
        }
    }

    /** 读取当前仍然活跃的下载任务句柄。 */
    private suspend fun getActiveExecution(appId: String): ActiveDownloadExecution? {
        val execution = executionMutex.withLock { activeExecutions[appId] } ?: return null
        if (!execution.job.isCompleted) return execution
        unregisterExecution(appId, execution.control)
        return null
    }

    /** 在任务结束时清理活动下载任务注册表。 */
    private suspend fun unregisterExecution(appId: String, control: DownloadExecutionControl) {
        val released = executionMutex.withLock {
            val execution = activeExecutions[appId]
            if (execution?.control === control) {
                activeExecutions.remove(appId)
                execution
            } else null
        }
        if (released?.hostAcquired == true) executionHost.release(appId)
    }

    /** 根据持久化任务记录恢复页面运行态。 */
    private suspend fun syncState(record: DownloadTaskRecord) {
        val apkPath = resolveDownloadedApkPath(record)
        when (record.status) {
            DownloadStatus.COMPLETED -> stateCenter.updateDownload(
                appId = record.appId,
                status = DownloadStatus.COMPLETED,
                progress = 100,
                localApkPath = apkPath,
                errorMessage = null,
                errorCode = null,
            )

            DownloadStatus.PAUSED, DownloadStatus.RUNNING, DownloadStatus.WAITING -> stateCenter.updateDownload(
                appId = record.appId,
                status = record.status,
                progress = record.progress,
                localApkPath = null,
                errorMessage = record.failureMessage,
                errorCode = record.failureCode,
            )

            DownloadStatus.FAILED, DownloadStatus.CANCELED, DownloadStatus.IDLE -> stateCenter.updateDownload(
                appId = record.appId,
                status = record.status,
                progress = record.progress,
                localApkPath = null,
                errorMessage = record.failureMessage,
                errorCode = record.failureCode,
            )
        }
    }

    /** 规范化冷启动恢复时读到的旧任务记录。 */
    private suspend fun normalizeRecoveredTask(record: DownloadTaskRecord): DownloadTaskRecord {
        val now = System.currentTimeMillis()
        val apkPath = resolveDownloadedApkPath(record)
        val downloadedBytes = resolveDownloadBytes(record)
        val totalBytes = record.totalBytes.takeIf { it > 0L } ?: downloadedBytes
        val progress = when {
            totalBytes > 0L -> calculateProgress(downloadedBytes, totalBytes)
            record.progress > 0 -> record.progress
            else -> 0
        }
        return buildNormalizedRecord(record, apkPath, downloadedBytes, totalBytes, progress, now)
    }

    /** 计算实际已下载字节数，优先以磁盘文件大小为准。 */
    private fun resolveDownloadBytes(record: DownloadTaskRecord): Long {
        val targetFile = File(record.targetFilePath)
        return when {
            targetFile.exists() -> targetFile.length()
            record.downloadedBytes > 0L -> record.downloadedBytes
            else -> 0L
        }
    }

    /** 根据状态构建规范化记录，处理失真、中间态和数据不一致三种情况。 */
    private fun buildNormalizedRecord(
        record: DownloadTaskRecord,
        apkPath: String?,
        downloadedBytes: Long,
        totalBytes: Long,
        progress: Int,
        now: Long,
    ): DownloadTaskRecord = when {
        // 已完成任务如果找不到 APK，说明持久化记录已失真，需要直接转成失败态。
        record.status == DownloadStatus.COMPLETED && apkPath == null -> record.copy(
            status = DownloadStatus.FAILED,
            progress = 0,
            downloadedBytes = 0L,
            speedBytesPerSec = 0L,
            failureCode = DownloadFailureCode.FILE_MISSING.name,
            failureMessage = DownloadFailureCode.FILE_MISSING.displayText,
            updatedAt = now,
        )

        // 上次停在运行/等待中间态的任务，冷启动后统一转成可恢复的暂停态。
        record.status == DownloadStatus.RUNNING || record.status == DownloadStatus.WAITING -> record.copy(
            status = DownloadStatus.PAUSED,
            progress = progress,
            downloadedBytes = downloadedBytes,
            totalBytes = totalBytes,
            speedBytesPerSec = 0L,
            failureCode = null,
            failureMessage = if (downloadedBytes > 0L) BusinessText.DOWNLOAD_INTERRUPTED_RESUMABLE else null,
            updatedAt = now,
        )

        // 文件大小或进度与历史记录不一致时，用当前磁盘事实修正记录。
        record.downloadedBytes != downloadedBytes || record.totalBytes != totalBytes || record.progress != progress -> record.copy(
            progress = progress,
            downloadedBytes = downloadedBytes,
            totalBytes = totalBytes,
            updatedAt = now,
        )

        else -> record
    }

    /** 解析当前任务对应的 APK 路径，优先使用仍然存在的目标文件。 */
    private suspend fun resolveDownloadedApkPath(record: DownloadTaskRecord): String? {
        val recordPath = record.targetFilePath.takeIf { it.isNotBlank() && File(it).exists() }
        val artifactPath = repository.getDownloadedApk(record.appId)?.takeIf { it.isNotBlank() && File(it).exists() }
        return recordPath ?: artifactPath
    }

    /** 判断当前任务是否符合自动恢复条件。 */
    private fun shouldAutoResume(record: DownloadTaskRecord, preferences: DownloadPreferences): Boolean =
        preferences.autoResumeOnLaunch && (record.status == DownloadStatus.PAUSED || record.status == DownloadStatus.WAITING) && record.downloadUrl != null

    /** 判断当前任务是否符合自动重试条件。 */
    private fun shouldAutoRetry(record: DownloadTaskRecord, preferences: DownloadPreferences): Boolean =
        preferences.autoRetryEnabled &&
            record.status == DownloadStatus.FAILED &&
            record.retryCount < preferences.maxAutoRetryCount &&
            record.downloadUrl != null

    /** 将字节进度转换为百分比进度。 */
    private fun calculateProgress(downloadedBytes: Long, totalBytes: Long): Int {
        if (totalBytes <= 0L) {
            return 0
        }
        return ((downloadedBytes * 100) / totalBytes).toInt().coerceIn(0, 100)
    }

    /** 创建新的下载任务记录。 */
    private fun newRecord(appId: String, detail: AppDetail, targetFilePath: String, now: Long): DownloadTaskRecord = DownloadTaskRecord(
        taskId = "download-$appId",
        appId = appId,
        status = DownloadStatus.IDLE,
        progress = 0,
        targetFilePath = targetFilePath,
        downloadedBytes = 0L,
        totalBytes = 0L,
        failureCode = null,
        failureMessage = null,
        retryCount = 0,
        downloadUrl = detail.apkUrl,
        tempDirPath = null,
        eTag = null,
        lastModified = null,
        supportsRange = false,
        checksumType = detail.checksumType,
        checksumValue = detail.checksumValue,
        segmentCount = 1,
        createdAt = now,
        updatedAt = now,
    )

    private companion object {
        val ACTIVE_INSTALL_STATUSES = setOf(InstallStatus.WAITING, InstallStatus.INSTALLING, InstallStatus.PENDING_USER_ACTION)
        private const val PLATFORM_UNSUPPORTED_ERROR_CODE = "PLATFORM_UNSUPPORTED"

        /**
         * 下载侧产物级失败码：字节本身已被判定不可信，重试必须重新拉取。
         * REMOTE_FILE_CHANGED 在探测阶段已清分片，但 Range 响应校验失败路径不会清，统一在此兜底。
         */
        val DOWNLOAD_ARTIFACT_FAILURE_CODES = setOf(
            DownloadFailureCode.CHECKSUM_MISMATCH.name,
            DownloadFailureCode.MERGE_FAILED.name,
            DownloadFailureCode.REMOTE_FILE_CHANGED.name,
        )
        /** 默认同时下载的 APK 数量上限（用户要求「最多同时下载 3 个 apk」）。 */
        const val DEFAULT_MAX_CONCURRENT_DOWNLOADS = 3

        /** RUNNING 态重复进度落盘的最小间隔，与底层分片刷盘节流保持同量级。 */
        private const val RUNNING_PERSIST_INTERVAL_MS = 500L

        /** 把毫秒间隔换算成纳秒，与单调钟时间戳比较。 */
        private const val NANOS_PER_MS = 1_000_000L
    }
}
