package com.xzq.appstore.feature.search

import com.xzq.appstore.common.ui.StatusTone
import com.xzq.appstore.data.model.AppDetail
import com.xzq.appstore.data.model.AppViewData
import com.xzq.appstore.data.model.CatalogQuery
import com.xzq.appstore.common.navigation.CatalogSection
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
import com.xzq.appstore.domain.state.PrimaryAction
import com.xzq.appstore.domain.upgrade.UpgradeBatchResult
import com.xzq.appstore.domain.upgrade.UpgradeManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TestWatcher
import org.junit.runner.Description
import com.xzq.appstore.data.model.PolicySettings

@OptIn(ExperimentalCoroutinesApi::class)
class SearchViewModelTest {
    @get:Rule
    val mainDispatcherRule = MainDispatcherRule()

    @Test
    fun `keyword category and committed query are saved and restored in a fresh model`() = runTest {
        fun model(handle: androidx.lifecycle.SavedStateHandle) = SearchViewModel(
            FakeAppManager(), DefaultStateCenter(), RecordingDownloadManager(), RecordingInstallManager(),
            RecordingUpgradeManager(), FakePolicyCenter(), ioDispatcher = mainDispatcherRule.dispatcher,
            savedStateHandle = handle)
        val handle = androidx.lifecycle.SavedStateHandle()
        val original = model(handle)
        original.search("unfinished input")
        original.selectCategory("工具")
        runCurrent()
        val restored = model(androidx.lifecycle.SavedStateHandle(handle.keys().associateWith { handle.get<Any?>(it) }))
        assertEquals("unfinished input", restored.uiState.value.keyword)
        assertEquals("工具", restored.uiState.value.selectedCategory)
        assertEquals("unfinished input", restored.uiState.value.committedQuery)
        advanceUntilIdle()
    }

    @Test
    fun `未执行查询不会覆盖已保存的 committedQuery`() = runTest {
        val handle = androidx.lifecycle.SavedStateHandle()
        val viewModel = SearchViewModel(
            FakeAppManager(), DefaultStateCenter(), RecordingDownloadManager(), RecordingInstallManager(),
            RecordingUpgradeManager(), FakePolicyCenter(), ioDispatcher = mainDispatcherRule.dispatcher,
            savedStateHandle = handle,
        )
        viewModel.load()
        advanceUntilIdle()
        viewModel.search("demo")
        advanceTimeBy(301)
        runCurrent()
        assertEquals("demo", viewModel.uiState.value.committedQuery)

        viewModel.search("unfinished")
        val restored = SearchViewModel(
            FakeAppManager(), DefaultStateCenter(), RecordingDownloadManager(), RecordingInstallManager(),
            RecordingUpgradeManager(), FakePolicyCenter(), ioDispatcher = mainDispatcherRule.dispatcher,
            savedStateHandle = androidx.lifecycle.SavedStateHandle(handle.keys().associateWith { handle.get<Any?>(it) }),
        )
        assertEquals("unfinished", restored.uiState.value.keyword)
        assertEquals("demo", restored.uiState.value.committedQuery)
        advanceUntilIdle()
    }

    @Test
    fun `onPrimaryClick 为恢复动作时会恢复下载`() = runTest {
        val downloadManager = RecordingDownloadManager()
        val installManager = RecordingInstallManager()
        val upgradeManager = RecordingUpgradeManager()
        val viewModel = SearchViewModel(
            appManager = FakeAppManager(),
            stateCenter = DefaultStateCenter(),
            downloadManager = downloadManager,
            installManager = installManager,
            upgradeManager = upgradeManager,
            policyCenter = FakePolicyCenter(),
            ioDispatcher = mainDispatcherRule.dispatcher,
        )

        viewModel.onPrimaryClick(TEST_RESUME_APP)
        advanceUntilIdle()

        assertEquals(TEST_RESUME_APP.appId, downloadManager.resumedAppIds.single())
        assertTrue(installManager.installedAppIds.isEmpty())
        assertTrue(upgradeManager.startedUpgradeAppIds.isEmpty())
    }

    @Test
    fun `onPrimaryClick 为升级动作时会启动升级`() = runTest {
        val downloadManager = RecordingDownloadManager()
        val installManager = RecordingInstallManager()
        val upgradeManager = RecordingUpgradeManager()
        val viewModel = SearchViewModel(
            appManager = FakeAppManager(),
            stateCenter = DefaultStateCenter(),
            downloadManager = downloadManager,
            installManager = installManager,
            upgradeManager = upgradeManager,
            policyCenter = FakePolicyCenter(),
            ioDispatcher = mainDispatcherRule.dispatcher,
        )

        viewModel.onPrimaryClick(TEST_UPGRADE_APP)
        advanceUntilIdle()

        assertEquals(TEST_UPGRADE_APP.appId, upgradeManager.startedUpgradeAppIds.single())
        assertTrue(downloadManager.startedAppIds.isEmpty())
        assertTrue(installManager.installedAppIds.isEmpty())
    }

    @Test
    fun `onPrimaryClick 为禁用动作时不会触发任何业务入口`() = runTest {
        val downloadManager = RecordingDownloadManager()
        val installManager = RecordingInstallManager()
        val upgradeManager = RecordingUpgradeManager()
        val viewModel = SearchViewModel(
            appManager = FakeAppManager(),
            stateCenter = DefaultStateCenter(),
            downloadManager = downloadManager,
            installManager = installManager,
            upgradeManager = upgradeManager,
            policyCenter = FakePolicyCenter(),
            ioDispatcher = mainDispatcherRule.dispatcher,
        )

        viewModel.onPrimaryClick(TEST_DISABLED_APP)
        advanceUntilIdle()

        assertTrue(downloadManager.startedAppIds.isEmpty())
        assertTrue(downloadManager.resumedAppIds.isEmpty())
        assertTrue(installManager.installedAppIds.isEmpty())
        assertTrue(upgradeManager.startedUpgradeAppIds.isEmpty())
        assertTrue(upgradeManager.checkedUpgradeAppIds.isEmpty())
    }

    @Test
    fun `重复提交同一关键词也会结束 Loading 状态`() = runTest {
        val viewModel = SearchViewModel(
            appManager = FakeAppManager(),
            stateCenter = DefaultStateCenter(),
            downloadManager = RecordingDownloadManager(),
            installManager = RecordingInstallManager(),
            upgradeManager = RecordingUpgradeManager(),
            policyCenter = FakePolicyCenter(),
            ioDispatcher = mainDispatcherRule.dispatcher,
        )
        viewModel.load()
        advanceUntilIdle()

        viewModel.search("demo")
        advanceUntilIdle()
        assertTrue(viewModel.uiState.value.screenState != SearchScreenState.Loading)

        // 点击与当前关键词完全相同的联想词时，输入流必须再次发射并触发防抖重查，否则页面卡在 Loading。
        viewModel.search("demo")
        advanceUntilIdle()
        assertTrue(viewModel.uiState.value.screenState != SearchScreenState.Loading)
    }

    @Test
    fun `慢旧查询不能覆盖最新关键词和结果`() = runTest {
        val manager = FakeAppManager { query ->
            if (query.keyword == "old") withContext(NonCancellable) { delay(2000) }
            listOf(TEST_RESUME_APP.copy(appId = query.keyword.ifEmpty { "catalog" }))
        }
        val viewModel = createViewModel(manager)
        viewModel.load()
        advanceUntilIdle()
        viewModel.search("old")
        advanceTimeBy(301)
        runCurrent()
        viewModel.search("new")
        advanceTimeBy(301)
        runCurrent()
        assertEquals("new", viewModel.uiState.value.apps.single().appId)
        advanceUntilIdle()
        assertEquals("new", viewModel.uiState.value.keyword)
        assertEquals("new", viewModel.uiState.value.apps.single().appId)
    }

    @Test
    fun `页面重建重复 load 保留查询且不额外加载`() = runTest {
        var requests = 0
        val manager = FakeAppManager { requests++; listOf(TEST_RESUME_APP) }
        val viewModel = createViewModel(manager)
        viewModel.load(CatalogPage.Game)
        advanceUntilIdle()
        viewModel.search("demo")
        advanceUntilIdle()
        val previousRequests = requests
        viewModel.load(CatalogPage.Game)
        advanceUntilIdle()
        assertEquals(previousRequests, requests)
        assertEquals("demo", viewModel.uiState.value.keyword)
    }

    @Test
    fun `分类查询失败后可重试并恢复内容`() = runTest {
        var fail = true
        val queries = mutableListOf<CatalogQuery>()
        val manager = FakeAppManager { query ->
            queries += query
            if (query.category != null && fail) error("offline")
            listOf(TEST_RESUME_APP.copy(category = "办公"))
        }
        val viewModel = createViewModel(manager)
        viewModel.load(CatalogPage.Category)
        advanceUntilIdle()
        assertEquals(listOf("办公"), viewModel.uiState.value.categories)
        viewModel.selectCategory("办公")
        advanceUntilIdle()
        assertTrue(viewModel.uiState.value.screenState is SearchScreenState.Error)
        fail = false
        viewModel.retry()
        advanceUntilIdle()
        assertEquals(SearchScreenState.Content, viewModel.uiState.value.screenState)
        assertEquals(CatalogQuery(section = CatalogSection.Category, category = "办公"), queries.last())
    }

    @Test
    fun `查询期间的最后一次策略变化会补刷新`() = runTest {
        val policy = FakePolicyCenter()
        var resultId = "before"
        var slow = false
        val viewModel = createViewModel(FakeAppManager {
            val captured = resultId
            if (slow) delay(1000)
            listOf(TEST_RESUME_APP.copy(appId = captured))
        }, policy)
        viewModel.load()
        advanceUntilIdle()
        slow = true
        viewModel.retry()
        runCurrent()
        resultId = "after"
        policy.updateSettings(PolicySettings(wifiConnected = false))
        advanceUntilIdle()
        assertEquals("after", viewModel.uiState.value.apps.single().appId)
    }

    private fun createViewModel(manager: AppManager, policy: PolicyCenter = FakePolicyCenter()) = SearchViewModel(
        manager, DefaultStateCenter(), RecordingDownloadManager(), RecordingInstallManager(),
        RecordingUpgradeManager(), policy, ioDispatcher = mainDispatcherRule.dispatcher,
    )

    private class FakeAppManager(
        val catalog: suspend (CatalogQuery) -> List<AppViewData> = { emptyList() },
    ) : AppManager {
        override suspend fun getCatalogApps(query: CatalogQuery) = catalog(query)
        override suspend fun getHomeApps(): List<AppViewData> = emptyList()

        override suspend fun getAppDetail(appId: String): AppDetail = TEST_APP_DETAIL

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

        override fun openApp(packageName: String): Boolean = true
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

        /** 累计记录所有启动升级请求，便于断言精确调用次数。 */
        val startedUpgradeAppIds = mutableListOf<String>()

        override suspend fun startUpgrade(appId: String) {
            startedUpgradeAppIds.add(appId)
        }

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

        override fun canDownload(appId: String): PolicyResult = PolicyResult(true)

        override fun canInstall(appId: String): PolicyResult = PolicyResult(true)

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
        /** 测试详情模型。 */
        val TEST_APP_DETAIL = AppDetail(
            appId = "demo.search",
            packageName = "com.nio.demo.search",
            name = "Demo Search",
            description = "demo search app",
            versionName = "1.0.0",
            apkUrl = "https://example.com/demo-search.apk",
        )

        /** 恢复动作卡片。 */
        val TEST_RESUME_APP = AppViewData(
            appId = "demo.resume",
            name = "Demo Resume",
            description = "resume test app",
            versionName = "1.0.3",
            packageName = "com.nio.demo.resume",
            stateText = "已暂停",
            statusTone = StatusTone.WARNING,
            primaryAction = PrimaryAction.RESUME,
            progress = 40,
        )

        /** 升级动作卡片。 */
        val TEST_UPGRADE_APP = AppViewData(
            appId = "demo.upgrade",
            name = "Demo Upgrade",
            description = "upgrade test app",
            versionName = "2.0.0",
            packageName = "com.nio.demo.upgrade",
            stateText = "可升级",
            statusTone = StatusTone.WARNING,
            primaryAction = PrimaryAction.UPGRADE,
            installed = true,
        )

        /** 禁用动作卡片。 */
        val TEST_DISABLED_APP = AppViewData(
            appId = "demo.disabled",
            name = "Demo Disabled",
            description = "disabled test app",
            versionName = "2.0.1",
            packageName = "com.nio.demo.disabled",
            stateText = "处理中",
            statusTone = StatusTone.INFO,
            primaryAction = PrimaryAction.DISABLED,
        )
    }
}
