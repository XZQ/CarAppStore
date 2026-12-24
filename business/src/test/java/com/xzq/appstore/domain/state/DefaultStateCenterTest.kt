package com.xzq.appstore.domain.state

import com.xzq.appstore.data.model.DownloadStatus
import com.xzq.appstore.data.model.InstallStatus
import com.xzq.appstore.data.model.UpgradeStatus
import com.xzq.appstore.data.model.PrimaryAction

import com.xzq.appstore.domain.text.BusinessText
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DefaultStateCenterTest {
    @Test
    fun `fact refresh preserves failed upgrade and actionable error`() {
        val center = DefaultStateCenter()
        center.updateUpgrade("app.test", UpgradeStatus.FAILED, errorMessage = "try again", errorCode = "SESSION_COMMIT_FAILED")
        center.syncInstalled("app.test", "1.0", 1L)
        center.syncUpgradeAvailability("app.test", true)
        center.syncUpgradeAvailability("app.test", false)
        val state = center.snapshot("app.test")
        assertEquals(InstallStatus.INSTALLED, state.installStatus)
        assertEquals(UpgradeStatus.FAILED, state.upgradeStatus)
        assertEquals("try again", state.errorMessage)
        assertEquals("SESSION_COMMIT_FAILED", state.errorCode)
        assertEquals(1L, state.installedVersionCode)
    }

    @Test
    fun `系统安装事实会把遗留的安装失败记录收敛为已安装`() {
        val center = DefaultStateCenter()
        center.updateInstall("app.test", InstallStatus.FAILED, errorMessage = "install failed", errorCode = "INSTALLED_PACKAGE_NOT_FOUND")
        center.syncInstalled("app.test", "1.0", 1L)
        val state = center.snapshot("app.test")
        assertEquals(InstallStatus.INSTALLED, state.installStatus)
        assertEquals("1.0", state.installedVersion)
        assertEquals(1L, state.installedVersionCode)
        assertNull(state.errorMessage)
        assertNull(state.errorCode)
        assertEquals(PrimaryAction.OPEN, state.primaryAction)
    }

    @Test
    fun `syncInstalled 不会打断进行中的安装任务`() {
        val center = DefaultStateCenter()
        center.updateInstall("app.test", InstallStatus.INSTALLING)
        center.syncInstalled("app.test", "1.0", 1L)
        val state = center.snapshot("app.test")
        assertEquals(InstallStatus.INSTALLING, state.installStatus)
        assertEquals(1L, state.installedVersionCode)
        assertEquals(PrimaryAction.DISABLED, state.primaryAction)
    }

    @Test
    fun `syncUninstalled 清除已失效的升级中状态`() {
        val center = DefaultStateCenter()
        center.syncInstalled("app.test", "1.0", 1L)
        center.updateUpgrade("app.test", UpgradeStatus.UPGRADING)
        assertEquals(PrimaryAction.DISABLED, center.snapshot("app.test").primaryAction)
        center.syncUninstalled("app.test", center.snapshot("app.test"))
        val state = center.snapshot("app.test")
        assertEquals(InstallStatus.NOT_INSTALLED, state.installStatus)
        assertNull(state.installedVersion)
        assertEquals(UpgradeStatus.NONE, state.upgradeStatus)
        assertEquals(PrimaryAction.DOWNLOAD, state.primaryAction)
    }

    @Test
    fun `snapshot 对未知应用返回默认状态`() {
        val center = DefaultStateCenter()
        val state = center.snapshot("unknown.app")
        assertEquals("unknown.app", state.appId)
        assertEquals(DownloadStatus.IDLE, state.downloadStatus)
        assertEquals(InstallStatus.NOT_INSTALLED, state.installStatus)
        assertEquals(UpgradeStatus.NONE, state.upgradeStatus)
        assertEquals(0, state.progress)
        assertNull(state.localApkPath)
        assertNull(state.installedVersion)
        assertNull(state.errorMessage)
        assertNull(state.errorCode)
    }

    @Test
    fun `updateDownload 正确更新下载维度状态`() {
        val center = DefaultStateCenter()
        center.updateDownload("app.test", DownloadStatus.RUNNING, progress = 50, localApkPath = null, errorMessage = null, errorCode = null)
        val state = center.snapshot("app.test")
        assertEquals(DownloadStatus.RUNNING, state.downloadStatus)
        assertEquals(50, state.progress)
        assertEquals(PrimaryAction.PAUSE, state.primaryAction)
    }

    @Test
    fun `updateDownload 保留未传入的历史字段`() {
        val center = DefaultStateCenter()
        center.updateInstall("app.test", InstallStatus.INSTALLED, versionName = "1.0.0")
        center.updateDownload("app.test", DownloadStatus.COMPLETED, progress = 100, localApkPath = "/data/test.apk")
        val state = center.snapshot("app.test")
        assertEquals(DownloadStatus.COMPLETED, state.downloadStatus)
        assertEquals(InstallStatus.INSTALLED, state.installStatus)
        assertEquals("1.0.0", state.installedVersion)
        assertEquals("/data/test.apk", state.localApkPath)
    }

    @Test
    fun `updateInstall 正确更新安装维度状态`() {
        val center = DefaultStateCenter()
        center.updateInstall("app.test", InstallStatus.INSTALLING)
        val state = center.snapshot("app.test")
        assertEquals(InstallStatus.INSTALLING, state.installStatus)
        assertEquals(PrimaryAction.DISABLED, state.primaryAction)
    }

    @Test
    fun `updateInstall 成功时记录版本号`() {
        val center = DefaultStateCenter()
        center.updateInstall("app.test", InstallStatus.INSTALLED, versionName = "2.0.0")
        val state = center.snapshot("app.test")
        assertEquals(InstallStatus.INSTALLED, state.installStatus)
        assertEquals("2.0.0", state.installedVersion)
        assertEquals(PrimaryAction.OPEN, state.primaryAction)
    }

    @Test
    fun `updateUpgrade 正确更新升级维度状态`() {
        val center = DefaultStateCenter()
        center.updateInstall("app.test", InstallStatus.INSTALLED, versionName = "1.0.0")
        center.updateUpgrade("app.test", UpgradeStatus.AVAILABLE)
        val state = center.snapshot("app.test")
        assertEquals(UpgradeStatus.AVAILABLE, state.upgradeStatus)
        assertEquals(PrimaryAction.UPGRADE, state.primaryAction)
    }

    @Test
    fun `resetError 清理错误信息`() {
        val center = DefaultStateCenter()
        center.updateDownload("app.test", DownloadStatus.FAILED, errorMessage = "网络超时", errorCode = "TIMEOUT")
        val before = center.snapshot("app.test")
        assertEquals("网络超时", before.errorMessage)
        assertEquals("TIMEOUT", before.errorCode)

        center.resetError("app.test")
        val after = center.snapshot("app.test")
        assertNull(after.errorMessage)
        assertNull(after.errorCode)
    }

    @Test
    fun `syncInstalled 同步安装结果`() {
        val center = DefaultStateCenter()
        center.syncInstalled("app.test", "3.0.0")
        val state = center.snapshot("app.test")
        assertEquals(InstallStatus.INSTALLED, state.installStatus)
        assertEquals("3.0.0", state.installedVersion)
    }

    @Test
    fun `observe 返回的 StateFlow 随更新变化`() = runBlocking {
        val center = DefaultStateCenter()
        val flow = center.observe("app.test")
        assertEquals(DownloadStatus.IDLE, flow.value.downloadStatus)

        center.updateDownload("app.test", DownloadStatus.WAITING)
        assertEquals(DownloadStatus.WAITING, flow.value.downloadStatus)
    }

    @Test
    fun `observeAll 包含所有已操作应用的状态`() {
        val center = DefaultStateCenter()
        center.updateDownload("app.a", DownloadStatus.RUNNING)
        center.updateInstall("app.b", InstallStatus.INSTALLED, versionName = "1.0")

        val all = center.observeAll().value
        assertTrue(all.containsKey("app.a"))
        assertTrue(all.containsKey("app.b"))
        assertEquals(DownloadStatus.RUNNING, all["app.a"]?.downloadStatus)
        assertEquals(InstallStatus.INSTALLED, all["app.b"]?.installStatus)
    }

    @Test
    fun `StateReducer 下载完成时主动作为 INSTALL`() {
        val state = StateReducer.reduce(AppState(appId = "test", downloadStatus = DownloadStatus.COMPLETED, installStatus = InstallStatus.NOT_INSTALLED))
        assertEquals(PrimaryAction.INSTALL, state.primaryAction)
    }

    @Test
    fun `StateReducer 已安装无升级时主动作为 OPEN`() {
        val state = StateReducer.reduce(AppState(appId = "test", installStatus = InstallStatus.INSTALLED, upgradeStatus = UpgradeStatus.NONE))
        assertEquals(PrimaryAction.OPEN, state.primaryAction)
    }

    @Test
    fun `StateReducer 已安装有升级时主动作为 UPGRADE`() {
        val state = StateReducer.reduce(AppState(appId = "test", installStatus = InstallStatus.INSTALLED, upgradeStatus = UpgradeStatus.AVAILABLE))
        assertEquals(PrimaryAction.UPGRADE, state.primaryAction)
    }

    @Test
    fun `StateReducer 下载失败时主动作为 RETRY_DOWNLOAD`() {
        val state = StateReducer.reduce(AppState(appId = "test", downloadStatus = DownloadStatus.FAILED))
        assertEquals(PrimaryAction.RETRY_DOWNLOAD, state.primaryAction)
    }

    @Test
    fun `StateReducer 安装失败时主动作为 RETRY_INSTALL`() {
        val state = StateReducer.reduce(AppState(appId = "test", installStatus = InstallStatus.FAILED,
            downloadStatus = DownloadStatus.COMPLETED, localApkPath = "/data/test.apk"))
        assertEquals(PrimaryAction.RETRY_INSTALL, state.primaryAction)
    }

    @Test
    fun `平台不支持的安装失败不再提供重试入口`() {
        val state = StateReducer.reduce(AppState(
            appId = "test",
            installStatus = InstallStatus.FAILED,
            downloadStatus = DownloadStatus.COMPLETED,
            localApkPath = "/data/test.apk",
            errorCode = InstallFailureRetry.PLATFORM_UNSUPPORTED,
        ))
        assertEquals(PrimaryAction.UNSUPPORTED, state.primaryAction)
    }

    @Test
    fun `产物与目录不一致的安装失败改为重新下载`() {
        for (code in listOf("APK_SIGNER_MISMATCH", "APK_VERSION_MISMATCH", "APK_INVALID", "APK_MISSING")) {
            val state = StateReducer.reduce(AppState(
                appId = "test",
                installStatus = InstallStatus.FAILED,
                downloadStatus = DownloadStatus.COMPLETED,
                localApkPath = "/data/test.apk",
                errorCode = code,
            ))
            assertEquals(code, PrimaryAction.RETRY_DOWNLOAD, state.primaryAction)
        }
    }

    @Test
    fun `策略拦截保留重试安装入口等待环境恢复`() {
        val state = StateReducer.reduce(AppState(
            appId = "test",
            installStatus = InstallStatus.FAILED,
            downloadStatus = DownloadStatus.COMPLETED,
            localApkPath = "/data/test.apk",
            errorCode = "POLICY_BLOCKED",
        ))
        assertEquals(PrimaryAction.RETRY_INSTALL, state.primaryAction)
    }

    @Test
    fun `failed installation without a usable artifact offers redownload`() {
        for (status in listOf(DownloadStatus.IDLE, DownloadStatus.FAILED, DownloadStatus.CANCELED, DownloadStatus.COMPLETED)) {
            val state = StateReducer.reduce(AppState(appId = "test", installStatus = InstallStatus.FAILED, downloadStatus = status))
            assertEquals(PrimaryAction.RETRY_DOWNLOAD, state.primaryAction)
        }
    }

    @Test
    fun `StateReducer 暂停时主动作为 RESUME`() {
        val state = StateReducer.reduce(AppState(appId = "test", downloadStatus = DownloadStatus.PAUSED))
        assertEquals(PrimaryAction.RESUME, state.primaryAction)
    }

    @Test
    fun `StateReducer 升级中时主动作为 DISABLED`() {
        val state = StateReducer.reduce(AppState(appId = "test", upgradeStatus = UpgradeStatus.UPGRADING))
        assertEquals(PrimaryAction.DISABLED, state.primaryAction)
    }

    @Test
    fun `StateReducer 等待系统确认时主动作为 DISABLED`() {
        val state = StateReducer.reduce(AppState(appId = "test", installStatus = InstallStatus.PENDING_USER_ACTION))
        assertEquals(PrimaryAction.DISABLED, state.primaryAction)
    }

    @Test
    fun `StateReducer 升级失败时主动作为 UPGRADE 允许重试`() {
        val state = StateReducer.reduce(
            AppState(appId = "test", installStatus = InstallStatus.INSTALLED, upgradeStatus = UpgradeStatus.FAILED, errorMessage = "升级安装失败"),
        )
        assertEquals(PrimaryAction.UPGRADE, state.primaryAction)
        assertEquals("升级安装失败", state.statusText)
    }

    @Test
    fun `StateReducer 升级失败文案正确展示`() {
        val state = StateReducer.reduce(AppState(appId = "test", upgradeStatus = UpgradeStatus.FAILED, errorMessage = null))
        assertEquals(BusinessText.STATUS_UPGRADE_FAILED, state.statusText)
        assertEquals(PrimaryAction.UPGRADE, state.primaryAction)
    }

    @Test
    fun `并发 updateDownload 不会丢失更新`() = runBlocking {
        val center = DefaultStateCenter()
        val appId = "concurrent.app"
        val parallelism = 32

        coroutineScope {
            (1..parallelism).map { index ->
                async(Dispatchers.Default) {
                    center.updateDownload(appId, DownloadStatus.RUNNING, progress = index)
                }
            }.awaitAll()
        }

        val finalState = center.snapshot(appId)
        assertEquals(DownloadStatus.RUNNING, finalState.downloadStatus)
        // 32 次串行 mutate 中最后一次写入的 progress 应该被保留，0 表示发生了 lost update。
        assertTrue(
            "expected one of the concurrent progress values, got ${finalState.progress}",
            finalState.progress in 1..parallelism,
        )
        // observeAll 必须收敛到同一个 final snapshot，不允许撕裂。
        assertEquals(finalState, center.observeAll().value[appId])
    }

    @Test
    fun `跨 appId 并发更新互不干扰`() = runBlocking {
        val center = DefaultStateCenter()
        val appIds = (1..16).map { "app.$it" }

        coroutineScope {
            appIds.map { id ->
                async(Dispatchers.Default) {
                    center.updateDownload(id, DownloadStatus.RUNNING, progress = 50)
                    center.updateInstall(id, InstallStatus.INSTALLED, versionName = "1.0.0")
                }
            }.awaitAll()
        }

        appIds.forEach { id ->
            val state = center.snapshot(id)
            assertEquals(DownloadStatus.RUNNING, state.downloadStatus)
            assertEquals(InstallStatus.INSTALLED, state.installStatus)
            assertEquals("1.0.0", state.installedVersion)
        }
    }
}
