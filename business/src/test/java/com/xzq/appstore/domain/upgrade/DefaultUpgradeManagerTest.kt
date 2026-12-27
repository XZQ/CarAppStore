package com.xzq.appstore.domain.upgrade

import com.xzq.appstore.core.downloader.DownloadEvent
import com.xzq.appstore.core.downloader.DownloadExecutionControl
import com.xzq.appstore.core.downloader.DownloadRemoteMeta
import com.xzq.appstore.core.downloader.DownloadRequest
import com.xzq.appstore.core.downloader.DownloadStopReason
import com.xzq.appstore.core.downloader.FileDownloader
import com.xzq.appstore.core.installer.InstallEvent
import com.xzq.appstore.core.installer.InstallRequest
import com.xzq.appstore.core.installer.PackageInstaller
import com.xzq.appstore.core.installer.ApkIdentity
import com.xzq.appstore.core.installer.ApkIdentityValidator
import com.xzq.appstore.core.installer.ApkVerifier
import com.xzq.appstore.core.installer.ApkVerificationPolicy
import com.xzq.appstore.core.installer.ExpectedApkIdentity
import com.xzq.appstore.core.logger.AppLogger
import com.xzq.appstore.core.tracker.EventTracker
import com.xzq.appstore.data.model.AppDetail
import com.xzq.appstore.data.model.AppInfo
import com.xzq.appstore.data.model.AppPlatform
import com.xzq.appstore.data.model.DownloadPreferences
import com.xzq.appstore.data.model.DownloadTaskRecord
import com.xzq.appstore.data.model.InstalledApp
import com.xzq.appstore.data.model.PolicySettings
import com.xzq.appstore.data.model.UpgradeInfo
import com.xzq.appstore.data.repository.AppRepository
import com.xzq.appstore.domain.download.DefaultDownloadManager
import com.xzq.appstore.domain.install.DefaultInstallManager
import com.xzq.appstore.domain.install.InstallManager
import com.xzq.appstore.domain.policy.PolicyCenter
import com.xzq.appstore.domain.policy.PolicyResult
import com.xzq.appstore.domain.state.DefaultStateCenter
import com.xzq.appstore.data.model.DownloadStatus
import com.xzq.appstore.data.model.InstallStatus
import com.xzq.appstore.data.model.UpgradeStatus
import com.xzq.appstore.domain.text.BusinessText
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import java.io.File
import java.nio.file.Files

class DefaultUpgradeManagerTest {
    @Test
    fun `canceled upgrade becomes retryable and releases per app execution`() = runBlocking {
        stateCenter.syncInstalled(TEST_APP_ID, "1.0.0", 1L)
        val enteredDownload = CompletableDeferred<Unit>()
        val finishDownload = CompletableDeferred<Unit>()
        val manager = createManager(fileDownloader = object : FileDownloader {
            override suspend fun download(request: DownloadRequest, control: DownloadExecutionControl, onEvent: suspend (DownloadEvent) -> Unit) {
                onEvent(DownloadEvent.Running(0L, 1024L, 0L))
                enteredDownload.complete(Unit)
                finishDownload.await()
                request.targetFile.writeBytes(ByteArray(1024))
                onEvent(DownloadEvent.Completed(request.targetFile, 1024L))
            }
        }, pollIntervalMs = 1L)
        val operation = launch { manager.startUpgrade(TEST_APP_ID) }
        withTimeout(2_000L) { enteredDownload.await() }
        operation.cancelAndJoin()
        assertEquals(UpgradeStatus.FAILED, stateCenter.snapshot(TEST_APP_ID).upgradeStatus)
        assertEquals(BusinessText.UPGRADE_INTERRUPTED, stateCenter.snapshot(TEST_APP_ID).errorMessage)
        finishDownload.complete(Unit)
        withTimeout(2_000L) { manager.startUpgrade(TEST_APP_ID) }
        assertEquals(UpgradeStatus.NONE, stateCenter.snapshot(TEST_APP_ID).upgradeStatus)
    }

    @Test
    fun `下载阶段策略失效时升级立即收敛并带出原因`() = runBlocking {
        stateCenter.syncInstalled(TEST_APP_ID, "1.0.0", 1L)
        val enteredDownload = CompletableDeferred<Unit>()
        val finishDownload = CompletableDeferred<Unit>()
        val policyCenter = ToggleablePolicyCenter()
        val manager = createManager(policyCenter = policyCenter, fileDownloader = object : FileDownloader {
            override suspend fun download(request: DownloadRequest, control: DownloadExecutionControl, onEvent: suspend (DownloadEvent) -> Unit) {
                onEvent(DownloadEvent.Running(0L, 1024L, 0L))
                enteredDownload.complete(Unit)
                finishDownload.await()
                request.targetFile.writeBytes(ByteArray(1024))
                onEvent(DownloadEvent.Completed(request.targetFile, 1024L))
            }
        }, pollIntervalMs = 1L)
        val operation = launch { manager.startUpgrade(TEST_APP_ID) }
        withTimeout(2_000L) { enteredDownload.await() }
        policyCenter.downloadAllowed = false
        withTimeout(2_000L) { operation.join() }
        val state = stateCenter.snapshot(TEST_APP_ID)
        assertEquals(UpgradeStatus.FAILED, state.upgradeStatus)
        assertEquals("POLICY_BLOCKED", state.errorCode)
        assertEquals(BusinessText.upgradeRestricted(PolicyResult(false, "行车中禁止下载").reason), state.errorMessage)
        finishDownload.complete(Unit)
        Unit
    }

    @Test
    fun `下载完成后策略不再允许安装时不会启动安装器`() = runBlocking {
        stateCenter.syncInstalled(TEST_APP_ID, "1.0.0", 1L)
        var installCalls = 0
        val policyCenter = ToggleablePolicyCenter().apply { installAllowed = false }
        val manager = createManager(policyCenter = policyCenter, packageInstaller = object : PackageInstaller {
            override suspend fun install(request: InstallRequest, onEvent: suspend (InstallEvent) -> Unit) {
                installCalls++
            }
        }, pollIntervalMs = 1L)
        manager.startUpgrade(TEST_APP_ID)
        assertEquals(0, installCalls)
        val state = stateCenter.snapshot(TEST_APP_ID)
        assertEquals(UpgradeStatus.FAILED, state.upgradeStatus)
        assertEquals("POLICY_BLOCKED", state.errorCode)
    }

    @Test
    fun `安装器在进入会话前被策略拦截时升级按策略拦截收敛并保留原因`() = runBlocking {
        stateCenter.syncInstalled(TEST_APP_ID, "1.0.0", 1L)
        val policyCenter = object : AllowAllPolicyCenter() {
            var canInstallCalls = 0
            override fun canInstall(appId: String): PolicyResult {
                canInstallCalls += 1
                // 第 1 次是升级编排进入安装前的校验，第 2 次是安装器自己的校验：只有后者被拦截，
                // 模拟两次校验之间车况刚好变化。
                return if (canInstallCalls == 2) PolicyResult(false, "当前非驻车状态") else PolicyResult(true)
            }
        }
        val manager = createManager(policyCenter = policyCenter, packageInstaller = object : PackageInstaller {
            override suspend fun install(request: InstallRequest, onEvent: suspend (InstallEvent) -> Unit) = Unit
        }, pollIntervalMs = 1L)

        manager.startUpgrade(TEST_APP_ID)

        val state = stateCenter.snapshot(TEST_APP_ID)
        assertEquals(UpgradeStatus.FAILED, state.upgradeStatus)
        assertEquals("POLICY_BLOCKED", state.errorCode)
        assertEquals("安装受限：当前非驻车状态", state.errorMessage)
    }

    @Test
    fun `等待安装阶段按节流周期复查策略，策略失效时收敛为 POLICY_BLOCKED`() = runBlocking {
        stateCenter.syncInstalled(TEST_APP_ID, "1.0.0", 1L)
        repository.saveApk(TEST_APP_ID, File(workDir, "cached.apk").apply { writeBytes(byteArrayOf(1)) }.absolutePath)
        val policyCenter = ToggleablePolicyCenter()
        val manager = createManager(
            policyCenter = policyCenter,
            apkVerifier = targetVerifier(2L),
            installManagerOverride = object : InstallManager {
                override suspend fun install(appId: String): Boolean {
                    stateCenter.updateInstall(appId, InstallStatus.PENDING_USER_ACTION)
                    policyCenter.installAllowed = false
                    return true
                }

                override suspend fun clearFailed(appId: String) = Unit
            },
            pollIntervalMs = 1L,
        )

        withTimeout(2_000L) { manager.startUpgrade(TEST_APP_ID) }

        val state = stateCenter.snapshot(TEST_APP_ID)
        assertEquals(UpgradeStatus.FAILED, state.upgradeStatus)
        assertEquals("POLICY_BLOCKED", state.errorCode)
    }

    @Test
    fun `duplicate cached upgrade does not treat the old installed version as success`() = runBlocking {
        stateCenter.syncInstalled(TEST_APP_ID, "1.0.0", 1L)
        repository.saveApk(TEST_APP_ID, File(workDir, "cached.apk").apply { writeBytes(byteArrayOf(1)) }.absolutePath)
        val enteredInstall = CompletableDeferred<Unit>()
        val finishInstall = CompletableDeferred<Unit>()
        var installCalls = 0
        val manager = createManager(apkVerifier = targetVerifier(2L), packageInstaller = object : PackageInstaller {
            override suspend fun install(request: InstallRequest, onEvent: suspend (InstallEvent) -> Unit) {
                installCalls++
                enteredInstall.complete(Unit)
                finishInstall.await()
                onEvent(InstallEvent.Success("2.0.0", 2L))
            }
        }, pollIntervalMs = 1L)
        val operation = launch { manager.startUpgrade(TEST_APP_ID) }
        withTimeout(2_000L) { enteredInstall.await() }
        manager.startUpgrade(TEST_APP_ID)
        assertEquals(1, installCalls)
        assertEquals(UpgradeStatus.UPGRADING, stateCenter.snapshot(TEST_APP_ID).upgradeStatus)
        finishInstall.complete(Unit)
        withTimeout(2_000L) { operation.join() }
        assertEquals(UpgradeStatus.NONE, stateCenter.snapshot(TEST_APP_ID).upgradeStatus)
    }

    @Test
    fun `unchanged installed version is not accepted as upgraded`() = runBlocking {
        stateCenter.syncInstalled(TEST_APP_ID, "1.0.0", 1L)
        repository.saveApk(TEST_APP_ID, File(workDir, "cached.apk").apply { writeBytes(byteArrayOf(1)) }.absolutePath)
        createManager(apkVerifier = targetVerifier(2L), packageInstaller = object : PackageInstaller {
            override suspend fun install(request: InstallRequest, onEvent: suspend (InstallEvent) -> Unit) = Unit
        }, waitTimeoutMs = 20L, pollIntervalMs = 1L).startUpgrade(TEST_APP_ID)
        assertEquals(UpgradeStatus.FAILED, stateCenter.snapshot(TEST_APP_ID).upgradeStatus)
        assertEquals(BusinessText.UPGRADE_INSTALL_TIMEOUT, stateCenter.snapshot(TEST_APP_ID).errorMessage)
    }

    @Test
    fun `upgrade staging exception ends waiting state and can be retried`() = runBlocking {
        stateCenter.syncInstalled(TEST_APP_ID, "1.0.0", 1L)
        repository.stageFailure = java.io.IOException("store unavailable")
        val manager = createManager(pollIntervalMs = 1L)
        manager.startUpgrade(TEST_APP_ID)
        assertEquals(UpgradeStatus.FAILED, stateCenter.snapshot(TEST_APP_ID).upgradeStatus)
        repository.stageFailure = null
        withTimeout(2_000L) { manager.startUpgrade(TEST_APP_ID) }
        assertEquals(UpgradeStatus.NONE, stateCenter.snapshot(TEST_APP_ID).upgradeStatus)
    }

    @Test
    fun `exception after upgrade enters running state becomes failure and releases execution`() = runBlocking {
        stateCenter.syncInstalled(TEST_APP_ID, "1.0.0", 1L)
        repository.saveApk(TEST_APP_ID, File(workDir, "cached.apk").apply { writeBytes(byteArrayOf(1)) }.absolutePath)
        var failInstall = true
        val manager = createManager(apkVerifier = targetVerifier(2L), installManagerOverride = object : InstallManager {
            override suspend fun install(appId: String): Boolean {
                if (failInstall) throw java.io.IOException("installer unavailable")
                stateCenter.updateInstall(appId, InstallStatus.INSTALLED, versionName = "2.0.0", versionCode = 2L)
                return true
            }
            override suspend fun clearFailed(appId: String) = Unit
        }, pollIntervalMs = 1L)
        manager.startUpgrade(TEST_APP_ID)
        assertEquals(UpgradeStatus.FAILED, stateCenter.snapshot(TEST_APP_ID).upgradeStatus)
        assertEquals("UPGRADE_FAILED", stateCenter.snapshot(TEST_APP_ID).errorCode)
        failInstall = false
        withTimeout(2_000L) { manager.startUpgrade(TEST_APP_ID) }
        assertEquals(UpgradeStatus.NONE, stateCenter.snapshot(TEST_APP_ID).upgradeStatus)
    }

    @Test
    fun `busy artifact lock converges upgrade immediately instead of waiting for install timeout`() = runBlocking {
        stateCenter.syncInstalled(TEST_APP_ID, "1.0.0", 1L)
        val apkFile = File(workDir, "test.apk").apply { writeBytes(ByteArray(1024)) }
        repository.saveApk(TEST_APP_ID, apkFile.absolutePath)
        val manager = createManager(installManagerOverride = object : InstallManager {
            override suspend fun install(appId: String): Boolean {
                // 模拟产物锁被下载命令短暂占用：安装未执行。
                return false
            }
            override suspend fun clearFailed(appId: String) = Unit
        }, pollIntervalMs = 1L)

        // 若升级未快速收敛，这里会等到 30 分钟安装超时才知道结果。
        withTimeout(2_000L) { manager.startUpgrade(TEST_APP_ID) }

        val state = stateCenter.snapshot(TEST_APP_ID)
        assertEquals(UpgradeStatus.FAILED, state.upgradeStatus)
        assertEquals(BusinessText.UPGRADE_INSTALL_BUSY, state.errorMessage)
        // 收敛为失败后 staged 目标版本必须被清理，不能污染下一次普通安装。
        assertNull(repository.stagedVersion)
    }

    @Test
    fun `cancellation after successful installation preserves installed upgrade`() = runBlocking {
        stateCenter.syncInstalled(TEST_APP_ID, "1.0.0", 1L)
        repository.saveApk(TEST_APP_ID, File(workDir, "cached.apk").apply { writeBytes(byteArrayOf(1)) }.absolutePath)
        val manager = createManager(apkVerifier = targetVerifier(2L), packageInstaller = object : PackageInstaller {
            override suspend fun install(request: InstallRequest, onEvent: suspend (InstallEvent) -> Unit) {
                onEvent(InstallEvent.Success("2.0.0", 2L))
                throw CancellationException("caller closed")
            }
        })
        try {
            manager.startUpgrade(TEST_APP_ID)
            fail("Cancellation must propagate")
        } catch (_: CancellationException) {
            assertEquals(UpgradeStatus.NONE, stateCenter.snapshot(TEST_APP_ID).upgradeStatus)
            assertEquals(2L, stateCenter.snapshot(TEST_APP_ID).installedVersionCode)
        }
    }
    @Test
    fun `same display version with higher numeric code is an update`() = runBlocking {
        stateCenter.syncInstalled(TEST_APP_ID, "2.0.0", 1L)
        assertEquals(true, createManager().checkUpgrade(TEST_APP_ID))
    }

    @Test
    fun `newer looking display version cannot downgrade numeric code`() = runBlocking {
        stateCenter.syncInstalled(TEST_APP_ID, "1.0.0-beta", 3L)
        assertEquals(false, createManager().checkUpgrade(TEST_APP_ID))
    }
    @Test
    fun `verified cached target upgrades offline without starting downloader`() = runBlocking {
        stateCenter.syncInstalled(TEST_APP_ID, "1.0.0", 1L)
        val apk = File(workDir, "cached.apk").apply { writeBytes(byteArrayOf(1, 2, 3)) }
        repository.saveApk(TEST_APP_ID, apk.absolutePath)
        val manager = createManager(policyCenter = OfflinePolicyCenter(), apkVerifier = targetVerifier(2L),
            fileDownloader = object : FileDownloader {
                override suspend fun download(request: DownloadRequest, control: DownloadExecutionControl, onEvent: suspend (DownloadEvent) -> Unit) {
                    fail("Verified cache must not start a download")
                }
            })
        manager.startUpgrade(TEST_APP_ID)
        assertEquals(UpgradeStatus.NONE, stateCenter.snapshot(TEST_APP_ID).upgradeStatus)
        assertEquals(InstallStatus.INSTALLED, stateCenter.snapshot(TEST_APP_ID).installStatus)
    }

    @Test
    fun `older cached version cannot bypass offline download policy`() = runBlocking {
        stateCenter.syncInstalled(TEST_APP_ID, "1.0.0", 1L)
        repository.saveApk(TEST_APP_ID, File(workDir, "old.apk").apply { writeBytes(byteArrayOf(1)) }.absolutePath)
        createManager(policyCenter = OfflinePolicyCenter(), apkVerifier = targetVerifier(1L)).startUpgrade(TEST_APP_ID)
        assertEquals(UpgradeStatus.FAILED, stateCenter.snapshot(TEST_APP_ID).upgradeStatus)
        assertEquals(InstallStatus.INSTALLED, stateCenter.snapshot(TEST_APP_ID).installStatus)
        assertEquals("1.0.0", stateCenter.snapshot(TEST_APP_ID).installedVersion)
    }

    @Test
    fun `corrupt cached payload cannot bypass offline download policy`() = runBlocking {
        stateCenter.syncInstalled(TEST_APP_ID, "1.0.0", 1L)
        repository.checksumValue = "0".repeat(64)
        repository.saveApk(TEST_APP_ID, File(workDir, "corrupt.apk").apply { writeBytes(byteArrayOf(1)) }.absolutePath)
        createManager(policyCenter = OfflinePolicyCenter(), apkVerifier = targetVerifier(2L)).startUpgrade(TEST_APP_ID)
        assertEquals(UpgradeStatus.FAILED, stateCenter.snapshot(TEST_APP_ID).upgradeStatus)
        assertEquals(null, repository.stagedVersion)
    }

    private fun targetVerifier(versionCode: Long) = object : ApkVerifier {
        override fun verify(apkFile: File, expected: ExpectedApkIdentity, policy: ApkVerificationPolicy) =
            ApkIdentityValidator.validate(ApkIdentity(expected.packageName, versionCode, "2.0.0", setOf("test-signer")), expected, policy)
    }

    private lateinit var workDir: File
    private lateinit var stateCenter: DefaultStateCenter
    private lateinit var repository: FakeUpgradeRepository

    @Before
    fun setUp() {
        workDir = Files.createTempDirectory("upgrade-manager-test").toFile()
        stateCenter = DefaultStateCenter()
        repository = FakeUpgradeRepository(workDir)
    }

    @Test
    fun `checkUpgrade 无已安装版本时返回 false`() = runBlocking {
        val manager = createManager()
        val result = manager.checkUpgrade(TEST_APP_ID)
        assertEquals(false, result)
        assertEquals(UpgradeStatus.NONE, stateCenter.snapshot(TEST_APP_ID).upgradeStatus)
    }

    @Test
    fun `checkUpgrade 有新版本时返回 true 并标记 AVAILABLE`() = runBlocking {
        stateCenter.syncInstalled(TEST_APP_ID, "1.0.0", 1L)
        val manager = createManager()
        val result = manager.checkUpgrade(TEST_APP_ID)
        assertEquals(true, result)
        assertEquals(UpgradeStatus.AVAILABLE, stateCenter.snapshot(TEST_APP_ID).upgradeStatus)
    }

    @Test
    fun `checkUpgrade ignores updates for other platforms`() = runBlocking {
        repository.supportedPlatforms = setOf(AppPlatform.IOS)
        stateCenter.syncInstalled(TEST_APP_ID, "1.0.0", 1L)

        val result = createManager().checkUpgrade(TEST_APP_ID)

        assertEquals(false, result)
        assertEquals(UpgradeStatus.NONE, stateCenter.snapshot(TEST_APP_ID).upgradeStatus)
    }

    @Test
    fun `checkUpgrade 版本相同时返回 false`() = runBlocking {
        stateCenter.syncInstalled(TEST_APP_ID, "2.0.0", 2L)
        val manager = createManager()
        val result = manager.checkUpgrade(TEST_APP_ID)
        assertEquals(false, result)
        assertEquals(UpgradeStatus.NONE, stateCenter.snapshot(TEST_APP_ID).upgradeStatus)
    }

    @Test
    fun `startUpgrade 策略拦截时直接标记升级失败`() = runBlocking {
        val manager = createManager(policyCenter = DenyAllPolicyCenter())
        manager.startUpgrade(TEST_APP_ID)
        assertEquals(UpgradeStatus.FAILED, stateCenter.snapshot(TEST_APP_ID).upgradeStatus)
    }

    @Test
    fun `startUpgrade blocks updates for other platforms`() = runBlocking {
        repository.supportedPlatforms = setOf(AppPlatform.WINDOWS)
        stateCenter.syncInstalled(TEST_APP_ID, "1.0.0", 1L)

        createManager().startUpgrade(TEST_APP_ID)

        assertEquals(UpgradeStatus.FAILED, stateCenter.snapshot(TEST_APP_ID).upgradeStatus)
        assertEquals(BusinessText.STATUS_PLATFORM_UNSUPPORTED, stateCenter.snapshot(TEST_APP_ID).errorMessage)
    }

    @Test
    fun `startUpgrade 版本无升级时标记 NONE`() = runBlocking {
        stateCenter.syncInstalled(TEST_APP_ID, "2.0.0", 2L)
        val manager = createManager()
        manager.startUpgrade(TEST_APP_ID)
        assertEquals(UpgradeStatus.NONE, stateCenter.snapshot(TEST_APP_ID).upgradeStatus)
    }

    @Test
    fun `下载失败后清理暂存的升级目标版本`() = runBlocking {
        stateCenter.syncInstalled(TEST_APP_ID, "1.0.0", 1L)
        val manager = createManager(fileDownloader = object : FileDownloader {
            override suspend fun download(request: DownloadRequest, control: DownloadExecutionControl, onEvent: suspend (DownloadEvent) -> Unit) {
                onEvent(DownloadEvent.Failed(com.xzq.appstore.core.downloader.DownloadFailureCode.NETWORK_TIMEOUT, "boom"))
            }
        }, pollIntervalMs = 1L)

        manager.startUpgrade(TEST_APP_ID)

        assertEquals(UpgradeStatus.FAILED, stateCenter.snapshot(TEST_APP_ID).upgradeStatus)
        assertEquals("2.0.0", repository.lastStagedVersion)
        assertNull("升级收敛后必须清理目标版本", repository.stagedVersion)
    }

    @Test
    fun `startUpgrade 成功完成下载和安装后升级状态回到 NONE`() = runBlocking {
        stateCenter.syncInstalled(TEST_APP_ID, "1.0.0", 1L)
        val apkFile = File(workDir, "test.apk").apply { writeBytes(ByteArray(1024)) }
        repository.saveApk(TEST_APP_ID, apkFile.absolutePath)

        val manager = createManager()
        manager.startUpgrade(TEST_APP_ID)

        val state = stateCenter.snapshot(TEST_APP_ID)
        assertEquals(InstallStatus.INSTALLED, state.installStatus)
        assertEquals(DownloadStatus.IDLE, state.downloadStatus)
        assertNull(state.localApkPath)
    }

    @Test
    fun `startUpgrade stageUpgrade 记录了目标版本`() = runBlocking {
        stateCenter.syncInstalled(TEST_APP_ID, "1.0.0", 1L)
        val apkFile = File(workDir, "test.apk").apply { writeBytes(ByteArray(1024)) }
        repository.saveApk(TEST_APP_ID, apkFile.absolutePath)

        val manager = createManager()
        manager.startUpgrade(TEST_APP_ID)

        // 目标版本确实写入过，但升级收敛后必须清理，避免污染后续普通安装。
        assertEquals("2.0.0", repository.lastStagedVersion)
        assertNull(repository.stagedVersion)
    }

    @Test
    fun `checkAllUpgrades 返回所有有升级可用的应用`() = runBlocking {
        stateCenter.syncInstalled("app.a", "1.0.0", 1L)
        stateCenter.syncInstalled("app.b", "1.0.0", 1L)
        stateCenter.syncInstalled("app.c", "2.0.0", 2L)
        repository.addInstalledApp("app.a", "App A", "1.0.0")
        repository.addInstalledApp("app.b", "App B", "1.0.0")
        repository.addInstalledApp("app.c", "App C", "2.0.0")

        val manager = createManager()
        val result = manager.checkAllUpgrades()

        assertEquals(listOf("app.a", "app.b"), result)
        assertEquals(UpgradeStatus.AVAILABLE, stateCenter.snapshot("app.a").upgradeStatus)
        assertEquals(UpgradeStatus.AVAILABLE, stateCenter.snapshot("app.b").upgradeStatus)
        assertEquals(UpgradeStatus.NONE, stateCenter.snapshot("app.c").upgradeStatus)
    }

    @Test
    fun `startBatchUpgrade 逐个串行执行升级`() = runBlocking {
        stateCenter.syncInstalled("app.a", "1.0.0", 1L)
        stateCenter.syncInstalled("app.b", "1.0.0", 1L)
        repository.addInstalledApp("app.a", "App A", "1.0.0")
        repository.addInstalledApp("app.b", "App B", "1.0.0")

        val apkA = File(workDir, "app.a.apk").apply { writeBytes(ByteArray(512)) }
        val apkB = File(workDir, "app.b.apk").apply { writeBytes(ByteArray(512)) }
        repository.saveApk("app.a", apkA.absolutePath)
        repository.saveApk("app.b", apkB.absolutePath)

        val manager = createManager()
        manager.startBatchUpgrade(listOf("app.a", "app.b"))

        assertEquals(InstallStatus.INSTALLED, stateCenter.snapshot("app.a").installStatus)
        assertEquals(InstallStatus.INSTALLED, stateCenter.snapshot("app.b").installStatus)
    }

    @Test
    fun `startBatchUpgrade 遇到执行中的同应用任务会跳过并继续后续应用`() = runBlocking {
        stateCenter.syncInstalled("app.a", "1.0.0", 1L)
        stateCenter.syncInstalled("app.b", "1.0.0", 1L)
        repository.addInstalledApp("app.a", "App A", "1.0.0")
        repository.addInstalledApp("app.b", "App B", "1.0.0")
        val enteredDownloadA = CompletableDeferred<Unit>()
        val finishDownloadA = CompletableDeferred<Unit>()
        val manager = createManager(fileDownloader = object : FileDownloader {
            override suspend fun download(request: DownloadRequest, control: DownloadExecutionControl, onEvent: suspend (DownloadEvent) -> Unit) {
                if (request.appId == "app.a") {
                    enteredDownloadA.complete(Unit)
                    finishDownloadA.await()
                }
                request.targetFile.apply { parentFile?.mkdirs(); writeBytes(ByteArray(1024)) }
                onEvent(DownloadEvent.MetaReady(DownloadRemoteMeta(contentLength = 1024L, supportsRange = false)))
                onEvent(DownloadEvent.Running(1024L, 1024L, 128L))
                onEvent(DownloadEvent.Completed(request.targetFile, 1024L))
            }
        }, pollIntervalMs = 1L)
        val singleUpgrade = launch { manager.startUpgrade("app.a") }
        withTimeout(5_000L) { enteredDownloadA.await() }

        val result = manager.startBatchUpgrade(listOf("app.a", "app.b"))

        assertEquals(listOf("app.b"), result.succeeded)
        assertEquals(BusinessText.STATUS_UPGRADING, result.skipped["app.a"])
        assertTrue(result.failed.isEmpty())
        assertEquals(UpgradeStatus.NONE, stateCenter.snapshot("app.b").upgradeStatus)

        finishDownloadA.complete(Unit)
        withTimeout(5_000L) { singleUpgrade.join() }
        assertEquals(UpgradeStatus.NONE, stateCenter.snapshot("app.a").upgradeStatus)
    }

    @Test
    fun `startUpgrade 下载被取消时不会无限等待并标记升级失败`() = runBlocking {
        stateCenter.syncInstalled(TEST_APP_ID, "1.0.0", 1L)
        val manager = createManager(fileDownloader = object : FileDownloader {
            override suspend fun download(request: DownloadRequest, control: DownloadExecutionControl, onEvent: suspend (DownloadEvent) -> Unit) {
                onEvent(DownloadEvent.Stopped(reason = DownloadStopReason.CANCELED, downloadedBytes = 0L, totalBytes = 1024L))
            }
        })

        withTimeout(1_000L) {
            manager.startUpgrade(TEST_APP_ID)
        }

        assertEquals(DownloadStatus.CANCELED, stateCenter.snapshot(TEST_APP_ID).downloadStatus)
        assertEquals(UpgradeStatus.FAILED, stateCenter.snapshot(TEST_APP_ID).upgradeStatus)
    }

    @Test
    fun `startUpgrade 下载长期未完成时标记下载超时`() = runBlocking {
        stateCenter.syncInstalled(TEST_APP_ID, "1.0.0", 1L)
        val manager = createManager(
            fileDownloader = object : FileDownloader {
                override suspend fun download(request: DownloadRequest, control: DownloadExecutionControl, onEvent: suspend (DownloadEvent) -> Unit) = Unit
            },
            waitTimeoutMs = 20L,
            pollIntervalMs = 1L,
        )

        manager.startUpgrade(TEST_APP_ID)

        assertEquals(BusinessText.UPGRADE_DOWNLOAD_TIMEOUT, stateCenter.snapshot(TEST_APP_ID).errorMessage)
    }

    @Test
    fun `startUpgrade 安装长期未完成时标记安装超时`() = runBlocking {
        stateCenter.syncInstalled(TEST_APP_ID, "1.0.0", 1L)
        val manager = createManager(
            packageInstaller = object : PackageInstaller {
                override suspend fun install(request: InstallRequest, onEvent: suspend (InstallEvent) -> Unit) {
                    onEvent(InstallEvent.Waiting)
                }
            },
            // 同一超时同时作用于下载与安装两阶段：下载假件虽瞬间完成，但跑在真实 IO 调度器上，
            // 20ms 在并行测试的调度抖动下会让下载阶段先超时（误报下载超时）。放宽到 1s 保证下载
            // 阶段可靠完成，安装阶段因永不完成仍会在超时后收敛；测试耗时约等于该超时。
            waitTimeoutMs = 1_000L,
            pollIntervalMs = 1L,
        )

        manager.startUpgrade(TEST_APP_ID)

        assertEquals(BusinessText.UPGRADE_INSTALL_TIMEOUT, stateCenter.snapshot(TEST_APP_ID).errorMessage)
    }

    @Test(expected = IllegalArgumentException::class)
    fun `checkUpgrade 空白 appId 抛异常`() {
        runBlocking {
            val manager = createManager()
            manager.checkUpgrade("")
        }
    }

    @Test(expected = IllegalArgumentException::class)
    fun `startUpgrade 空白 appId 抛异常`() {
        runBlocking {
            val manager = createManager()
            manager.startUpgrade("")
        }
    }

    @Test(expected = IllegalArgumentException::class)
    fun `startBatchUpgrade 空列表抛异常`() {
        runBlocking {
            val manager = createManager()
            manager.startBatchUpgrade(emptyList())
        }
    }

    private fun createManager(
        policyCenter: PolicyCenter = AllowAllPolicyCenter(),
        fileDownloader: FileDownloader? = null,
        packageInstaller: PackageInstaller? = null,
        pollIntervalMs: Long = 200L,
        waitTimeoutMs: Long = 30L * 60L * 1000L,
        apkVerifier: ApkVerifier? = null,
        installManagerOverride: InstallManager? = null,
    ): DefaultUpgradeManager {
        File(workDir, "test.apk").apply { parentFile?.mkdirs() }
        val effectivePackageInstaller = packageInstaller ?: object : PackageInstaller {
            override suspend fun install(request: InstallRequest, onEvent: suspend (InstallEvent) -> Unit) {
                onEvent(InstallEvent.Waiting)
                onEvent(InstallEvent.SessionCreated(1))
                onEvent(InstallEvent.Installing)
                onEvent(InstallEvent.Success("2.0.0", request.targetVersionCode))
            }
        }

        val effectiveFileDownloader = fileDownloader ?: object : FileDownloader {
            override suspend fun download(request: DownloadRequest, control: DownloadExecutionControl, onEvent: suspend (DownloadEvent) -> Unit) {
                request.targetFile.apply { parentFile?.mkdirs(); writeBytes(ByteArray(1024)) }
                onEvent(DownloadEvent.MetaReady(DownloadRemoteMeta(contentLength = 1024L, supportsRange = false)))
                onEvent(DownloadEvent.Running(1024L, 1024L, 128L))
                onEvent(DownloadEvent.Completed(request.targetFile, 1024L))
            }
        }

        val downloadManager = DefaultDownloadManager(
            repository = repository,
            stateCenter = stateCenter,
            policyCenter = policyCenter,
            fileDownloader = effectiveFileDownloader,
            logger = QuietLogger(),
            tracker = QuietTracker(),
        )

        val installManager = DefaultInstallManager(
            repository = repository,
            stateCenter = stateCenter,
            policyCenter = policyCenter,
            packageInstaller = effectivePackageInstaller,
            logger = QuietLogger(),
            tracker = QuietTracker(),
        )

        return DefaultUpgradeManager(
            repository = repository,
            stateCenter = stateCenter,
            policyCenter = policyCenter,
            downloadManager = downloadManager,
            installManager = installManagerOverride ?: installManager,
            logger = QuietLogger(),
            tracker = QuietTracker(),
            pollIntervalMs = pollIntervalMs,
            waitTimeoutMs = waitTimeoutMs,
            apkVerifier = apkVerifier,
        )
    }

    private companion object {
        const val TEST_APP_ID = "test.app"
    }

    private open class AllowAllPolicyCenter : PolicyCenter {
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

    /** 运行中可切换放行结果的策略中心，用于模拟行车 / 低存储等环境变化。 */
    private class ToggleablePolicyCenter : AllowAllPolicyCenter() {
        @Volatile var downloadAllowed: Boolean = true
        @Volatile var installAllowed: Boolean = true

        override fun canDownload(appId: String) =
            if (downloadAllowed) PolicyResult(true) else PolicyResult(false, "行车中禁止下载")

        override fun canInstall(appId: String) =
            if (installAllowed) PolicyResult(true) else PolicyResult(false, "请先驻车再安装")

        override fun canUpgrade(appId: String, apkAlreadyDownloaded: Boolean) =
            if (apkAlreadyDownloaded) canInstall(appId) else canDownload(appId)
    }

    private class OfflinePolicyCenter : AllowAllPolicyCenter() {
        override fun canDownload(appId: String) = PolicyResult(false, "Wi-Fi unavailable")
        override fun canUpgrade(appId: String) = canDownload(appId)
    }

    private class DenyAllPolicyCenter : PolicyCenter {
        /** 测试策略流。 */
        private val settingsFlow = MutableStateFlow(PolicySettings())
        override fun canDownload(appId: String) = PolicyResult(false, "禁止")
        override fun canInstall(appId: String) = PolicyResult(false, "禁止")
        override fun canUpgrade(appId: String) = PolicyResult(false, "禁止")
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

    private class FakeUpgradeRepository(private val workDir: File) : AppRepository {
        private val apkPaths = mutableMapOf<String, String>()
        var stagedVersion: String? = null

        /** 记录最近一次暂存的目标版本，用于确认升级链路确实下发过目标版本。 */
        var lastStagedVersion: String? = null
        private val installedAppsList = mutableListOf<InstalledApp>()
        var supportedPlatforms: Set<AppPlatform> = setOf(AppPlatform.ANDROID)
        var checksumValue: String? = null
        var stageFailure: Exception? = null

        fun saveApk(appId: String, path: String) {
            apkPaths[appId] = path
        }

        fun addInstalledApp(appId: String, name: String, versionName: String) {
            installedAppsList.add(InstalledApp(appId = appId, packageName = "com.nio.$appId", name = name, versionName = versionName))
        }

        override suspend fun getHomeApps() = emptyList<AppInfo>()
        override suspend fun getAppDetail(appId: String) = AppDetail(
            appId = appId, packageName = "com.nio.$appId", name = "App $appId",
            supportedPlatforms = supportedPlatforms,
            description = "", versionName = "2.0.0", versionCode = 2L,
            signerCertificateSha256 = listOf("test-signer"), apkUrl = "https://example.com/$appId.apk",
            checksumType = "SHA-256", checksumValue = checksumValue,
        )

        override suspend fun getInstalledApps() = if (installedAppsList.isNotEmpty()) {
            installedAppsList.toList()
        } else {
            listOf(InstalledApp(appId = TEST_APP_ID, packageName = "com.nio.test", name = "Test", versionName = "1.0.0"))
        }

        override suspend fun markInstalled(appId: String) = Unit
        override suspend fun saveDownloadedApk(appId: String, apkPath: String) {
            apkPaths[appId] = apkPath
        }

        override suspend fun getDownloadedApk(appId: String) = apkPaths[appId]
        override suspend fun clearDownloadedApk(appId: String) {
            apkPaths.remove(appId)
        }

        override suspend fun getUpgradeInfo(appId: String) = UpgradeInfo(appId = appId, latestVersion = "2.0.0", hasUpgrade = true, latestVersionCode = 2L)
        override suspend fun stageUpgrade(appId: String, versionName: String) {
            stageFailure?.let { throw it }
            stagedVersion = versionName
            lastStagedVersion = versionName
        }

        override suspend fun peekStagedUpgradeVersion(appId: String) = stagedVersion

        override suspend fun clearStagedUpgrade(appId: String) {
            stagedVersion = null
        }
        override suspend fun saveDownloadTask(record: DownloadTaskRecord) = Unit
        override suspend fun getDownloadTask(appId: String): DownloadTaskRecord? = null
        override suspend fun getAllDownloadTasks() = emptyList<DownloadTaskRecord>()
        override suspend fun removeDownloadTask(appId: String) = Unit
        override suspend fun getOrCreateDownloadFile(appId: String): File {
            return File(workDir, "downloads/$appId.apk").apply { parentFile?.mkdirs() }
        }

        override suspend fun getDownloadPreferences() = DownloadPreferences()
        override suspend fun saveDownloadPreferences(preferences: DownloadPreferences) = Unit
        override fun getPolicySettings() = PolicySettings()
        override fun openApp(packageName: String) = false
    }
}
