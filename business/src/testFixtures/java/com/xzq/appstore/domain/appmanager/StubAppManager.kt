package com.xzq.appstore.domain.appmanager

import com.xzq.appstore.data.model.AppDetail
import com.xzq.appstore.data.model.AppViewData
import com.xzq.appstore.data.model.DownloadTaskViewData
import com.xzq.appstore.data.model.InstallTaskViewData
import com.xzq.appstore.data.model.TaskCenterStats
import com.xzq.appstore.data.model.UpgradeTaskViewData

/**
 * 供 business 与各 feature 模块单测复用的 AppManager 空实现基类，
 * 避免在每个 ViewModel 测试里重复手写十余个样板 override。
 */
open class StubAppManager(
    private val defaultDetail: AppDetail = DEFAULT_DETAIL,
) : AppManager {
    override suspend fun getHomeApps(): List<AppViewData> = emptyList()

    override suspend fun getAppDetail(appId: String): AppDetail = defaultDetail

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

    companion object {
        private val DEFAULT_DETAIL = AppDetail(
            appId = "stub.app",
            packageName = "com.example.stub",
            name = "Stub App",
            description = "stub app detail",
            versionName = "1.0.0",
            apkUrl = "https://example.com/stub.apk",
        )
    }
}
