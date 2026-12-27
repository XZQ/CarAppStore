package com.xzq.appstore.feature.installcenter

import com.xzq.appstore.common.ui.StatusTone
import com.xzq.appstore.core.installer.InstallSessionStore
import com.xzq.appstore.data.model.AppDetail
import com.xzq.appstore.data.model.AppViewData
import com.xzq.appstore.data.model.DownloadPreferences
import com.xzq.appstore.data.model.DownloadTaskViewData
import com.xzq.appstore.data.model.InstallTaskViewData
import com.xzq.appstore.data.model.SessionBucket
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
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TestWatcher
import org.junit.runner.Description
import java.nio.file.Files

@OptIn(ExperimentalCoroutinesApi::class)
class InstallCenterViewModelTest {
    @get:Rule
    val mainDispatcherRule = MainDispatcherRule()

    @Test
    fun `load 有任务时会进入内容态`() = runTest {
        val viewModel = InstallCenterViewModel(
            appManager = FakeAppManager(),
            stateCenter = DefaultStateCenter(),
            downloadManager = RecordingDownloadManager(),
            installManager = RecordingInstallManager(),
            upgradeManager = RecordingUpgradeManager(),
            installSessionStore = InstallSessionStore(Files.createTempFile("install-center-load", ".json").toFile()),
            ioDispatcher = mainDispatcherRule.dispatcher,
        )

        viewModel.load()
        advanceUntilIdle()

        assertEquals(InstallCenterScreenState.Content, viewModel.uiState.value.screenState)
        assertEquals(1, viewModel.uiState.value.tasks.size)
        // 头部统计直接由本次已加载的列表得出，不再触发第二次全量聚合。
        assertEquals(TaskCenterStats(failedCount = 1), viewModel.uiState.value.stats)
    }

    @Test
    fun `中断恢复会话不会在扩展区失败数中被重复计数`() = runTest {
        val recoveredTask = TEST_RETRY_INSTALL_TASK.copy(
            appId = "demo.recovered",
            reasonText = "安装会话在上次退出时中断，可重试安装",
            sessionBucket = SessionBucket.RECOVERED,
        )
        val appManager = object : FakeAppManager() {
            override suspend fun getInstallTasks(): List<InstallTaskViewData> = listOf(recoveredTask)
        }
        val viewModel = InstallCenterViewModel(
            appManager = appManager,
            stateCenter = DefaultStateCenter(),
            downloadManager = RecordingDownloadManager(),
            installManager = RecordingInstallManager(),
            upgradeManager = RecordingUpgradeManager(),
            installSessionStore = InstallSessionStore(Files.createTempFile("install-center-recovered", ".json").toFile()),
            ioDispatcher = mainDispatcherRule.dispatcher,
        )

        viewModel.load()
        advanceUntilIdle()

        assertEquals(1, viewModel.uiState.value.failedCount)
        assertEquals(1, viewModel.uiState.value.controlsUiState.failedCount)
        assertEquals(1, viewModel.uiState.value.controlsUiState.recoveredSessionCount)
    }

    @Test
    fun `onPrimaryClick 为重试安装动作时会发起安装`() = runTest {
        val installManager = RecordingInstallManager()
        val viewModel = InstallCenterViewModel(
            appManager = FakeAppManager(),
            stateCenter = DefaultStateCenter(),
            downloadManager = RecordingDownloadManager(),
            installManager = installManager,
            upgradeManager = RecordingUpgradeManager(),
            installSessionStore = InstallSessionStore(Files.createTempFile("install-center", ".json").toFile()),
            ioDispatcher = mainDispatcherRule.dispatcher,
        )

        viewModel.onPrimaryClick(TEST_RETRY_INSTALL_TASK.appId, TEST_RETRY_INSTALL_TASK.primaryAction)
        advanceUntilIdle()

        assertEquals(TEST_RETRY_INSTALL_TASK.appId, installManager.installedAppId)
    }

    @Test
    fun `onPrimaryClick 为重新下载动作时会发起下载`() = runTest {
        val downloadManager = RecordingDownloadManager()
        val viewModel = InstallCenterViewModel(
            appManager = FakeAppManager(),
            stateCenter = DefaultStateCenter(),
            downloadManager = downloadManager,
            installManager = RecordingInstallManager(),
            upgradeManager = RecordingUpgradeManager(),
            installSessionStore = InstallSessionStore(Files.createTempFile("install-center-retry-download", ".json").toFile()),
            ioDispatcher = mainDispatcherRule.dispatcher,
        )

        viewModel.onPrimaryClick(TEST_RETRY_INSTALL_TASK.appId, PrimaryAction.RETRY_DOWNLOAD)
        advanceUntilIdle()

        assertEquals(TEST_RETRY_INSTALL_TASK.appId, downloadManager.startedAppId)
    }

    @Test
    fun `load 失败时会进入错误态`() = runTest {
        val viewModel = InstallCenterViewModel(
            appManager = FailingAppManager(),
            stateCenter = DefaultStateCenter(),
            downloadManager = RecordingDownloadManager(),
            installManager = RecordingInstallManager(),
            upgradeManager = RecordingUpgradeManager(),
            installSessionStore = InstallSessionStore(Files.createTempFile("install-center-fail", ".json").toFile()),
            ioDispatcher = mainDispatcherRule.dispatcher,
        )

        viewModel.load()
        advanceUntilIdle()

        assertEquals(InstallCenterScreenState.Error("install tasks unavailable"), viewModel.uiState.value.screenState)
    }

    @Test
    fun `batch query failure is visible and subsequent operation recovers`() = runTest {
        val manager = FakeAppManager()
        val viewModel = InstallCenterViewModel(
            appManager = manager, stateCenter = DefaultStateCenter(),
            downloadManager = RecordingDownloadManager(),
            installManager = RecordingInstallManager(), upgradeManager = RecordingUpgradeManager(),
            installSessionStore = InstallSessionStore(Files.createTempFile("install-operation", ".json").toFile()),
            ioDispatcher = mainDispatcherRule.dispatcher,
        )
        manager.taskReadFailure = IllegalStateException("task storage unavailable")
        viewModel.onBatchStartRunnable()
        advanceUntilIdle()
        assertEquals(InstallCenterScreenState.Error("task storage unavailable"), viewModel.uiState.value.screenState)

        manager.taskReadFailure = null
        viewModel.onBatchStartRunnable()
        advanceUntilIdle()
        assertEquals(InstallCenterScreenState.Content, viewModel.uiState.value.screenState)
    }

    @Test
    fun `batch cancellation does not become a page error or refresh`() = runTest {
        val manager = FakeAppManager().apply { taskReadFailure = CancellationException("screen closed") }
        val viewModel = InstallCenterViewModel(
            appManager = manager, stateCenter = DefaultStateCenter(),
            downloadManager = RecordingDownloadManager(),
            installManager = RecordingInstallManager(), upgradeManager = RecordingUpgradeManager(),
            installSessionStore = InstallSessionStore(Files.createTempFile("install-operation", ".json").toFile()),
            ioDispatcher = mainDispatcherRule.dispatcher,
        )
        viewModel.onBatchStartRunnable()
        advanceUntilIdle()
        assertEquals(InstallCenterScreenState.Loading, viewModel.uiState.value.screenState)
    }

    @Test
    fun `cancelled page load does not become a load error`() = runTest {
        val manager = FakeAppManager().apply { taskReadFailure = CancellationException("screen closed") }
        val viewModel = InstallCenterViewModel(
            appManager = manager, stateCenter = DefaultStateCenter(),
            downloadManager = RecordingDownloadManager(),
            installManager = RecordingInstallManager(), upgradeManager = RecordingUpgradeManager(),
            installSessionStore = InstallSessionStore(Files.createTempFile("install-operation", ".json").toFile()),
            ioDispatcher = mainDispatcherRule.dispatcher,
        )
        viewModel.load()
        advanceUntilIdle()
        assertEquals(InstallCenterScreenState.Loading, viewModel.uiState.value.screenState)
    }

    private open class FakeAppManager : StubAppManager(TEST_APP_DETAIL) {
        var taskReadFailure: Exception? = null

        override suspend fun getInstallTasks(): List<InstallTaskViewData> {
            taskReadFailure?.let { throw it }
            return listOf(TEST_RETRY_INSTALL_TASK)
        }
    }

    private class FailingAppManager : FakeAppManager() {
        override suspend fun getInstallTasks(): List<InstallTaskViewData> = error("install tasks unavailable")
    }

    private class RecordingDownloadManager : DownloadManager {
        /** 最近一次发起下载的应用。 */
        var startedAppId: String? = null

        override suspend fun startDownload(appId: String) {
            startedAppId = appId
        }

        override suspend fun pauseDownload(appId: String) = Unit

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
        override suspend fun startUpgrade(appId: String) = Unit

        override suspend fun checkUpgrade(appId: String): Boolean = true

        override suspend fun checkAllUpgrades(): List<String> = emptyList()

        override suspend fun startBatchUpgrade(appIds: List<String>) = UpgradeBatchResult()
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
            appId = "demo.install.center",
            packageName = "com.nio.demo.install.center",
            name = "Install Center",
            description = "install center test app",
            versionName = "1.0.0",
            apkUrl = "https://example.com/install-center.apk",
        )

        /** 可重试安装任务。 */
        val TEST_RETRY_INSTALL_TASK = InstallTaskViewData(
            appId = "demo.retry.install",
            packageName = "com.nio.demo.retry.install",
            name = "Retry Install",
            versionName = "1.0.1",
            stateText = "安装失败",
            statusTone = StatusTone.ERROR,
            overallStatus = TaskOverallStatus.FAILED,
            primaryAction = PrimaryAction.RETRY_INSTALL,
            reasonText = "安装中断",
            sessionBucket = SessionBucket.FAILED,
        )
    }
}
