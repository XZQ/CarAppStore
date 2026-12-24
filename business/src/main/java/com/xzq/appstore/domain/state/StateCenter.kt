package com.xzq.appstore.domain.state

import com.xzq.appstore.data.model.DownloadStatus
import com.xzq.appstore.data.model.InstallStatus
import com.xzq.appstore.data.model.UpgradeStatus

import kotlinx.coroutines.flow.StateFlow

interface StateCenter {
    /** 监听指定应用的运行态变化。 */
    fun observe(appId: String): StateFlow<AppState>

    /** 读取指定应用的当前状态快照。 */
    fun snapshot(appId: String): AppState

    /** 监听全部应用的状态快照。 */
    fun observeAll(): StateFlow<Map<String, AppState>>

    /** 同步系统已安装版本事实；保留进行中的任务，被事实推翻的遗留失败记录收敛为已安装。 */
    fun syncInstalled(appId: String, versionName: String, versionCode: Long = 0L)

    /** 应用权威卸载事实，查询期间发生的任务变化必须保留。 */
    fun syncUninstalled(appId: String, expectedState: AppState)

    /** 刷新目录升级可用性，不结束正在执行或等待重试的升级。 */
    fun syncUpgradeAvailability(appId: String, available: Boolean)

    /** 更新动作反馈，不伪造下载、安装或版本事实。 */
    fun updateError(appId: String, message: String, code: String)

    /** 更新下载子状态；非完成态的 null 路径会清除旧产物引用。 */
    fun updateDownload(
        appId: String,
        status: DownloadStatus,
        progress: Int? = null,
        localApkPath: String? = null,
        errorMessage: String? = null,
        errorCode: String? = null,
    )

    /** 更新安装子状态。 */
    fun updateInstall(
        appId: String,
        status: InstallStatus,
        versionName: String? = null,
        errorMessage: String? = null,
        errorCode: String? = null,
        versionCode: Long? = null,
    )

    /** 更新升级子状态。 */
    fun updateUpgrade(appId: String, status: UpgradeStatus, errorMessage: String? = null, errorCode: String? = null)

    /** 清理指定应用当前状态上的错误信息。 */
    fun resetError(appId: String)
}
