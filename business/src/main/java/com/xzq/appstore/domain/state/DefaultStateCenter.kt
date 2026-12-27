package com.xzq.appstore.domain.state

import com.xzq.appstore.data.model.DownloadStatus
import com.xzq.appstore.data.model.InstallStatus
import com.xzq.appstore.data.model.UpgradeStatus

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

class DefaultStateCenter : StateCenter {
    /** 每个应用对应的状态流，按 appId 建立索引。 */
    private val stateMap = ConcurrentHashMap<String, MutableStateFlow<AppState>>()

    /** 全量状态快照，供列表和聚合层统一监听。 */
    private val allStates = MutableStateFlow<Map<String, AppState>>(emptyMap())

    /** 保护 mutate 读-改-写与 allStates 刷新的原子性。 */
    private val mutateLock = ReentrantLock()

    /** 返回指定应用的状态流，不存在时按默认状态初始化。 */
    override fun observe(appId: String): StateFlow<AppState> =
        stateMap.computeIfAbsent(appId) { MutableStateFlow(StateReducer.reduce(AppState(appId = appId))) }

    /** 读取指定应用状态的当前快照。 */
    override fun snapshot(appId: String): AppState = observe(appId).value

    /** 返回全部应用状态的聚合视图。 */
    override fun observeAll(): StateFlow<Map<String, AppState>> = allStates

    /**
     * 页面读取系统事实时同步版本与安装事实；进行中的任务终态仍由安装、下载和升级执行者更新。
     *
     * 系统事实（PackageManager 已安装）优先于遗留的失败记录：安装后校验失败但系统
     * 实际已装好的应用必须收敛回 INSTALLED，否则页面会永久停留在“安装失败”。
     */
    override fun syncInstalled(appId: String, versionName: String, versionCode: Long) {
        mutate(appId) {
            when (it.installStatus) {
                InstallStatus.NOT_INSTALLED -> it.copy(
                    installStatus = InstallStatus.INSTALLED,
                    installedVersion = versionName,
                    installedVersionCode = versionCode,
                )
                // 失败记录被系统事实推翻：收敛到已安装，并清理随失败遗留的错误，
                // 避免状态文案继续展示一个已经不再成立的失败原因。
                InstallStatus.FAILED -> it.copy(
                    installStatus = InstallStatus.INSTALLED,
                    installedVersion = versionName,
                    installedVersionCode = versionCode,
                    errorMessage = null,
                    errorCode = null,
                )
                // WAITING / INSTALLING / PENDING_USER_ACTION / INSTALLED 只刷新版本事实。
                else -> it.copy(
                    installedVersion = versionName,
                    installedVersionCode = versionCode,
                )
            }
        }
    }

    override fun syncUpgradeAvailability(appId: String, available: Boolean) {
        mutate(appId) {
            if (it.upgradeStatus == UpgradeStatus.UPGRADING || it.upgradeStatus == UpgradeStatus.FAILED) it
            else it.copy(upgradeStatus = if (available) UpgradeStatus.AVAILABLE else UpgradeStatus.NONE)
        }
    }

    override fun syncUninstalled(appId: String, expectedState: AppState) {
        mutate(appId) {
            if (it != expectedState || it.installStatus in ACTIVE_INSTALL_STATUSES) it
            else it.copy(
                installedVersion = null,
                installedVersionCode = 0L,
                installStatus = if (it.installStatus == InstallStatus.INSTALLED) InstallStatus.NOT_INSTALLED else it.installStatus,
                // 应用已不在系统中，进行中的升级不可能再落地：保留 UPGRADING 会让卡片永久停在
                // 「升级中」且主动作一直是 DISABLED，必须一并清除。
                upgradeStatus = UpgradeStatus.NONE,
            )
        }
    }

    /** 更新下载维度状态，并保留未传入的历史字段。 */
    override fun updateDownload(appId: String, status: DownloadStatus, progress: Int?, localApkPath: String?, errorMessage: String?, errorCode: String?) {
        mutate(appId) {
            it.copy(
                downloadStatus = status,
                progress = progress ?: it.progress,
                // 只有完成态可以保留已验证产物；清理、取消或失败必须丢弃旧路径。
                localApkPath = if (status == DownloadStatus.COMPLETED) localApkPath ?: it.localApkPath else localApkPath,
                errorMessage = errorMessage,
                errorCode = errorCode,
            )
        }
    }

    /** 更新安装维度状态，并在成功时同步已安装版本。 */
    override fun updateInstall(appId: String, status: InstallStatus, versionName: String?, errorMessage: String?, errorCode: String?, versionCode: Long?) {
        mutate(appId) {
            it.copy(installStatus = status,
                installedVersion = if (status == InstallStatus.NOT_INSTALLED) null else versionName ?: it.installedVersion,
                installedVersionCode = if (status == InstallStatus.NOT_INSTALLED) 0L else versionCode ?: it.installedVersionCode,
                errorMessage = errorMessage, errorCode = errorCode)
        }
    }

    /** 更新升级维度状态。 */
    override fun updateUpgrade(appId: String, status: UpgradeStatus, errorMessage: String?, errorCode: String?) {
        mutate(appId) {
            it.copy(upgradeStatus = status, errorMessage = errorMessage, errorCode = errorCode)
        }
    }

    /** 保留业务事实，仅更新动作反馈。 */
    override fun updateError(appId: String, message: String, code: String) {
        mutate(appId) { it.copy(errorMessage = message, errorCode = code) }
    }

    /** 清理指定应用状态上的错误信息。 */
    override fun resetError(appId: String) {
        mutate(appId) { it.copy(errorMessage = null, errorCode = null) }
    }

    /** 在单点入口内完成状态变换、归约和全量快照刷新。同一 appId 的并发 mutate 串行化，避免丢失更新。 */
    private fun mutate(appId: String, transform: (AppState) -> AppState) {
        mutateLock.withLock {
            val existed = stateMap.containsKey(appId)
            val flow = stateMap.computeIfAbsent(appId) { MutableStateFlow(StateReducer.reduce(AppState(appId = appId))) }
            // 所有状态变更都会先经过 reducer，保证状态文案和主动作保持一致。
            val reduced = StateReducer.reduce(transform(flow.value))
            if (existed && reduced == flow.value) return
            flow.value = reduced
            allStates.value = stateMap.mapValues { entry -> entry.value.value }
        }
    }
}
