package com.xzq.appstore.feature.upgrade

import androidx.lifecycle.viewModelScope
import com.xzq.appstore.common.base.BaseViewModel
import com.xzq.appstore.core.tracker.EventTracker
import com.xzq.appstore.data.model.TaskCenterFilter
import com.xzq.appstore.data.model.TaskCenterStats
import com.xzq.appstore.data.model.UpgradeCenterControlsUiState
import com.xzq.appstore.data.model.UpgradeTaskViewData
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
import com.xzq.appstore.data.model.TaskOverallStatus

class UpgradeViewModel(
    /** 升级中心聚合入口。 */
    private val appManager: AppManager,
    /** 用于监听全局升级状态变化。 */
    private val stateCenter: StateCenter,
    /** 升级链路会经过下载与安装，任务主动作可能是暂停 / 继续 / 重试安装，升级中心必须能真正分发。 */
    private val downloadManager: DownloadManager,
    /** 安装业务入口。 */
    private val installManager: InstallManager,
    /** 升级业务入口。 */
    private val upgradeManager: UpgradeManager,
    /** 用户点击行为打点入口；生产环境注入容器级 FileEventTracker。 */
    private val eventTracker: EventTracker = EventTracker(),
    /** 页面数据加载使用的调度器，测试时可注入 TestDispatcher。 */
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
) : BaseViewModel<UpgradeUiState>(UpgradeUiState()) {
    /** 升级中心状态订阅任务。 */
    private var observeJob: Job? = null

    /** 当前选中的任务筛选条件。 */
    private var selectedFilter: TaskCenterFilter = TaskCenterFilter.ALL

    /** 升级中心单项任务主动作分发器。 */
    private val primaryActionExecutor = AppPrimaryActionExecutor(
        appManager = appManager,
        stateCenter = stateCenter,
        downloadManager = downloadManager,
        installManager = installManager,
        upgradeManager = upgradeManager,
        tracker = eventTracker,
        ioDispatcher = ioDispatcher,
    )

    /** 初始化升级中心并开始监听状态变化。 */
    fun load() {
        viewModelScope.launch {
            refresh(showLoading = true)
            observeStateChanges()
        }
    }

    /** 处理升级任务主按钮点击。 */
    fun onPrimaryClick(item: UpgradeTaskViewData) {
        launchOperation {
            primaryActionExecutor.execute(appId = item.appId, action = item.primaryAction, packageName = item.packageName)
            refresh()
        }
    }

    /** 重试失败升级任务；只覆盖失败态，未开始的可用升级由「批量开始升级」负责。 */
    fun onRetryFailed() {
        launchOperation {
            withContext(ioDispatcher) {
                val failed = appManager.getUpgradeTasks().filter { it.overallStatus == TaskOverallStatus.FAILED }
                failed.forEach { task ->
                    primaryActionExecutor.execute(task.appId, task.primaryAction, task.packageName)
                }
            }
            refresh()
        }
    }

    /** 批量启动当前筛选范围内所有可执行升级任务；走 UpgradeManager.startBatchUpgrade 保持串行与策略门控。 */
    fun onStartAllRunnable() {
        launchOperation {
            withContext(ioDispatcher) {
                val runnable = appManager.getUpgradeTasks()
                    .filter { it.primaryAction == PrimaryAction.UPGRADE && selectedFilter.matches(it.overallStatus) }
                    .map { it.appId }
                if (runnable.isNotEmpty()) {
                    upgradeManager.startBatchUpgrade(runnable)
                }
            }
            refresh()
        }
    }

    /** 切换升级中心筛选条件。 */
    fun onCycleFilter() {
        selectedFilter = selectedFilter.next()
        launchOperation { refresh() }
    }

    /** 监听页面全局状态变化。
     * 进度事件高频触发，用周期采样限频，保证持续下载期间升级任务仍会刷新。 */
    private fun observeStateChanges() {
        if (observeJob != null) {
            return
        }
        observeJob = stateCenter.observeAll().onEach {
            delay(STATE_REFRESH_SAMPLE_MS)
            refresh()
        }.launchIn(viewModelScope)
    }

    /** 重新计算升级中心页面状态。
     * 任务聚合涉及目录过滤、升级信息查询和系统包查询，统一切到 IO 线程，避免阻塞主线程。 */
    private suspend fun refresh(showLoading: Boolean = false) {
        if (showLoading) {
            _uiState.update { it.copy(screenState = UpgradeScreenState.Loading) }
        }
        runCatching {
            withContext(ioDispatcher) {
                val allTasks = appManager.getUpgradeTasks()
                val visible = allTasks.filter { selectedFilter.matches(it.overallStatus) }
                // 按总状态判定失败数，与头部 stats.failedCount 和 onRetryFailed() 保持同一口径。
                val failedCount = allTasks.count { it.overallStatus == TaskOverallStatus.FAILED }
                val runnableCount = visible.count { it.primaryAction == PrimaryAction.UPGRADE }
                UpgradeUiState(
                    tasks = visible,
                    availableCount = allTasks.size,
                    failedCount = failedCount,
                    // 与 AppManager 统计口径一致，直接基于本次已加载列表计算，
                    // 避免为了一份统计再做一次目录 + 已装应用 + 升级信息的全量查询。
                    stats = buildTaskStats(allTasks),
                    selectedFilter = selectedFilter,
                    batchRunnableCount = runnableCount,
                    showFailurePanel = failedCount > 0,
                    controlsUiState = UpgradeCenterControlsUiState(runnableCount = runnableCount, failedCount = failedCount),
                    screenState = if (visible.isEmpty()) {
                        UpgradeScreenState.Empty
                    } else {
                        UpgradeScreenState.Content
                    },
                )
            }
        }.onSuccess { _uiState.value = it }.onFailure { throwable ->
            if (throwable is CancellationException) throw throwable
            _uiState.value = UpgradeUiState(selectedFilter = selectedFilter, screenState = UpgradeScreenState.Error(throwable.message.orEmpty()))
        }
    }

    /** 与 AppManager 统计口径一致，直接基于本次已加载列表计算。 */
    private fun buildTaskStats(tasks: List<UpgradeTaskViewData>): TaskCenterStats = TaskCenterStats(
        activeCount = tasks.count { it.overallStatus == TaskOverallStatus.ACTIVE },
        pendingCount = tasks.count { it.overallStatus == TaskOverallStatus.PENDING },
        failedCount = tasks.count { it.overallStatus == TaskOverallStatus.FAILED },
        completedCount = tasks.count { it.overallStatus == TaskOverallStatus.COMPLETED },
    )

    /** 操作异常反馈到页面，取消继续传播，后续重试仍可执行。 */
    private fun launchOperation(operation: suspend () -> Unit) {
        viewModelScope.launch {
            try {
                operation()
            } catch (canceled: CancellationException) {
                throw canceled
            } catch (failure: Exception) {
                _uiState.update { it.copy(screenState = UpgradeScreenState.Error(failure.message.orEmpty())) }
            }
        }
    }

    private companion object {
        /** 高频状态变化刷新采样周期（毫秒）。 */
        const val STATE_REFRESH_SAMPLE_MS = 300L
    }
}
