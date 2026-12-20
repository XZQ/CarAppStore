package com.xzq.appstore.feature.downloadmanager

import com.xzq.appstore.common.ui.StatusTone
import com.xzq.appstore.data.model.AppDetail
import com.xzq.appstore.data.model.AppViewData
import com.xzq.appstore.data.model.DownloadPreferences
import com.xzq.appstore.data.model.DownloadTaskViewData
import com.xzq.appstore.data.model.InstallTaskViewData
import com.xzq.appstore.data.model.PolicySettings
import com.xzq.appstore.data.model.TaskCenterStats
import com.xzq.appstore.data.model.TaskOverallStatus
import com.xzq.appstore.data.model.UpgradeTaskViewData
import com.xzq.appstore.domain.appmanager.AppManager
import com.xzq.appstore.domain.download.DownloadManager
import com.xzq.appstore.domain.install.InstallManager
import com.xzq.appstore.domain.policy.PolicyCenter
import com.xzq.appstore.domain.policy.PolicyResult
import com.xzq.appstore.domain.state.DefaultStateCenter
import com.xzq.appstore.domain.state.DownloadStatus
import com.xzq.appstore.domain.state.PrimaryAction
import com.xzq.appstore.domain.upgrade.UpgradeBatchResult
import com.xzq.appstore.domain.upgrade.UpgradeManager
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TestWatcher
import org.junit.runner.Description

@OptIn(ExperimentalCoroutinesApi::class)
class DownloadManagerViewModelTest {
    @get:Rule
    val mainDispatcherRule = MainDispatcherRule()

    @Test
    fun `load 有任务时会进入内容态`() = runTest {
        val appManager = FakeAppManager()
        val viewModel = DownloadManagerViewModel(
            appManager = appManager,
            stateCenter = DefaultStateCenter(),
            downloadManager = RecordingDownloadManager(),
            installManager = RecordingInstallManager(),
            upgradeManager = RecordingUpgradeManager(),
            policyCenter = FakePolicyCenter(),
            ioDispatcher = mainDispatcherRule.dispatcher,
        )

        viewModel.load()
        advanceUntilIdle()

        assertEquals(DownloadManagerScreenState.Content, viewModel.uiState.value.screenState)
        assertEquals(2, viewModel.uiState.value.visibleTaskCount)
        assertEquals(TaskCenterStats(activeCount = 1), viewModel.uiState.value.downloadStats)
        assertEquals(TaskCenterStats(completedCount = 1), viewModel.uiState.value.installStats)
        assertEquals(TaskCenterStats(activeCount = 1, completedCount = 1), viewModel.uiState.value.combinedStats)
        assertTrue(appManager.downloadTaskQueryCount >= 1)
        assertTrue(appManager.installTaskQueryCount >= 1)
        assertEquals(0, appManager.downloadStatsQueryCount)
        assertEquals(0, appManager.installStatsQueryCount)
    }

    @Test
    fun `失败数只统计失败态下载任务，带提示的暂停任务不算失败`() = runTest {
        val interrupted = TEST_RESUME_TASK.copy(overallStatus = TaskOverallStatus.PENDING, reasonText = "上次下载中断，可继续下载")
        val failed = TEST_RESUME_TASK.copy(
            appId = "demo.failed.task",
            overallStatus = TaskOverallStatus.FAILED,
            primaryAction = PrimaryAction.RETRY_DOWNLOAD,
            reasonText = "NETWORK_INTERRUPTED · 网络中断",
        )
        val appManager = object : FakeAppManager() {
            override suspend fun getDownloadTasks(): List<DownloadTaskViewData> = listOf(interrupted, failed)
            override suspend fun getInstallTasks(): List<InstallTaskViewData> = emptyList()
        }
        val viewModel = DownloadManagerViewModel(
            appManager = appManager,
            stateCenter = DefaultStateCenter(),
            downloadManager = RecordingDownloadManager(),
            installManager = RecordingInstallManager(),
            upgradeManager = RecordingUpgradeManager(),
            policyCenter = FakePolicyCenter(),
            ioDispatcher = mainDispatcherRule.dispatcher,
        )

        viewModel.load()
        advanceUntilIdle()

        assertEquals(1, viewModel.uiState.value.failedCount)
        assertEquals(1, viewModel.uiState.value.combinedStats.failedCount)
    }

    @Test
    fun `偏好开关使用原子变换重载`() = runTest {
        val downloadManager = RecordingDownloadManager()
        val viewModel = DownloadManagerViewModel(
            appManager = FakeAppManager(), stateCenter = DefaultStateCenter(), downloadManager = downloadManager,
            installManager = RecordingInstallManager(), upgradeManager = RecordingUpgradeManager(),
            policyCenter = FakePolicyCenter(), ioDispatcher = mainDispatcherRule.dispatcher,
        )

        viewModel.onToggleAutoResume()
        advanceUntilIdle()
        viewModel.onToggleAutoRetry()
        advanceUntilIdle()

        assertEquals(2, downloadManager.transformUpdateCount)
        assertEquals(0, downloadManager.replaceUpdateCount)
        assertTrue(downloadManager.preferences.autoResumeOnLaunch)
        assertFalse(downloadManager.preferences.autoRetryEnabled)
    }

    @Test
    fun `onPrimaryClick 为恢复动作时会恢复下载`() = runTest {
        val appManager = FakeAppManager()
        val downloadManager = RecordingDownloadManager()
        val installManager = RecordingInstallManager()
        val viewModel = DownloadManagerViewModel(
            appManager = appManager,
            stateCenter = DefaultStateCenter(),
            downloadManager = downloadManager,
            installManager = installManager,
            upgradeManager = RecordingUpgradeManager(),
            policyCenter = FakePolicyCenter(),
            ioDispatcher = mainDispatcherRule.dispatcher,
        )

        viewModel.onPrimaryClick(TEST_RESUME_TASK)
        advanceUntilIdle()

        assertEquals(TEST_RESUME_TASK.appId, downloadManager.resumedAppIds.single())
        assertTrue(installManager.installedAppIds.isEmpty())
    }

    @Test
    fun `onInstallPrimaryClick 为打开动作时会打开应用`() = runTest {
        val appManager = FakeAppManager()
        val downloadManager = RecordingDownloadManager()
        val installManager = RecordingInstallManager()
        val viewModel = DownloadManagerViewModel(
            appManager = appManager,
            stateCenter = DefaultStateCenter(),
            downloadManager = downloadManager,
            installManager = installManager,
            upgradeManager = RecordingUpgradeManager(),
            policyCenter = FakePolicyCenter(),
            ioDispatcher = mainDispatcherRule.dispatcher,
        )

        viewModel.onInstallPrimaryClick(TEST_OPEN_INSTALL_TASK)
        advanceUntilIdle()

        assertEquals(TEST_OPEN_INSTALL_TASK.packageName, appManager.openedPackageName)
        assertTrue(downloadManager.resumedAppIds.isEmpty())
    }

    @Test
    fun `load 失败时会进入错误态`() = runTest {
        val viewModel = DownloadManagerViewModel(
            appManager = FailingAppManager(),
            stateCenter = DefaultStateCenter(),
            downloadManager = RecordingDownloadManager(),
            installManager = RecordingInstallManager(),
            upgradeManager = RecordingUpgradeManager(),
            policyCenter = FakePolicyCenter(),
            ioDispatcher = mainDispatcherRule.dispatcher,
        )

        viewModel.load()
        advanceUntilIdle()

        assertEquals(DownloadManagerScreenState.Error("download tasks unavailable"), viewModel.uiState.value.screenState)
    }

    @Test
    fun `连续进度事件期间会按采样周期刷新任务`() = runTest {
        val appManager = FakeAppManager()
        val stateCenter = DefaultStateCenter()
        val viewModel = DownloadManagerViewModel(
            appManager = appManager,
            stateCenter = stateCenter,
            downloadManager = RecordingDownloadManager(),
            installManager = RecordingInstallManager(),
            upgradeManager = RecordingUpgradeManager(),
            policyCenter = FakePolicyCenter(),
            ioDispatcher = mainDispatcherRule.dispatcher,
        )
        viewModel.load()
        runCurrent()
        val initialQueryCount = appManager.downloadTaskQueryCount

        repeat(5) { index ->
            stateCenter.updateDownload(TEST_RESUME_TASK.appId, DownloadStatus.RUNNING, progress = index + 1)
            advanceTimeBy(200L)
            runCurrent()
        }

        // 事件间隔始终短于 300ms；若使用 debounce，这里仍只有初始化查询。
        assertTrue(appManager.downloadTaskQueryCount >= initialQueryCount + 3)
    }

    @Test
    fun `batch query failure is visible and subsequent operation recovers`() = runTest {
        val manager = FakeAppManager()
        val viewModel = DownloadManagerViewModel(
            appManager = manager, stateCenter = DefaultStateCenter(),
            downloadManager = RecordingDownloadManager(), installManager = RecordingInstallManager(),
            upgradeManager = RecordingUpgradeManager(), policyCenter = FakePolicyCenter(),
            ioDispatcher = mainDispatcherRule.dispatcher,
        )
        manager.taskReadFailure = IllegalStateException("task storage unavailable")
        viewModel.onClearFailed()
        advanceUntilIdle()
        assertEquals(DownloadManagerScreenState.Error("task storage unavailable"), viewModel.uiState.value.screenState)

        manager.taskReadFailure = null
        viewModel.onClearFailed()
        advanceUntilIdle()
        assertEquals(DownloadManagerScreenState.Content, viewModel.uiState.value.screenState)
    }

    @Test
    fun `batch cancellation does not become a page error or refresh`() = runTest {
        val manager = FakeAppManager().apply { taskReadFailure = CancellationException("screen closed") }
        val viewModel = DownloadManagerViewModel(
            appManager = manager, stateCenter = DefaultStateCenter(),
            downloadManager = RecordingDownloadManager(), installManager = RecordingInstallManager(),
            upgradeManager = RecordingUpgradeManager(), policyCenter = FakePolicyCenter(),
            ioDispatcher = mainDispatcherRule.dispatcher,
        )
        viewModel.onClearFailed()
        advanceUntilIdle()
        assertEquals(DownloadManagerScreenState.Loading, viewModel.uiState.value.screenState)
    }

    @Test
    fun `cancelled page load does not become a load error`() = runTest {
        val manager = FakeAppManager().apply { taskReadFailure = CancellationException("screen closed") }
        val viewModel = DownloadManagerViewModel(
            appManager = manager, stateCenter = DefaultStateCenter(),
            downloadManager = RecordingDownloadManager(), installManager = RecordingInstallManager(),
            upgradeManager = RecordingUpgradeManager(), policyCenter = FakePolicyCenter(),
            ioDispatcher = mainDispatcherRule.dispatcher,
        )
        viewModel.load()
        advanceUntilIdle()
        assertEquals(DownloadManagerScreenState.Loading, viewModel.uiState.value.screenState)
    }

    private open class FakeAppManager : AppManager {
        var taskReadFailure: Exception? = null

        /** 最近一次被请求打开的包名。 */
        var openedPackageName: String? = null

        /** 下载任务查询次数，用于验证持续状态流不会饿死页面刷新。 */
        var downloadTaskQueryCount: Int = 0
            private set

        var installTaskQueryCount: Int = 0
            private set

        var downloadStatsQueryCount: Int = 0
            private set

        var installStatsQueryCount: Int = 0
            private set

        override suspend fun getHomeApps(): List<AppViewData> = emptyList()

        override suspend fun getAppDetail(appId: String): AppDetail = TEST_APP_DETAIL

        override suspend fun getMyApps(): List<AppViewData> = emptyList()

        override suspend fun getHomeAppViewData(appId: String): AppViewData? = null

        override suspend fun searchApps(keyword: String): List<AppViewData> = emptyList()

        override suspend fun getDownloadManageApps(): List<AppViewData> = emptyList()

        override suspend fun getDownloadTasks(): List<DownloadTaskViewData> {
            taskReadFailure?.let { throw it }
            downloadTaskQueryCount += 1
            return listOf(TEST_RESUME_TASK)
        }

        override suspend fun getUpgradeManageApps(): List<AppViewData> = emptyList()

        override suspend fun getInstallTasks(): List<InstallTaskViewData> {
            installTaskQueryCount += 1
            return listOf(TEST_OPEN_INSTALL_TASK)
        }

        override suspend fun getUpgradeTasks(): List<UpgradeTaskViewData> = emptyList()

        override suspend fun getDownloadTaskStats(): TaskCenterStats {
            downloadStatsQueryCount += 1
            return TaskCenterStats(activeCount = 1)
        }

        override suspend fun getInstallTaskStats(): TaskCenterStats {
            installStatsQueryCount += 1
            return TaskCenterStats(completedCount = 1)
        }

        override suspend fun getUpgradeTaskStats(): TaskCenterStats = TaskCenterStats()

        override fun getPolicyPrompt(): String = ""

        override fun openApp(packageName: String): Boolean {
            openedPackageName = packageName
            return true
        }
    }

    private class FailingAppManager : FakeAppManager() {
        override suspend fun getDownloadTasks(): List<DownloadTaskViewData> = error("download tasks unavailable")
    }

    private class RecordingDownloadManager : DownloadManager {
        /** 累计记录所有恢复下载请求，便于断言精确调用次数。 */
        val resumedAppIds = mutableListOf<String>()
        var preferences = DownloadPreferences()
        var transformUpdateCount = 0
        var replaceUpdateCount = 0

        override suspend fun startDownload(appId: String) = Unit

        override suspend fun pauseDownload(appId: String) = Unit

        override suspend fun resumeDownload(appId: String) {
            resumedAppIds.add(appId)
        }

        override suspend fun cancelDownload(appId: String) = Unit

        override suspend fun removeTask(appId: String, clearFile: Boolean) = Unit

        override suspend fun clearCompletedTasks(): Int = 0

        override suspend fun retryFailedTasks(): Int = 0

        override suspend fun getPreferences(): DownloadPreferences = preferences

        override suspend fun updatePreferences(preferences: DownloadPreferences) {
            replaceUpdateCount += 1
            this.preferences = preferences
        }

        override suspend fun updatePreferences(update: (DownloadPreferences) -> DownloadPreferences) {
            transformUpdateCount += 1
            preferences = update(preferences)
        }
    }

    private class RecordingInstallManager : InstallManager {
        /** 累计记录所有安装请求，便于断言精确调用次数。 */
        val installedAppIds = mutableListOf<String>()

        override suspend fun install(appId: String): Boolean {
            installedAppIds.add(appId)
            return true
        }

        override suspend fun clearFailed(appId: String) = Unit
    }

    private class RecordingUpgradeManager : UpgradeManager {
        override suspend fun startUpgrade(appId: String) = Unit

        override suspend fun checkUpgrade(appId: String): Boolean = true

        override suspend fun checkAllUpgrades(): List<String> = emptyList()

        override suspend fun startBatchUpgrade(appIds: List<String>) = UpgradeBatchResult()
    }

    private class FakePolicyCenter : PolicyCenter {
        /** 测试策略流。 */
        private val settingsFlow = MutableStateFlow(PolicySettings())

        override fun canDownload(appId: String): PolicyResult = PolicyResult(allow = true)

        override fun canInstall(appId: String): PolicyResult = PolicyResult(allow = true)

        override fun canUpgrade(appId: String): PolicyResult = PolicyResult(allow = true)

        override fun observeSettings() = settingsFlow

        override fun getSettings(): PolicySettings = settingsFlow.value

        override fun getStoredSettings(): PolicySettings = settingsFlow.value

        override fun updateSettings(settings: PolicySettings) {
            settingsFlow.value = settings
        }
    }

    class MainDispatcherRule(
        /** 测试主线程调度器。 */
        val dispatcher: TestDispatcher = StandardTestDispatcher(),
    ) : TestWatcher() {
        override fun starting(description: Description) {
            Dispatchers.setMain(dispatcher)
        }

        override fun finished(description: Description) {
            Dispatchers.resetMain()
        }
    }

    private companion object {
        /** 测试详情模型。 */
        val TEST_APP_DETAIL = AppDetail(
            appId = "demo.download.center",
            packageName = "com.nio.demo.download.center",
            name = "Download Center",
            description = "download center test app",
            versionName = "1.0.0",
            apkUrl = "https://example.com/download-center.apk",
        )

        /** 恢复下载任务。 */
        val TEST_RESUME_TASK = DownloadTaskViewData(
            appId = "demo.resume.task",
            name = "Resume Task",
            versionName = "1.0.0",
            stateText = "已暂停",
            statusTone = StatusTone.WARNING,
            overallStatus = TaskOverallStatus.ACTIVE,
            progress = 42,
            primaryAction = PrimaryAction.RESUME,
            sizeText = "42MB/100MB",
            speedText = "0KB/s",
            timeText = "刚刚",
            pathText = "/data/demo.apk",
            secondaryActionText = "移除",
            showSecondaryAction = true,
            installed = false,
        )

        /** 打开安装任务。 */
        val TEST_OPEN_INSTALL_TASK = InstallTaskViewData(
            appId = "demo.install.open",
            packageName = "com.nio.demo.install.open",
            name = "Installed App",
            versionName = "2.0.0",
            stateText = "已安装",
            statusTone = StatusTone.SUCCESS,
            overallStatus = TaskOverallStatus.COMPLETED,
            primaryAction = PrimaryAction.OPEN,
        )
    }
}
