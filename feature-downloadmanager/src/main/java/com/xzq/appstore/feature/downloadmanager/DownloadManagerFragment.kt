package com.xzq.appstore.feature.downloadmanager

import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.text.format.Formatter
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.xzq.appstore.feature.downloadmanager.R as FeatureR
import androidx.fragment.app.viewModels
import com.xzq.appstore.common.R
import com.xzq.appstore.common.base.BaseTaskCenterFragment
import com.xzq.appstore.common.ui.InstallTaskAdapter
import com.xzq.appstore.common.ui.TaskCenterUiFormatter
import com.xzq.appstore.data.model.TaskCenterActionUiState
import com.xzq.appstore.data.model.TaskCenterEmptyUiState
import com.xzq.appstore.data.model.TaskCenterExtensionUiState
import com.xzq.appstore.data.model.TaskCenterFailureUiState
import com.xzq.appstore.feature.downloadmanager.databinding.FragmentDownloadManagerBinding
import com.xzq.appstore.feature.downloadmanager.databinding.ViewDownloadCenterPreferencesBinding
import com.xzq.appstore.common.ui.FiveActionHandlers

class DownloadManagerFragment : BaseTaskCenterFragment() {
    private var _binding: FragmentDownloadManagerBinding? = null

    private val binding get() = requireNotNull(_binding) { "Binding 已销毁" }

    private var preferencesBinding: ViewDownloadCenterPreferencesBinding? = null

    /** 下载偏好扩展区控制器。 */
    private var preferencesController: DownloadCenterPreferencesController? = null

    /** 最近一次页面恢复时确认的安装权限事实。 */
    private var canRequestPackageInstaller = false

    /** 服务是否已完成初始化，避免 onResume 提前访问尚未就绪的依赖。 */
    private var servicesReady = false

    /** 下载中心 ViewModel。 */
    private val viewModel: DownloadManagerViewModel by viewModels {
        DownloadManagerViewModelFactory(
            appServices.appManager,
            appServices.stateCenter,
            appServices.downloadManager,
            appServices.installManager,
            appServices.upgradeManager,
            appServices.policyCenter,
            appServices.eventTracker,
        )
    }

    /** 下载任务列表适配器。 */
    private val downloadAdapter by lazy {
        DownloadTaskAdapter(
            onPrimaryClick = { item -> viewModel.onPrimaryClick(item) },
            onSecondaryClick = { item -> viewModel.onSecondaryClick(item) },
            onDetailClick = { item -> navigator.openDetail(item.appId) },
        )
    }

    /** 待安装任务列表适配器。 */
    private val installAdapter by lazy {
        InstallTaskAdapter(
            onPrimaryClick = { item -> viewModel.onInstallPrimaryClick(item) },
            onDetailClick = { item -> navigator.openDetail(item.appId) },
        )
    }

    /** 创建下载中心视图。 */
    override fun onCreateView(inflater: LayoutInflater, container: ViewGroup?, savedInstanceState: Bundle?): View {
        _binding = FragmentDownloadManagerBinding.inflate(inflater, container, false)
        return binding.root
    }

    /** 初始化下载中心的扩展区、列表区和事件绑定。 */
    override fun onServicesReady(view: View, savedInstanceState: Bundle?) {
        super.onServicesReady(view, savedInstanceState)
        bindCenterTitle(binding.headerBlock, getString(R.string.screen_download_manager_title))
        bindExtensionSlot(
            extensionBinding = binding.extensionSlot,
            uiState = TaskCenterExtensionUiState(
                centerName = getString(R.string.screen_download_center_name),
                title = getString(R.string.screen_download_extension_title),
                hint = getString(R.string.screen_download_extension_hint),
                showPanel = true,
            ),
        )
        // 下载中心把偏好设置扩展区挂接到公共扩展插槽中。
        val prefsBinding = ViewDownloadCenterPreferencesBinding.inflate(layoutInflater, binding.extensionSlot.extensionContentContainer, false)
        preferencesBinding = prefsBinding
        prefsBinding.btnClearCache.setOnClickListener { confirmCacheCleanup() }
        preferencesController = DownloadCenterPreferencesController(prefsBinding)
        attachExtensionContent(binding.extensionSlot, prefsBinding.root)

        bindEmptyHandlers(emptyPanelBinding = binding.emptyPanel, onPrimary = navigator::openHome, onSecondary = navigator::openMyApps)
        // 失败面板按钮不随状态变化，视图创建时一次性绑定，避免每次状态排放重复设置 listener。
        bindFailureHandlers(failureBinding = binding.failurePanel, onPrimary = viewModel::onRetryFailed, onSecondary = viewModel::onClearFailed)

        setupListBlock(binding.installTaskBlock, installAdapter, getString(R.string.screen_install_tasks))
        setupListBlock(binding.downloadTaskBlock, downloadAdapter, getString(R.string.screen_download_tasks))

        // 批量动作区负责筛选切换、失败重试、安装就绪和已完成清理。
        bindActionHandlers(
            actionBinding = binding.actionBlock,
            onPrimary = viewModel::onCycleFilter,
            onSecondary = viewModel::onRetryFailed,
            onTertiary = viewModel::onBatchInstallReady,
            onQuaternary = ::confirmCacheCleanup,
        )
        preferencesController?.bindHandlers(
            FiveActionHandlers(
                onFirst = viewModel::onToggleAutoResume,
                onSecond = viewModel::onToggleAutoRetry,
                onThird = viewModel::onToggleWifi,
                onFourth = viewModel::onToggleParking,
                onFifth = viewModel::onToggleStorage,
            ),
        )
        observeState()
        viewModel.load()
        servicesReady = true
    }

    override fun onResume() {
        super.onResume()
        if (!servicesReady) return
        canRequestPackageInstaller = canRequestPackageInstalls()
        viewModel.refreshSystemFacts()
    }

    /** 订阅下载中心 UI 状态，并刷新头部、扩展区和任务列表。 */
    private fun observeState() {
        observeCenterState(viewModel.uiState) { state ->
            val showTaskPanels = state.screenState == DownloadManagerScreenState.Content
            val showChrome = state.screenState !is DownloadManagerScreenState.Error
            val subtitle = when (val screenState = state.screenState) {
                DownloadManagerScreenState.Loading -> getString(R.string.loading)
                DownloadManagerScreenState.Content -> TaskCenterUiFormatter.subtitle(
                    filter = state.selectedFilter,
                    primaryLabel = getString(R.string.screen_download_primary_label),
                    primaryCount = state.tasks.size,
                    secondaryLabel = getString(R.string.screen_download_secondary_label),
                    secondaryCount = state.installTasks.size,
                    failedCount = state.failedCount,
                )

                DownloadManagerScreenState.Empty -> getString(R.string.screen_download_empty_hint)
                is DownloadManagerScreenState.Error -> screenState.message.ifBlank {
                    getString(R.string.screen_download_error_hint)
                }
            }
            val hint = when (val screenState = state.screenState) {
                DownloadManagerScreenState.Loading -> getString(R.string.screen_download_loading_hint)
                DownloadManagerScreenState.Content,
                DownloadManagerScreenState.Empty,
                    -> listOf(
                    TaskCenterUiFormatter.headerHint(getString(R.string.screen_download_overview_title)),
                    TaskCenterUiFormatter.batchSummary(state.selectedFilter, state.visibleTaskCount, state.failedCount),
                ).joinToString("\n")

                is DownloadManagerScreenState.Error -> screenState.message.ifBlank {
                    getString(R.string.screen_download_error_hint)
                }
            }
            // 头部摘要同时展示下载任务和待安装任务的联合统计。
            bindHeaderBlock(
                headerBinding = binding.headerBlock,
                centerName = getString(R.string.screen_download_center_name),
                subtitle = subtitle,
                hint = hint,
                visibleCount = state.visibleTaskCount,
                totalCount = state.allTaskCount,
                statsPrefix = getString(R.string.screen_download_overview_hint),
                stats = state.combinedStats,
            )
            binding.actionBlock.root.visibility = if (showChrome) View.VISIBLE else View.GONE
            binding.extensionSlot.root.visibility = if (showChrome) View.VISIBLE else View.GONE
            bindActionBlock(
                actionBinding = binding.actionBlock,
                uiState = TaskCenterActionUiState(
                    centerName = getString(R.string.screen_download_center_name),
                    scopeHint = getString(R.string.screen_download_controls_hint),
                    selectedFilter = state.selectedFilter,
                    secondaryText = getString(R.string.screen_download_retry_failed_format, state.failedCount),
                    tertiaryText = getString(R.string.screen_download_install_ready_format, state.readyInstallCount),
                    quaternaryText = getString(R.string.screen_download_clear_completed),
                    runnableCount = state.readyInstallCount,
                    failedCount = state.failedCount,
                ),
            )
            // 失败面板和空态面板根据当前筛选结果动态切换。
            bindFailurePanel(
                failureBinding = binding.failurePanel,
                uiState = TaskCenterFailureUiState(
                    centerName = getString(R.string.screen_download_center_name),
                    failedCount = state.failedCount,
                    primaryText = getString(R.string.screen_download_retry_failed_format, state.failedCount),
                    secondaryText = getString(R.string.action_clear_failed),
                    showPanel = showChrome && state.failedCount > 0,
                ),
            )

            // 弱网横幅跟随错误态展示；权限引导在安装就绪时提示开启未知来源权限。
            bindWeakNetPanel(
                weakNetBinding = binding.weakNetBanner,
                title = getString(R.string.ui_weak_net_title),
                desc = getString(R.string.ui_weak_net_desc),
                showPanel = state.screenState is DownloadManagerScreenState.Error,
            )
            bindPermissionPanel(
                permissionBinding = binding.permissionBanner,
                title = getString(R.string.ui_permission_title),
                desc = getString(R.string.ui_permission_desc),
                actionText = getString(R.string.ui_permission_action),
                showPanel = state.readyInstallCount > 0 && !canRequestPackageInstaller,
                onAction = ::openInstallPermissionSettings,
            )

            bindEmptyPanel(
                emptyPanelBinding = binding.emptyPanel,
                uiState = TaskCenterEmptyUiState(
                    centerName = getString(R.string.screen_download_center_name),
                    selectedFilter = state.selectedFilter,
                    primaryText = getString(R.string.screen_download_go_home),
                    secondaryText = getString(R.string.screen_download_go_my_apps),
                    showEmpty = state.screenState == DownloadManagerScreenState.Empty || state.screenState is DownloadManagerScreenState.Error,
                    showSecondary = true,
                ),
            )
            bindListBlock(
                listBlockBinding = binding.installTaskBlock,
                sectionName = getString(R.string.screen_install_tasks),
                visible = showTaskPanels && state.installTasks.isNotEmpty(),
            )
            bindListBlock(
                listBlockBinding = binding.downloadTaskBlock,
                sectionName = getString(R.string.screen_download_tasks),
                visible = showTaskPanels && state.tasks.isNotEmpty(),
            )

            // 扩展控制区和双列表会随同一份 UI 状态一起刷新。
            preferencesController?.bind(state.preferencesUiState)
            preferencesBinding?.apply {
                tvCacheSummary.text = getString(FeatureR.string.download_cache_summary, Formatter.formatFileSize(requireContext(), state.downloadedCacheBytes))
                tvCacheResult.text = state.clearedTaskCount?.let { getString(FeatureR.string.download_cache_result, it) }.orEmpty()
            }

            installAdapter.submitList(state.installTasks)
            downloadAdapter.submitList(state.tasks)
        }
    }

    /** 弹出确认框，用户确认后清理已完成任务的安装包缓存。 */
    private fun confirmCacheCleanup() {
        MaterialAlertDialogBuilder(requireContext())
            .setTitle(FeatureR.string.download_cache_clear)
            .setMessage(FeatureR.string.download_cache_confirm)
            .setNegativeButton(android.R.string.cancel, null)
            .setPositiveButton(FeatureR.string.download_cache_clear) { _, _ -> viewModel.onClearCompleted() }
            .show()
    }

    override fun onDestroyView() {
        // lazy adapter 跨视图重建存活，先解绑避免 RecyclerView 滞留整棵旧 item 视图树（与首页/搜索对齐）。
        binding.installTaskBlock.recyclerTaskList.adapter = null
        binding.downloadTaskBlock.recyclerTaskList.adapter = null
        super.onDestroyView()
        preferencesController = null
        preferencesBinding = null
        servicesReady = false
        _binding = null
    }

    companion object {
        /** 创建下载中心实例。 */
        fun newInstance() = DownloadManagerFragment()
    }
}
