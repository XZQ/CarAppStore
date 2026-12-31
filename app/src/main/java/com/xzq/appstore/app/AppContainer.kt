package com.xzq.appstore.app

import android.content.Context
import com.xzq.appstore.BuildConfig
import com.xzq.appstore.common.base.AppServices
import com.xzq.appstore.core.downloader.DownloadSourceResolver
import com.xzq.appstore.core.downloader.DownloadSourceResolverConfig
import com.xzq.appstore.core.downloader.DownloadStore
import com.xzq.appstore.core.downloader.RealFileDownloader
import com.xzq.appstore.core.downloader.SimulatedFileDownloader
import com.xzq.appstore.core.installer.AndroidInstallPermissionGateway
import com.xzq.appstore.core.installer.AndroidOwnedInstallSessionGateway
import com.xzq.appstore.core.installer.AndroidPackageIdentityVerifier
import com.xzq.appstore.core.installer.ApkVerificationPolicy
import com.xzq.appstore.core.installer.InstallSessionStore
import com.xzq.appstore.core.installer.InstallSessionReconciler
import com.xzq.appstore.core.installer.InstallUserActionDispatcher
import com.xzq.appstore.core.installer.RealPackageInstaller
import com.xzq.appstore.core.installer.SystemPackageInstallerSessionAdapter
import com.xzq.appstore.core.logger.AppLogger
import com.xzq.appstore.core.policy.AndroidPolicyRuntimeSignalProvider
import com.xzq.appstore.core.policy.BroadcastVehicleStateSignalProvider
import com.xzq.appstore.core.policy.StaticVehicleStateSignalProvider
import com.xzq.appstore.core.policy.VehicleRuntimeState
import com.xzq.appstore.core.policy.VehicleStateSignalProvider
import com.xzq.appstore.core.tracker.EventTracker
import com.xzq.appstore.core.tracker.FileEventTracker
import com.xzq.appstore.data.datasource.local.AppLocalDataSource
import com.xzq.appstore.data.datasource.remote.AppCatalogTrustPolicy
import com.xzq.appstore.data.datasource.remote.AppRemoteDataSource
import com.xzq.appstore.data.datasource.remote.DownloadSourceCatalog
import com.xzq.appstore.data.datasource.remote.HttpUrlConnectionAppCatalogHttpClient
import com.xzq.appstore.data.datasource.system.AndroidStorageInfoProvider
import com.xzq.appstore.data.datasource.system.AppSystemDataSource
import com.xzq.appstore.data.downloadenv.DownloadEnvironment
import com.xzq.appstore.data.downloadenv.DownloadEnvironmentEntry
import com.xzq.appstore.data.downloadenv.LocalDownloadEnvironmentProvider
import com.xzq.appstore.data.local.store.JsonBackedLocalStoreFacade
import com.xzq.appstore.data.local.store.LocalStoreFacade
import com.xzq.appstore.data.model.ClientPlatformCapabilities
import com.xzq.appstore.data.repository.AppRepository
import com.xzq.appstore.data.repository.RealAppRepository
import com.xzq.appstore.domain.appmanager.AppManager
import com.xzq.appstore.domain.appmanager.DefaultAppManager
import com.xzq.appstore.domain.download.DefaultDownloadManager
import com.xzq.appstore.domain.download.DownloadManager
import com.xzq.appstore.domain.install.DefaultInstallManager
import com.xzq.appstore.domain.install.InstallManager
import com.xzq.appstore.domain.policy.DefaultPolicyCenter
import com.xzq.appstore.domain.policy.PolicyCenter
import com.xzq.appstore.domain.state.DefaultStateCenter
import com.xzq.appstore.domain.state.StateCenter
import com.xzq.appstore.domain.upgrade.DefaultUpgradeManager
import com.xzq.appstore.domain.upgrade.UpgradeManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch

/**
 * AppContainer 是当前 app 壳层的主装配入口。
 *
 * 它的职责是：
 * 1. 创建跨页面共享的核心依赖；
 * 2. 把 data / core / business 中的实现装配起来；
 * 3. 向 UI 壳层提供稳定的对象入口。
 *
 * 目前不把它继续拆成更细的 bootstrap/assembly 对象，
 * 但已经把文件路径等细节收敛到 AppStoragePaths，减少壳层中的散乱引用。
 */
class AppContainer(context: Context) : AppServices {
    /** 应用级上下文，避免持有页面级 context 导致泄漏。 */
    private val appContext = context.applicationContext

    /** 统一管理应用壳层会用到的本地文件路径。 */
    private val storagePaths: AppStoragePaths by lazy { AppStoragePaths(appContext) }

    /** 日志器，当前作为全局基础能力在壳层统一创建。 */
    override val logger: AppLogger by lazy { AppLogger() }

    /** 打点器，供下载、安装、升级等链路复用。 */
    private val eventTrackerDelegate = lazy { FileEventTracker(storagePaths.eventLogFile, logger = logger) }
    override val eventTracker: EventTracker by eventTrackerDelegate

    /** 统一数据层访问入口，当前默认采用结构化 JSON 落盘实现。 */
    val localStoreFacade: LocalStoreFacade by lazy {
        JsonBackedLocalStoreFacade(storagePaths.structuredLocalStoreFile)
    }

    /** 下载环境配置入口，当前优先从统一数据层读取，并保留兼容兜底逻辑。 */
    override val downloadEnvironmentProvider: LocalDownloadEnvironmentProvider by lazy {
        LocalDownloadEnvironmentProvider(appContext, localStoreFacade)
    }

    /** 下载环境入口对象，用来统一读取当前下载环境配置。 */
    private val downloadEnvironmentEntry by lazy {
        DownloadEnvironmentEntry(downloadEnvironmentProvider)
    }

    /** 当前生效的下载环境配置快照。 */
    private val downloadEnvConfig by lazy {
        downloadEnvironmentEntry.currentConfig()
    }

    /** 生产认证接入层写入短期令牌；两种 audience 独立管理，不保存到磁盘或构建配置。 */
    val catalogCredentials by lazy {
        val endpointUrl = if (downloadEnvConfig.runtimeCatalogAuthentication) {
            requireNotNull(downloadEnvConfig.catalogEndpointUrl) {
                "RUNTIME 目录鉴权要求配置 CARAPPSTORE_CATALOG_PROD_URL"
            }
        } else null
        com.xzq.appstore.core.auth.RuntimeBearerCredentials(endpointUrl)
    }
    val downloadCredentials by lazy {
        val baseUrl = if (downloadEnvConfig.runtimeDownloadAuthentication) {
            require(downloadEnvConfig.downloadBaseUrl.isNotBlank()) {
                "RUNTIME 下载鉴权要求配置 CARAPPSTORE_DOWNLOAD_PROD_BASE_URL"
            }
            downloadEnvConfig.downloadBaseUrl
        } else null
        com.xzq.appstore.core.auth.RuntimeBearerCredentials(baseUrl)
    }

    /** 远端数据源，根据当前下载环境切换下载源目录。 */
    private val remoteDataSource: AppRemoteDataSource by lazy {
        AppRemoteDataSource(
            context = appContext,
            sourceCatalog = DownloadSourceCatalog(downloadEnvConfig),
            catalogEndpointUrl = downloadEnvConfig.catalogEndpointUrl,
            catalogRequestHeaders = downloadEnvConfig.catalogRequestHeaders,
            httpClient = HttpUrlConnectionAppCatalogHttpClient(catalogCredentials::headersFor),
            catalogCacheFile = storagePaths.remoteCatalogCacheFile,
            catalogCacheMetadataFile = storagePaths.remoteCatalogCacheMetadataFile,
            catalogTrustPolicy = catalogTrustPolicy,
        )
    }

    /** 本地数据源，当前已开始统一接入结构化访问入口。 */
    private val localDataSource: AppLocalDataSource by lazy {
        AppLocalDataSource(appContext, localStoreFacade)
    }

    /** 系统数据源，封装系统安装应用、包信息等读取能力。 */
    private val systemDataSource: AppSystemDataSource by lazy {
        AppSystemDataSource(appContext)
    }

    /** 仓库层装配入口，负责聚合远端、本地、系统三类数据。 */
    val repository: AppRepository by lazy {
        RealAppRepository(remoteDataSource, localDataSource, systemDataSource)
    }

    /** 全局状态中心。 */
    override val stateCenter: StateCenter by lazy { DefaultStateCenter() }

    /** 当前仓库交付 Android 客户端，其他平台客户端应在各自装配入口替换该值。 */
    private val platformCapabilities = ClientPlatformCapabilities()

    /** OEM 车载策略仅在广播动作与驻车字段都配置完整时启用；口径与信号提供者一致（先 trim 再判空）。 */
    private val vehicleInstallPolicyEnabled: Boolean by lazy {
        BuildConfig.CARAPPSTORE_OEM_VEHICLE_ACTION.trim().isNotEmpty() &&
            BuildConfig.CARAPPSTORE_OEM_PARKING_EXTRA.trim().isNotEmpty()
    }

    /** 可选车况信号提供者；通用平台使用静态兜底但不会启用驻车限制。 */
    private val vehicleStateSignalProvider: VehicleStateSignalProvider by lazy {
        val action = BuildConfig.CARAPPSTORE_OEM_VEHICLE_ACTION.trim()
        val parkingExtra = BuildConfig.CARAPPSTORE_OEM_PARKING_EXTRA.trim()
        if (BuildConfig.DEBUG && downloadEnvConfig.environment == DownloadEnvironment.LOCAL_SIM) {
            StaticVehicleStateSignalProvider(VehicleRuntimeState(parkingMode = true, sourceName = "local-sim"))
        } else if (action.isNotBlank() && parkingExtra.isNotBlank()) {
            BroadcastVehicleStateSignalProvider(
                context = appContext,
                action = action,
                parkingExtraName = parkingExtra,
                powerExtraName = BuildConfig.CARAPPSTORE_OEM_POWER_EXTRA.trim(),
                broadcastPermission = BuildConfig.CARAPPSTORE_OEM_VEHICLE_PERMISSION.trim(),
            )
        } else {
            StaticVehicleStateSignalProvider()
        }
    }

    /** 策略实时信号提供者；保留 lazy 委托，供 shutdown 判断是否已初始化再释放监听。 */
    private val runtimeSignalProviderDelegate = lazy {
        AndroidPolicyRuntimeSignalProvider(
            context = appContext,
            vehicleStateSignalProvider = vehicleStateSignalProvider,
            vehicleInstallPolicyEnabled = vehicleInstallPolicyEnabled,
            logger = logger,
        )
    }
    private val runtimeSignalProvider by runtimeSignalProviderDelegate

    /** 提供设备可用存储空间查询。 */
    private val storageInfoProvider by lazy {
        AndroidStorageInfoProvider(appContext)
    }

    /** 全局策略中心。 */
    private val policyCenterDelegate = lazy {
        DefaultPolicyCenter(storageInfoProvider, localDataSource, runtimeSignalProvider)
    }
    override val policyCenter: PolicyCenter by policyCenterDelegate

    /** 下载执行器：优先走真实下载器，下载源策略不允许真实 HTTP 时回退模拟实现。 */
    private val fileDownloader by lazy {
        RealFileDownloader(
            store = DownloadStore(storagePaths.downloadsDir),
            sourceResolver = DownloadSourceResolver(
                DownloadSourceResolverConfig(
                    defaultSourcePolicy = downloadEnvConfig.defaultSourcePolicy,
                    allowMockSource = downloadEnvConfig.allowMockSource,
                    allowDirectHttp = downloadEnvConfig.allowDirectHttp,
                ),
            ),
            fallbackDownloader = SimulatedFileDownloader(),
            requestHeadersProvider = downloadCredentials::headersFor,
            availableSpace = storageInfoProvider::writableSpaceBytes,
        )
    }

    /** 安装会话存储，当前同时服务安装器与安装中心。 */
    override val installSessionStore: InstallSessionStore by lazy {
        InstallSessionStore(storagePaths.installSessionsFile)
    }

    /** 安装确认动作分发器，供壳层统一拉起系统确认页。 */
    override val installUserActionDispatcher: InstallUserActionDispatcher by lazy {
        InstallUserActionDispatcher()
    }

    /** 统一读取安装前 APK archive 与安装后 PackageManager 事实。 */
    private val packageIdentityVerifier by lazy { AndroidPackageIdentityVerifier(appContext) }

    /** 查询并清理本应用遗留的平台安装会话。 */
    private val ownedInstallSessionGateway by lazy { AndroidOwnedInstallSessionGateway(appContext) }

    /** 冷启动安装会话对账入口。 */
    private val installSessionReconciler by lazy {
        InstallSessionReconciler(installSessionStore, ownedInstallSessionGateway, packageIdentityVerifier)
    }

    /** 系统安装 Session 适配器，供真实安装器复用。 */
    private val packageInstallerSessionAdapter by lazy {
        SystemPackageInstallerSessionAdapter(appContext, installUserActionDispatcher)
    }

    /** 仅 Debug+LOCAL_SIM 允许目录与 APK 缺少 versionCode / 签名摘要。 */
    private val allowMissingTrustMetadata: Boolean by lazy {
        BuildConfig.DEBUG && downloadEnvConfig.environment == DownloadEnvironment.LOCAL_SIM
    }

    /** 目录解析阶段就拒绝缺少 versionCode / 签名摘要的条目，避免用户点到安装才失败。 */
    private val catalogTrustPolicy: AppCatalogTrustPolicy by lazy {
        if (allowMissingTrustMetadata) AppCatalogTrustPolicy.RELAXED else AppCatalogTrustPolicy.STRICT
    }

    /** 除 Debug+LOCAL_SIM 外，所有环境都必须提供 versionCode 与签名摘要。 */
    private val apkVerificationPolicy by lazy {
        ApkVerificationPolicy(
            requireVersionCode = !allowMissingTrustMetadata,
            requireSignerCertificate = !allowMissingTrustMetadata,
        )
    }

    /** 安装执行器：走系统安装会话实现，供安装与升级业务编排层复用。 */
    private val packageInstaller by lazy {
        RealPackageInstaller(
            sessionAdapter = packageInstallerSessionAdapter,
            sessionStore = installSessionStore,
            apkVerifier = packageIdentityVerifier,
            installedPackageInspector = packageIdentityVerifier,
            verificationPolicy = apkVerificationPolicy,
            permissionGateway = AndroidInstallPermissionGateway(appContext),
        )
    }

    /** 下载业务编排入口。 */
    val downloadExecutionHost by lazy { AndroidDownloadExecutionHost(appContext) }
    private val artifactAccess = com.xzq.appstore.domain.install.ApkArtifactAccess()
    private val downloadManagerDelegate = lazy {
        DefaultDownloadManager(
            repository = repository,
            stateCenter = stateCenter,
            policyCenter = policyCenter,
            fileDownloader = fileDownloader,
            logger = logger,
            tracker = eventTracker,
            platformCapabilities = platformCapabilities,
            executionHost = downloadExecutionHost,
            artifactAccess = artifactAccess,
        )
    }
    override val downloadManager: DownloadManager by downloadManagerDelegate

    /** 安装业务编排入口。 */
    override val installManager: InstallManager by lazy {
        DefaultInstallManager(
            repository = repository,
            stateCenter = stateCenter,
            policyCenter = policyCenter,
            packageInstaller = packageInstaller,
            artifactAccess = artifactAccess,
            logger = logger,
            tracker = eventTracker,
            platformCapabilities = platformCapabilities,
        )
    }

    /** 升级业务编排入口。 */
    override val upgradeManager: UpgradeManager by lazy {
        DefaultUpgradeManager(
            repository = repository,
            stateCenter = stateCenter,
            policyCenter = policyCenter,
            downloadManager = downloadManager,
            installManager = installManager,
            logger = logger,
            tracker = eventTracker,
            platformCapabilities = platformCapabilities,
            apkVerifier = packageIdentityVerifier,
            apkVerificationPolicy = apkVerificationPolicy,
        )
    }

    /** 应用管理聚合入口，给首页、详情页、我的应用、各任务中心使用。 */
    override val appManager: AppManager by lazy {
        DefaultAppManager(repository, stateCenter, installSessionStore, policyCenter, platformCapabilities)
    }

    private val initializationScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val initialization = initializationScope.async(start = CoroutineStart.LAZY) { initializeServices() }

    /** 只调度初始化；构造容器和启动 Application 时不执行磁盘或系统包查询。 */
    fun startInitialization() { initialization.start() }

    /** 页面与系统服务共用的门控；对账失败会向调用方报告，不能绕过后继续安装。 */
    override suspend fun awaitReady() = initialization.await()

    private fun initializeServices() {
        // 冷启动时先对齐本地记录、平台 Session 与 PackageManager 安装事实，再启动下载链恢复。
        val reconciliation = installSessionReconciler.reconcile()
        logger.d(
            "AppContainer",
            "install session reconciliation completed=${reconciliation.completedSessionCount}, " +
                "interrupted=${reconciliation.interruptedSessionCount}, abandoned=${reconciliation.abandonedPlatformSessionCount}",
        )
        // 访问下载管理器时会触发其初始化逻辑，顺带执行下载任务恢复。
        downloadManager
        // 在同一个 IO 初始化阶段展开页面工厂会读取的依赖。
        installManager
        upgradeManager
        appManager
        installUserActionDispatcher
    }

    /**
     * 释放底层系统监听与协程作用域。
     *
     * 进程退出时系统会自然回收 BroadcastReceiver / NetworkCallback，但在测试与
     * AppContainer 重建场景下必须显式释放，否则会跨用例累积悬挂 receiver。
     */
    suspend fun shutdown() {
        initialization.cancelAndJoin()
        if (downloadManagerDelegate.isInitialized()) downloadManager.close()
        initializationScope.cancel()
        if (policyCenterDelegate.isInitialized()) policyCenter.close()
        if (runtimeSignalProviderDelegate.isInitialized()) runtimeSignalProvider.close()
        if (eventTrackerDelegate.isInitialized()) (eventTracker as FileEventTracker).close()
    }

    /** 系统销毁服务后由容器作用域完成暂停落盘，避免服务自己的作用域先取消清理。 */
    fun pauseDownloadsAfterServiceStop() {
        initializationScope.launch {
            try {
                awaitReady()
                downloadManager.pauseAllDownloads()
            } catch (canceled: CancellationException) {
                throw canceled
            } catch (failure: Exception) {
                logger.w("AppContainer", "Unable to pause downloads after service stop", failure)
            }
        }
    }
}
