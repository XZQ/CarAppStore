package com.xzq.appstore.feature.upgrade

import com.xzq.appstore.common.ui.StatusTone
import com.xzq.appstore.data.model.AppDetail
import com.xzq.appstore.data.model.AppViewData
import com.xzq.appstore.data.model.DownloadPreferences
import com.xzq.appstore.data.model.DownloadTaskViewData
import com.xzq.appstore.data.model.InstallTaskViewData
import com.xzq.appstore.data.model.TaskCenterStats
import com.xzq.appstore.data.model.TaskOverallStatus
import com.xzq.appstore.data.model.UpgradeTaskViewData
import com.xzq.appstore.domain.appmanager.StubAppManager
import com.xzq.appstore.domain.download.DownloadManager
import com.xzq.appstore.domain.install.InstallManager
import com.xzq.appstore.domain.state.DefaultStateCenter
import com.xzq.appstore.data.model.PrimaryAction
import com.xzq.appstore.domain.upgrade.UpgradeBatchResult
import com.xzq.appstore.domain.upgrade.UpgradeManager
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TestWatcher
import org.junit.runner.Description

@OptIn(ExperimentalCoroutinesApi::class)
class UpgradeViewModelTest {
    @get:Rule
    val mainDispatcherRule = MainDispatcherRule()

    @Test
    fun `load 有任务时会进入内容态`() = runTest {
        val viewModel = UpgradeViewModel(
            appManager = FakeAppManager(), stateCenter = DefaultStateCenter(),
            downloadManager = RecordingDownloadManager(), installManager = RecordingInstallManager(),
            upgradeManager = RecordingUpgradeManager(), ioDispatcher = mainDispatcherRule.dispatcher,
        )

        viewModel.load()
        advanceUntilIdle()

        assertEquals(UpgradeScreenState.Content, viewModel.uiState.value.screenState)
        assertEquals(2, viewModel.uiState.value.availableCount)
        // 头部统计直接由本次已加载的列表得出，不再触发第二次全量聚合。
        assertEquals(TaskCenterStats(pendingCount = 1, completedCount = 1), viewModel.uiState.value.stats)
    }

    @Test
    fun `onPrimaryClick 为升级动作时会发起升级`() = runTest {
        val appManager = FakeAppManager()
        val upgradeManager = RecordingUpgradeManager()
        val viewModel = UpgradeViewModel(
            appManager = appManager, stateCenter = DefaultStateCenter(),
            downloadManager = RecordingDownloadManager(), installManager = RecordingInstallManager(),
            upgradeManager = upgradeManager, ioDispatcher = mainDispatcherRule.dispatcher,
        )

        viewModel.onPrimaryClick(TEST_UPGRADE_TASK)
        advanceUntilIdle()

        assertEquals(TEST_UPGRADE_TASK.appId, upgradeManager.startedUpgradeAppId)
        assertNull(appManager.openedPackageName)
    }

    @Test
    fun `onPrimaryClick 为重试安装动作时会发起安装`() = runTest {
        val installManager = RecordingInstallManager()
        val viewModel = UpgradeViewModel(
            appManager = FakeAppManager(), stateCenter = DefaultStateCenter(),
            downloadManager = RecordingDownloadManager(), installManager = installManager,
            upgradeManager = RecordingUpgradeManager(), ioDispatcher = mainDispatcherRule.dispatcher,
        )

        viewModel.onPrimaryClick(TEST_UPGRADE_TASK.copy(primaryAction = PrimaryAction.RETRY_INSTALL))
        advanceUntilIdle()

        assertEquals(TEST_UPGRADE_TASK.appId, installManager.installedAppId)
    }

    @Test
    fun `onPrimaryClick 为暂停动作时会暂停下载`() = runTest {
        val downloadManager = RecordingDownloadManager()
        val viewModel = UpgradeViewModel(
            appManager = FakeAppManager(), stateCenter = DefaultStateCenter(),
            downloadManager = downloadManager, installManager = RecordingInstallManager(),
            upgradeManager = RecordingUpgradeManager(), ioDispatcher = mainDispatcherRule.dispatcher,
        )

        viewModel.onPrimaryClick(TEST_UPGRADE_TASK.copy(primaryAction = PrimaryAction.PAUSE))
        advanceUntilIdle()

        assertEquals(TEST_UPGRADE_TASK.appId, downloadManager.pausedAppId)
    }

    @Test
    fun `onRetryFailed 只重试失败项，不会顺带启动尚未开始的升级`() = runTest {
        val failedTask = TEST_UPGRADE_TASK.copy(
            appId = "demo.failed.upgrade",
            name = "Failed Upgrade",
            stateText = "升级失败",
            statusTone = StatusTone.ERROR,
            overallStatus = TaskOverallStatus.FAILED,
        )
        val appManager = object : FakeAppManager() {
            override suspend fun getUpgradeTasks(): List<UpgradeTaskViewData> = listOf(failedTask, TEST_UPGRADE_TASK)
        }
        val upgradeManager = RecordingUpgradeManager()
        val viewModel = UpgradeViewModel(
            appManager = appManager, stateCenter = DefaultStateCenter(),
            downloadManager = RecordingDownloadManager(), installManager = RecordingInstallManager(),
            upgradeManager = upgradeManager, ioDispatcher = mainDispatcherRule.dispatcher,
        )

        viewModel.onRetryFailed()
        advanceUntilIdle()

        assertEquals("按钮文案是「重试失败项」，不能把可用升级也一并启动", listOf(failedTask.appId), upgradeManager.startedUpgradeAppIds)
    }

    @Test
    fun `带提示文案的待处理升级不计入失败数，与头部统计和重试入口口径一致`() = runTest {
        val pendingWithNote = TEST_UPGRADE_TASK.copy(reasonText = "无法打开应用")
        val appManager = object : FakeAppManager() {
            override suspend fun getUpgradeTasks(): List<UpgradeTaskViewData> = listOf(pendingWithNote)
        }
        val viewModel = UpgradeViewModel(
            appManager = appManager,
            stateCenter = DefaultStateCenter(),
            downloadManager = RecordingDownloadManager(),
            installManager = RecordingInstallManager(),
            upgradeManager = RecordingUpgradeManager(),
            ioDispatcher = mainDispatcherRule.dispatcher,
        )

        viewModel.load()
        advanceUntilIdle()

        assertEquals(0, viewModel.uiState.value.failedCount)
        assertEquals(false, viewModel.uiState.value.showFailurePanel)
        assertEquals(0, viewModel.uiState.value.stats.failedCount)
    }

    @Test
    fun `onStartAllRunnable 委托给 startBatchUpgrade 串行执行可升级列表`() = runTest {
        val upgradeManager = RecordingUpgradeManager()
        val viewModel = UpgradeViewModel(
            appManager = FakeAppManager(),
            stateCenter = DefaultStateCenter(),
            downloadManager = RecordingDownloadManager(),
            installManager = RecordingInstallManager(),
            upgradeManager = upgradeManager,
            ioDispatcher = mainDispatcherRule.dispatcher,
        )

        viewModel.onStartAllRunnable()
        advanceUntilIdle()

        assertEquals(listOf(listOf(TEST_UPGRADE_TASK.appId)), upgradeManager.batchUpgradeCalls)
        assertEquals(emptyList<String>(), upgradeManager.startedUpgradeAppIds)
    }

    @Test
    fun `onPrimaryClick 为打开动作时会打开应用`() = runTest {
        val appManager = FakeAppManager()
        val upgradeManager = RecordingUpgradeManager()
        val viewModel = UpgradeViewModel(
            appManager = appManager, stateCenter = DefaultStateCenter(),
            downloadManager = RecordingDownloadManager(), installManager = RecordingInstallManager(),
            upgradeManager = upgradeManager, ioDispatcher = mainDispatcherRule.dispatcher,
        )

        viewModel.onPrimaryClick(TEST_OPEN_TASK)
        advanceUntilIdle()

        assertEquals(TEST_OPEN_TASK.packageName, appManager.openedPackageName)
        assertNull(upgradeManager.startedUpgradeAppId)
    }

    @Test
    fun `load 失败时会进入错误态`() = runTest {
        val viewModel = UpgradeViewModel(
            appManager = FailingAppManager(), stateCenter = DefaultStateCenter(),
            downloadManager = RecordingDownloadManager(), installManager = RecordingInstallManager(),
            upgradeManager = RecordingUpgradeManager(), ioDispatcher = mainDispatcherRule.dispatcher,
        )

        viewModel.load()
        advanceUntilIdle()

        assertEquals(UpgradeScreenState.Error("upgrade tasks unavailable"), viewModel.uiState.value.screenState)
    }

    @Test
    fun `batch query failure is visible and subsequent operation recovers`() = runTest {
        val manager = FakeAppManager()
        val viewModel = UpgradeViewModel(
            appManager = manager, stateCenter = DefaultStateCenter(),
            downloadManager = RecordingDownloadManager(), installManager = RecordingInstallManager(),
            upgradeManager = RecordingUpgradeManager(), ioDispatcher = mainDispatcherRule.dispatcher,
        )
        manager.taskReadFailure = IllegalStateException("task storage unavailable")
        viewModel.onStartAllRunnable()
        advanceUntilIdle()
        assertEquals(UpgradeScreenState.Error("task storage unavailable"), viewModel.uiState.value.screenState)

        manager.taskReadFailure = null
        viewModel.onStartAllRunnable()
        advanceUntilIdle()
        assertEquals(UpgradeScreenState.Content, viewModel.uiState.value.screenState)
    }

    @Test
    fun `batch cancellation does not become a page error or refresh`() = runTest {
        val manager = FakeAppManager().apply { taskReadFailure = CancellationException("screen closed") }
        val viewModel = UpgradeViewModel(
            appManager = manager, stateCenter = DefaultStateCenter(),
            downloadManager = RecordingDownloadManager(), installManager = RecordingInstallManager(),
            upgradeManager = RecordingUpgradeManager(), ioDispatcher = mainDispatcherRule.dispatcher,
        )
        viewModel.onStartAllRunnable()
        advanceUntilIdle()
        assertEquals(UpgradeScreenState.Loading, viewModel.uiState.value.screenState)
    }

    @Test
    fun `cancelled page load does not become a load error`() = runTest {
        val manager = FakeAppManager().apply { taskReadFailure = CancellationException("screen closed") }
        val viewModel = UpgradeViewModel(
            appManager = manager, stateCenter = DefaultStateCenter(),
            downloadManager = RecordingDownloadManager(), installManager = RecordingInstallManager(),
            upgradeManager = RecordingUpgradeManager(), ioDispatcher = mainDispatcherRule.dispatcher,
        )
        viewModel.load()
        advanceUntilIdle()
        assertEquals(UpgradeScreenState.Loading, viewModel.uiState.value.screenState)
    }

    private open class FakeAppManager : StubAppManager(TEST_APP_DETAIL) {
        var taskReadFailure: Exception? = null

        /** 最近一次被请求打开的包名。 */
        var openedPackageName: String? = null

        override suspend fun getUpgradeTasks(): List<UpgradeTaskViewData> {
            taskReadFailure?.let { throw it }
            return listOf(TEST_UPGRADE_TASK, TEST_OPEN_TASK)
        }

        override fun openApp(packageName: String): Boolean {
            openedPackageName = packageName
            return true
        }
    }

    private class FailingAppManager : FakeAppManager() {
        override suspend fun getUpgradeTasks(): List<UpgradeTaskViewData> = error("upgrade tasks unavailable")
    }

    private class RecordingDownloadManager : DownloadManager {
        /** 最近一次发起下载的应用。 */
        var startedAppId: String? = null

        /** 最近一次被暂停的应用。 */
        var pausedAppId: String? = null

        override suspend fun startDownload(appId: String) {
            startedAppId = appId
        }

        override suspend fun pauseDownload(appId: String) {
            pausedAppId = appId
        }

        override suspend fun resumeDownload(appId: String) = Unit

        override suspend fun cancelDownload(appId: String) = Unit

        override suspend fun removeTask(appId: String, clearFile: Boolean) = Unit

        override suspend fun clearCompletedTasks(): Int = 0

        override suspend fun retryFailedTasks(): Int = 0

        override suspend fun getPreferences(): DownloadPreferences = DownloadPreferences()

        override suspend fun updatePreferences(preferences: DownloadPreferences) = Unit
    }

    private class RecordingInstallManager : InstallManager {
        /** 最近一次发起安装的应用。 */
        var installedAppId: String? = null

        override suspend fun install(appId: String): Boolean {
            installedAppId = appId
            return true
        }

        override suspend fun clearFailed(appId: String) = Unit
    }

    private class RecordingUpgradeManager : UpgradeManager {
        /** 最近一次发起升级的应用。 */
        var startedUpgradeAppId: String? = null

        /** 依次发起过升级的应用。 */
        val startedUpgradeAppIds = mutableListOf<String>()

        /** 通过批量入口发起过的升级列表。 */
        val batchUpgradeCalls = mutableListOf<List<String>>()

        override suspend fun startUpgrade(appId: String) {
            startedUpgradeAppId = appId
            startedUpgradeAppIds += appId
        }

        override suspend fun checkUpgrade(appId: String): Boolean = true

        override suspend fun checkAllUpgrades(): List<String> = emptyList()

        override suspend fun startBatchUpgrade(appIds: List<String>): UpgradeBatchResult {
            batchUpgradeCalls += appIds
            return UpgradeBatchResult(succeeded = appIds)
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
            appId = "demo.upgrade.center",
            packageName = "com.nio.demo.upgrade.center",
            name = "Upgrade Center",
            description = "upgrade center test app",
            versionName = "1.0.0",
            apkUrl = "https://example.com/upgrade-center.apk",
        )

        /** 升级动作任务。 */
        val TEST_UPGRADE_TASK = UpgradeTaskViewData(
            appId = "demo.upgrade.task",
            packageName = "com.nio.demo.upgrade.task",
            name = "Upgrade Task",
            currentVersion = "1.0.0",
            targetVersion = "2.0.0",
            stateText = "可升级",
            statusTone = StatusTone.WARNING,
            overallStatus = TaskOverallStatus.PENDING,
            primaryAction = PrimaryAction.UPGRADE,
        )

        /** 打开动作任务。 */
        val TEST_OPEN_TASK = UpgradeTaskViewData(
            appId = "demo.open.task",
            packageName = "com.nio.demo.open.task",
            name = "Open Task",
            currentVersion = "2.0.0",
            targetVersion = "2.0.0",
            stateText = "已升级",
            statusTone = StatusTone.SUCCESS,
            overallStatus = TaskOverallStatus.COMPLETED,
            primaryAction = PrimaryAction.OPEN,
        )
    }
}
