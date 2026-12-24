package com.xzq.appstore.domain.install

import com.xzq.appstore.core.installer.InstallEvent
import com.xzq.appstore.core.installer.InstallFailureCode
import com.xzq.appstore.core.installer.InstallRequest
import com.xzq.appstore.core.installer.PackageInstaller
import com.xzq.appstore.core.logger.AppLogger
import com.xzq.appstore.core.tracker.EventTracker
import com.xzq.appstore.data.model.AppDetail
import com.xzq.appstore.data.model.AppPlatform
import com.xzq.appstore.data.repository.AppRepository
import com.xzq.appstore.domain.policy.PolicyCenter
import com.xzq.appstore.domain.policy.PolicyResult
import com.xzq.appstore.domain.state.DefaultStateCenter
import com.xzq.appstore.data.model.DownloadStatus
import com.xzq.appstore.data.model.InstallStatus
import com.xzq.appstore.data.model.PrimaryAction
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import java.nio.file.Files
import com.xzq.appstore.data.model.AppInfo
import com.xzq.appstore.data.model.DownloadPreferences
import com.xzq.appstore.data.model.DownloadTaskRecord
import com.xzq.appstore.data.model.InstalledApp
import com.xzq.appstore.data.model.PolicySettings
import com.xzq.appstore.data.model.UpgradeInfo

class DefaultInstallManagerTest {

    private lateinit var workDir: File
    private lateinit var stateCenter: DefaultStateCenter
    private lateinit var repository: FakeInstallRepository
    private lateinit var installer: ControllablePackageInstaller

    @Before
    fun setUp() {
        workDir = Files.createTempDirectory("install-manager-test").toFile()
        stateCenter = DefaultStateCenter()
        repository = FakeInstallRepository(workDir)
        installer = ControllablePackageInstaller()
    }

    private fun createManager(policyCenter: PolicyCenter = AllowAllPolicyCenter(), packageInstaller: PackageInstaller = installer,
        artifactAccess: ApkArtifactAccess = ApkArtifactAccess()): DefaultInstallManager {
        return DefaultInstallManager(
            repository = repository,
            stateCenter = stateCenter,
            policyCenter = policyCenter,
            packageInstaller = packageInstaller,
            logger = QuietLogger(),
            tracker = QuietTracker(),
            artifactAccess = artifactAccess,
        )
    }

    @Test
    fun `busy artifact lock reports install not attempted without state writes`() = runBlocking {
        val access = ApkArtifactAccess()
        val apkFile = File(workDir, "test.apk").apply { writeBytes(ByteArray(1024)) }
        repository.saveApk(TEST_APP_ID, apkFile.absolutePath)
        installer.scenario = InstallScenario.SUCCESS
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val holder = launch {
            access.tryUse(TEST_APP_ID) {
                entered.complete(Unit)
                release.await()
            }
        }
        entered.await()

        val attempted = createManager(artifactAccess = access).install(TEST_APP_ID)

        // 产物被占用时安装必须显式报告「未执行」，且不写入任何安装状态。
        assertFalse(attempted)
        assertEquals(InstallStatus.NOT_INSTALLED, stateCenter.snapshot(TEST_APP_ID).installStatus)
        assertNull(installer.capturedRequest)

        release.complete(Unit)
        holder.join()
        // 锁释放后同一安装入口恢复可用。
        assertTrue(createManager(artifactAccess = access).install(TEST_APP_ID))
        assertEquals(InstallStatus.INSTALLED, stateCenter.snapshot(TEST_APP_ID).installStatus)
    }

    @Test
    fun `active download reports install not attempted without state writes`() = runBlocking {
        val apkFile = File(workDir, "test.apk").apply { writeBytes(ByteArray(1024)) }
        repository.saveApk(TEST_APP_ID, apkFile.absolutePath)
        stateCenter.updateDownload(TEST_APP_ID, DownloadStatus.RUNNING)

        // 下载仍在进行时安装必须显式报告「未执行」，否则升级编排会空轮询到安装超时。
        assertFalse(createManager().install(TEST_APP_ID))
        assertEquals(InstallStatus.NOT_INSTALLED, stateCenter.snapshot(TEST_APP_ID).installStatus)
        assertNull(installer.capturedRequest)
    }

    @Test
    fun `removed catalog entry becomes recoverable failure without losing APK`() = runBlocking {
        val apk = File(workDir, "cached.apk").apply { writeBytes(ByteArray(1024)) }
        repository.saveApk(TEST_APP_ID, apk.absolutePath)
        stateCenter.updateDownload(TEST_APP_ID, DownloadStatus.COMPLETED, localApkPath = apk.absolutePath)
        repository.detailFailure = IllegalArgumentException("entry removed")
        createManager().install(TEST_APP_ID)
        assertEquals(InstallStatus.FAILED, stateCenter.snapshot(TEST_APP_ID).installStatus)
        assertEquals(PrimaryAction.RETRY_INSTALL, stateCenter.snapshot(TEST_APP_ID).primaryAction)
        assertEquals(apk.absolutePath, repository.getApk(TEST_APP_ID))
        assertNull(installer.capturedRequest)
    }

    @Test(expected = kotlinx.coroutines.CancellationException::class)
    fun `installation cancellation propagates and does not become failure`() = runBlocking {
        repository.detailFailure = kotlinx.coroutines.CancellationException("canceled")
        try { createManager().install(TEST_APP_ID) } finally {
            assertEquals(InstallStatus.NOT_INSTALLED, stateCenter.snapshot(TEST_APP_ID).installStatus)
        }
        Unit
    }

    @Test
    fun `canceled active install becomes retryable and releases artifact lease`() = runBlocking {
        val access = ApkArtifactAccess()
        val apk = File(workDir, "cached.apk").apply { writeBytes(ByteArray(1024)) }
        repository.saveApk(TEST_APP_ID, apk.absolutePath)
        stateCenter.updateDownload(TEST_APP_ID, DownloadStatus.COMPLETED, localApkPath = apk.absolutePath)
        val cancelingInstaller = object : PackageInstaller {
            override suspend fun install(request: InstallRequest, onEvent: suspend (InstallEvent) -> Unit) {
                onEvent(InstallEvent.PendingUserAction(1, "confirmation"))
                throw kotlinx.coroutines.CancellationException("page closed")
            }
        }
        try {
            createManager(packageInstaller = cancelingInstaller, artifactAccess = access).install(TEST_APP_ID)
            org.junit.Assert.fail("Cancellation must propagate")
        } catch (_: kotlinx.coroutines.CancellationException) {
            assertEquals(InstallStatus.FAILED, stateCenter.snapshot(TEST_APP_ID).installStatus)
            assertEquals(InstallFailureCode.INSTALL_INTERRUPTED.name, stateCenter.snapshot(TEST_APP_ID).errorCode)
            assertEquals(PrimaryAction.RETRY_INSTALL, stateCenter.snapshot(TEST_APP_ID).primaryAction)
            assertEquals(apk.absolutePath, repository.getApk(TEST_APP_ID))
        }
        createManager(artifactAccess = access).install(TEST_APP_ID)
        assertEquals(InstallStatus.INSTALLED, stateCenter.snapshot(TEST_APP_ID).installStatus)
    }

    @Test
    fun `installer exception becomes failed state and releases artifact lease`() = runBlocking {
        val access = ApkArtifactAccess()
        val apk = File(workDir, "cached.apk").apply { writeBytes(ByteArray(1024)) }
        repository.saveApk(TEST_APP_ID, apk.absolutePath)
        val failingInstaller = object : PackageInstaller {
            override suspend fun install(request: InstallRequest, onEvent: suspend (InstallEvent) -> Unit) {
                onEvent(InstallEvent.Waiting)
                throw java.io.IOException("session storage unavailable")
            }
        }
        createManager(packageInstaller = failingInstaller, artifactAccess = access).install(TEST_APP_ID)
        assertEquals(InstallStatus.FAILED, stateCenter.snapshot(TEST_APP_ID).installStatus)
        createManager(artifactAccess = access).install(TEST_APP_ID)
        assertEquals(InstallStatus.INSTALLED, stateCenter.snapshot(TEST_APP_ID).installStatus)
    }

    @Test
    fun `installed system fact survives failed mirror write`() = runBlocking {
        val apk = File(workDir, "cached.apk").apply { writeBytes(ByteArray(1024)) }
        repository.saveApk(TEST_APP_ID, apk.absolutePath)
        repository.markFailure = java.io.IOException("mirror unavailable")
        createManager().install(TEST_APP_ID)
        assertEquals(InstallStatus.INSTALLED, stateCenter.snapshot(TEST_APP_ID).installStatus)
        assertEquals("1.0.0", stateCenter.snapshot(TEST_APP_ID).installedVersion)
        assertEquals(PrimaryAction.OPEN, stateCenter.snapshot(TEST_APP_ID).primaryAction)
    }

    @Test
    fun `exception after confirmed success cannot replace installed fact with failure`() = runBlocking {
        val apk = File(workDir, "cached.apk").apply { writeBytes(ByteArray(1024)) }
        repository.saveApk(TEST_APP_ID, apk.absolutePath)
        createManager(packageInstaller = object : PackageInstaller {
            override suspend fun install(request: InstallRequest, onEvent: suspend (InstallEvent) -> Unit) {
                onEvent(InstallEvent.Success("1.0.0", 1L))
                throw java.io.IOException("final diagnostics unavailable")
            }
        }).install(TEST_APP_ID)
        assertEquals(InstallStatus.INSTALLED, stateCenter.snapshot(TEST_APP_ID).installStatus)
        assertEquals(1L, stateCenter.snapshot(TEST_APP_ID).installedVersionCode)
        assertEquals(PrimaryAction.OPEN, stateCenter.snapshot(TEST_APP_ID).primaryAction)
    }

    @Test
    fun `install 策略拦截时直接标记安装失败`() = runBlocking {
        val manager = createManager(policyCenter = DenyAllPolicyCenter())

        manager.install(TEST_APP_ID)

        val state = stateCenter.snapshot(TEST_APP_ID)
        assertEquals(InstallStatus.FAILED, state.installStatus)
        assertTrue(requireNotNull(state.errorMessage).contains("安装受限"))
    }

    @Test
    fun `install blocks catalog entries for other platforms before creating a session`() = runBlocking {
        repository.supportedPlatforms = setOf(AppPlatform.IOS)

        createManager().install(TEST_APP_ID)

        val state = stateCenter.snapshot(TEST_APP_ID)
        assertEquals(InstallStatus.FAILED, state.installStatus)
        assertEquals("PLATFORM_UNSUPPORTED", state.errorCode)
        assertNull(installer.capturedRequest)
    }

    @Test
    fun `install APK 路径缺失时标记下载和安装都失败`() = runBlocking {
        val manager = createManager()
        // 不保存 APK 路径

        manager.install(TEST_APP_ID)

        val state = stateCenter.snapshot(TEST_APP_ID)
        assertEquals(DownloadStatus.FAILED, state.downloadStatus)
        assertEquals(InstallStatus.FAILED, state.installStatus)
        assertEquals(InstallFailureCode.APK_MISSING.name, state.errorCode)
        assertEquals(PrimaryAction.RETRY_DOWNLOAD, state.primaryAction)
    }

    @Test
    fun `install 成功时更新安装状态和下载状态`() = runBlocking {
        val apkFile = File(workDir, "test.apk").apply { writeBytes(ByteArray(1024)) }
        repository.saveApk(TEST_APP_ID, apkFile.absolutePath)
        installer.scenario = InstallScenario.SUCCESS

        val manager = createManager()
        manager.install(TEST_APP_ID)

        val state = stateCenter.snapshot(TEST_APP_ID)
        assertEquals(InstallStatus.INSTALLED, state.installStatus)
        assertEquals(DownloadStatus.IDLE, state.downloadStatus)
        assertNull(state.localApkPath)
        assertNull(repository.getApk(TEST_APP_ID))
        assertEquals("1.0.0", state.installedVersion)
        assertTrue(repository.installedApps.contains(TEST_APP_ID))
        assertTrue(repository.taskRemoved.contains(TEST_APP_ID))
    }

    @Test
    fun `install APK损坏时同时清理下载产物并标记失败`() = runBlocking {
        val apkFile = File(workDir, "test.apk").apply { writeBytes(ByteArray(1024)) }
        repository.saveApk(TEST_APP_ID, apkFile.absolutePath)
        installer.scenario = InstallScenario.APK_INVALID

        val manager = createManager()
        manager.install(TEST_APP_ID)

        val state = stateCenter.snapshot(TEST_APP_ID)
        assertEquals(InstallStatus.FAILED, state.installStatus)
        assertEquals(DownloadStatus.FAILED, state.downloadStatus)
        assertNull(repository.getApk(TEST_APP_ID))
    }

    @Test
    fun `install APK签名不受信任时清理下载产物并标记失败`() = runBlocking {
        val apkFile = File(workDir, "test.apk").apply { writeBytes(ByteArray(1024)) }
        repository.saveApk(TEST_APP_ID, apkFile.absolutePath)
        installer.scenario = InstallScenario.APK_TRUST_FAILURE
        repository.saveDownloadTask(DownloadTaskRecord(taskId = "download-$TEST_APP_ID", appId = TEST_APP_ID,
            status = DownloadStatus.COMPLETED, progress = 100, targetFilePath = apkFile.absolutePath,
            downloadedBytes = 1024, totalBytes = 1024, createdAt = 1, updatedAt = 1))

        val manager = createManager()
        manager.install(TEST_APP_ID)

        val state = stateCenter.snapshot(TEST_APP_ID)
        assertEquals(InstallStatus.FAILED, state.installStatus)
        assertEquals(DownloadStatus.FAILED, state.downloadStatus)
        assertEquals(InstallFailureCode.APK_SIGNER_MISMATCH.name, state.errorCode)
        assertNull(repository.getApk(TEST_APP_ID))
        assertEquals(PrimaryAction.RETRY_DOWNLOAD, state.primaryAction)
        assertEquals(DownloadStatus.FAILED, repository.getDownloadTask(TEST_APP_ID)?.status)
        assertEquals(InstallFailureCode.APK_SIGNER_MISMATCH.name, repository.getDownloadTask(TEST_APP_ID)?.failureCode)
        assertEquals(0L, repository.getDownloadTask(TEST_APP_ID)?.downloadedBytes)
    }

    @Test
    fun `install 底层安装失败时正确标记安装失败状态`() = runBlocking {
        val apkFile = File(workDir, "test.apk").apply { writeBytes(ByteArray(1024)) }
        repository.saveApk(TEST_APP_ID, apkFile.absolutePath)
        installer.scenario = InstallScenario.GENERIC_FAILURE

        val manager = createManager()
        manager.install(TEST_APP_ID)

        val state = stateCenter.snapshot(TEST_APP_ID)
        assertEquals(InstallStatus.FAILED, state.installStatus)
        assertEquals(InstallFailureCode.SESSION_COMMIT_FAILED.name, state.errorCode)
    }

    @Test
    fun `安装失败后清理暂存的升级目标版本`() = runBlocking {
        val apkFile = File(workDir, "test.apk").apply { writeBytes(ByteArray(1024)) }
        repository.saveApk(TEST_APP_ID, apkFile.absolutePath)
        repository.stageUpgradeVersion(TEST_APP_ID, "2.0.0")
        installer.scenario = InstallScenario.GENERIC_FAILURE

        createManager().install(TEST_APP_ID)

        assertEquals(InstallStatus.FAILED, stateCenter.snapshot(TEST_APP_ID).installStatus)
        assertNull("失败后不能留下陈旧的升级目标版本", repository.peekStagedUpgradeVersion(TEST_APP_ID))
    }

    @Test
    fun `install 正确传递升级目标版本`() = runBlocking {
        val apkFile = File(workDir, "test.apk").apply { writeBytes(ByteArray(1024)) }
        repository.saveApk(TEST_APP_ID, apkFile.absolutePath)
        repository.stageUpgradeVersion(TEST_APP_ID, "2.0.0")
        installer.scenario = InstallScenario.SUCCESS

        val manager = createManager()
        manager.install(TEST_APP_ID)

        assertEquals("2.0.0", installer.capturedRequest?.targetVersion)
        assertEquals(TEST_VERSION_CODE, installer.capturedRequest?.targetVersionCode)
        assertEquals(setOf(TEST_SIGNER), installer.capturedRequest?.signerCertificateSha256)
    }

    @Test
    fun `clearFailed 本地APK有效时恢复到可安装的非活动状态`() = runBlocking {
        val apkFile = File(workDir, "test.apk").apply { writeBytes(ByteArray(1024)) }
        repository.saveApk(TEST_APP_ID, apkFile.absolutePath)
        stateCenter.updateInstall(TEST_APP_ID, InstallStatus.FAILED, errorMessage = "安装失败", errorCode = "UNKNOWN")

        val manager = createManager()
        manager.clearFailed(TEST_APP_ID)

        val state = stateCenter.snapshot(TEST_APP_ID)
        assertEquals(InstallStatus.NOT_INSTALLED, state.installStatus)
        assertEquals(PrimaryAction.INSTALL, state.primaryAction)
        assertEquals(DownloadStatus.COMPLETED, state.downloadStatus)
        assertNull(state.errorMessage)
        assertNull(state.errorCode)
    }

    @Test
    fun `post install cleanup failure remains counted after restore and can be retried`() = runBlocking {
        val apk = completedApk()
        repository.cleanupFailure = java.io.IOException("APK deletion failed")
        createManager().install(TEST_APP_ID)
        assertEquals(InstallStatus.INSTALLED, stateCenter.snapshot(TEST_APP_ID).installStatus)
        assertEquals("APK_CLEANUP_FAILED", stateCenter.snapshot(TEST_APP_ID).errorCode)
        assertEquals(DownloadStatus.COMPLETED, repository.getDownloadTask(TEST_APP_ID)?.status)
        // 重建下载管理器，模拟从持久化任务恢复缓存管理入口。
        val downloads = createDownloadManager()
        try {
            assertEquals(1024L, downloads.getDownloadedCacheBytes())
            assertTrue(apk.exists())
            repository.cleanupFailure = null
            assertEquals(1, downloads.clearCompletedTasks())
            assertEquals(0L, downloads.getDownloadedCacheBytes())
            assertNull(repository.getDownloadTask(TEST_APP_ID))
            assertTrue(!apk.exists())
            assertEquals(InstallStatus.INSTALLED, stateCenter.snapshot(TEST_APP_ID).installStatus)
        } finally { downloads.close() }
    }

    @Test
    fun `task removal failure cannot undo successful installation or resurrect deleted APK`() = runBlocking {
        val apk = completedApk()
        repository.removeTaskFailure = java.io.IOException("metadata unavailable")
        createManager().install(TEST_APP_ID)
        assertEquals(InstallStatus.INSTALLED, stateCenter.snapshot(TEST_APP_ID).installStatus)
        assertTrue(!apk.exists())
        assertNull(repository.getApk(TEST_APP_ID))
        assertEquals(DownloadStatus.IDLE, stateCenter.snapshot(TEST_APP_ID).downloadStatus)
        repository.removeTaskFailure = null
        repository.removeDownloadTask(TEST_APP_ID)
        assertNull(repository.getDownloadTask(TEST_APP_ID))
    }

    @Test
    fun `cleared installation failure allows download cache removal`() = runBlocking {
        val apkFile = completedApk()
        val downloads = createDownloadManager()
        try {
            stateCenter.updateInstall(TEST_APP_ID, InstallStatus.FAILED, errorCode = "SESSION_COMMIT_FAILED")
            createManager().clearFailed(TEST_APP_ID)
            assertEquals(1, downloads.clearCompletedTasks())
            assertNull(repository.getDownloadTask(TEST_APP_ID))
            assertTrue(!apkFile.exists())
        } finally { downloads.close() }
    }

    @Test
    fun `clear failed cannot reset an active installer or erase installed version`() = runBlocking {
        completedApk()
        stateCenter.updateInstall(TEST_APP_ID, InstallStatus.INSTALLED, versionName = "1.0", versionCode = 1)
        stateCenter.updateInstall(TEST_APP_ID, InstallStatus.PENDING_USER_ACTION)
        createManager().clearFailed(TEST_APP_ID)
        assertEquals(InstallStatus.PENDING_USER_ACTION, stateCenter.snapshot(TEST_APP_ID).installStatus)
        stateCenter.updateInstall(TEST_APP_ID, InstallStatus.FAILED)
        createManager().clearFailed(TEST_APP_ID)
        assertEquals(InstallStatus.INSTALLED, stateCenter.snapshot(TEST_APP_ID).installStatus)
        assertEquals(1L, stateCenter.snapshot(TEST_APP_ID).installedVersionCode)
    }

    private suspend fun completedApk(): File = File(workDir, "completed.apk").apply {
        writeBytes(ByteArray(1024))
        repository.saveApk(TEST_APP_ID, absolutePath)
        stateCenter.updateDownload(TEST_APP_ID, DownloadStatus.COMPLETED, 100, localApkPath = absolutePath)
        repository.saveDownloadTask(DownloadTaskRecord(taskId = "download-$TEST_APP_ID", appId = TEST_APP_ID,
            status = DownloadStatus.COMPLETED, progress = 100, targetFilePath = absolutePath,
            downloadedBytes = length(), totalBytes = length(), createdAt = 1, updatedAt = 1))
    }

    private fun createDownloadManager() = com.xzq.appstore.domain.download.DefaultDownloadManager(
        repository, stateCenter, AllowAllPolicyCenter(),
        object : com.xzq.appstore.core.downloader.FileDownloader {
            override suspend fun download(request: com.xzq.appstore.core.downloader.DownloadRequest,
                control: com.xzq.appstore.core.downloader.DownloadExecutionControl,
                onEvent: suspend (com.xzq.appstore.core.downloader.DownloadEvent) -> Unit) = error("No transfer expected")
        }, QuietLogger(), QuietTracker(), dispatcher = kotlinx.coroutines.Dispatchers.Unconfined)

    @Test
    fun `clearFailed 本地APK无效时复位下载和安装状态`() = runBlocking {
        stateCenter.updateInstall(TEST_APP_ID, InstallStatus.FAILED, errorMessage = "安装失败", errorCode = "UNKNOWN")

        val manager = createManager()
        manager.clearFailed(TEST_APP_ID)

        val state = stateCenter.snapshot(TEST_APP_ID)
        assertEquals(InstallStatus.NOT_INSTALLED, state.installStatus)
        assertEquals(DownloadStatus.IDLE, state.downloadStatus)
        assertNull(state.errorMessage)
    }

    @Test(expected = IllegalArgumentException::class)
    fun `install 空白 appId 抛异常`() = runBlocking {
        val manager = createManager()
        manager.install("")
        Unit
    }

    @Test(expected = IllegalArgumentException::class)
    fun `clearFailed 空白 appId 抛异常`() = runBlocking {
        val manager = createManager()
        manager.clearFailed("")
    }

    private companion object {
        const val TEST_APP_ID = "test.app"
        const val TEST_VERSION_CODE = 100L
        const val TEST_SIGNER = "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa"
    }

    private class AllowAllPolicyCenter : PolicyCenter {
        /** 测试策略流。 */
        private val settingsFlow = MutableStateFlow(PolicySettings())
        override fun canDownload(appId: String) = PolicyResult(true)
        override fun canInstall(appId: String) = PolicyResult(true)
        override fun canUpgrade(appId: String) = PolicyResult(true)
        override fun observeSettings() = settingsFlow
        override fun getSettings() = settingsFlow.value
        override fun getStoredSettings() = settingsFlow.value
        override fun updateSettings(settings: PolicySettings) {
            settingsFlow.value = settings
        }
    }

    private class DenyAllPolicyCenter : PolicyCenter {
        /** 测试策略流。 */
        private val settingsFlow = MutableStateFlow(PolicySettings())
        override fun canDownload(appId: String) = PolicyResult(false, "禁止下载")
        override fun canInstall(appId: String) = PolicyResult(false, "禁止安装")
        override fun canUpgrade(appId: String) = PolicyResult(false, "禁止升级")
        override fun observeSettings() = settingsFlow
        override fun getSettings() = settingsFlow.value
        override fun getStoredSettings() = settingsFlow.value
        override fun updateSettings(settings: PolicySettings) {
            settingsFlow.value = settings
        }
    }

    private class QuietLogger : AppLogger() {
        override fun d(tag: String, message: String) = Unit
        override fun w(tag: String, message: String, throwable: Throwable?) = Unit
    }

    private class QuietTracker : EventTracker() {
        override fun track(event: String) = Unit
    }

    private enum class InstallScenario { SUCCESS, APK_INVALID, APK_TRUST_FAILURE, GENERIC_FAILURE, SESSION_ERROR }

    private class ControllablePackageInstaller : PackageInstaller {
        var scenario: InstallScenario = InstallScenario.SUCCESS
        var capturedRequest: InstallRequest? = null

        override suspend fun install(request: InstallRequest, onEvent: suspend (InstallEvent) -> Unit) {
            capturedRequest = request
            when (scenario) {
                InstallScenario.SUCCESS -> {
                    onEvent(InstallEvent.Waiting)
                    onEvent(InstallEvent.SessionCreated(1))
                    onEvent(InstallEvent.PendingUserAction(1, "确认安装"))
                    onEvent(InstallEvent.Installing)
                    onEvent(InstallEvent.Progress(1, 50))
                    onEvent(InstallEvent.Success("1.0.0"))
                }

                InstallScenario.APK_INVALID -> {
                    onEvent(InstallEvent.Waiting)
                    onEvent(InstallEvent.Failed(InstallFailureCode.APK_INVALID, "APK 无效"))
                }

                InstallScenario.APK_TRUST_FAILURE -> {
                    onEvent(InstallEvent.Waiting)
                    onEvent(InstallEvent.Failed(InstallFailureCode.APK_SIGNER_MISMATCH, InstallFailureCode.APK_SIGNER_MISMATCH.displayText))
                }

                InstallScenario.GENERIC_FAILURE -> {
                    onEvent(InstallEvent.Waiting)
                    onEvent(InstallEvent.SessionCreated(1))
                    onEvent(InstallEvent.Failed(InstallFailureCode.SESSION_COMMIT_FAILED, "提交失败"))
                }

                InstallScenario.SESSION_ERROR -> {
                    onEvent(InstallEvent.Waiting)
                    onEvent(InstallEvent.Failed(InstallFailureCode.SESSION_CREATE_FAILED, "会话创建失败"))
                }
            }
        }
    }

    private class FakeInstallRepository(private val workDir: File) : AppRepository {
        private val apkPaths = mutableMapOf<String, String>()
        private val stagedVersions = mutableMapOf<String, String>()
        private val tasks = mutableMapOf<String, DownloadTaskRecord>()
        val installedApps = mutableSetOf<String>()
        val taskRemoved = mutableSetOf<String>()
        var supportedPlatforms: Set<AppPlatform> = setOf(AppPlatform.ANDROID)
        var detailFailure: Exception? = null
        var markFailure: Exception? = null
        var cleanupFailure: Exception? = null
        var removeTaskFailure: Exception? = null

        fun saveApk(appId: String, path: String) {
            apkPaths[appId] = path
        }

        fun getApk(appId: String): String? = apkPaths[appId]
        fun stageUpgradeVersion(appId: String, version: String) {
            stagedVersions[appId] = version
        }

        override suspend fun getHomeApps() = emptyList<AppInfo>()
        override suspend fun getAppDetail(appId: String): AppDetail {
            detailFailure?.let { throw it }
            return AppDetail(
            appId = appId,
            packageName = "com.nio.test",
            supportedPlatforms = supportedPlatforms,
            name = "Test App",
            description = "test",
            versionName = "1.0.0",
            versionCode = TEST_VERSION_CODE,
            signerCertificateSha256 = listOf(TEST_SIGNER),
            apkUrl = "https://example.com/test.apk",
        )
        }

        override suspend fun getInstalledApps() = emptyList<InstalledApp>()
        override suspend fun markInstalled(appId: String) {
            markFailure?.let { throw it }
            installedApps.add(appId)
        }

        override suspend fun saveDownloadedApk(appId: String, apkPath: String) {
            apkPaths[appId] = apkPath
        }

        override suspend fun getDownloadedApk(appId: String) = apkPaths[appId]
        override suspend fun clearDownloadedApk(appId: String) {
            cleanupFailure?.let { throw it }
            apkPaths[appId]?.let { File(it).delete() }
            apkPaths.remove(appId)
        }

        override suspend fun getUpgradeInfo(appId: String) = UpgradeInfo(appId = appId, latestVersion = "2.0.0", hasUpgrade = true)

        override suspend fun stageUpgrade(appId: String, versionName: String) {
            stagedVersions[appId] = versionName
        }

        override suspend fun peekStagedUpgradeVersion(appId: String) = stagedVersions[appId]

        override suspend fun clearStagedUpgrade(appId: String) {
            stagedVersions.remove(appId)
        }
        override suspend fun saveDownloadTask(record: DownloadTaskRecord) { tasks[record.appId] = record }
        override suspend fun getDownloadTask(appId: String) = tasks[appId]
        override suspend fun getAllDownloadTasks() = tasks.values.toList()
        override suspend fun removeDownloadTask(appId: String) {
            removeTaskFailure?.let { throw it }
            tasks.remove(appId)
            taskRemoved.add(appId)
        }

        override suspend fun getOrCreateDownloadFile(appId: String): File {
            return File(workDir, "downloads/$appId.apk").apply { parentFile?.mkdirs() }
        }

        override suspend fun getDownloadPreferences() = DownloadPreferences()
        override suspend fun saveDownloadPreferences(preferences: DownloadPreferences) = Unit
        override fun getPolicySettings() = PolicySettings()
        override fun openApp(packageName: String) = false
    }
}
