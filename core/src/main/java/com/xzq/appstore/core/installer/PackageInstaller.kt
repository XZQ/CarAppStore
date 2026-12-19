package com.xzq.appstore.core.installer

import android.content.Intent
import java.io.File

interface PackageInstaller {
    /** 执行一次安装请求，并通过事件回调持续上报安装进展。 */
    suspend fun install(request: InstallRequest, onEvent: suspend (InstallEvent) -> Unit)
}

data class InstallRequest(
    /** 安装链路对应的稳定应用标识。 */
    val appId: String,
    /** 安装完成后期望得到的包名。 */
    val packageName: String,
    /** 成功后应写入为已安装的目标版本。 */
    val targetVersion: String,
    /** 当前用于安装的本地安装包文件。 */
    val apkFile: File,
    /** 目录声明的 APK versionCode，旧目录未提供时为 0。 */
    val targetVersionCode: Long = 0L,
    /** 目录允许的 APK 签名证书 SHA-256 摘要。 */
    val signerCertificateSha256: Set<String> = emptySet(),
)

enum class InstallFailureCode(val displayText: String) {
    /** 未授予安装未知应用权限。 */
    PERMISSION_REQUIRED(InstallerText.FAILURE_PERMISSION_REQUIRED),

    /** 安装前发现 APK 文件不存在。 */
    APK_MISSING(InstallerText.FAILURE_APK_MISSING),

    /** APK 文件无效或不可解析。 */
    APK_INVALID(InstallerText.FAILURE_APK_INVALID),

    /** APK manifest 中的包名与目录声明不一致。 */
    APK_PACKAGE_MISMATCH(InstallerText.FAILURE_APK_PACKAGE_MISMATCH),

    /** 严格环境下目录未提供 APK versionCode。 */
    APK_VERSION_MISSING(InstallerText.FAILURE_APK_VERSION_MISSING),

    /** APK 版本与目录声明不一致。 */
    APK_VERSION_MISMATCH(InstallerText.FAILURE_APK_VERSION_MISMATCH),

    /** 严格环境下目录未提供签名证书摘要。 */
    APK_SIGNER_MISSING(InstallerText.FAILURE_APK_SIGNER_MISSING),

    /** APK 签名证书不在目录允许集合中。 */
    APK_SIGNER_MISMATCH(InstallerText.FAILURE_APK_SIGNER_MISMATCH),

    /** 平台回调或 PackageManager 返回了不同包名。 */
    INSTALLED_PACKAGE_MISMATCH(InstallerText.FAILURE_INSTALLED_PACKAGE_MISMATCH),

    /** 平台成功回调后 PackageManager 中仍找不到目标包。 */
    INSTALLED_PACKAGE_NOT_FOUND(InstallerText.FAILURE_INSTALLED_PACKAGE_NOT_FOUND),

    /** PackageManager 中的最终版本与已验证 APK 不一致。 */
    INSTALLED_VERSION_MISMATCH(InstallerText.FAILURE_INSTALLED_VERSION_MISMATCH),

    /** PackageManager 中的签名身份与已验证 APK 不一致。 */
    INSTALLED_SIGNER_MISMATCH(InstallerText.FAILURE_INSTALLED_SIGNER_MISMATCH),

    /** 安装前被策略中心拦截。 */
    POLICY_BLOCKED(InstallerText.FAILURE_POLICY_BLOCKED),

    /** 创建系统安装会话失败。 */
    SESSION_CREATE_FAILED(InstallerText.FAILURE_SESSION_CREATE_FAILED),

    /** APK 写入系统安装会话失败。 */
    SESSION_WRITE_FAILED(InstallerText.FAILURE_SESSION_WRITE_FAILED),

    /** 提交系统安装会话失败。 */
    SESSION_COMMIT_FAILED(InstallerText.FAILURE_SESSION_COMMIT_FAILED),

    /** 当前环境不支持系统安装会话。 */
    SESSION_NOT_SUPPORTED(InstallerText.FAILURE_SESSION_NOT_SUPPORTED),

    /** 安装过程中发生中断。 */
    INSTALL_INTERRUPTED(InstallerText.FAILURE_INSTALL_INTERRUPTED),

    /** 未归类的未知安装失败。 */
    UNKNOWN(InstallerText.FAILURE_UNKNOWN),
}

sealed class InstallEvent {
    /** 安装任务已进入等待执行阶段。 */
    object Waiting : InstallEvent()

    /** 系统安装会话已创建。 */
    data class SessionCreated(val sessionId: Int) : InstallEvent()

    /** 安装进度发生变化。 */
    data class Progress(val sessionId: Int, val progress: Int) : InstallEvent()
    data class PendingUserAction(
        /** 当前等待系统确认的安装会话标识。 */
        val sessionId: Int,
        /** 系统确认阶段展示给用户的提示文案。 */
        val message: String,
        /** 系统要求拉起的确认 Intent。 */
        val confirmationIntent: Intent? = null,
    ) : InstallEvent()

    /** 系统已经开始真正执行安装。 */
    object Installing : InstallEvent()

    /** 安装成功并返回最终版本号。 */
    data class Success(val installedVersion: String, val installedVersionCode: Long = 0L) : InstallEvent()

    /** 安装失败并返回归一化失败信息。 */
    data class Failed(val code: InstallFailureCode, val message: String) : InstallEvent()
}
