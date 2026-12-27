package com.xzq.appstore.app

import android.content.Intent
import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import android.content.ActivityNotFoundException
import android.os.Bundle
import android.provider.Settings
import android.view.View
import android.widget.Button
import android.widget.TextView
import android.widget.FrameLayout
import android.widget.Toast
import androidx.annotation.StringRes
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.enableEdgeToEdge
import androidx.core.content.ContextCompat
import androidx.core.net.toUri
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.app.AlertDialog
import androidx.fragment.app.Fragment
import androidx.fragment.app.FragmentManager
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.lifecycle.withStarted
import com.xzq.appstore.BuildConfig
import com.xzq.appstore.R
import com.xzq.appstore.common.base.AppContainerProvider
import com.xzq.appstore.common.navigation.MainNavigator
import com.xzq.appstore.common.navigation.CatalogSection
import com.xzq.appstore.data.model.TaskCenterStats
import com.xzq.appstore.databinding.ActivityMainBinding
import com.xzq.appstore.feature.detail.DetailFragment
import com.xzq.appstore.feature.downloadmanager.DownloadManagerFragment
import com.xzq.appstore.feature.home.HomeFragment
import com.xzq.appstore.feature.installcenter.InstallCenterFragment
import com.xzq.appstore.feature.myapp.MyAppFragment
import com.xzq.appstore.feature.search.CatalogPage
import com.xzq.appstore.feature.search.SearchFragment
import com.xzq.appstore.feature.upgrade.UpgradeFragment
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import com.xzq.appstore.common.R as CommonR

/**
 * MainActivity 是当前 app 壳层的主页面。
 *
 * 多端契约：
 * - phone / sw600dp：只有 bottomNav 中的 4 个一级按钮（Home / Game / Software / MyApps）。
 * - sw900dp-land：完整 navigationRail + 右侧 desktopSidePanel，附带
 *   Category/Rank/Essential/Debug/DesktopDownload 与 tvDesktopSummary* 视图。
 *
 * 因此 tvDesktopSummaryTitle/Body 与 btnNavCategory/btnNavRank/btnNavEssential/btnNavDebug/btnNavDesktopDownload
 * 只在桌面壳层真实存在；本类用 [optionalButton] / [optionalTextView] 做 nullable 查找，
 * 避免在 phone 布局里塞 0×0 占位视图（旧实现会导致按钮被设点击事件但用户看不见）。
 */
class MainActivity : AppCompatActivity(), MainNavigator {
    private lateinit var binding: ActivityMainBinding
    private var shellReady = false
    private var pendingNavigation: (() -> Unit)? = null
    private val notificationPermission = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (!granted) Toast.makeText(this, R.string.download_notifications_denied, Toast.LENGTH_LONG).show()
    }

    /** 从应用壳层获取的共享服务入口。 */
    private val appServices get() = (applicationContext as AppContainerProvider).appServices

    /** 初始化主页面、导航按钮和安装确认监听。 */
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        binding = ActivityMainBinding.inflate(layoutInflater)
        binding.root.visibility = View.INVISIBLE
        awaitInitialization()
    }

    private fun awaitInitialization() {
        val startupView = TextView(this).apply {
            gravity = android.view.Gravity.CENTER
            setText(R.string.app_initializing)
            setPadding(STARTUP_VIEW_PADDING_PX, STARTUP_VIEW_PADDING_PX, STARTUP_VIEW_PADDING_PX, STARTUP_VIEW_PADDING_PX)
        }
        val root = FrameLayout(this).apply {
            setBackgroundColor(ContextCompat.getColor(this@MainActivity, CommonR.color.car_bg))
            addView(binding.root)
            addView(startupView, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))
        }
        setContentView(root)
        binding.root.addOnLayoutChangeListener { view, _, _, _, _, _, _, _, _ ->
            view.findViewById<View>(R.id.desktopSidePanel)?.let { panel ->
                val widthDp = view.width / resources.displayMetrics.density
                val visible = widthDp >= DESKTOP_SIDE_PANEL_MIN_WIDTH_DP && resources.configuration.fontScale <= DESKTOP_SIDE_PANEL_MAX_FONT_SCALE
                val visibility = if (visible) View.VISIBLE else View.GONE
                if (panel.visibility != visibility) panel.visibility = visibility
            }
        }
        root.applyShellInsets { imeVisible ->
            // 手机键盘展开时让出底部导航空间，保留搜索结果的可视区域。
            binding.root.findViewById<View>(R.id.bottomNav)?.visibility = if (imeVisible) View.GONE else View.VISIBLE
        }
        lifecycleScope.launch {
            try {
                (application as App).appContainer.awaitReady()
            } catch (canceled: CancellationException) {
                throw canceled
            } catch (failure: Exception) {
                appServices.logger.w("MainActivity", "App initialization failed", failure)
                startupView.setText(R.string.app_initialization_failed)
                startupView.setOnClickListener {
                    startupView.isEnabled = false
                    restartApplication()
                }
                return@launch
            }
            lifecycle.withStarted {
                root.removeView(startupView)
                binding.root.visibility = View.VISIBLE
                showAppShell()
            }
        }
    }

    private fun showAppShell() {
        shellReady = true
        bindNavigationClicks()
        supportFragmentManager.addOnBackStackChangedListener(::syncNavigationFromFragment)
        supportFragmentManager.registerFragmentLifecycleCallbacks(object : FragmentManager.FragmentLifecycleCallbacks() {
            override fun onFragmentResumed(fm: FragmentManager, fragment: Fragment) = syncNavigationFromFragment()
        }, false)
        observeInstallUserActions()
        observeTaskSummaryStats()
        observeDownloadNotificationPermission()
        refreshInstalledFacts()

        if (intent.getBooleanExtra(DownloadForegroundService.EXTRA_OPEN_DOWNLOADS, false)) {
            intent.removeExtra(DownloadForegroundService.EXTRA_OPEN_DOWNLOADS)
            openDownloadManager()
        } else if (supportFragmentManager.findFragmentById(R.id.fragmentContainer) == null) {
            openHome()
        }
        syncNavigationFromFragment()
    }

    override fun onPostResume() {
        super.onPostResume()
        pendingNavigation?.let { pendingNavigation = null; it() }
        if (shellReady) {
            syncNavigationFromFragment()
            refreshInstalledFacts()
        }
    }

    private fun refreshInstalledFacts() {
        lifecycleScope.launch {
            try {
                withContext(Dispatchers.IO) { appServices.appManager.refreshInstalledApps() }
            } catch (canceled: CancellationException) {
                throw canceled
            } catch (failure: Exception) {
                appServices.logger.w("MainActivity", "Unable to refresh installed facts", failure)
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        if (shellReady && intent.getBooleanExtra(DownloadForegroundService.EXTRA_OPEN_DOWNLOADS, false)) {
            intent.removeExtra(DownloadForegroundService.EXTRA_OPEN_DOWNLOADS)
            openDownloadManager()
        }
    }

    private fun observeDownloadNotificationPermission() {
        if (Build.VERSION.SDK_INT < 33) return
        val app = application as App
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                app.appContainer.downloadExecutionHost.activeAppIds.collect { ids ->
                    if (ids.isNotEmpty() && !app.notificationPermissionRequested &&
                        ContextCompat.checkSelfPermission(this@MainActivity, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
                        app.notificationPermissionRequested = true
                        notificationPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
                    }
                }
            }
        }
    }

    /** 更新顶部标题栏文案。 */
    override fun updateTitle(title: String) {
        binding.tvTitle.text = title
    }

    /** 以新的 AppContainer 重启根任务，确保页面 ViewModel 不再持有旧环境依赖。 */
    override fun restartApplication() {
        lifecycleScope.launch {
            (application as App).reloadAppContainer()
            startActivity(
                Intent(this@MainActivity, MainActivity::class.java).apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)
                },
            )
            finish()
        }
    }

    /** 打开首页。 */
    override fun openHome() {
        navigateTo(
            fragment = HomeFragment.newInstance(), titleRes = R.string.title_home,
            tag = TAG_HOME, selectedButton = binding.btnNavHome, addToBackStack = false,
        )
    }

    /** 打开下载中心。 */
    override fun openDownloadManager() {
        navigateTo(
            fragment = DownloadManagerFragment.newInstance(),
            titleRes = R.string.title_download_manager,
            tag = TAG_DOWNLOAD,
            selectedButton = optionalButton(R.id.btnNavDesktopDownload),
        )
    }

    // 升级 / 安装中心在导航栏里没有专属按钮，不高亮同名的目录入口（分类、排行）。
    /** 打开升级中心。 */
    override fun openUpgradeManager() {
        navigateTo(fragment = UpgradeFragment.newInstance(), titleRes = R.string.title_upgrade, tag = TAG_UPGRADE, selectedButton = null)
    }

    /** 打开安装中心。 */
    override fun openInstallManager() {
        navigateTo(
            fragment = InstallCenterFragment.newInstance(),
            titleRes = R.string.title_install_manager,
            tag = TAG_INSTALL,
            selectedButton = null,
        )
    }

    /** 打开开发设置页。 */
    override fun openDeveloperSettings() {
        if (!BuildConfig.DEBUG) return
        val destination = DeveloperSettingsDestination.create() ?: return
        navigateTo(
            fragment = destination,
            titleRes = R.string.title_developer_settings,
            tag = TAG_DEBUG,
            selectedButton = optionalButton(R.id.btnNavDebug),
        )
    }

    /** 打开一级目录页（软件 / 游戏 / 分类 / 排行 / 必备 / 活动），并选中对应的导航按钮。 */
    override fun openCatalog(section: CatalogSection) {
        val page = CatalogPage.valueOf(section.name)
        navigateTo(
            fragment = SearchFragment.newInstance(page),
            title = page.title,
            tag = "$TAG_CATALOG:${page.name}",
            selectedButton = when (section) {
                CatalogSection.Software -> binding.btnNavSoftware
                CatalogSection.Game -> binding.btnNavGame
                CatalogSection.Category -> optionalButton(R.id.btnNavCategory)
                CatalogSection.Rank -> optionalButton(R.id.btnNavRank)
                CatalogSection.Essential -> optionalButton(R.id.btnNavEssential)
                CatalogSection.Activity -> null
            },
        )
    }

    override fun openAppSettings() {
        val labels = arrayOf(getString(R.string.settings_network), getString(R.string.settings_storage), getString(R.string.settings_install_permission))
        AlertDialog.Builder(this)
            .setTitle(R.string.title_app_settings)
            .setItems(labels) { _, which ->
                val intent = when (which) {
                    0 -> Intent(Settings.ACTION_WIFI_SETTINGS)
                    1 -> Intent(Settings.ACTION_INTERNAL_STORAGE_SETTINGS)
                    else -> Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, "package:$packageName".toUri())
                }
                try {
                    startActivity(intent)
                } catch (failure: ActivityNotFoundException) {
                    appServices.logger.w("MainActivity", "System settings unavailable", failure)
                    Toast.makeText(this, CommonR.string.settings_unavailable, Toast.LENGTH_LONG).show()
                }
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    /** 打开应用详情页。 */
    override fun openDetail(appId: String) {
        navigateTo(fragment = DetailFragment.newInstance(appId), titleRes = R.string.title_detail, tag = "$TAG_DETAIL:$appId", selectedButton = null)
    }

    /** 打开“我的应用”页面。 */
    override fun openMyApps() {
        navigateTo(fragment = MyAppFragment.newInstance(), titleRes = R.string.title_my_apps, tag = TAG_MY_APPS, selectedButton = binding.btnNavMyApps)
    }

    /**
     * 统一绑定顶部导航点击事件。
     *
     * 桌面专属按钮（Category/Rank/Essential/Debug/DesktopDownload）只在桌面壳层存在，
     * 因此通过 [optionalButton] nullable 查找后再绑定，避免 phone 布局被绑定到隐形按钮。
     */
    private fun bindNavigationClicks() {
        binding.btnNavHome.setOnClickListener { openHome() }
        binding.btnNavGame.setOnClickListener { openCatalog(CatalogSection.Game) }
        binding.btnNavSoftware.setOnClickListener { openCatalog(CatalogSection.Software) }
        binding.btnNavMyApps.setOnClickListener { openMyApps() }
        optionalButton(R.id.btnNavCategory)?.setOnClickListener { openCatalog(CatalogSection.Category) }
        optionalButton(R.id.btnNavRank)?.setOnClickListener { openCatalog(CatalogSection.Rank) }
        optionalButton(R.id.btnNavEssential)?.setOnClickListener { openCatalog(CatalogSection.Essential) }
        // 开发者设置仅调试构建可达，避免调试能力（切环境/清缓存/Mock 源）进入 release 包。
        optionalButton(R.id.btnNavDebug)?.let { debugButton ->
            debugButton.visibility = if (BuildConfig.DEBUG) View.VISIBLE else View.GONE
            if (BuildConfig.DEBUG) {
                debugButton.setOnClickListener { openDeveloperSettings() }
            }
        }
        optionalButton(R.id.btnNavDesktopDownload)?.setOnClickListener { openDownloadManager() }
    }

    /**
     * 壳层统一响应系统安装确认请求，避免业务层直接依赖 Activity。
     */
    private fun observeInstallUserActions() {
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                val dispatcher = appServices.installUserActionDispatcher
                dispatcher.actions.collect { pending ->
                    pending.keys.forEach { sessionId ->
                        try {
                            dispatcher.launchPending(sessionId) { startActivity(it) }
                        } catch (failure: ActivityNotFoundException) {
                            reportInstallLaunchFailure(failure)
                        } catch (failure: SecurityException) {
                            reportInstallLaunchFailure(failure)
                        }
                    }
                }
            }
        }
    }

    private fun reportInstallLaunchFailure(failure: Exception) {
        appServices.logger.w("MainActivity", "Unable to open installation confirmation", failure)
        Toast.makeText(this, R.string.install_confirmation_launch_failed, Toast.LENGTH_LONG).show()
    }

    private fun observeTaskSummaryStats() {
        // 仅桌面扩展壳层存在任务摘要栏；手机 / 平板布局不启动周期采样协程。
        if (optionalTextView(R.id.tvDesktopSummaryTitle) == null || optionalTextView(R.id.tvDesktopSummaryBody) == null) return
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                // 下载进度持续推进时也要周期刷新摘要；采样可限频且不会像防抖一样被连续事件长期饿死。
                appServices.stateCenter.observeAll().collect {
                    delay(TASK_SUMMARY_SAMPLE_MS)
                    updateTaskSummary()
                }
            }
        }
    }

    private suspend fun updateTaskSummary() {
        val titleView = optionalTextView(R.id.tvDesktopSummaryTitle) ?: return
        val bodyView = optionalTextView(R.id.tvDesktopSummaryBody) ?: return
        // 统计快照一次加载目录、已装应用和安装会话，统一下放 IO 线程，避免阻塞主线程。
        val snapshot = withContext(Dispatchers.IO) {
            appServices.appManager.getTaskCenterStatsSnapshot()
        }
        titleView.text = getString(CommonR.string.ui_task_summary)
        bodyView.text = buildTaskSummaryBody(snapshot.downloadStats, snapshot.installStats, snapshot.upgradeStats)
    }

    private fun buildTaskSummaryBody(downloadStats: TaskCenterStats, installStats: TaskCenterStats, upgradeStats: TaskCenterStats): String = listOf(
        formatTaskStats(getString(R.string.task_label_download), downloadStats),
        formatTaskStats(getString(R.string.task_label_install), installStats),
        formatTaskStats(getString(R.string.task_label_upgrade), upgradeStats),
    ).joinToString("\n")

    private fun formatTaskStats(label: String, stats: TaskCenterStats): String = getString(
        R.string.task_summary_line_format,
        label,
        stats.activeCount,
        stats.pendingCount,
        stats.failedCount,
        stats.completedCount,
    )

    /**
     * 统一进行页面切换。
     *
     * @param fragment 目标页面
     * @param titleRes 页面标题资源
     * @param tag 目标页面的稳定标识，用于同页去重
     * @param selectedButton 当前应高亮的导航按钮，可为空
     * @param addToBackStack 是否加入返回栈
     */
    private fun navigateTo(fragment: Fragment, @StringRes titleRes: Int, tag: String, selectedButton: Button?, addToBackStack: Boolean = true) {
        navigateTo(fragment = fragment, title = getString(titleRes), tag = tag, selectedButton = selectedButton, addToBackStack = addToBackStack)
    }

    private fun navigateTo(fragment: Fragment, title: String, tag: String, selectedButton: Button?, addToBackStack: Boolean = true) {
        if (supportFragmentManager.isStateSaved) {
            pendingNavigation = { navigateTo(fragment, title, tag, selectedButton, addToBackStack) }
            return
        }
        supportFragmentManager.executePendingTransactions()
        if (!addToBackStack) supportFragmentManager.popBackStackImmediate(null, FragmentManager.POP_BACK_STACK_INCLUSIVE)
        // 连续点击同一目标（同一页面或同一应用的详情页）时跳过，避免返回栈堆叠重复实例。
        val current = supportFragmentManager.findFragmentById(R.id.fragmentContainer)
        if (current?.tag == tag) {
            updateTitle(title)
            selectNav(selectedButton)
            return
        }
        supportFragmentManager.beginTransaction().replace(R.id.fragmentContainer, fragment, tag).apply {
            if (addToBackStack) {
                addToBackStack(null)
            }
        }.commit()

        updateTitle(title)
        selectNav(selectedButton)
        trackPageView(title)
    }

    /** 从已恢复的 Fragment 标识还原标题与选中态，覆盖返回、旋转和进程恢复。 */
    private fun syncNavigationFromFragment() {
        val tag = supportFragmentManager.findFragmentById(R.id.fragmentContainer)?.tag ?: return
        val page = if (tag.startsWith("$TAG_CATALOG:")) CatalogPage.entries.firstOrNull { it.name == tag.substringAfter(':') } else null
        val (title, selected) = when {
            page != null -> page.title to when (page) {
                CatalogPage.Software -> R.id.btnNavSoftware
                CatalogPage.Game -> R.id.btnNavGame
                CatalogPage.Category -> R.id.btnNavCategory
                CatalogPage.Rank -> R.id.btnNavRank
                CatalogPage.Essential -> R.id.btnNavEssential
                CatalogPage.Activity -> View.NO_ID
            }
            tag == TAG_HOME -> getString(R.string.title_home) to R.id.btnNavHome
            tag == TAG_MY_APPS -> getString(R.string.title_my_apps) to R.id.btnNavMyApps
            tag == TAG_DOWNLOAD -> getString(R.string.title_download_manager) to R.id.btnNavDesktopDownload
            tag == TAG_UPGRADE -> getString(R.string.title_upgrade) to View.NO_ID
            tag == TAG_INSTALL -> getString(R.string.title_install_manager) to View.NO_ID
            tag == TAG_DEBUG -> getString(R.string.title_developer_settings) to R.id.btnNavDebug
            tag.startsWith("$TAG_DETAIL:") -> getString(R.string.title_detail) to View.NO_ID
            else -> return
        }
        updateTitle(title)
        selectNav(optionalButton(selected))
    }

    private fun trackPageView(title: String) {
        appServices.eventTracker.track("page_view_${title.toEventToken()}")
    }

    private fun String.toEventToken(): String = trim().replace(EVENT_WHITESPACE, "_").ifBlank { "unknown" }

    /**
     * 统一处理导航按钮选中态。
     *
     * 壳层只维护一级导航按钮的显隐与选中，不感知业务状态；桌面专属按钮不存在时跳过。
     */
    private fun selectNav(selected: Button?) {
        val ids = listOf(
            R.id.btnNavHome,
            R.id.btnNavGame,
            R.id.btnNavSoftware,
            R.id.btnNavCategory,
            R.id.btnNavRank,
            R.id.btnNavEssential,
            R.id.btnNavMyApps,
            R.id.btnNavDebug,
            R.id.btnNavDesktopDownload,
        )
        ids.forEach { id ->
            val button = optionalButton(id) ?: return@forEach
            button.isSelected = button == selected
        }
    }

    /** 按 id 查找可选 Button，结果按布局缓存，桌面专属按钮在 phone/sw600dp 布局中不存在时返回 null。 */
    private fun optionalButton(id: Int): Button? = optionalView(id) as? Button

    /** 按 id 查找可选 TextView，结果按布局缓存，桌面侧栏标题在 phone/sw600dp 布局中不存在时返回 null。 */
    private fun optionalTextView(id: Int): TextView? = optionalView(id) as? TextView

    /** 可选视图缓存：布局固定后 findViewById 结果不变，null 结果也需要缓存以避免重复全树遍历。 */
    private fun optionalView(id: Int): View? {
        if (!optionalViewCache.containsKey(id)) {
            optionalViewCache[id] = binding.root.findViewById<View?>(id)
        }
        return optionalViewCache[id]
    }

    /** 可选视图缓存表，仅主线程访问。 */
    private val optionalViewCache = mutableMapOf<Int, View?>()

    private companion object {
        /** 任务摘要刷新采样周期（毫秒），与下载进度节流同量级。 */
        const val TASK_SUMMARY_SAMPLE_MS = 500L

        /** 页面曝光事件名里的空白分隔符；每次导航都会用到，预编译而不是逐次构建。 */
        val EVENT_WHITESPACE = Regex("\\s+")

        /** 启动占位文案的内边距（像素）。 */
        private const val STARTUP_VIEW_PADDING_PX = 32

        /** 桌面右侧任务摘要栏需要的最小窗口宽度（dp），窄于此宽度时让位给内容区。 */
        private const val DESKTOP_SIDE_PANEL_MIN_WIDTH_DP = 1200

        /** 字体放大超过该倍数时隐藏桌面右侧摘要栏，把宽度留给内容。 */
        private const val DESKTOP_SIDE_PANEL_MAX_FONT_SCALE = 1.3f

        /** 一级页面与详情页的导航标识，用于同页去重。 */
        const val TAG_HOME = "home"
        const val TAG_CATALOG = "catalog"
        const val TAG_DOWNLOAD = "download"
        const val TAG_UPGRADE = "upgrade"
        const val TAG_INSTALL = "install"
        const val TAG_DEBUG = "debug"
        const val TAG_DETAIL = "detail"
        const val TAG_MY_APPS = "my_apps"
    }
}
