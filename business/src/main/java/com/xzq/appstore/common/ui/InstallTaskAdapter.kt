package com.xzq.appstore.common.ui

import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import com.xzq.appstore.common.R
import com.xzq.appstore.common.base.AppIdDiffCallback
import com.xzq.appstore.common.databinding.ItemInstallTaskBinding
import com.xzq.appstore.data.model.InstallTaskViewData
import com.xzq.appstore.data.model.TaskOverallStatus
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** 安装任务卡片呈现；下载中心与安装中心共用同一份布局与绑定。 */
class InstallTaskAdapter(
    /** 主动作按钮点击回调。 */
    private val onPrimaryClick: (InstallTaskViewData) -> Unit,
    /** 详情按钮点击回调。 */
    private val onDetailClick: (InstallTaskViewData) -> Unit,
) : ListAdapter<InstallTaskViewData, InstallTaskAdapter.TaskViewHolder>(DiffCallback) {

    /** 创建安装任务卡片 ViewHolder。 */
    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): TaskViewHolder {
        val binding = ItemInstallTaskBinding.inflate(LayoutInflater.from(parent.context), parent, false)
        return TaskViewHolder(binding)
    }

    /** 绑定安装任务卡片数据。 */
    override fun onBindViewHolder(holder: TaskViewHolder, position: Int) = holder.bind(getItem(position))

    inner class TaskViewHolder(private val binding: ItemInstallTaskBinding) : RecyclerView.ViewHolder(binding.root) {
        /** 把安装任务数据渲染到卡片。 */
        fun bind(item: InstallTaskViewData) {
            binding.layoutInstallTaskCard.applyTaskCardBackground(item.overallStatus)
            binding.tvInstallTaskName.text = item.name
            binding.tvInstallTaskVersion.text = binding.root.context.getString(R.string.task_install_target_version_format, item.versionName)
            binding.tvInstallTaskState.applyTagStyle(CarUiStyle.tagStyle(item.stateText, item.statusTone))
            binding.tvInstallTaskBucket.applyTagStyle(
                CarUiStyle.tagStyle(CarUiStyle.taskBucketText(item.overallStatus), CarUiStyle.taskBucketTone(item.overallStatus)),
            )
            binding.tvInstallTaskSummary.text = when (item.overallStatus) {
                TaskOverallStatus.ACTIVE -> binding.root.context.getString(R.string.task_install_summary_active)
                TaskOverallStatus.PENDING -> binding.root.context.getString(R.string.task_install_summary_pending)
                TaskOverallStatus.FAILED -> binding.root.context.getString(R.string.task_install_summary_failed)
                TaskOverallStatus.COMPLETED -> binding.root.context.getString(R.string.task_install_summary_completed)
            }
            binding.tvInstallTaskTime.text = binding.root.context.getString(
                R.string.task_updated_time_format,
                SimpleDateFormat("MM-dd HH:mm", Locale.getDefault()).format(Date(item.updatedAt)),
            )
            val hasSessionMeta = !item.sessionIdText.isNullOrBlank() ||
                !item.sessionPhaseText.isNullOrBlank() ||
                !item.sessionProgressText.isNullOrBlank()
            binding.layoutInstallSessionMeta.visibility = if (hasSessionMeta) View.VISIBLE else View.GONE
            binding.tvInstallTaskSessionId.text = item.sessionIdText ?: "-"
            binding.tvInstallTaskSessionPhase.text = item.sessionPhaseText ?: "-"
            binding.tvInstallTaskSessionProgress.text = item.sessionProgressText ?: "-"
            binding.tvInstallTaskReason.visibility = if (item.reasonText.isNullOrBlank()) View.GONE else View.VISIBLE
            binding.tvInstallTaskReason.text = item.reasonText
            binding.btnInstallPrimary.applyActionStyle(CarUiStyle.actionStyle(item.primaryAction))
            binding.btnInstallPrimary.setOnClickListener { onPrimaryClick(item) }
            binding.btnInstallDetail.setOnClickListener { onDetailClick(item) }
        }
    }

    companion object {
        /** 安装任务列表差异比较器（基于 appId 复用通用基类）。 */
        private val DiffCallback = object : AppIdDiffCallback<InstallTaskViewData>({ it.appId }, { old, new -> old == new }) {}
    }
}
