package com.xzq.appstore.domain.upgrade

import com.xzq.appstore.core.downloader.DownloadFileHelper
import com.xzq.appstore.core.installer.ApkVerifier
import com.xzq.appstore.core.installer.ApkVerificationPolicy
import com.xzq.appstore.core.installer.ApkVerificationResult
import com.xzq.appstore.core.installer.ExpectedApkIdentity
import com.xzq.appstore.core.logger.AppLogger
import com.xzq.appstore.core.tracker.EventTracker
import com.xzq.appstore.data.model.ClientPlatformCapabilities
import com.xzq.appstore.data.repository.AppRepository
import com.xzq.appstore.domain.download.DownloadManager
import com.xzq.appstore.domain.install.InstallManager
import com.xzq.appstore.domain.policy.PolicyCenter
import com.xzq.appstore.data.model.DownloadStatus
import com.xzq.appstore.data.model.InstallStatus
import com.xzq.appstore.domain.state.StateCenter
import com.xzq.appstore.data.model.UpgradeStatus
import com.xzq.appstore.domain.text.BusinessText
import kotlinx.coroutines.delay
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap

class DefaultUpgradeManager(
    /** 统一数据入口，负责升级信息和 staged version 读写。 */
    private val repository: AppRepository,
    /** 升级运行态状态中心。 */
    private val stateCenter: StateCenter,
    /** 升级前置策略中心。 */
    private val policyCenter: PolicyCenter,
    /** 升级下载阶段使用的下载编排器。 */
    private val downloadManager: DownloadManager,
    /** 升级安装阶段使用的安装编排器。 */
    private val installManager: InstallManager,
    /** 升级链路日志器。 */
    private val logger: AppLogger,
    /** 升级链路打点器。 */
    private val tracker: EventTracker,
    /** 轮询下载与安装终态的间隔；生产默认保持 200ms。 */
    private val pollIntervalMs: Long = POLL_INTERVAL_MS,
    /** 单个升级阶段的最大等待时间；生产默认 30 分钟。 */
    private val waitTimeoutMs: Long = WAIT_TIMEOUT_MS,
    /** 当前客户端平台能力，用于阻止升级到其他平台安装包。 */
    private val platformCapabilities: ClientPlatformCapabilities = ClientPlatformCapabilities(),
    /** 未装配校验器时不复用缓存；生产与安装器共用同一身份校验器。 */
    private val apkVerifier: ApkVerifier? = null,
    private val apkVerificationPolicy: ApkVerificationPolicy = ApkVerificationPolicy(true, true),
) : UpgradeManager {
    /** 同一应用只允许一个升级编排器，重复点击不能覆盖正在执行的任务。 */
    private val upgradeLocks = ConcurrentHashMap<String, Mutex>()

    /** 检查当前应用是否存在可升级版本，并同步升级状态。 */
    override suspend fun checkUpgrade(appId: String): Boolean {
        require(appId.isNotBlank()) { "appId 不能为空" }
        val installedVersionCode = stateCenter.snapshot(appId).installedVersionCode
        if (!isCurrentPlatformSupported(appId)) {
            stateCenter.syncUpgradeAvailability(appId, available = false)
            return false
        }
        val info = repository.getUpgradeInfo(appId)
        val available = info.hasUpgrade && installedVersionCode > 0L && info.latestVersionCode > installedVersionCode
        stateCenter.syncUpgradeAvailability(appId, available)
        return available
    }

    /** 检查全部已安装应用是否有可升级版本，返回有升级的 appId 列表。 */
    override suspend fun checkAllUpgrades(): List<String> {
        val installed = repository.getInstalledApps()
        return installed.mapNotNull { app ->
            val hasUpgrade = checkUpgrade(app.appId)
            if (hasUpgrade) app.appId else null
        }
    }

    /** 批量启动升级流程，逐个串行执行，遇到失败时停止后续。 */
    override suspend fun startBatchUpgrade(appIds: List<String>): UpgradeBatchResult {
        require(appIds.isNotEmpty()) { "升级列表不能为空" }
        val succeeded = mutableListOf<String>()
        val failed = mutableMapOf<String, String>()
        val skipped = mutableMapOf<String, String>()
        for (appId in appIds) {
            require(appId.isNotBlank()) { "升级列表中的 appId 不能为空" }
            if (!isCurrentPlatformSupported(appId)) {
                val reason = BusinessText.STATUS_PLATFORM_UNSUPPORTED
                stateCenter.updateUpgrade(appId, UpgradeStatus.FAILED, errorMessage = reason)
                skipped[appId] = reason
                return@startBatchUpgrade UpgradeBatchResult(succeeded = succeeded, failed = failed, skipped = skipped)
            }
            // 与单任务升级一致：APK 已落盘时不再要求下载链路条件。
            // 缓存校验含整包哈希与 archive 解析，这里算一次后连同策略判断一起传给编排器复用。
            val cachedApk = CachedApkProbe(cachedTargetApk(appId))
            val policy = policyCenter.canUpgrade(appId, cachedApk.path != null)
            if (!policy.allow) {
                val reason = BusinessText.upgradeRestricted(policy.reason)
                stateCenter.updateUpgrade(appId, UpgradeStatus.FAILED, errorMessage = reason)
                skipped[appId] = reason
                return@startBatchUpgrade UpgradeBatchResult(succeeded = succeeded, failed = failed, skipped = skipped)
            }
            // 同应用已有单任务升级在执行时跳过该应用并继续后续应用；
            // 不能把「执行中去重」误判为失败而中断整批。
            if (!startUpgradeExclusive(appId, cachedApk)) {
                skipped[appId] = BusinessText.STATUS_UPGRADING
                continue
            }
            val state = stateCenter.snapshot(appId)
            if (state.upgradeStatus == UpgradeStatus.NONE) {
                succeeded.add(appId)
            } else {
                failed[appId] = state.errorMessage ?: BusinessText.UPGRADE_INSTALL_FAILED
                return@startBatchUpgrade UpgradeBatchResult(succeeded = succeeded, failed = failed, skipped = skipped)
            }
        }
        return UpgradeBatchResult(succeeded = succeeded, failed = failed, skipped = skipped)
    }

    /**
     * 启动升级流程。
     *
     * 当前实现本质上是一个编排器：先下载，再安装，并通过轮询状态中心等待阶段完成。
     */
    override suspend fun startUpgrade(appId: String) {
        startUpgradeExclusive(appId, null)
    }

    /**
     * 获取同应用升级互斥锁后执行升级编排。
     *
     * @param cachedApk 调用方已完成的缓存校验结果；null 表示由编排器自行校验
     * @return false 表示该应用已有升级任务在执行，本次调用被去重忽略
     */
    private suspend fun startUpgradeExclusive(appId: String, cachedApk: CachedApkProbe?): Boolean {
        require(appId.isNotBlank()) { "appId 不能为空" }
        val lock = upgradeLocks.computeIfAbsent(appId) { Mutex() }
        if (!lock.tryLock()) return false
        var targetVersionCode = 0L
        try {
            startUpgradeInternal(appId, cachedApk) { targetVersionCode = it }
        } catch (canceled: CancellationException) {
            if (stateCenter.snapshot(appId).upgradeStatus == UpgradeStatus.UPGRADING) {
                finishInterruptedUpgrade(appId, targetVersionCode, BusinessText.UPGRADE_INTERRUPTED, "UPGRADE_INTERRUPTED")
            }
            throw canceled
        } catch (failure: Exception) {
            logger.w("UpgradeManager", "Unable to execute upgrade: $appId", failure)
            finishInterruptedUpgrade(appId, targetVersionCode, BusinessText.ACTION_FAILED, "UPGRADE_FAILED")
        } finally {
            // 升级已经收敛（成功 / 失败 / 取消）时清掉目标版本：失败路径不清理会让
            // 下一次普通安装继续按旧目标版本校验 APK，被误判成版本不一致。
            if (stateCenter.snapshot(appId).upgradeStatus != UpgradeStatus.UPGRADING) {
                try {
                    repository.clearStagedUpgrade(appId)
                } catch (canceled: CancellationException) {
                    throw canceled
                } catch (failure: Exception) {
                    logger.w("UpgradeManager", "Unable to clear staged upgrade: $appId", failure)
                }
            }
            lock.unlock()
        }
        return true
    }

    /** 中断或异常不得覆盖已经确认的目标版本安装事实。 */
    private fun finishInterruptedUpgrade(appId: String, targetVersionCode: Long, message: String, code: String) {
        val state = stateCenter.snapshot(appId)
        if (targetVersionCode > 0L && state.installStatus == InstallStatus.INSTALLED &&
            state.installedVersionCode >= targetVersionCode) {
            stateCenter.updateUpgrade(appId, UpgradeStatus.NONE)
        } else {
            stateCenter.updateUpgrade(appId, UpgradeStatus.FAILED, errorMessage = message, errorCode = code)
        }
    }

    private suspend fun startUpgradeInternal(appId: String, cachedApk: CachedApkProbe?, onTargetChosen: (Long) -> Unit) {
        if (!isCurrentPlatformSupported(appId)) {
            stateCenter.updateUpgrade(appId, UpgradeStatus.FAILED, errorMessage = BusinessText.STATUS_PLATFORM_UNSUPPORTED)
            return
        }
        // 升级前先做策略判断，APK 已落盘时跳过下载相关条件，避免 Wi-Fi 漂移等误拦已就绪任务。
        val cachedApkPath = if (cachedApk != null) cachedApk.path else cachedTargetApk(appId)
        val policy = policyCenter.canUpgrade(appId, cachedApkPath != null)
        if (!policy.allow) {
            stateCenter.updateUpgrade(appId, UpgradeStatus.FAILED, errorMessage = BusinessText.upgradeRestricted(policy.reason))
            return
        }

        // 读取升级信息，并确认当前版本确实落后于目标版本。
        val upgradeInfo = repository.getUpgradeInfo(appId)
        val currentVersionCode = stateCenter.snapshot(appId).installedVersionCode
        if (!upgradeInfo.hasUpgrade || currentVersionCode <= 0L || upgradeInfo.latestVersionCode <= currentVersionCode) {
            stateCenter.updateUpgrade(appId, UpgradeStatus.NONE)
            return
        }
        onTargetChosen(upgradeInfo.latestVersionCode)

        logger.d("UpgradeManager", "startUpgrade: $appId to ${upgradeInfo.latestVersion}")
        tracker.track("upgrade_start_$appId")
        repository.stageUpgrade(appId, upgradeInfo.latestVersion)
        stateCenter.resetError(appId)
        stateCenter.updateUpgrade(appId, UpgradeStatus.UPGRADING)

        // 校验通过的目标缓存直接进入安装，离线时不再重新触发下载策略。
        if (cachedApkPath != null) {
            stateCenter.updateDownload(appId, DownloadStatus.COMPLETED, progress = 100, localApkPath = cachedApkPath)
        } else {
            downloadManager.startDownload(appId)
            when (awaitDownloadResult(appId)) {
                DownloadAwaitResult.COMPLETED -> Unit
                DownloadAwaitResult.FAILED -> {
                    stateCenter.updateUpgrade(appId, UpgradeStatus.FAILED, errorMessage = BusinessText.UPGRADE_DOWNLOAD_FAILED)
                    return
                }

                DownloadAwaitResult.INTERRUPTED -> {
                    stateCenter.updateUpgrade(appId, UpgradeStatus.FAILED, errorMessage = BusinessText.UPGRADE_DOWNLOAD_INTERRUPTED)
                    return
                }

                DownloadAwaitResult.POLICY_BLOCKED -> {
                    val reason = policyCenter.canDownload(appId).reason
                    stateCenter.updateUpgrade(
                        appId,
                        UpgradeStatus.FAILED,
                        errorMessage = BusinessText.upgradeRestricted(reason),
                        errorCode = POLICY_BLOCKED_CODE,
                    )
                    return
                }

                null -> {
                    stateCenter.updateUpgrade(appId, UpgradeStatus.FAILED, errorMessage = BusinessText.UPGRADE_DOWNLOAD_TIMEOUT)
                    return
                }
            }
        }

        // 进入安装前重新校验策略：下载阶段可能持续数分钟，期间可能已开始行车或存储转低。
        val installPolicy = policyCenter.canInstall(appId)
        if (!installPolicy.allow) {
            stateCenter.updateUpgrade(
                appId,
                UpgradeStatus.FAILED,
                errorMessage = BusinessText.upgradeRestricted(installPolicy.reason),
                errorCode = POLICY_BLOCKED_CODE,
            )
            return
        }

        // 第二阶段进入安装链路，等待最终安装结果决定升级是否成功。
        // 产物被并发操作（下载命令 / 缓存清理）短暂占用时安装不会执行，
        // 必须立即收敛为可重试失败，而不是静默跳过后空轮询到安装超时。
        if (!installManager.install(appId)) {
            stateCenter.updateUpgrade(appId, UpgradeStatus.FAILED, errorMessage = BusinessText.UPGRADE_INSTALL_BUSY)
            return
        }
        when (awaitInstallResult(appId, upgradeInfo.latestVersionCode)) {
            InstallAwaitResult.INSTALLED -> {
                stateCenter.updateUpgrade(appId, UpgradeStatus.NONE)
                tracker.track("upgrade_success_$appId")
            }

            InstallAwaitResult.FAILED -> stateCenter.updateUpgrade(appId, UpgradeStatus.FAILED, errorMessage = BusinessText.UPGRADE_INSTALL_FAILED)
            InstallAwaitResult.POLICY_BLOCKED -> stateCenter.updateUpgrade(
                appId,
                UpgradeStatus.FAILED,
                // 安装器自己拦截时沿用安装侧记下的原因；等待期间策略变化时取当前策略原因。
                errorMessage = stateCenter.snapshot(appId)
                    .takeIf { it.installStatus == InstallStatus.FAILED && it.errorCode == POLICY_BLOCKED_CODE }
                    ?.errorMessage ?: BusinessText.upgradeRestricted(policyCenter.canInstall(appId).reason),
                errorCode = POLICY_BLOCKED_CODE,
            )
            null -> stateCenter.updateUpgrade(appId, UpgradeStatus.FAILED, errorMessage = BusinessText.UPGRADE_INSTALL_TIMEOUT)
        }
    }

    /** 等待下载阶段进入成功、失败或中断终态，超时返回 null。 */
    private suspend fun awaitDownloadResult(appId: String): DownloadAwaitResult? = withTimeoutOrNull(waitTimeoutMs) {
        var ticksSincePolicyCheck = 0
        while (true) {
            delay(pollIntervalMs)
            ticksSincePolicyCheck++
            when (stateCenter.snapshot(appId).downloadStatus) {
                DownloadStatus.COMPLETED -> return@withTimeoutOrNull DownloadAwaitResult.COMPLETED
                DownloadStatus.FAILED -> return@withTimeoutOrNull DownloadAwaitResult.FAILED
                DownloadStatus.CANCELED -> return@withTimeoutOrNull DownloadAwaitResult.INTERRUPTED
                // 下载管理器会在策略变化时暂停任务；被策略暂停时要带上原因收敛，
                // 而不是笼统报「下载中断」，也不能一直等到 30 分钟超时。
                DownloadStatus.PAUSED -> return@withTimeoutOrNull if (policyCenter.canDownload(appId).allow) {
                    DownloadAwaitResult.INTERRUPTED
                } else {
                    DownloadAwaitResult.POLICY_BLOCKED
                }

                // 传输中的任务只按固定节奏复查策略：canDownload 含存储空间 IPC，不必每个轮询周期都查；
                // 策略变化本身会让下载管理器暂停任务，上面的 PAUSED 分支随即带原因收敛。
                else -> if (ticksSincePolicyCheck >= POLICY_CHECK_EVERY_TICKS) {
                    ticksSincePolicyCheck = 0
                    if (!policyCenter.canDownload(appId).allow) {
                        return@withTimeoutOrNull DownloadAwaitResult.POLICY_BLOCKED
                    }
                }
            }
        }
        error("下载等待循环不应在未返回终态时结束")
    }

    /** 读取目录声明并判断当前客户端能否处理该应用安装包。 */
    private suspend fun isCurrentPlatformSupported(appId: String): Boolean {
        return platformCapabilities.supports(repository.getAppDetail(appId).supportedPlatforms)
    }

    /** 等待安装阶段进入终态，超时返回 null。 */
    private suspend fun awaitInstallResult(appId: String, targetVersionCode: Long): InstallAwaitResult? = withTimeoutOrNull(waitTimeoutMs) {
        var ticksSincePolicyCheck = 0
        while (true) {
            delay(pollIntervalMs)
            ticksSincePolicyCheck++
            val state = stateCenter.snapshot(appId)
            when (state.installStatus) {
                InstallStatus.INSTALLED -> if (state.installedVersionCode >= targetVersionCode) {
                    return@withTimeoutOrNull InstallAwaitResult.INSTALLED
                }
                // 安装器在进入会话前也会校验策略；两次校验之间策略刚好变化时，安装侧已记下拦截原因，
                // 这里同样按策略拦截收敛，而不是笼统的「升级安装失败」。
                InstallStatus.FAILED -> return@withTimeoutOrNull if (state.errorCode == POLICY_BLOCKED_CODE) {
                    InstallAwaitResult.POLICY_BLOCKED
                } else {
                    InstallAwaitResult.FAILED
                }
                else -> Unit
            }
            // 与下载等待阶段保持一致，按固定节奏复查策略，避免等待系统确认页期间每 200ms 触发一次策略检查。
            if (ticksSincePolicyCheck >= POLICY_CHECK_EVERY_TICKS) {
                ticksSincePolicyCheck = 0
                if (!policyCenter.canInstall(appId).allow) {
                    return@withTimeoutOrNull InstallAwaitResult.POLICY_BLOCKED
                }
            }
        }
        error("安装等待循环不应在未返回终态时结束")
    }

    /** 缓存复用必须匹配本次升级的包、版本、签名及目录提供的文件摘要。 */
    private suspend fun cachedTargetApk(appId: String): String? {
        val verifier = apkVerifier ?: return null
        val path = repository.getDownloadedApk(appId)?.takeIf { it.isNotBlank() } ?: return null
        val file = File(path)
        if (!file.isFile || !file.canRead() || file.length() <= 0L) return null
        val detail = repository.getAppDetail(appId)
        val upgrade = repository.getUpgradeInfo(appId)
        if (detail.versionCode <= 0L || detail.versionCode != upgrade.latestVersionCode) return null
        return try {
            val identity = verifier.verify(file, ExpectedApkIdentity(detail.packageName, detail.versionCode,
                upgrade.latestVersion, detail.signerCertificateSha256.toSet()), apkVerificationPolicy)
            if (identity !is ApkVerificationResult.Verified) return null
            if (!DownloadFileHelper.verifyFile(file, 0L, detail.checksumType, detail.checksumValue).ok) return null
            path
        } catch (failure: IOException) {
            logger.w("UpgradeManager", "Unable to read cached upgrade: $appId", failure)
            null
        }
    }

    private enum class DownloadAwaitResult { COMPLETED, FAILED, INTERRUPTED, POLICY_BLOCKED }

    private enum class InstallAwaitResult { INSTALLED, FAILED, POLICY_BLOCKED }

    /** 一次缓存校验的结果；用包装类型区分「已校验且无缓存」与「尚未校验」。 */
    private class CachedApkProbe(val path: String?)

    private companion object {
        /** 与安装链路共用同一失败码，便于 UI 用同一套文案区分策略拦截。 */
        const val POLICY_BLOCKED_CODE = "POLICY_BLOCKED"
        const val POLL_INTERVAL_MS = 200L
        const val WAIT_TIMEOUT_MS = 30L * 60L * 1000L

        /** 等待下载期间每隔多少个轮询周期复查一次下载策略（生产约 1 秒）。 */
        const val POLICY_CHECK_EVERY_TICKS = 5
    }
}
