package com.xzq.appstore.core.installer

import com.xzq.appstore.core.logger.AppLogger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlinx.coroutines.yield

class RealPackageInstaller(
    /** 系统安装会话适配层，负责与平台 Session API 交互。 */
    private val sessionAdapter: PackageInstallerSessionAdapter,
    /** 安装会话持久化存储。 */
    private val sessionStore: InstallSessionStore,
    /** 安装前 APK archive 身份校验入口。 */
    private val apkVerifier: ApkVerifier,
    /** 平台成功回调后的已安装包事实查询入口。 */
    private val installedPackageInspector: InstalledPackageInspector,
    /** 当前构建与下载环境对应的 APK 身份校验策略。 */
    private val verificationPolicy: ApkVerificationPolicy,
    /** 未知来源安装权限查询入口。 */
    private val permissionGateway: InstallPermissionGateway = object : InstallPermissionGateway {
        override fun canRequestInstalls(): Boolean = true
    },
    /** 平台不支持真实安装会话时使用的兜底安装器。 */
    private val fallbackInstaller: PackageInstaller? = null,
    private val logger: AppLogger = AppLogger(),
) : PackageInstaller {

    /**
     * 执行真实安装流程。
     *
     * 这个方法负责 APK 基础校验、系统会话创建、APK 写入、提交以及最终结果回收。
     */
    override suspend fun install(request: InstallRequest, onEvent: suspend (InstallEvent) -> Unit) = withContext(Dispatchers.IO) {
        // 安装前先做最基本的文件有效性校验，避免无效 APK 进入系统会话。
        if (!request.apkFile.exists()) {
            onEvent(InstallEvent.Failed(InstallFailureCode.APK_MISSING, InstallFailureCode.APK_MISSING.displayText))
            return@withContext
        }
        if (request.apkFile.length() <= 0L) {
            onEvent(InstallEvent.Failed(InstallFailureCode.APK_INVALID, InstallFailureCode.APK_INVALID.displayText))
            return@withContext
        }
        val verifiedApk = verifyApk(request, onEvent) ?: return@withContext

        if (!permissionGateway.canRequestInstalls()) {
            onEvent(InstallEvent.Failed(InstallFailureCode.PERMISSION_REQUIRED, InstallFailureCode.PERMISSION_REQUIRED.displayText))
            return@withContext
        }

        // 平台不支持真实会话时，只在显式注入兜底安装器的测试场景回退。
        if (!sessionAdapter.supportsRealSession()) {
            fallbackInstaller?.install(request, onEvent) ?: onEvent(
                InstallEvent.Failed(InstallFailureCode.SESSION_NOT_SUPPORTED, InstallFailureCode.SESSION_NOT_SUPPORTED.displayText)
            )
            return@withContext
        }

        onEvent(InstallEvent.Waiting)
        val createdAt = System.currentTimeMillis()
        // 第一步创建系统安装会话，并在失败时立即记录失败会话。
        val sessionId = try {
            sessionAdapter.createSession(request)
        } catch (canceled: CancellationException) {
            throw canceled
        } catch (failure: Exception) {
            logger.w("PackageInstaller", "Unable to create installation session", failure)
            -1
        }
        if (sessionId < 0) {
            persistSession(
                InstallSessionRecord(
                    // 创建失败的会话没有系统 sessionId；按应用生成稳定的负数记录标识，
                    // 否则不同应用的失败记录都以 -1 落盘而在存储里互相覆盖。
                    sessionId = failedCreateRecordId(request.appId),
                    appId = request.appId,
                    packageName = request.packageName,
                    apkPath = request.apkFile.absolutePath,
                    targetVersion = request.targetVersion,
                    targetVersionCode = verifiedApk.versionCode,
                    signerCertificateSha256 = verifiedApk.signerCertificateSha256,
                    status = InstallSessionStatus.FAILED_CREATE,
                    progress = 0,
                    failureCode = InstallFailureCode.SESSION_CREATE_FAILED.name,
                    failureMessage = InstallFailureCode.SESSION_CREATE_FAILED.displayText,
                    createdAt = createdAt,
                    updatedAt = System.currentTimeMillis(),
                )
            )
            onEvent(InstallEvent.Failed(InstallFailureCode.SESSION_CREATE_FAILED, InstallFailureCode.SESSION_CREATE_FAILED.displayText))
            return@withContext
        }

        executeCreatedSession(request, verifiedApk, sessionId, createdAt, onEvent)
    }

    /**
     * 为创建失败的会话生成稳定的负数记录标识：同一应用重复失败只覆盖自己的记录，不同应用互不覆盖；
     * 负数保证不会与系统分配的 sessionId 混淆，界面也据此不展示会话编号。
     */
    private fun failedCreateRecordId(appId: String): Int = -(appId.hashCode() and 0x7FFF_FFFF) - 1

    /** 会话创建后始终释放未成功的系统资源；成功事实不因页面取消而丢失。 */
    private suspend fun executeCreatedSession(request: InstallRequest, verifiedApk: ApkIdentity, sessionId: Int,
        createdAt: Long, onEvent: suspend (InstallEvent) -> Unit) {
        var platformSucceeded = false
        try {
            persistSession(InstallSessionRecord(sessionId = sessionId, appId = request.appId,
                packageName = request.packageName, apkPath = request.apkFile.absolutePath,
                targetVersion = request.targetVersion, targetVersionCode = verifiedApk.versionCode,
                signerCertificateSha256 = verifiedApk.signerCertificateSha256, status = InstallSessionStatus.CREATED,
                progress = 0, createdAt = createdAt, updatedAt = System.currentTimeMillis()))
            onEvent(InstallEvent.SessionCreated(sessionId))
            onEvent(InstallEvent.Installing)
            if (!writeSession(request, sessionId, onEvent)) return
            val commit = commitSession(sessionId, onEvent)
            platformSucceeded = commit.success
            if (!commit.success) return
            withContext(NonCancellable) {
                val installedIdentity = verifyInstalledIdentity(request, verifiedApk, commit, sessionId, onEvent) ?: return@withContext
                publishInstalledSuccess(sessionId, installedIdentity, onEvent)
            }
        } catch (canceled: CancellationException) {
            if (!platformSucceeded) {
                try {
                    reconcileCanceledSession(request, verifiedApk, sessionId, onEvent)
                } catch (failure: Exception) {
                    canceled.addSuppressed(failure)
                    logger.w("PackageInstaller", "Unable to reconcile canceled session: $sessionId", failure)
                }
            }
            throw canceled
        } finally {
            if (!platformSucceeded) {
                // 事实对账成功也可能只是目标原本已安装，仍回收本次可能存活的冗余 Session。
                runCatching { sessionAdapter.abandonSession(sessionId) }
                    .onFailure { logger.w("PackageInstaller", "Unable to abandon installation session: $sessionId", it) }
            }
        }
    }

    /** 将安装包写入平台 Session，并把写入失败转换为可重试事件。 */
    private suspend fun writeSession(request: InstallRequest, sessionId: Int, onEvent: suspend (InstallEvent) -> Unit): Boolean {
        // 进入阻塞写入前让出一次作为取消检查点；不再用固定延迟模拟进度节奏。
        yield()
        val writeOk = try {
            sessionAdapter.writeApkToSession(sessionId, request.apkFile)
        } catch (canceled: CancellationException) {
            throw canceled
        } catch (failure: Exception) {
            logger.w("PackageInstaller", "Unable to write installation session: $sessionId", failure)
            false
        }
        if (!writeOk) {
            sessionStore.updateStatus(
                sessionId = sessionId,
                status = InstallSessionStatus.FAILED_WRITE,
                progress = 20,
                failureCode = InstallFailureCode.SESSION_WRITE_FAILED.name,
                failureMessage = InstallFailureCode.SESSION_WRITE_FAILED.displayText,
            )
            onEvent(InstallEvent.Progress(sessionId, 20))
            onEvent(InstallEvent.Failed(InstallFailureCode.SESSION_WRITE_FAILED, InstallFailureCode.SESSION_WRITE_FAILED.displayText))
            return false
        }

        // APK 写入成功后，更新会话进度，供安装中心展示中间阶段。
        sessionStore.updateStatus(sessionId = sessionId, status = InstallSessionStatus.WRITTEN, progress = 55)
        onEvent(InstallEvent.Progress(sessionId, 55))
        return true
    }

    /** 提交并等待系统确认，协程取消由外层统一持久化和回收。 */
    private suspend fun commitSession(sessionId: Int, onEvent: suspend (InstallEvent) -> Unit): InstallCommitResult {
        // 与 writeSession 相同：只保留取消检查点，提交前不固定等待。
        yield()
        sessionStore.updateStatus(sessionId = sessionId, status = InstallSessionStatus.COMMITTED, progress = 80)
        onEvent(InstallEvent.Progress(sessionId, 80))
        val commit = try {
            sessionAdapter.commitSession(sessionId) { message, confirmationIntent ->
                // 进入系统确认阶段后，先把会话状态持久化，再通知壳层拉起确认页。
                sessionStore.updateStatus(sessionId = sessionId, status = InstallSessionStatus.PENDING_USER_ACTION, progress = 90)
                onEvent(InstallEvent.Progress(sessionId, 90))
                onEvent(InstallEvent.PendingUserAction(sessionId = sessionId, message = message, confirmationIntent = confirmationIntent))
            }
        } catch (canceled: CancellationException) {
            throw canceled
        } catch (t: Exception) {
            InstallCommitResult(success = false, message = t.message ?: InstallFailureCode.SESSION_COMMIT_FAILED.displayText, installedPackageName = null)
        }

        if (!commit.success) {
            // 提交失败时统一转成 FAILED_COMMIT，保持失败来源可追踪。
            sessionStore.updateStatus(
                sessionId = sessionId,
                status = InstallSessionStatus.FAILED_COMMIT,
                progress = 85,
                failureCode = InstallFailureCode.SESSION_COMMIT_FAILED.name,
                failureMessage = commit.message,
            )
            onEvent(InstallEvent.Progress(sessionId, 85))
            onEvent(InstallEvent.Failed(InstallFailureCode.SESSION_COMMIT_FAILED, commit.message))
        }
        return commit
    }

    /** 取消时保留安装包，记录可恢复的中断事实。 */
    private fun persistInterruptedSession(sessionId: Int) {
        runCatching {
            sessionStore.updateStatus(sessionId, InstallSessionStatus.RECOVERED_INTERRUPTED,
                sessionStore.get(sessionId)?.progress ?: 0, InstallFailureCode.INSTALL_INTERRUPTED.name,
                InstallFailureCode.INSTALL_INTERRUPTED.displayText)
        }.onFailure { logger.w("PackageInstaller", "Unable to persist interrupted session: $sessionId", it) }
    }

    /** 系统成功与协程取消可能同时发生，取消后仍以完整安装身份核对最终事实。 */
    private suspend fun reconcileCanceledSession(request: InstallRequest, verifiedApk: ApkIdentity, sessionId: Int,
        onEvent: suspend (InstallEvent) -> Unit) = withContext(NonCancellable) {
        val result = validateInstalledIdentity(request, verifiedApk)
        if (result is ApkVerificationResult.Verified) {
            publishInstalledSuccess(sessionId, result.identity, onEvent)
        } else {
            persistInterruptedSession(sessionId)
        }
    }

    /** 最终成功事件与会话记录一起发布，保持系统事实和业务状态一致。 */
    private suspend fun publishInstalledSuccess(sessionId: Int, installed: ApkIdentity, onEvent: suspend (InstallEvent) -> Unit) {
        sessionStore.updateStatus(sessionId = sessionId, status = InstallSessionStatus.CALLBACK_SUCCESS, progress = 100)
        onEvent(InstallEvent.Progress(sessionId, 100))
        onEvent(InstallEvent.Success(installed.versionName, installed.versionCode))
    }

    /** 在创建系统会话前校验 APK archive 的包名、版本和签名证书。 */
    private suspend fun verifyApk(request: InstallRequest, onEvent: suspend (InstallEvent) -> Unit): ApkIdentity? {
        val expected = ExpectedApkIdentity(
            packageName = request.packageName,
            versionCode = request.targetVersionCode,
            versionName = request.targetVersion,
            signerCertificateSha256 = request.signerCertificateSha256,
        )
        return when (val result = apkVerifier.verify(request.apkFile, expected, verificationPolicy)) {
            is ApkVerificationResult.Verified -> result.identity
            is ApkVerificationResult.Rejected -> {
                onEvent(InstallEvent.Failed(result.code, result.message))
                null
            }
        }
    }

    /** 平台成功回调后，以 PackageManager 的包名、版本和签名作为最终安装事实。 */
    private suspend fun verifyInstalledIdentity(
        request: InstallRequest,
        verifiedApk: ApkIdentity,
        commit: InstallCommitResult,
        sessionId: Int,
        onEvent: suspend (InstallEvent) -> Unit,
    ): ApkIdentity? {
        if (!commit.installedPackageName.isNullOrBlank() && commit.installedPackageName != request.packageName) {
            failInstalledVerification(sessionId, InstallFailureCode.INSTALLED_PACKAGE_MISMATCH, onEvent)
            return null
        }
        return when (val result = validateInstalledIdentity(request, verifiedApk)) {
            is ApkVerificationResult.Verified -> result.identity
            is ApkVerificationResult.Rejected -> {
                failInstalledVerification(sessionId, result.code, onEvent)
                null
            }
        }
    }

    /** 正常完成及取消对账共用同一身份规则，防止只匹配版本就接受其他签名的包。 */
    private fun validateInstalledIdentity(request: InstallRequest, verifiedApk: ApkIdentity): ApkVerificationResult {
        val installed = installedPackageInspector.getInstalledIdentity(request.packageName)
            ?: return ApkVerificationResult.Rejected(InstallFailureCode.INSTALLED_PACKAGE_NOT_FOUND)
        val expected = ExpectedApkIdentity(request.packageName, verifiedApk.versionCode, verifiedApk.versionName,
            verifiedApk.signerCertificateSha256)
        return when (val result = ApkIdentityValidator.validate(installed, expected, POST_INSTALL_VERIFICATION_POLICY)) {
            is ApkVerificationResult.Verified -> result
            is ApkVerificationResult.Rejected -> ApkVerificationResult.Rejected(when (result.code) {
                InstallFailureCode.APK_PACKAGE_MISMATCH -> InstallFailureCode.INSTALLED_PACKAGE_MISMATCH
                InstallFailureCode.APK_VERSION_MISSING, InstallFailureCode.APK_VERSION_MISMATCH -> InstallFailureCode.INSTALLED_VERSION_MISMATCH
                InstallFailureCode.APK_SIGNER_MISSING, InstallFailureCode.APK_SIGNER_MISMATCH -> InstallFailureCode.INSTALLED_SIGNER_MISMATCH
                else -> result.code
            })
        }
    }

    /** 持久化安装后的事实校验失败并通知业务层。 */
    private suspend fun failInstalledVerification(
        sessionId: Int,
        failureCode: InstallFailureCode,
        onEvent: suspend (InstallEvent) -> Unit,
    ) {
        sessionStore.updateStatus(
            sessionId = sessionId,
            status = InstallSessionStatus.FAILED_VERIFY_INSTALLED,
            progress = POST_INSTALL_VERIFICATION_PROGRESS,
            failureCode = failureCode.name,
            failureMessage = failureCode.displayText,
        )
        onEvent(InstallEvent.Progress(sessionId, POST_INSTALL_VERIFICATION_PROGRESS))
        onEvent(InstallEvent.Failed(failureCode, failureCode.displayText))
    }

    /** 持久化安装会话记录。 */
    private fun persistSession(record: InstallSessionRecord) {
        sessionStore.save(record)
    }

    private companion object {
        const val POST_INSTALL_VERIFICATION_PROGRESS = 95
        val POST_INSTALL_VERIFICATION_POLICY = ApkVerificationPolicy(requireVersionCode = true, requireSignerCertificate = true)
    }
}
