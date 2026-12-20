package com.xzq.appstore.common.ui

import android.content.Context
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.RecyclerView

/** 按列表实际可用宽度排版，适配侧栏、分屏和窗口缩放。 */
class CatalogGridLayoutManager(context: Context) : GridLayoutManager(context, 1) {
    private val minimumCardWidth = (MINIMUM_CARD_WIDTH_DP * context.resources.displayMetrics.density *
        (context.resources.configuration.fontScale / REFERENCE_FONT_SCALE).coerceAtLeast(1f)).toInt().coerceAtLeast(1)

    override fun onLayoutChildren(recycler: RecyclerView.Recycler, state: RecyclerView.State) {
        spanCount = ((width - paddingLeft - paddingRight) / minimumCardWidth).coerceIn(1, MAXIMUM_SPAN_COUNT)
        super.onLayoutChildren(recycler, state)
    }

    private companion object {
        /** 单张应用卡片需要的最小宽度（dp）。 */
        private const val MINIMUM_CARD_WIDTH_DP = 320

        /** 上述宽度对应的字体缩放；字体更大时按比例放大卡片占位。 */
        private const val REFERENCE_FONT_SCALE = 1.3f

        /** 列表最多排布的列数。 */
        private const val MAXIMUM_SPAN_COUNT = 3
    }
}
