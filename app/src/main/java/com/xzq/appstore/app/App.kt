package com.xzq.appstore.app

import android.app.Application
import com.xzq.appstore.common.base.AppContainerProvider
import com.xzq.appstore.common.base.AppServices
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext

/**
 * App 是应用级入口，同时实现 AppContainerProvider，
 * 供 common/base 与各 feature 页面获取全局服务入口。
 */
class App : Application(), AppContainerProvider {
    /** 通知权限在本次进程第一次下载时按需申请。 */
    var notificationPermissionRequested = false

    /** 应用进程内共享的依赖装配容器。 */
    lateinit var appContainer: AppContainer
        private set

    /** 对外暴露的全局服务入口，供 common 与 feature 层读取。 */
    override val appServices: AppServices
        get() = appContainer

    /** 在应用启动时完成全局依赖初始化。 */
    override fun onCreate() {
        super.onCreate()
        // 应用启动后立刻装配容器，保证后续页面能直接获取业务服务。
        appContainer = AppContainer(this)
        appContainer.startInitialization()
    }

    /** 关闭旧容器并按最新持久化配置重新装配全局依赖；不可被调用方页面销毁中断，防止留下已关闭的容器。 */
    suspend fun reloadAppContainer() = withContext(NonCancellable) {
        withContext(Dispatchers.IO) { appContainer.shutdown() }
        appContainer = AppContainer(this@App)
        appContainer.startInitialization()
    }
}
