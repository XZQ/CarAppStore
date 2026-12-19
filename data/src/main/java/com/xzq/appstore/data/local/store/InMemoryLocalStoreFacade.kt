package com.xzq.appstore.data.local.store

import com.xzq.appstore.data.local.entity.DownloadArtifactRefEntity
import com.xzq.appstore.data.local.entity.DownloadTaskEntity
import com.xzq.appstore.data.local.entity.InstalledAppEntity
import com.xzq.appstore.data.local.entity.SettingsEntity

class InMemoryLocalStoreFacade : LocalStoreFacade {

    /** 内存态的已安装应用表，按 appId 建索引。 */
    private val installedApps = linkedMapOf<String, InstalledAppEntity>()

    /** 内存态的下载任务表，按 appId 建索引。 */
    private val downloadTasks = linkedMapOf<String, DownloadTaskEntity>()

    /** 内存态的下载产物引用表，按 appId 建索引。 */
    private val downloadArtifactRefs = linkedMapOf<String, DownloadArtifactRefEntity>()

    /** 内存态的设置表，按 key 建索引。 */
    private val settings = linkedMapOf<String, SettingsEntity>()

    /** 保存已安装应用记录。 */
    override fun saveInstalledApp(entity: InstalledAppEntity) {
        installedApps[entity.appId] = entity
    }

    /** 读取全部已安装应用记录。 */
    override fun getInstalledApps(): List<InstalledAppEntity> = installedApps.values.toList()

    /** 保存下载任务记录。 */
    override fun saveDownloadTask(entity: DownloadTaskEntity) {
        downloadTasks[entity.appId] = entity
    }

    /** 读取指定应用的下载任务记录。 */
    override fun getDownloadTask(appId: String): DownloadTaskEntity? = downloadTasks[appId]

    /** 读取全部下载任务记录，并按更新时间倒序输出。 */
    override fun getAllDownloadTasks(): List<DownloadTaskEntity> = downloadTasks.values.sortedByDescending { it.updatedAt }

    /** 删除指定应用的下载任务记录。 */
    override fun removeDownloadTask(appId: String) {
        downloadTasks.remove(appId)
    }

    /** 保存下载产物引用记录。 */
    override fun saveDownloadArtifactRef(entity: DownloadArtifactRefEntity) {
        downloadArtifactRefs[entity.appId] = entity
    }

    /** 读取下载产物引用记录。 */
    override fun getDownloadArtifactRef(appId: String): DownloadArtifactRefEntity? = downloadArtifactRefs[appId]

    /** 删除下载产物引用记录。 */
    override fun removeDownloadArtifactRef(appId: String) {
        downloadArtifactRefs.remove(appId)
    }

    /** 保存设置项。 */
    override fun saveSetting(entity: SettingsEntity) {
        settings[entity.key] = entity
    }

    /** 读取指定设置项。 */
    override fun getSetting(key: String): SettingsEntity? = settings[key]

    /** 删除指定设置项。 */
    override fun removeSetting(key: String) {
        settings.remove(key)
    }
}
