package com.xzq.appstore.feature.detail

import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.fragment.app.viewModels
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.xzq.appstore.common.R
import com.xzq.appstore.common.base.BaseFragment
import com.xzq.appstore.common.ui.AppImageLoader
import com.xzq.appstore.common.ui.CarUiStyle
import com.xzq.appstore.common.ui.applyActionStyle
import com.xzq.appstore.common.ui.applyTagStyle
import com.xzq.appstore.data.model.AppDetail
import com.xzq.appstore.feature.detail.databinding.FragmentDetailBinding
import kotlinx.coroutines.launch

class DetailFragment : BaseFragment() {
    private var _binding: FragmentDetailBinding? = null

    private val binding get() = requireNotNull(_binding) { "Binding 已销毁" }

    /** 当前详情页对应的应用标识。 */
    private val appId: String by lazy {
        requireArguments().getString(ARG_APP_ID).orEmpty()
    }

    /** 详情页 ViewModel。 */
    private val viewModel: DetailViewModel by viewModels {
        DetailViewModelFactory(
            appManager = appServices.appManager,
            downloadManager = appServices.downloadManager,
            installManager = appServices.installManager,
            upgradeManager = appServices.upgradeManager,
            stateCenter = appServices.stateCenter,
            policyCenter = appServices.policyCenter,
            eventTracker = appServices.eventTracker,
        )
    }

    /** 服务是否已完成初始化，避免 onResume 提前触发详情加载。 */
    private var servicesReady = false

    /** 创建详情页视图。 */
    override fun onCreateView(inflater: LayoutInflater, container: ViewGroup?, savedInstanceState: Bundle?): View {
        _binding = FragmentDetailBinding.inflate(inflater, container, false)
        return binding.root
    }

    /** 初始化详情页标题、状态订阅和按钮事件。 */
    override fun onServicesReady(view: View, savedInstanceState: Bundle?) {
        super.onServicesReady(view, savedInstanceState)
        navigator.updateTitle(getString(R.string.screen_detail_title))
        observeState()
        viewModel.load(appId)

        binding.btnPrimaryAction.setOnClickListener { viewModel.onPrimaryClick() }
        binding.btnGoMyApps.setOnClickListener { navigator.openMyApps() }
        binding.btnBackHome.setOnClickListener { navigator.openHome() }
        servicesReady = true
        binding.includeDetailAppInfo.policyIntercept.btnInterceptAction.setOnClickListener {
            appServices.eventTracker.track("policy_intercept_open_settings")
            navigator.openAppSettings()
        }
    }

    override fun onResume() {
        super.onResume()
        if (servicesReady) viewModel.refresh()
    }

    /** 最近一次已绑定的详情引用，静态内容只在详情或页面状态变化时刷新。 */
    private var boundDetail: AppDetail? = null

    /** 最近一次已绑定的页面状态。 */
    private var boundScreenState: DetailScreenState? = null

    /** 订阅详情页 UI 状态，并刷新详情信息与主动作。 */
    private fun observeState() {
        viewLifecycleOwner.lifecycleScope.launch {
            viewLifecycleOwner.repeatOnLifecycle(androidx.lifecycle.Lifecycle.State.STARTED) {
                viewModel.uiState.collect { state ->
                    val appInfoBinding = binding.includeDetailAppInfo
                    val taskStatusBinding = binding.includeDetailTaskStatus
                    // 静态内容(名称、图片、描述、元信息)只在详情数据或页面状态变化时刷新，
                    // 避免高频进度 tick 每次都重新发起图片请求。
                    if (state.appDetail !== boundDetail || state.screenState != boundScreenState) {
                        boundDetail = state.appDetail
                        boundScreenState = state.screenState
                        bindStaticDetail(state)
                    }
                    // 头图与兜底文案的互斥显隐在内容态交给 AppImageLoader 管理，不能每次进度刷新都把兜底文案强制设回可见。
                    if (state.screenState != DetailScreenState.Content) {
                        appInfoBinding.ivDetailHero.visibility = View.GONE
                        appInfoBinding.tvDetailHero.visibility = View.GONE
                    }
                    appInfoBinding.tvDetailMeta.visibility = if (state.screenState == DetailScreenState.Content) {
                        View.VISIBLE
                    } else {
                        View.GONE
                    }
                    taskStatusBinding.tvState.applyTagStyle(CarUiStyle.tagStyle(state.stateText, state.statusTone))
                    // 进度和主动作始终跟随状态中心与业务编排结果刷新。
                    taskStatusBinding.progressDownload.progress = state.progress
                    taskStatusBinding.tvProgress.text = if (state.progress > 0) {
                        getString(R.string.screen_detail_progress_format, state.progress)
                    } else {
                        getString(R.string.screen_detail_no_progress)
                    }
                    appInfoBinding.tvPolicyPrompt.text = state.policyPrompt
                    appInfoBinding.tvPolicyPrompt.visibility = if (state.policyPrompt.isBlank()) View.GONE else View.VISIBLE
                    val interceptBinding = appInfoBinding.policyIntercept
                    interceptBinding.tvInterceptReason.text = state.interceptReason
                    interceptBinding.root.visibility = if (state.interceptReason.isBlank()) View.GONE else View.VISIBLE
                    binding.btnPrimaryAction.applyActionStyle(CarUiStyle.actionStyle(state.primaryAction))
                }
            }
        }
    }

    /** 绑定不随任务进度变化的静态详情内容。 */
    private fun bindStaticDetail(state: DetailUiState) {
        val appInfoBinding = binding.includeDetailAppInfo
        appInfoBinding.tvDetailName.text = state.appDetail?.name ?: getString(R.string.screen_detail_empty_name)
        appInfoBinding.tvDetailHero.text = buildHeroText(state)
        if (state.screenState == DetailScreenState.Content) {
            AppImageLoader.load(appInfoBinding.ivDetailHero, state.appDetail?.bannerUrl.orEmpty(), appInfoBinding.tvDetailHero)
        } else {
            appInfoBinding.ivDetailHero.visibility = View.GONE
            appInfoBinding.tvDetailHero.visibility = View.GONE
        }
        appInfoBinding.tvDetailInitial.text = state.appDetail?.iconText?.ifBlank {
            state.appDetail?.name.firstDisplayChar()
        }.orEmpty()
        AppImageLoader.load(appInfoBinding.ivDetailIcon, state.appDetail?.iconUrl.orEmpty(), appInfoBinding.tvDetailInitial)
        appInfoBinding.tvDetailVersion.text = buildVersionText(state)
        appInfoBinding.tvDetailDesc.text = buildDescriptionText(state)
        bindScreenshots(state)
        appInfoBinding.tvDetailMeta.text = buildMetaText(state)
    }

    /** 组装版本、副标题与状态文案。 */
    private fun buildVersionText(state: DetailUiState): String = when (val screenState = state.screenState) {
        DetailScreenState.Loading -> getString(R.string.loading)
        is DetailScreenState.Error -> screenState.message.ifBlank {
            getString(R.string.screen_detail_error_hint)
        }

        DetailScreenState.Content -> {
            val detail = state.appDetail
            getString(R.string.screen_detail_version_meta_format, detail?.versionName.orEmpty(), detail?.sizeText.orEmpty(), detail?.lastUpdatedText.orEmpty())
        }
    }

    /** 组装详情页描述。 */
    private fun buildDescriptionText(state: DetailUiState): String = when (state.screenState) {
        DetailScreenState.Loading -> getString(R.string.screen_detail_loading_hint)
        is DetailScreenState.Error -> getString(R.string.screen_detail_error_hint)
        DetailScreenState.Content -> state.appDetail?.description.orEmpty()
    }

    private fun buildHeroText(state: DetailUiState): String {
        val detail = state.appDetail ?: return ""
        return detail.heroText.ifBlank { detail.description }
    }

    private fun bindScreenshots(state: DetailUiState) {
        val screenshots = state.appDetail?.screenshotUrls.orEmpty().take(3)
        val infoBinding = binding.includeDetailAppInfo
        val isContent = state.screenState == DetailScreenState.Content
        infoBinding.layoutScreenshots.visibility = if (isContent && screenshots.isNotEmpty()) View.VISIBLE else View.GONE
        val imageViews = listOf(infoBinding.ivScreenshot1, infoBinding.ivScreenshot2, infoBinding.ivScreenshot3)
        imageViews.forEachIndexed { index, imageView ->
            val source = screenshots.getOrNull(index).orEmpty()
            imageView.visibility = if (source.isBlank()) View.GONE else View.VISIBLE
            // 截图是内容性图片，给 TalkBack 提供逐张描述，覆盖布局里通用的详情页标题。
            imageView.contentDescription = getString(R.string.screen_detail_screenshot_description, index + 1)
            AppImageLoader.load(imageView, source)
        }
    }

    /** 组装详情页信任信息。 */
    private fun buildMetaText(state: DetailUiState): String {
        val detail = state.appDetail ?: return ""
        return listOf(
            getString(R.string.screen_detail_developer_format, detail.developerName),
            getString(R.string.screen_detail_category_format, detail.category),
            getString(R.string.screen_detail_rating_format, detail.ratingText),
            getString(R.string.screen_detail_compatibility_format, detail.compatibilitySummary),
            getString(R.string.screen_detail_permissions_format, detail.permissionsSummary),
            getString(R.string.screen_detail_update_summary_format, detail.updateSummary),
        ).filterNot { it.substringAfter('：').isBlank() }.joinToString("\n")
    }

    /** 提取应用名称首个可见字符作为轻量图标。 */
    private fun String?.firstDisplayChar(): String = this?.trim()?.firstOrNull()?.toString().orEmpty()

    override fun onDestroyView() {
        super.onDestroyView()
        // 视图销毁后重置静态绑定标记：返回栈重建视图时，即使 collect 重放同一个详情实例也要重新绑定，
        // 否则名称/图标/截图等静态内容不会绑进新容器。
        boundDetail = null
        boundScreenState = null
        servicesReady = false
        _binding = null
    }

    companion object {
        /** Bundle 中应用标识的键名。 */
        private const val ARG_APP_ID = "arg_app_id"

        /** 创建指定应用的详情页实例。 */
        fun newInstance(appId: String) = DetailFragment().apply {
            arguments = Bundle().apply {
                putString(ARG_APP_ID, appId)
            }
        }
    }
}
