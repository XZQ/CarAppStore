package com.xzq.appstore.feature.downloadmanager

import androidx.lifecycle.viewModelScope
import com.xzq.appstore.common.base.BaseViewModel
import com.xzq.appstore.core.tracker.EventTracker
import com.xzq.appstore.data.model.DownloadCenterPreferencesUiState
import com.xzq.appstore.data.model.DownloadTaskViewData
import com.xzq.appstore.data.model.InstallTaskViewData
import com.xzq.appstore.data.model.TaskCenterFilter
import com.xzq.appstore.data.model.TaskCenterStats
import com.xzq.appstore.domain.action.AppPrimaryActionExecutor
import com.xzq.appstore.domain.appmanager.AppManager
import com.xzq.appstore.domain.download.DownloadManager
import com.xzq.appstore.domain.install.InstallManager
import com.xzq.appstore.domain.policy.PolicyCenter
import com.xzq.appstore.data.model.PrimaryAction
import com.xzq.appstore.domain.state.StateCenter
import com.xzq.appstore.domain.upgrade.UpgradeManager
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import com.xzq.appstore.data.model.TaskOverallStatus

@OptIn(FlowPreview::class)
class DownloadManagerViewModel(
    /** 提供任务中心聚合视图数据。 */
    private val appManager: AppManager,
    /** 用于监听全局任务状态变化。 */
    private val stateCenter: StateCenter,
    /** 下载业务入口。 */
    private val downloadManager: DownloadManager,
    /** 安装业务入口。 */
    private val installManager: InstallManager,
    /** 升级业务入口，用于安装后刷新升级可用性。 */
    private val upgradeManager: UpgradeManager,
    /** 策略设置入口。 */
    private val policyCenter: PolicyCenter,
    /** 用户点击行为打点入口；生产环境注入容器级 FileEventTracker。 */
    private val eventTracker: EventTracker = EventTracker(),
    /** 聚合任务数据的后台调度器；保留注入点以便单元测试与生产行为一致。 */
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
) : BaseViewModel<DownloadManagerUiState>(DownloadManagerUiState()) {
    /** 状态订阅任务，避免重复注册全局观察。 */
    private var observeJob: Job? = null

    /** 策略订阅任务。 */
    private var observePolicyJob: Job? = null

    /** 当前选中的任务筛选条件。 */
    private var selectedFilter: TaskCenterFilter = TaskCenterFilter.ALL

    /** 下载中心单项任务主动作分发器。 */
    private val primaryActionExecutor = AppPrimaryActionExecutor(
        appManager = appManager,
        stateCenter = stateCenter,
        downloadManager = downloadManager,
        installManager = installManager,
        upgradeManager = upgradeManager,
        tracker = eventTracker,
        ioDispatcher = ioDispatcher,
    )

    /** 初始化页面数据并开始观察状态变化。 */
    fun load() {
        viewModelScope.launch {
            refresh(showLoading = true)
            observeStateChanges()
            observePolicyChanges()
        }
    }

    /** 处理下载任务主按钮点击。 */
    fun onPrimaryClick(item: DownloadTaskViewData) {
        launchOperation {
            primaryActionExecutor.execute(
                appId = item.appId,
                action = item.primaryAction,
                packageName = item.packageName.takeIf { it.isNotBlank() },
            )
            refresh()
        }
    }

    /** 处理安装任务区主按钮点击。 */
    fun onInstallPrimaryClick(item: InstallTaskViewData) {
        launchOperation {
            primaryActionExecutor.execute(appId = item.appId, action = item.primaryAction, packageName = item.packageName)
            refresh()
        }
    }

    /** 处理下载任务二级按钮点击。 */
    fun onSecondaryClick(item: DownloadTaskViewData) {
        launchOperation {
            withContext(ioDispatcher) {
                // 文案与行为必须一一对应：「取消任务」保留记录置为已取消，
                // 「清理安装包」「删除任务」才连同记录一起移除。
                when (item.overallStatus) {
                    TaskOverallStatus.PENDING, TaskOverallStatus.ACTIVE -> downloadManager.cancelDownload(item.appId)
                    TaskOverallStatus.COMPLETED, TaskOverallStatus.FAILED -> downloadManager.removeTask(item.appId, clearFile = true)
                }
            }
            refresh()
        }
    }

    /** 切换当前筛选条件。 */
    fun onCycleFilter() {
        selectedFilter = selectedFilter.next()
        launchOperation { refresh() }
    }

    /** 清理所有已完成任务。 */
    fun onClearCompleted() {
        launchOperation {
            val count = withContext(ioDispatcher) { downloadManager.clearCompletedTasks() }
            refresh()
            _uiState.update { it.copy(clearedTaskCount = count) }
        }
    }

    /** 清理所有失败任务。 */
    fun onClearFailed() {
        launchOperation {
            withContext(ioDispatcher) {
                val failedTasks = appManager.getDownloadTasks().filter {
                    it.overallStatus == TaskOverallStatus.FAILED
                }
                failedTasks.forEach { downloadManager.removeTask(it.appId, clearFile = true) }
            }
            refresh()
        }
    }

    /** 重试失败的下载和安装任务。 */
    fun onRetryFailed() {
        launchOperation {
            withContext(ioDispatcher) {
                val installFailed = appManager.getInstallTasks().filter { it.primaryAction == PrimaryAction.RETRY_INSTALL }
                installFailed.forEach { primaryActionExecutor.execute(it.appId, it.primaryAction, it.packageName) }
                downloadManager.retryFailedTasks()
            }
            refresh()
        }
    }

    /** 批量安装所有已下载完成的任务。 */
    fun onBatchInstallReady() {
        launchOperation {
            withContext(ioDispatcher) {
                val readyDownloads = appManager.getDownloadTasks().filter {
                    it.primaryAction == PrimaryAction.INSTALL || it.primaryAction == PrimaryAction.RETRY_INSTALL
                }
                readyDownloads.forEach { primaryActionExecutor.execute(it.appId, it.primaryAction) }
            }
            refresh()
        }
    }

    /** 页面回到前台时刷新权限等系统事实对应的页面状态。 */
    fun refreshSystemFacts() {
        launchOperation { refresh(showLoading = false) }
    }

    /** 切换自动恢复开关。 */
    fun onToggleAutoResume() {
        launchOperation {
            withContext(ioDispatcher) {
                downloadManager.updatePreferences { it.copy(autoResumeOnLaunch = !it.autoResumeOnLaunch) }
            }
            refresh()
        }
    }

    /** 切换自动重试开关。 */
    fun onToggleAutoRetry() {
        launchOperation {
            withContext(ioDispatcher) {
                downloadManager.updatePreferences { it.copy(autoRetryEnabled = !it.autoRetryEnabled) }
            }
            refresh()
        }
    }

    /** 切换 Wi‑Fi 策略开关。 */
    fun onToggleWifi() {
        updatePolicy { it.copy(wifiConnected = !it.wifiConnected) }
    }

    /** 切换驻车策略开关。 */
    fun onToggleParking() {
        updatePolicy { it.copy(parkingMode = !it.parkingMode) }
    }

    /** 切换低存储策略开关。 */
    fun onToggleStorage() {
        updatePolicy { it.copy(lowStorageMode = !it.lowStorageMode) }
    }

    private fun updatePolicy(change: (com.xzq.appstore.data.model.PolicySettings) -> com.xzq.appstore.data.model.PolicySettings) {
        launchOperation {
            // 变换交给策略中心在锁内对最新值执行，读取-变换-落盘-发布整体串行化。
            withContext(ioDispatcher) { policyCenter.updateSettings(change) }
            refresh()
        }
    }

    /** 监听全局任务状态变化，并在变化时刷新页面。
     * 进度事件高频触发，用周期采样限频，保证持续下载期间任务列表仍会刷新。 */
    private fun observeStateChanges() {
        if (observeJob != null) {
            return
        }
        observeJob = stateCenter.observeAll().onEach {
            delay(STATE_REFRESH_SAMPLE_MS)
            refresh()
        }.launchIn(viewModelScope)
    }

    /** 监听策略变化，并在变化时刷新下载中心。 */
    private fun observePolicyChanges() {
        if (observePolicyJob != null) {
            return
        }
        observePolicyJob = policyCenter.observeSettings().debounce(POLICY_REFRESH_DEBOUNCE_MS).onEach { refresh() }.launchIn(viewModelScope)
    }

    /** 重新计算页面所需的下载中心 UI 状态。
     * 重计算涉及本地存储读写（任务记录/偏好）与目录解析，统一切到 IO 线程，避免阻塞主线程造成车机卡顿/ANR。 */
    private suspend fun refresh(showLoading: Boolean = false) {
        if (showLoading) {
            _uiState.update { it.copy(screenState = DownloadManagerScreenState.Loading) }
        }
        val result = runCatching {
            withContext(ioDispatcher) {
                val allTasks = appManager.getDownloadTasks()
                val allInstallTasks = appManager.getInstallTasks()
                val preferences = downloadManager.getPreferences()
                val policy = policyCenter.getSettings()
                // 先按当前筛选条件得到可见任务，再计算统计信息和开关区状态。
                val visibleTasks = allTasks.filter { selectedFilter.matches(it.overallStatus) }
                val visibleInstallTasks = allInstallTasks.filter { selectedFilter.matches(it.overallStatus) }
                val downloadStats = buildTaskStats(allTasks.map { it.overallStatus })
                val installStats = buildTaskStats(allInstallTasks.map { it.overallStatus })
                val visibleTaskCount = visibleTasks.size + visibleInstallTasks.size

                DownloadManagerUiState(
                    downloadedCacheBytes = downloadManager.getDownloadedCacheBytes(),
                    clearedTaskCount = _uiState.value.clearedTaskCount,
                    tasks = visibleTasks,
                    installTasks = visibleInstallTasks,
                    allTaskCount = allTasks.size + allInstallTasks.size,
                    selectedFilter = selectedFilter,
                    preferencesUiState = DownloadCenterPreferencesUiState(
                        autoResumeEnabled = preferences.autoResumeOnLaunch,
                        autoRetryEnabled = preferences.autoRetryEnabled,
                        maxAutoRetryCount = preferences.maxAutoRetryCount,
                        wifiConnected = policy.wifiConnected,
                        parkingMode = policy.parkingMode,
                        lowStorageMode = policy.lowStorageMode,
                    ),
                    // 下载任务按状态判定失败：暂停可续传的任务也带原因文案（上次下载中断），不能计入失败数；
                    // 待安装任务沿用安装中心「有失败信息即失败」的口径，与那边的清理动作一致。
                    failedCount = allTasks.count { it.overallStatus == TaskOverallStatus.FAILED } +
                        allInstallTasks.count { !it.reasonText.isNullOrBlank() },
                    readyInstallCount = visibleTasks.count {
                        it.primaryAction == PrimaryAction.INSTALL || it.primaryAction == PrimaryAction.RETRY_INSTALL
                    },
                    visibleTaskCount = visibleTaskCount,
                    combinedStats = TaskCenterStats(
                        activeCount = downloadStats.activeCount + installStats.activeCount,
                        pendingCount = downloadStats.pendingCount + installStats.pendingCount,
                        failedCount = downloadStats.failedCount + installStats.failedCount,
                        completedCount = downloadStats.completedCount + installStats.completedCount,
                    ),
                    screenState = if (visibleTaskCount == 0) {
                        DownloadManagerScreenState.Empty
                    } else {
                        DownloadManagerScreenState.Content
                    },
                )
            }
        }
        result.onSuccess { _uiState.value = it }.onFailure { throwable ->
            if (throwable is CancellationException) throw throwable
            _uiState.value = DownloadManagerUiState(
                selectedFilter = selectedFilter,
                screenState = DownloadManagerScreenState.Error(throwable.message.orEmpty()),
            )
        }
    }

    /** 与 AppManager 统计口径一致，直接基于本次已加载列表计算，避免重复全量查询。 */
    private fun buildTaskStats(statuses: List<TaskOverallStatus>): TaskCenterStats = TaskCenterStats(
        activeCount = statuses.count { it == TaskOverallStatus.ACTIVE },
        pendingCount = statuses.count { it == TaskOverallStatus.PENDING },
        failedCount = statuses.count { it == TaskOverallStatus.FAILED },
        completedCount = statuses.count { it == TaskOverallStatus.COMPLETED },
    )

    /** 操作异常反馈到页面，取消继续传播，后续重试仍可执行。 */
    private fun launchOperation(operation: suspend () -> Unit) {
        viewModelScope.launch {
            try {
                operation()
            } catch (canceled: CancellationException) {
                throw canceled
            } catch (failure: Exception) {
                _uiState.update { it.copy(screenState = DownloadManagerScreenState.Error(failure.message.orEmpty())) }
            }
        }
    }

    private companion object {
        /** 高频状态变化刷新采样周期（毫秒）。 */
        const val STATE_REFRESH_SAMPLE_MS = 300L

        /** 低频策略变化刷新防抖窗口（毫秒）。 */
        const val POLICY_REFRESH_DEBOUNCE_MS = 300L
    }
}
