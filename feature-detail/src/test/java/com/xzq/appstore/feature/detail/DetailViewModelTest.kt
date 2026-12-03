package com.xzq.appstore.feature.detail

import com.xzq.appstore.data.model.AppDetail
import com.xzq.appstore.data.model.AppPlatform
import com.xzq.appstore.data.model.AppViewData
import com.xzq.appstore.data.model.DownloadPreferences
import com.xzq.appstore.data.model.DownloadTaskViewData
import com.xzq.appstore.data.model.InstallTaskViewData
import com.xzq.appstore.data.model.TaskCenterStats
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
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.currentCoroutineContext
import kotlin.coroutines.ContinuationInterceptor
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import java.io.File
import org.junit.rules.TestWatcher
import org.junit.runner.Description
import com.xzq.appstore.data.model.PolicySettings

@OptIn(ExperimentalCoroutinesApi::class)
class DetailViewModelTest {
    @get:Rule
    val mainDispatcherRule = MainDispatcherRule()

    @Test
    fun `load 会加载详情并触发升级检查`() = runTest {
        val appManager = FakeAppManager()
        val upgradeManager = RecordingUpgradeManager()
        val stateCenter = DefaultStateCenter()
        val viewModel = DetailViewModel(
            appManager = appManager,
            downloadManager = RecordingDownloadManager(),
            installManager = RecordingInstallManager(),
            upgradeManager = upgradeManager,
            stateCenter = stateCenter,
            policyCenter = FakePolicyCenter(),
            ioDispatcher = mainDispatcherRule.dispatcher,
        )

        viewModel.load(TEST_APP_DETAIL.appId)
        advanceUntilIdle()

        assertEquals(TEST_APP_DETAIL, viewModel.uiState.value.appDetail)
        assertEquals(TEST_APP_DETAIL.appId, upgradeManager.checkedUpgradeAppIds.single())
        assertEquals(PrimaryAction.DOWNLOAD, viewModel.uiState.value.primaryAction)
    }

    @Test
    fun `页面恢复刷新会重新计算策略和主动作`() = runTest {
        val policy = FakePolicyCenter()
        val stateCenter = DefaultStateCenter()
        val viewModel = DetailViewModel(
            appManager = FakeAppManager(), downloadManager = RecordingDownloadManager(),
            installManager = RecordingInstallManager(), upgradeManager = RecordingUpgradeManager(),
            stateCenter = stateCenter, policyCenter = policy, ioDispatcher = mainDispatcherRule.dispatcher,
        )
        viewModel.load(TEST_APP_DETAIL.appId)
        advanceUntilIdle()
        policy.downloadAllowed = false
        stateCenter.syncInstalled(TEST_APP_DETAIL.appId, TEST_APP_DETAIL.versionName)

        viewModel.refresh()
        advanceUntilIdle()

        assertEquals("download blocked", viewModel.uiState.value.interceptReason)
        assertEquals(PrimaryAction.OPEN, viewModel.uiState.value.primaryAction)
    }

    @Test
    fun `本地 APK 的安装拦截会计入包体大小`() = runTest {
        val policy = FakePolicyCenter()
        val stateCenter = DefaultStateCenter()
        val viewModel = DetailViewModel(
            appManager = FakeAppManager(), downloadManager = RecordingDownloadManager(),
            installManager = RecordingInstallManager(), upgradeManager = RecordingUpgradeManager(),
            stateCenter = stateCenter, policyCenter = policy, ioDispatcher = mainDispatcherRule.dispatcher,
        )
        viewModel.load(TEST_APP_DETAIL.appId)
        advanceUntilIdle()
        val apk = File.createTempFile("detail-policy", ".apk").apply { writeBytes(ByteArray(128)) }
        try {
            stateCenter.updateDownload(TEST_APP_DETAIL.appId, DownloadStatus.COMPLETED, progress = 100, localApkPath = apk.absolutePath)
            policy.installAllowedForSize = false

            viewModel.refresh()
            advanceUntilIdle()

            assertEquals("install storage blocked", viewModel.uiState.value.interceptReason)
        } finally {
            apk.delete()
        }
    }

    @Test
    fun `onPrimaryClick 在打开动作时会使用详情包名打开应用`() = runTest {
        val appManager = FakeAppManager()
        val stateCenter = DefaultStateCenter()
        val viewModel = DetailViewModel(
            appManager = appManager,
            downloadManager = RecordingDownloadManager(),
            installManager = RecordingInstallManager(),
            upgradeManager = RecordingUpgradeManager(),
            stateCenter = stateCenter,
            policyCenter = FakePolicyCenter(),
            ioDispatcher = mainDispatcherRule.dispatcher,
        )

        viewModel.load(TEST_APP_DETAIL.appId)
        advanceUntilIdle()
        stateCenter.syncInstalled(TEST_APP_DETAIL.appId, TEST_APP_DETAIL.versionName)
        advanceUntilIdle()

        viewModel.onPrimaryClick()
        advanceUntilIdle()

        assertEquals(TEST_APP_DETAIL.packageName, appManager.openedPackageName)
    }

    @Test
    fun `onPrimaryClick 在暂停状态时会恢复当前应用下载`() = runTest {
        val downloadManager = RecordingDownloadManager()
        val stateCenter = DefaultStateCenter()
        val viewModel = DetailViewModel(
            appManager = FakeAppManager(),
            downloadManager = downloadManager,
            installManager = RecordingInstallManager(),
            upgradeManager = RecordingUpgradeManager(),
            stateCenter = stateCenter,
            policyCenter = FakePolicyCenter(),
            ioDispatcher = mainDispatcherRule.dispatcher,
        )

        viewModel.load(TEST_APP_DETAIL.appId)
        advanceUntilIdle()
        stateCenter.updateDownload(appId = TEST_APP_DETAIL.appId, status = DownloadStatus.PAUSED, progress = TEST_PROGRESS)
        advanceUntilIdle()

        viewModel.onPrimaryClick()
        advanceUntilIdle()

        assertEquals(TEST_APP_DETAIL.appId, downloadManager.resumedAppIds.single())
        assertTrue(downloadManager.startedAppIds.isEmpty())
    }

    @Test
    fun `other platform detail disables primary action and does not start download`() = runTest {
        val downloadManager = RecordingDownloadManager()
        val unsupportedDetail = TEST_APP_DETAIL.copy(supportedPlatforms = setOf(AppPlatform.IOS))
        val viewModel = DetailViewModel(
            appManager = FakeAppManager(unsupportedDetail),
            downloadManager = downloadManager,
            installManager = RecordingInstallManager(),
            upgradeManager = RecordingUpgradeManager(),
            stateCenter = DefaultStateCenter(),
            policyCenter = FakePolicyCenter(),
            ioDispatcher = mainDispatcherRule.dispatcher,
        )

        viewModel.load(unsupportedDetail.appId)
        advanceUntilIdle()
        viewModel.onPrimaryClick()
        advanceUntilIdle()

        assertEquals(PrimaryAction.UNSUPPORTED, viewModel.uiState.value.primaryAction)
        assertTrue(downloadManager.startedAppIds.isEmpty())
    }

    @Test
    fun `detail repository access uses injected IO dispatcher`() = runTest {
        val io = StandardTestDispatcher(testScheduler, "detail-io")
        var usedDispatcher: ContinuationInterceptor? = null
        val viewModel = DetailViewModel(
            appManager = FakeAppManager(onRead = { usedDispatcher = currentCoroutineContext()[ContinuationInterceptor] }),
            downloadManager = RecordingDownloadManager(), installManager = RecordingInstallManager(),
            upgradeManager = RecordingUpgradeManager(), stateCenter = DefaultStateCenter(), policyCenter = FakePolicyCenter(),
            ioDispatcher = io,
        )
        viewModel.load(TEST_APP_DETAIL.appId)
        advanceUntilIdle()
        assertEquals(io, usedDispatcher)
        assertEquals(DetailScreenState.Content, viewModel.uiState.value.screenState)
    }

    private class FakeAppManager(
        private val detail: AppDetail = TEST_APP_DETAIL,
        private val onRead: suspend () -> Unit = {},
    ) : AppManager {
        /** 最近一次被请求打开的包名。 */
        var openedPackageName: String? = null

        override suspend fun getHomeApps(): List<AppViewData> = emptyList()

        override suspend fun getAppDetail(appId: String): AppDetail { onRead(); return detail }

        override suspend fun getMyApps(): List<AppViewData> = emptyList()

        override suspend fun getHomeAppViewData(appId: String): AppViewData? = null

        override suspend fun searchApps(keyword: String): List<AppViewData> = emptyList()

        override suspend fun getDownloadManageApps(): List<AppViewData> = emptyList()

        override suspend fun getDownloadTasks(): List<DownloadTaskViewData> = emptyList()

        override suspend fun getUpgradeManageApps(): List<AppViewData> = emptyList()

        override suspend fun getInstallTasks(): List<InstallTaskViewData> = emptyList()

        override suspend fun getUpgradeTasks(): List<UpgradeTaskViewData> = emptyList()

        override suspend fun getDownloadTaskStats(): TaskCenterStats = TaskCenterStats()

        override suspend fun getInstallTaskStats(): TaskCenterStats = TaskCenterStats()

        override suspend fun getUpgradeTaskStats(): TaskCenterStats = TaskCenterStats()

        override fun getPolicyPrompt(): String = ""

        override fun openApp(packageName: String): Boolean {
            openedPackageName = packageName
            return true
        }
    }

    private class RecordingDownloadManager : DownloadManager {
        /** 累计记录所有启动下载请求，便于断言精确调用次数。 */
        val startedAppIds = mutableListOf<String>()

        /** 累计记录所有恢复下载请求，便于断言精确调用次数。 */
        val resumedAppIds = mutableListOf<String>()

        override suspend fun startDownload(appId: String) {
            startedAppIds.add(appId)
        }

        override suspend fun pauseDownload(appId: String) = Unit

        override suspend fun resumeDownload(appId: String) {
            resumedAppIds.add(appId)
        }

        override suspend fun cancelDownload(appId: String) = Unit

        override suspend fun removeTask(appId: String, clearFile: Boolean) = Unit

        override suspend fun clearCompletedTasks(): Int = 0

        override suspend fun retryFailedTasks(): Int = 0

        override suspend fun getPreferences(): DownloadPreferences = DownloadPreferences()

        override suspend fun updatePreferences(preferences: DownloadPreferences) = Unit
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
        /** 累计记录所有检查升级请求，便于断言精确调用次数。 */
        val checkedUpgradeAppIds = mutableListOf<String>()

        override suspend fun startUpgrade(appId: String) = Unit

        override suspend fun checkUpgrade(appId: String): Boolean {
            checkedUpgradeAppIds.add(appId)
            return true
        }

        override suspend fun checkAllUpgrades(): List<String> = emptyList()

        override suspend fun startBatchUpgrade(appIds: List<String>) = UpgradeBatchResult()
    }

    private class FakePolicyCenter : PolicyCenter {
        /** 测试策略流。 */
        private val settingsFlow = MutableStateFlow(PolicySettings())
        var downloadAllowed = true
        var installAllowedForSize = true

        override fun canDownload(appId: String): PolicyResult = PolicyResult(downloadAllowed, "download blocked")

        override fun canInstall(appId: String): PolicyResult = PolicyResult(true)

        override fun canInstall(appId: String, apkBytes: Long): PolicyResult =
            PolicyResult(installAllowedForSize, "install storage blocked")

        override fun canUpgrade(appId: String): PolicyResult = PolicyResult(true)

        override fun observeSettings() = settingsFlow

        override fun getSettings() = settingsFlow.value

        override fun getStoredSettings() = settingsFlow.value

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
        /** 测试进度百分比。 */
        const val TEST_PROGRESS = 64

        /** 测试详情模型。 */
        val TEST_APP_DETAIL = AppDetail(
            appId = "demo.detail",
            packageName = "com.nio.demo.detail",
            name = "Demo Detail",
            description = "detail test app",
            versionName = "1.0.0",
            apkUrl = "https://example.com/detail.apk",
        )
    }
}
