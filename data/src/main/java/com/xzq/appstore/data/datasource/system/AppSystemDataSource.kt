package com.xzq.appstore.data.datasource.system

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.PackageInfo
import android.os.Build
import com.xzq.appstore.data.model.InstalledApp

class AppSystemDataSource(
    /** 应用级上下文，用于查询系统包信息和启动应用。 */
    private val context: Context,
) {
    /** 请求系统打开指定包名应用。 */
    fun openApp(packageName: String): Boolean {
        return try {
            val intent = context.packageManager.getLaunchIntentForPackage(packageName) ?: return false
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            context.startActivity(intent)
            true
        } catch (_: ActivityNotFoundException) {
            false
        } catch (_: SecurityException) {
            false
        }
    }

    /** Android 11+ 在包可见性不足时，NameNotFound 不能证明卸载。 */
    fun canConfirmPackageAbsence(): Boolean = Build.VERSION.SDK_INT < Build.VERSION_CODES.R ||
        context.checkSelfPermission("android.permission.QUERY_ALL_PACKAGES") == PackageManager.PERMISSION_GRANTED

    /** 查询指定包名是否已安装。 */
    fun isPackageInstalled(packageName: String): Boolean {
        return try {
            context.packageManager.getPackageInfo(packageName, 0)
            true
        } catch (_: PackageManager.NameNotFoundException) {
            false
        }
    }

    /** 查询指定包名的已安装版本号，未安装时返回 null。 */
    fun getInstalledVersion(packageName: String): String? {
        return try {
            context.packageManager.getPackageInfo(packageName, 0).versionName
        } catch (_: PackageManager.NameNotFoundException) {
            null
        }
    }

    /** 查询指定 APK 文件的包信息，用于安装前校验。 */
    fun getPackageInfoFromApk(apkPath: String): ApkPackageInfo? {
        return try {
            val info = context.packageManager.getPackageArchiveInfo(apkPath, 0) ?: return null
            val packageName = info.packageName?.takeIf { it.isNotBlank() } ?: return null
            ApkPackageInfo(packageName = packageName, versionName = info.versionName.orEmpty(), versionCode = info.numericVersion())
        } catch (_: Exception) {
            null
        }
    }

    /**
     * 查询指定包名的已安装应用。
     *
     * 未安装的包不会出现在结果中；已安装但取不到 ApplicationInfo 的包以包名作为展示名返回，
     * 调用方只凭返回集合就能同时判定「已安装」与「确认缺席」，不必再逐包二次查询。
     */
    fun queryInstalledApps(packageNames: Set<String>): List<InstalledApp> {
        return packageNames.mapNotNull { packageName ->
            try {
                val info = context.packageManager.getPackageInfo(packageName, 0)
                val name = info.applicationInfo?.let { context.packageManager.getApplicationLabel(it).toString() } ?: packageName
                InstalledApp(appId = packageName, packageName = packageName, name = name, versionName = info.versionName.orEmpty(), versionCode = info.numericVersion())
            } catch (_: PackageManager.NameNotFoundException) {
                null
            }
        }
    }

    @Suppress("DEPRECATION")
    private fun PackageInfo.numericVersion(): Long = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) longVersionCode else versionCode.toLong()
}

/** APK 文件解析结果。 */
data class ApkPackageInfo(
    /** APK 中声明的包名。 */
    val packageName: String,
    /** APK 中声明的版本号。 */
    val versionName: String,
    val versionCode: Long = 0L,
)
