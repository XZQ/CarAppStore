package com.xzq.appstore.domain.policy

import com.xzq.appstore.core.logger.AppLogger
import com.xzq.appstore.core.policy.PolicyRuntimeSignalProvider
import com.xzq.appstore.core.policy.StorageInfoProvider
import com.xzq.appstore.core.policy.StorageBudget
import com.xzq.appstore.data.datasource.local.AppLocalDataSource
import com.xzq.appstore.data.model.PolicySettings
import com.xzq.appstore.domain.text.BusinessText
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn

class DefaultPolicyCenter(
    /** 用于读取设备可用存储空间。 */
    private val storageInfoProvider: StorageInfoProvider,
    /** 用于读取和保存策略设置的本地数据源。 */
    private val localDataSource: AppLocalDataSource,
    /** 提供系统/OEM 的实时策略信号。 */
    runtimeSignalProvider: PolicyRuntimeSignalProvider,
    /** 用于记录系统策略监听过程中的异常。 */
    private val logger: AppLogger = AppLogger(),
) : PolicyCenter {
    /** 策略中心内部协程作用域。 */
    private val policyScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    /** 当前持久化策略设置流。 */
    private val storedSettingsFlow = MutableStateFlow(localDataSource.getPolicySettings())

    /** 当前合并后的生效策略流。 */
    private val settingsFlow: StateFlow<PolicySettings> = storedSettingsFlow.combine(runtimeSignalProvider.observeSignals()) { stored, runtime ->
        mergePolicySettings(stored, runtime)
    }.stateIn(
        scope = policyScope,
        started = SharingStarted.Eagerly,
        initialValue = mergePolicySettings(storedSettingsFlow.value, runtimeSignalProvider.currentSignals()),
    )

    /** 校验下载链路是否满足网络和存储前置条件。 */
    override fun canDownload(appId: String): PolicyResult {
        val settings = getSettings()
        return when {
            !settings.wifiConnected -> PolicyResult(false, BusinessText.POLICY_NOT_WIFI)
            settings.lowStorageMode -> PolicyResult(false, BusinessText.POLICY_LOW_STORAGE)
            !StorageBudget.fits(storageInfoProvider.usableSpaceBytes()) -> PolicyResult(false, BusinessText.POLICY_DEVICE_STORAGE_LOW)
            else -> PolicyResult(true)
        }
    }

    /** 校验安装链路是否满足通用空间限制，以及可选车载平台的驻车限制。 */
    override fun canInstall(appId: String): PolicyResult {
        val settings = getSettings()
        return when {
            settings.vehicleInstallPolicyEnabled && !settings.parkingMode -> PolicyResult(false, BusinessText.POLICY_NOT_PARKING)
            settings.lowStorageMode -> PolicyResult(false, BusinessText.POLICY_LOW_STORAGE)
            else -> PolicyResult(true)
        }
    }

    override fun canInstall(appId: String, apkBytes: Long): PolicyResult {
        val policy = canInstall(appId)
        return if (!policy.allow) policy else if (!StorageBudget.canInstall(storageInfoProvider.usableSpaceBytes(), apkBytes)) {
            PolicyResult(false, BusinessText.POLICY_DEVICE_STORAGE_LOW)
        } else PolicyResult(true)
    }

    /** 升级同时依赖下载和安装两个策略校验结果。 */
    override fun canUpgrade(appId: String): PolicyResult {
        // 先复用下载策略，避免重复维护一套校验分支。
        val downloadPolicy = canDownload(appId)
        if (!downloadPolicy.allow) {
            return downloadPolicy
        }
        // 下载允许后再校验安装条件，保证升级链路两端都可执行。
        val installPolicy = canInstall(appId)
        if (!installPolicy.allow) {
            return installPolicy
        }
        return PolicyResult(true)
    }

    /**
     * 升级策略的可降级版本。
     *
     * APK 已落盘时升级链路不再消耗下载资源，因此仅校验安装前置条件，
     * 避免 Wi-Fi 漂移等下载相关条件误拦已经完成下载的升级任务。
     */
    override fun canUpgrade(appId: String, apkAlreadyDownloaded: Boolean): PolicyResult = if (apkAlreadyDownloaded) canInstall(appId) else canUpgrade(appId)

    /** 取消内部策略合并协程，避免在 AppContainer.shutdown 后悬挂。 */
    override fun close() {
        policyScope.cancel()
    }

    /** 观察当前持久化策略配置。 */
    override fun observeSettings(): StateFlow<PolicySettings> = settingsFlow

    /** 读取当前持久化的策略配置。 */
    override fun getSettings(): PolicySettings = settingsFlow.value

    /** 读取当前持久化的手动策略配置。 */
    override fun getStoredSettings(): PolicySettings = storedSettingsFlow.value

    /** 串行化「读取-变换-落盘-发布」，快速连续更新时磁盘与内存流始终一致。 */
    private val updateLock = Any()

    /** 持久化策略配置变更。 */
    override fun updateSettings(settings: PolicySettings) = updateSettings { settings }

    override fun updateSettings(update: (PolicySettings) -> PolicySettings) {
        synchronized(updateLock) {
            val next = update(storedSettingsFlow.value)
            localDataSource.savePolicySettings(next)
            storedSettingsFlow.value = next
        }
    }

    companion object {
        private const val TAG = "DefaultPolicyCenter"
    }
}
