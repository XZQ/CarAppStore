package com.xzq.appstore.feature.installcenter

import androidx.lifecycle.viewModelScope
import com.xzq.appstore.common.base.BaseViewModel
import com.xzq.appstore.core.installer.InstallSessionStore
import com.xzq.appstore.core.tracker.EventTracker
import com.xzq.appstore.data.model.InstallCenterControlsUiState
import com.xzq.appstore.data.model.InstallSessionFilter
import com.xzq.appstore.data.model.SessionBucket
import com.xzq.appstore.data.model.TaskCenterFilter
import com.xzq.appstore.data.model.TaskCenterStats
import com.xzq.appstore.data.model.TaskOverallStatus
import com.xzq.appstore.domain.action.AppPrimaryActionExecutor
import com.xzq.appstore.domain.appmanager.AppManager
import com.xzq.appstore.domain.download.DownloadManager
import com.xzq.appstore.domain.install.InstallManager
import com.xzq.appstore.data.model.PrimaryAction
import com.xzq.appstore.domain.state.StateCenter
import com.xzq.appstore.domain.upgrade.UpgradeManager
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import com.xzq.appstore.data.model.InstallTaskViewData

class InstallCenterViewModel(
    /** 提供安装中心聚合任务数据。 */
    private val appManager: AppManager,
    /** 用于监听全局安装状态变化。 */
    private val stateCenter: StateCenter,
    /** 安装失败且产物不可信时，任务主动作会变成重新下载，安装中心必须能真正发起下载。 */
    private val downloadManager: DownloadManager,
    /** 安装业务入口。 */
    private val installManager: InstallManager,
    /** 安装完成后的升级状态检查入口。 */
    private val upgradeManager: UpgradeManager,
    /** 安装会话存储，用于读取可重试会话。 */
    private val installSessionStore: InstallSessionStore,
    /** 用户点击行为打点入口；生产环境注入容器级 FileEventTracker。 */
    private val eventTracker: EventTracker = EventTracker(),
    /** 页面数据加载使用的调度器，测试时可注入 TestDispatcher。 */
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
) : BaseViewModel<InstallCenterUiState>(InstallCenterUiState()) {
    /** 状态订阅任务，避免重复注册观察。 */
    private var observeJob: Job? = null

    /** 当前选中的总状态筛选条件。 */
    private var selectedFilter: TaskCenterFilter = TaskCenterFilter.ALL

    /** 当前选中的会话筛选条件。 */
    private var selectedSessionFilter: InstallSessionFilter = InstallSessionFilter.ALL

    /** 安装中心单项任务主动作分发器。 */
    private val primaryActionExecutor = AppPrimaryActionExecutor(
        appManager = appManager,
        stateCenter = stateCenter,
        downloadManager = downloadManager,
        installManager = installManager,
        upgradeManager = upgradeManager,
        tracker = eventTracker,
        ioDispatcher = ioDispatcher,
    )

    /** 初始化页面并开始观察安装状态变化。 */
    fun load() {
        viewModelScope.launch {
            refresh(showLoading = true)
            observeStateChanges()
        }
    }

    /** 处理安装任务主按钮点击。 */
    fun onPrimaryClick(appId: String, action: PrimaryAction, packageName: String? = null) {
        launchOperation {
            primaryActionExecutor.execute(appId = appId, action = action, packageName = packageName?.takeIf { it.isNotBlank() })
            refresh()
        }
    }

    /** 切换安装中心总状态筛选条件。 */
    fun onCycleFilter() {
        selectedFilter = selectedFilter.next()
        launchOperation { refresh() }
    }

    /** 切换安装中心会话筛选条件。 */
    fun onCycleSessionFilter() {
        selectedSessionFilter = selectedSessionFilter.next()
        launchOperation { refresh() }
    }

    /** 批量启动所有当前可执行的安装任务。 */
    fun onBatchStartRunnable() {
        launchOperation {
            withContext(ioDispatcher) {
                appManager.getInstallTasks()
                    .filter { selectedFilter.matches(it.overallStatus) }
                    .filter { selectedSessionFilter.matches(it.sessionBucket) }
                    .filter { it.primaryAction == PrimaryAction.INSTALL || it.primaryAction == PrimaryAction.RETRY_INSTALL }
                    .forEach { primaryActionExecutor.execute(it.appId, it.primaryAction, it.packageName) }
            }
            refresh()
        }
    }

    /** 批量重试可重试的失败安装任务：只受会话筛选影响，与失败面板的计数口径一致，不按状态筛选收窄。 */
    fun onRetryFailed() {
        launchOperation {
            withContext(ioDispatcher) {
                appManager.getInstallTasks()
                    .filter { selectedSessionFilter.matches(it.sessionBucket) }
                    .filter { it.primaryAction == PrimaryAction.RETRY_INSTALL }
                    .forEach { primaryActionExecutor.execute(it.appId, it.primaryAction, it.packageName) }
            }
            refresh()
        }
    }

    /** 按安装会话维度批量重试可恢复会话。 */
    fun onRetryRetryableSessions() {
        launchOperation {
            withContext(ioDispatcher) {
                // 会话可重试不代表产物可信：产物终态失败按 StateReducer 必须重新下载，
                // 平台 / 系统能力缺失直接置灰，不能一律强行重试安装。
                installSessionStore.getRetryableSessions().map { it.appId }.distinct().forEach { appId ->
                    primaryActionExecutor.execute(appId, stateCenter.snapshot(appId).primaryAction)
                }
            }
            refresh()
        }
    }

    /** 清理安装中心失败态和失败会话。 */
    fun onClearFailed() {
        launchOperation {
            withContext(ioDispatcher) {
                // 先清空失败会话，再把应用级失败态恢复成可继续操作的状态。
                installSessionStore.clearFailedSessions()
                appManager.getInstallTasks().filter { it.reasonText != null }.forEach { installManager.clearFailed(it.appId) }
            }
            refresh()
        }
    }

    /** 安装中心摘要统计模型。 */
    private data class InstallCenterSummary(
        /** 当前所有失败任务数量。 */
        val failedCount: Int,
        /** 当前可执行安装任务数量。 */
        val runnableCount: Int,
        /** 当前恢复中断会话数量。 */
        val recoveredSessionCount: Int,
        /** 当前可重试会话数量。 */
        val retryableSessionCount: Int,
    )

    /** 计算安装中心顶部控制区需要使用的摘要数据。 */
    private fun summarize(allTasks: List<InstallTaskViewData>, visible: List<InstallTaskViewData>): InstallCenterSummary {
        val failedCount = allTasks.count { !it.reasonText.isNullOrBlank() }
        val sessionFailedCount = allTasks.count { it.sessionBucket == SessionBucket.FAILED }
        val recoveredInterruptedCount = allTasks.count { it.sessionBucket == SessionBucket.RECOVERED }
        val runnableCount = visible.count { it.primaryAction == PrimaryAction.INSTALL || it.primaryAction == PrimaryAction.RETRY_INSTALL }
        return InstallCenterSummary(
            failedCount = failedCount,
            runnableCount = runnableCount,
            recoveredSessionCount = recoveredInterruptedCount,
            retryableSessionCount = sessionFailedCount + recoveredInterruptedCount,
        )
    }

    /** 与 AppManager 统计口径一致，直接基于本次已加载列表计算。 */
    private fun buildTaskStats(tasks: List<InstallTaskViewData>): TaskCenterStats = TaskCenterStats(
        activeCount = tasks.count { it.overallStatus == TaskOverallStatus.ACTIVE },
        pendingCount = tasks.count { it.overallStatus == TaskOverallStatus.PENDING },
        failedCount = tasks.count { it.overallStatus == TaskOverallStatus.FAILED },
        completedCount = tasks.count { it.overallStatus == TaskOverallStatus.COMPLETED },
    )

    /** 监听全局安装状态变化。
     * 进度事件高频触发，用周期采样限频，保证持续下载期间安装任务仍会刷新。 */
    private fun observeStateChanges() {
        if (observeJob != null) {
            return
        }
        observeJob = stateCenter.observeAll().onEach {
            delay(STATE_REFRESH_SAMPLE_MS)
            refresh()
        }.launchIn(viewModelScope)
    }

    /** 重新计算安装中心页面状态。
     * 任务聚合涉及目录过滤、会话存储解析和系统包查询，统一切到 IO 线程，避免阻塞主线程。 */
    private suspend fun refresh(showLoading: Boolean = false) {
        if (showLoading) {
            _uiState.update { it.copy(screenState = InstallCenterScreenState.Loading) }
        }
        runCatching {
            withContext(ioDispatcher) {
                val allTasks = appManager.getInstallTasks()
                val visible = allTasks.filter { selectedFilter.matches(it.overallStatus) }.filter { selectedSessionFilter.matches(it.sessionBucket) }

                // 基于全部任务和当前可见任务分别计算失败数、可执行数和会话分桶摘要。
                val summary = summarize(allTasks, visible)

                InstallCenterUiState(
                    tasks = visible,
                    allTaskCount = allTasks.size,
                    failedCount = summary.failedCount,
                    // 与 AppManager 统计口径一致，直接基于本次已加载列表计算，
                    // 避免为了一份统计再做一次目录 + 已装应用 + 会话的全量查询。
                    stats = buildTaskStats(allTasks),
                    selectedFilter = selectedFilter,
                    selectedSessionFilter = selectedSessionFilter,
                    batchRunnableCount = summary.runnableCount,
                    clearFailedCount = summary.failedCount,
                    activeSessionCount = visible.count { it.sessionBucket == SessionBucket.ACTIVE },
                    failedSessionCount = visible.count { it.sessionBucket == SessionBucket.FAILED },
                    recoveredSessionCount = visible.count { it.sessionBucket == SessionBucket.RECOVERED },
                    showFailurePanel = summary.failedCount > 0,
                    controlsUiState = InstallCenterControlsUiState(
                        runnableCount = summary.runnableCount,
                        // 中断恢复的任务自带提示文案，已计入 summary.failedCount，不能再叠算 recoveredSessionCount。
                        failedCount = summary.failedCount,
                        retryableSessionCount = summary.retryableSessionCount,
                        recoveredSessionCount = summary.recoveredSessionCount,
                    ),
                    screenState = if (visible.isEmpty()) {
                        InstallCenterScreenState.Empty
                    } else {
                        InstallCenterScreenState.Content
                    },
                )
            }
        }.onSuccess { _uiState.value = it }.onFailure { throwable ->
            if (throwable is CancellationException) throw throwable
            _uiState.value = InstallCenterUiState(
                selectedFilter = selectedFilter,
                selectedSessionFilter = selectedSessionFilter,
                screenState = InstallCenterScreenState.Error(throwable.message.orEmpty()),
            )
        }
    }

    /** 操作异常反馈到页面，取消继续传播，后续重试仍可执行。 */
    private fun launchOperation(operation: suspend () -> Unit) {
        viewModelScope.launch {
            try {
                operation()
            } catch (canceled: CancellationException) {
                throw canceled
            } catch (failure: Exception) {
                _uiState.update { it.copy(screenState = InstallCenterScreenState.Error(failure.message.orEmpty())) }
            }
        }
    }

    private companion object {
        /** 高频状态变化刷新采样周期（毫秒）。 */
        const val STATE_REFRESH_SAMPLE_MS = 300L
    }
}
