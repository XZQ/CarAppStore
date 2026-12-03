package com.xzq.appstore.feature.search

import com.xzq.appstore.data.model.AppViewData

/**
 * SearchUiState 描述搜索页需要渲染的界面状态。
 */
data class SearchUiState(
    /** 当前搜索关键词。 */
    val keyword: String = "",
    /** 最近一次实际提交查询的关键词，用于区分输入中的文本与已执行查询。 */
    val committedQuery: String = "",
    /** 页面当前展示的搜索结果。 */
    val apps: List<AppViewData> = emptyList(),
    /** 输入关键词时展示的联想候选（独立于结果列表）。 */
    val suggestions: List<AppViewData> = emptyList(),
    /** 列表上方展示的策略提示。 */
    val policyPrompt: String = "",
    /** 搜索页当前的显式状态机。 */
    val screenState: SearchScreenState = SearchScreenState.Idle,
    val categories: List<String> = emptyList(),
    val selectedCategory: String? = null,
)

/**
 * SearchScreenState 描述搜索页当前所处的页面状态。
 */
sealed interface SearchScreenState {
    /** 搜索页尚未输入关键词。 */
    data object Idle : SearchScreenState

    /** 搜索页正在刷新结果。 */
    data object Loading : SearchScreenState

    /** 搜索页已有结果。 */
    data object Content : SearchScreenState

    /** 搜索结果为空。 */
    data object Empty : SearchScreenState

    /**
     * 搜索页加载失败。
     *
     * @property message 当前失败原因。
     */
    data class Error(
        /** 当前需要展示给用户的失败原因。 */
        val message: String,
    ) : SearchScreenState
}
