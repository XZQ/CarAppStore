package com.xzq.appstore.data.datasource.local

import android.content.Context
import com.xzq.appstore.data.local.entity.DownloadArtifactRefEntity
import com.xzq.appstore.data.local.entity.InstalledAppEntity
import com.xzq.appstore.data.local.mapper.DownloadTaskMapper
import com.xzq.appstore.data.local.store.InMemoryLocalStoreFacade
import com.xzq.appstore.data.local.store.LocalStoreFacade
import com.xzq.appstore.data.local.store.LocalStoreFallbackPolicy
import com.xzq.appstore.data.local.store.LocalStoreKeys
import com.xzq.appstore.data.model.DownloadPreferences
import com.xzq.appstore.data.model.DownloadSegmentRecord
import com.xzq.appstore.data.model.DownloadTaskRecord
import com.xzq.appstore.data.model.InstalledApp
import com.xzq.appstore.data.model.PolicySettings
import com.xzq.appstore.domain.state.DownloadStatus
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock
import com.xzq.appstore.core.logger.AppLogger
import com.xzq.appstore.data.local.entity.SettingsEntity

class AppLocalDataSource(
    context: Context,
    /** 统一结构化本地存储入口。 */
    private val localStoreFacade: LocalStoreFacade = InMemoryLocalStoreFacade(),
    /** 兼容存储诊断日志入口。 */
    private val logger: AppLogger = AppLogger(),
) {
    /** 当前模块统一使用的应用级 Context。 */
    private val appContext = context.applicationContext

    /** 兼容旧版本格式的 legacy 本地存储文件。 */
    private val storeFile = File(appContext.filesDir, "local_store.json")

    /** 下载产物默认目录。 */
    private val downloadDir = File(appContext.filesDir, "downloads").apply { mkdirs() }

    /** 已安装应用的 legacy 内存镜像。 */
    private val installedApps = mutableListOf<InstalledApp>()

    /** 已下载 APK 路径的 legacy 内存镜像。 */
    private val downloadedApkPaths = mutableMapOf<String, String>()

    /** staged upgrade 版本号的 legacy 内存镜像。 */
    private val stagedUpgradeVersions = mutableMapOf<String, String>()

    /** 下载任务的 legacy 内存镜像。 */
    private val downloadTasks = mutableMapOf<String, DownloadTaskRecord>()

    /** 下载分片的 legacy 内存镜像。 */
    private val downloadSegments = mutableMapOf<String, List<DownloadSegmentRecord>>()

    /** 下载偏好的 legacy 内存镜像。 */
    private var downloadPreferences = DownloadPreferences()

    /** 策略设置的 legacy 内存镜像。 */
    private var policySettings = PolicySettings()
    private val recentlyOpenedPackages = mutableListOf<String>()

    /** 保护 legacy fallback 文件读写和内存镜像的并发锁。 */
    private val legacyStoreLock = ReentrantLock()

    init {
        loadFromDisk()
    }

    /** 获取已安装应用列表。 */
    fun getInstalledApps(): List<InstalledApp> = legacyStoreLock.withLock { installedApps.toList() }

    fun getRecentlyOpenedPackages(): List<String> = legacyStoreLock.withLock {
        val facadeValue = localStoreFacade.getSetting(LocalStoreKeys.RECENTLY_OPENED_PACKAGES)?.value?.let(::decodeStringList).orEmpty()
        LocalStoreFallbackPolicy.preferFacadeList(facadeValue, recentlyOpenedPackages.toList()).take(MAX_RECENTLY_OPENED_PACKAGES)
    }

    fun recordRecentlyOpenedPackage(packageName: String) {
        val normalized = packageName.trim()
        if (normalized.isBlank()) {
            return
        }
        legacyStoreLock.withLock {
            val updated = (listOf(normalized) + getRecentlyOpenedPackagesLocked()).distinct().take(MAX_RECENTLY_OPENED_PACKAGES)
            recentlyOpenedPackages.clear()
            recentlyOpenedPackages.addAll(updated)
            localStoreFacade.saveSetting(
                SettingsEntity(key = LocalStoreKeys.RECENTLY_OPENED_PACKAGES, value = encodeStringList(updated), updatedAt = System.currentTimeMillis()),
            )
            persistLocked()
        }
    }

    /** 保存已安装应用，并同步到结构化存储和 legacy fallback。 */
    fun saveInstalledApp(app: InstalledApp) = legacyStoreLock.withLock {
        installedApps.removeAll { it.appId == app.appId }
        installedApps.add(app)
        localStoreFacade.saveInstalledApp(InstalledAppEntity(appId = app.appId, packageName = app.packageName, name = app.name, versionName = app.versionName, versionCode = app.versionCode))
        persistLocked()
    }

    /** 判断指定应用是否已经安装。 */
    fun isInstalled(appId: String): Boolean = legacyStoreLock.withLock {
        installedApps.any { it.appId == appId }
    }

    /** 保存已下载 APK 的路径引用。 */
    fun saveDownloadedApk(appId: String, apkPath: String) = legacyStoreLock.withLock {
        downloadedApkPaths[appId] = apkPath
        val file = File(apkPath)
        localStoreFacade.saveDownloadArtifactRef(
            DownloadArtifactRefEntity(
                appId = appId,
                apkPath = apkPath,
                fileSize = if (file.exists()) file.length() else 0L,
                fileExists = file.exists(),
                updatedAt = System.currentTimeMillis(),
            ),
        )
        persistLocked()
    }

    /** 获取仍然有效的 APK 路径。 */
    fun getDownloadedApk(appId: String): String? = legacyStoreLock.withLock {
        val facadePath = localStoreFacade.getDownloadArtifactRef(appId)?.apkPath?.takeIf { File(it).exists() }
        val legacyPath = downloadedApkPaths[appId]?.takeIf { File(it).exists() }
        LocalStoreFallbackPolicy.preferFacade(facadePath, legacyPath)
    }

    /**
     * 获取指定应用默认的下载目标文件。
     *
     * 使用原始 appId 的 SHA-256 磁盘键，避免点、下划线和大小写在文件系统中产生别名。
     * 旧版 APK 只通过持久化的路径引用读取，不猜测或复用旧文件名，防止覆盖其他应用。
     */
    fun getOrCreateDownloadFile(appId: String): File {
        val diskKey = MessageDigest.getInstance("SHA-256").digest(appId.toByteArray(Charsets.UTF_8))
            .joinToString("") { byte -> "%02x".format(byte.toInt() and 0xff) }
        val target = File(downloadDir, "apk-$diskKey.apk")
        check(target.canonicalFile.parentFile == downloadDir.canonicalFile) {
            "Blocked download path traversal"
        }
        return target
    }

    /** 获取当前策略设置。 */
    fun getPolicySettings(): PolicySettings = legacyStoreLock.withLock {
        val facadeValue = localStoreFacade.getSetting(LocalStoreKeys.POLICY_SETTINGS)?.value?.let { decodePolicySettings(it) }
        LocalStoreFallbackPolicy.preferFacade(facadeValue, policySettings) ?: PolicySettings()
    }

    /** 保存策略设置。 */
    fun savePolicySettings(settings: PolicySettings) = legacyStoreLock.withLock {
        policySettings = settings
        localStoreFacade.saveSetting(
            SettingsEntity(key = LocalStoreKeys.POLICY_SETTINGS, value = encodePolicySettings(settings), updatedAt = System.currentTimeMillis()),
        )
        persistLocked()
    }

    /** 保存 staged upgrade 的目标版本。 */
    fun stageUpgradeVersion(appId: String, versionName: String) = legacyStoreLock.withLock {
        stagedUpgradeVersions[appId] = versionName
        localStoreFacade.saveSetting(SettingsEntity(key = LocalStoreKeys.stagedUpgrade(appId), value = versionName, updatedAt = System.currentTimeMillis()))
        persistLocked()
    }

    /** 读取并消费 staged upgrade 版本号。 */
    fun consumeStagedUpgradeVersion(appId: String): String? = legacyStoreLock.withLock {
        val facadeKey = LocalStoreKeys.stagedUpgrade(appId)
        val facadeValue = localStoreFacade.getSetting(facadeKey)?.value
        val legacyValue = stagedUpgradeVersions.remove(appId)
        localStoreFacade.removeSetting(facadeKey)
        persistLocked()
        facadeValue ?: legacyValue
    }

    /** 只读取 staged upgrade 版本号，不执行消费。 */
    fun peekStagedUpgradeVersion(appId: String): String? = legacyStoreLock.withLock {
        LocalStoreFallbackPolicy.preferFacade(localStoreFacade.getSetting(LocalStoreKeys.stagedUpgrade(appId))?.value, stagedUpgradeVersions[appId])
    }

    /** 保存下载任务记录。 */
    fun saveDownloadTask(record: DownloadTaskRecord) = legacyStoreLock.withLock {
        downloadTasks[record.appId] = record
        localStoreFacade.saveDownloadTask(DownloadTaskMapper.toEntity(record))
        persistLocked()
    }

    /** 获取指定应用的下载任务记录。 */
    fun getDownloadTask(appId: String): DownloadTaskRecord? = legacyStoreLock.withLock {
        val facadeRecord = localStoreFacade.getDownloadTask(appId)?.let { DownloadTaskMapper.fromEntity(it) }
        LocalStoreFallbackPolicy.preferFacade(facadeRecord, downloadTasks[appId])
    }

    /** 获取所有下载任务记录。 */
    fun getAllDownloadTasks(): List<DownloadTaskRecord> = legacyStoreLock.withLock {
        val facadeTasks = localStoreFacade.getAllDownloadTasks().map { DownloadTaskMapper.fromEntity(it) }
        val legacyTasks = downloadTasks.values.sortedByDescending { it.updatedAt }
        LocalStoreFallbackPolicy.preferFacadeList(facadeTasks, legacyTasks)
    }

    /** 删除指定应用的下载任务。 */
    fun removeDownloadTask(appId: String) = legacyStoreLock.withLock {
        downloadTasks.remove(appId)
        downloadSegments.remove(appId)
        localStoreFacade.removeDownloadTask(appId)
        persistLocked()
    }

    /** 保存指定应用的下载分片记录。 */
    fun saveDownloadSegments(appId: String, segments: List<DownloadSegmentRecord>) = legacyStoreLock.withLock {
        downloadSegments[appId] = segments
        localStoreFacade.saveDownloadSegments(appId, segments.map { DownloadTaskMapper.toSegmentEntity(it) })
        persistLocked()
    }

    /** 获取指定应用的下载分片记录。 */
    fun getDownloadSegments(appId: String): List<DownloadSegmentRecord> = legacyStoreLock.withLock {
        val facadeSegments = localStoreFacade.getDownloadSegments(appId).map { DownloadTaskMapper.fromSegmentEntity(it) }
        val legacySegments = downloadSegments[appId].orEmpty()
        LocalStoreFallbackPolicy.preferFacadeList(facadeSegments, legacySegments)
    }

    /**
     * 清理所有已完成或已取消的下载任务。
     *
     * 任务事实以 facade 为准，legacy 内存镜像只是历史兼容视图；只遍历 `downloadTasks`
     * 会让只写入 facade 的任务永远清不掉（界面上「清理已完成」看起来没有反应）。
     */
    fun clearCompletedDownloadTasks(): Int = legacyStoreLock.withLock {
        val targets = (localStoreFacade.getAllDownloadTasks().map(DownloadTaskMapper::fromEntity) + downloadTasks.values)
            .distinctBy { it.appId }
            .filter { it.status == DownloadStatus.COMPLETED || it.status == DownloadStatus.CANCELED }
        targets.forEach { task ->
            // 已取消任务的 APK 不能再复用，需要顺带清理本地文件引用。
            if (task.status == DownloadStatus.CANCELED) {
                downloadedApkPaths.remove(task.appId)
                localStoreFacade.removeDownloadArtifactRef(task.appId)
                getOrCreateDownloadFile(task.appId).takeIf { it.exists() }?.delete()
            }
            downloadTasks.remove(task.appId)
            downloadSegments.remove(task.appId)
            localStoreFacade.removeDownloadTask(task.appId)
        }
        if (targets.isNotEmpty()) persistLocked()
        targets.size
    }

    /** 删除本应用的新格式 APK 与路径引用。旧文件可能被多个 appId 共享，保留它以免误删。 */
    fun clearDownloadedApk(appId: String) = legacyStoreLock.withLock {
        val file = getOrCreateDownloadFile(appId)
        if (file.exists() && !file.delete()) throw java.io.IOException("Unable to delete APK for $appId")
        downloadedApkPaths.remove(appId)
        localStoreFacade.removeDownloadArtifactRef(appId)
        persistLocked()
    }

    /** 获取下载偏好设置。 */
    fun getDownloadPreferences(): DownloadPreferences = legacyStoreLock.withLock {
        val facadeValue = localStoreFacade.getSetting(LocalStoreKeys.DOWNLOAD_PREFERENCES)?.value?.let { decodeDownloadPreferences(it) }
        LocalStoreFallbackPolicy.preferFacade(facadeValue, downloadPreferences) ?: DownloadPreferences()
    }

    /** 保存下载偏好设置。 */
    fun saveDownloadPreferences(preferences: DownloadPreferences) = legacyStoreLock.withLock {
        downloadPreferences = preferences
        localStoreFacade.saveSetting(
            SettingsEntity(key = LocalStoreKeys.DOWNLOAD_PREFERENCES, value = encodeDownloadPreferences(preferences), updatedAt = System.currentTimeMillis()),
        )
        persistLocked()
    }

    // ==================== loadFromDisk 解析辅助方法 ====================

    /** 不加锁版本的 getRecentlyOpenedPackages，仅供已持锁方法内部调用。 */
    private fun getRecentlyOpenedPackagesLocked(): List<String> {
        val facadeValue = localStoreFacade.getSetting(LocalStoreKeys.RECENTLY_OPENED_PACKAGES)?.value?.let(::decodeStringList).orEmpty()
        return LocalStoreFallbackPolicy.preferFacadeList(facadeValue, recentlyOpenedPackages.toList()).take(MAX_RECENTLY_OPENED_PACKAGES)
    }

    /** 从 JSON 数组解析已安装应用列表。 */
    private fun parseInstalledApps(array: JSONArray?): List<InstalledApp> {
        if (array == null) {
            return emptyList()
        }
        return List(array.length()) { index ->
            val item = array.getJSONObject(index)
            InstalledApp(
                appId = item.optString("appId"),
                packageName = item.optString("packageName"),
                name = item.optString("name"),
                versionName = item.optString("versionName"),
                versionCode = item.optLong("versionCode", 0L),
            )
        }
    }

    /** 从 JSON 数组解析下载任务，返回 appId -> record 映射。 */
    private fun parseDownloadTasks(array: JSONArray?): Map<String, DownloadTaskRecord> {
        if (array == null) {
            return emptyMap()
        }
        val result = mutableMapOf<String, DownloadTaskRecord>()
        repeat(array.length()) { index ->
            val item = array.getJSONObject(index)
            val record = DownloadTaskRecord(
                taskId = item.optString("taskId"),
                appId = item.optString("appId"),
                status = runCatching { DownloadStatus.valueOf(item.optString("status")) }.getOrElse { DownloadStatus.IDLE },
                progress = item.optInt("progress"),
                targetFilePath = item.optString("targetFilePath"),
                downloadedBytes = item.optLong("downloadedBytes"),
                totalBytes = item.optLong("totalBytes"),
                speedBytesPerSec = item.optLong("speedBytesPerSec"),
                failureCode = item.optString("failureCode").ifBlank { null },
                failureMessage = item.optString("failureMessage").ifBlank { null },
                retryCount = item.optInt("retryCount", 0),
                downloadUrl = item.optString("downloadUrl").ifBlank { null },
                tempDirPath = item.optString("tempDirPath").ifBlank { null },
                eTag = item.optString("eTag").ifBlank { null },
                lastModified = item.optString("lastModified").ifBlank { null },
                supportsRange = item.optBoolean("supportsRange", false),
                checksumType = item.optString("checksumType").ifBlank { null },
                checksumValue = item.optString("checksumValue").ifBlank { null },
                segmentCount = item.optInt("segmentCount", DEFAULT_SEGMENT_COUNT).coerceAtLeast(DEFAULT_SEGMENT_COUNT),
                createdAt = item.optLong("createdAt", item.optLong("updatedAt")),
                updatedAt = item.optLong("updatedAt"),
            )
            result[record.appId] = record
        }
        return result
    }

    /** 从 JSON 对象解析下载分片，返回 appId -> 分片列表映射。 */
    private fun parseDownloadSegments(obj: JSONObject?): Map<String, List<DownloadSegmentRecord>> {
        if (obj == null) {
            return emptyMap()
        }
        val result = mutableMapOf<String, List<DownloadSegmentRecord>>()
        obj.keys().forEach { appId ->
            val arr = obj.optJSONArray(appId) ?: JSONArray()
            val list = mutableListOf<DownloadSegmentRecord>()
            repeat(arr.length()) { index ->
                val item = arr.getJSONObject(index)
                list += DownloadSegmentRecord(
                    segmentId = item.optString("segmentId"),
                    taskId = item.optString("taskId"),
                    index = item.optInt("index"),
                    startByte = item.optLong("startByte"),
                    endByte = item.optLong("endByte"),
                    downloadedBytes = item.optLong("downloadedBytes"),
                    status = item.optString("status"),
                    tmpFilePath = item.optString("tmpFilePath"),
                    retryCount = item.optInt("retryCount", 0),
                    createdAt = item.optLong("createdAt"),
                    updatedAt = item.optLong("updatedAt"),
                )
            }
            result[appId] = list
        }
        return result
    }

    /** 从 JSON 对象解析下载偏好，对象为 null 时返回 null 表示无数据。 */
    private fun parseDownloadPreferences(obj: JSONObject?): DownloadPreferences? {
        if (obj == null) {
            return null
        }
        return DownloadPreferences(
            autoResumeOnLaunch = obj.optBoolean("autoResumeOnLaunch", false),
            autoRetryEnabled = obj.optBoolean("autoRetryEnabled", true),
            maxAutoRetryCount = obj.optInt("maxAutoRetryCount", 2).coerceAtLeast(0),
        )
    }

    /** 从 JSON 对象解析策略设置，对象为 null 时返回 null 表示无数据。 */
    private fun parsePolicySettings(obj: JSONObject?): PolicySettings? {
        if (obj == null) {
            return null
        }
        return PolicySettings(
            wifiConnected = obj.optBoolean("wifiConnected", true),
            parkingMode = obj.optBoolean("parkingMode", true),
            lowStorageMode = obj.optBoolean("lowStorageMode", false),
        )
    }

    private fun parseStringList(array: JSONArray?): List<String> {
        if (array == null) {
            return emptyList()
        }
        return List(array.length()) { index -> array.optString(index) }.map { it.trim() }.filter { it.isNotBlank() }
    }

    /** 从 legacy fallback 文件恢复当前内存镜像。 */
    private fun loadFromDisk() {
        legacyStoreLock.withLock {
            if (!storeFile.exists()) {
                return
            }
            runCatching {
                val root = JSONObject(storeFile.readText(Charsets.UTF_8))
                // 先整体解析到临时变量，成功后再一次性替换内存镜像：
                // 逐段 clear+重填时若中途抛错，会留下「installedApps 已更新、downloadTasks 仍空」的半更新状态。
                val parsedInstalled = parseInstalledApps(root.optJSONArray("installedApps"))
                val parsedApkPaths = mutableMapOf<String, String>()
                root.optJSONObject("downloadedApkPaths")?.let { obj ->
                    obj.keys().forEach { key -> parsedApkPaths[key] = obj.optString(key) }
                }
                val parsedStaged = mutableMapOf<String, String>()
                root.optJSONObject("stagedUpgradeVersions")?.let { obj ->
                    obj.keys().forEach { key -> parsedStaged[key] = obj.optString(key) }
                }
                val parsedTasks = parseDownloadTasks(root.optJSONArray("downloadTasks"))
                val parsedSegments = parseDownloadSegments(root.optJSONObject("downloadSegments"))
                val parsedPreferences = parseDownloadPreferences(root.optJSONObject("downloadPreferences"))
                val parsedPolicy = parsePolicySettings(root.optJSONObject("policySettings"))
                val parsedRecent = parseStringList(root.optJSONArray("recentlyOpenedPackages"))

                installedApps.clear()
                installedApps.addAll(parsedInstalled)
                downloadedApkPaths.clear()
                downloadedApkPaths.putAll(parsedApkPaths)
                stagedUpgradeVersions.clear()
                stagedUpgradeVersions.putAll(parsedStaged)
                downloadTasks.clear()
                downloadTasks.putAll(parsedTasks)
                downloadSegments.clear()
                downloadSegments.putAll(parsedSegments)
                parsedPreferences?.let { downloadPreferences = it }
                parsedPolicy?.let { policySettings = it }
                recentlyOpenedPackages.clear()
                recentlyOpenedPackages.addAll(parsedRecent)
            }.onFailure {
                // legacy 仅是兼容镜像（facade 为权威），解析失败不阻断启动，但必须留下诊断。
                logger.w("AppLocalDataSource", "Unable to load legacy local store; falling back to facade", it)
            }
        }
    }

    // ==================== persist 序列化辅助方法 ====================

    /** 将已安装应用列表序列化为 JSON 数组。 */
    private fun buildInstalledAppsJson(): JSONArray = JSONArray().apply {
        installedApps.forEach { app ->
            put(
                JSONObject().apply {
                    put("appId", app.appId)
                    put("packageName", app.packageName)
                    put("name", app.name)
                    put("versionName", app.versionName)
                    put("versionCode", app.versionCode)
                },
            )
        }
    }

    /** 将下载任务序列化为 JSON 数组。 */
    private fun buildDownloadTasksJson(): JSONArray = JSONArray().apply {
        downloadTasks.values.forEach { task ->
            put(
                JSONObject().apply {
                    put("taskId", task.taskId)
                    put("appId", task.appId)
                    put("status", task.status.name)
                    put("progress", task.progress)
                    put("targetFilePath", task.targetFilePath)
                    put("downloadedBytes", task.downloadedBytes)
                    put("totalBytes", task.totalBytes)
                    put("speedBytesPerSec", task.speedBytesPerSec)
                    put("failureCode", task.failureCode)
                    put("failureMessage", task.failureMessage)
                    put("retryCount", task.retryCount)
                    put("downloadUrl", task.downloadUrl)
                    put("tempDirPath", task.tempDirPath)
                    put("eTag", task.eTag)
                    put("lastModified", task.lastModified)
                    put("supportsRange", task.supportsRange)
                    put("checksumType", task.checksumType)
                    put("checksumValue", task.checksumValue)
                    put("segmentCount", task.segmentCount)
                    put("createdAt", task.createdAt)
                    put("updatedAt", task.updatedAt)
                },
            )
        }
    }

    /** 将下载分片序列化为 JSON 对象。 */
    private fun buildDownloadSegmentsJson(): JSONObject = JSONObject().apply {
        downloadSegments.forEach { (appId, segments) ->
            put(
                appId,
                JSONArray().apply {
                    segments.forEach { seg ->
                        put(
                            JSONObject().apply {
                                put("segmentId", seg.segmentId)
                                put("taskId", seg.taskId)
                                put("index", seg.index)
                                put("startByte", seg.startByte)
                                put("endByte", seg.endByte)
                                put("downloadedBytes", seg.downloadedBytes)
                                put("status", seg.status)
                                put("tmpFilePath", seg.tmpFilePath)
                                put("retryCount", seg.retryCount)
                                put("createdAt", seg.createdAt)
                                put("updatedAt", seg.updatedAt)
                            },
                        )
                    }
                },
            )
        }
    }

    private fun buildStringArray(values: List<String>): JSONArray = JSONArray().apply {
        values.forEach { value -> put(value) }
    }

    /** 将 JSON 原子写入 legacy fallback 文件（先写临时文件再替换）。 */
    private fun writeLegacyStore(root: JSONObject) {
        storeFile.parentFile?.mkdirs()
        // 先写临时文件再原子替换，与 VersionedJsonStore 对齐：绝不退化为 copy+delete，
        // 否则 copy 中途崩溃会留下半写 legacy 文件。同目录 rename 在同卷内原子。
        val tempFile = File(storeFile.parentFile, storeFile.name + LEGACY_TEMP_FILE_SUFFIX)
        tempFile.writeText(root.toString(), Charsets.UTF_8)
        val moved = runCatching {
            Files.move(tempFile.toPath(), storeFile.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
            true
        }.getOrElse { false }
        if (!moved) {
            Files.move(tempFile.toPath(), storeFile.toPath(), StandardCopyOption.REPLACE_EXISTING)
        }
    }

    /** 将下载偏好编码为 JSON 字符串。 */
    private fun encodeDownloadPreferences(value: DownloadPreferences): String = JSONObject().apply {
        put("autoResumeOnLaunch", value.autoResumeOnLaunch)
        put("autoRetryEnabled", value.autoRetryEnabled)
        put("maxAutoRetryCount", value.maxAutoRetryCount)
    }.toString()

    /** 从 JSON 字符串解码下载偏好；无法解析时返回 null，交给 legacy 镜像或默认值兜底。 */
    private fun decodeDownloadPreferences(raw: String): DownloadPreferences? = runCatching {
        val json = JSONObject(raw)
        DownloadPreferences(
            autoResumeOnLaunch = json.optBoolean("autoResumeOnLaunch", false),
            autoRetryEnabled = json.optBoolean("autoRetryEnabled", true),
            maxAutoRetryCount = json.optInt("maxAutoRetryCount", 2).coerceAtLeast(0),
        )
    }.onFailure { logger.w("AppLocalDataSource", "Unable to decode stored download preferences; using legacy or defaults", it) }.getOrNull()

    /** 将策略设置编码为 JSON 字符串。 */
    private fun encodePolicySettings(value: PolicySettings): String = JSONObject().apply {
        put("wifiConnected", value.wifiConnected)
        put("parkingMode", value.parkingMode)
        put("lowStorageMode", value.lowStorageMode)
    }.toString()

    /** 从 JSON 字符串解码策略设置；无法解析时返回 null，避免损坏的设置项阻断容器初始化。 */
    private fun decodePolicySettings(raw: String): PolicySettings? = runCatching {
        val json = JSONObject(raw)
        PolicySettings(
            wifiConnected = json.optBoolean("wifiConnected", true),
            parkingMode = json.optBoolean("parkingMode", true),
            lowStorageMode = json.optBoolean("lowStorageMode", false),
        )
    }.onFailure { logger.w("AppLocalDataSource", "Unable to decode stored policy settings; using legacy or defaults", it) }.getOrNull()

    private fun encodeStringList(values: List<String>): String = buildStringArray(values).toString()

    /** 从 JSON 字符串解码字符串列表；无法解析时返回 null，交给 legacy 镜像兜底。 */
    private fun decodeStringList(raw: String): List<String>? = runCatching { parseStringList(JSONArray(raw)) }
        .onFailure { logger.w("AppLocalDataSource", "Unable to decode stored string list; using legacy or defaults", it) }
        .getOrNull()

    /** 调用方必须已持有 legacyStoreLock。将当前 legacy 内存镜像持久化回兼容文件。 */
    private fun persistLocked() {
        val root = JSONObject().apply {
            put("schemaVersion", LEGACY_STORE_SCHEMA_VERSION)
            put("installedApps", buildInstalledAppsJson())
            put(
                "downloadedApkPaths",
                JSONObject().apply {
                    downloadedApkPaths.forEach { (appId, path) -> put(appId, path) }
                },
            )
            put(
                "stagedUpgradeVersions",
                JSONObject().apply {
                    stagedUpgradeVersions.forEach { (appId, version) -> put(appId, version) }
                },
            )
            put("downloadTasks", buildDownloadTasksJson())
            put("downloadSegments", buildDownloadSegmentsJson())
            put(
                "downloadPreferences",
                JSONObject().apply {
                    put("autoResumeOnLaunch", downloadPreferences.autoResumeOnLaunch)
                    put("autoRetryEnabled", downloadPreferences.autoRetryEnabled)
                    put("maxAutoRetryCount", downloadPreferences.maxAutoRetryCount)
                },
            )
            put(
                "policySettings",
                JSONObject().apply {
                    put("wifiConnected", policySettings.wifiConnected)
                    put("parkingMode", policySettings.parkingMode)
                    put("lowStorageMode", policySettings.lowStorageMode)
                },
            )
            put("recentlyOpenedPackages", buildStringArray(recentlyOpenedPackages))
        }
        writeLegacyStore(root)
    }

    private companion object {
        /** legacy fallback 文件当前 schema 版本。 */
        const val LEGACY_STORE_SCHEMA_VERSION = 1

        /** legacy fallback 临时文件后缀。 */
        const val LEGACY_TEMP_FILE_SUFFIX = ".tmp"

        /** 默认下载分片数量。 */
        const val DEFAULT_SEGMENT_COUNT = 1

        const val MAX_RECENTLY_OPENED_PACKAGES = 6
    }
}
