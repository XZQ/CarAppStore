package com.xzq.appstore.domain.install

interface InstallManager {
    /**
     * 启动指定应用的安装流程。
     *
     * @return false 表示产物正被其他操作（下载命令、缓存清理等）占用，本次未执行安装；
     * 调用方据此快速收敛，不应进入对安装终态的长轮询。
     */
    suspend fun install(appId: String): Boolean

    /** 清理指定应用的安装失败态，并恢复到可继续操作的状态。 */
    suspend fun clearFailed(appId: String)
}
