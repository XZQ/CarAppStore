package com.xzq.appstore.domain.policy

import androidx.test.core.app.ApplicationProvider
import com.xzq.appstore.core.policy.PolicyRuntimeSignalProvider
import com.xzq.appstore.core.policy.PolicyRuntimeSignals
import com.xzq.appstore.core.policy.StorageInfoProvider
import com.xzq.appstore.data.datasource.local.AppLocalDataSource
import com.xzq.appstore.data.model.PolicySettings
import com.xzq.appstore.domain.text.BusinessText
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * DefaultPolicyCenter 在构造期就要读取 AppLocalDataSource 和 StorageInfoProvider，
 * 且合并流依赖 StateFlow，是最能体现"多源数据聚合"的业务类。
 * 用 Robolectric 验证：
 * 1. 默认存储 + 健全 runtime 信号下 canDownload/canInstall/canUpgrade 给出合理判断；
 * 2. 通用平台不受驻车信号影响，车载平台保留驻车安装限制；
 * 3. 设备可用空间低于阈值时单独触发 POLICY_DEVICE_STORAGE_LOW；
 * 4. updateSettings 立即把新策略写回 stored（同步可观察）。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class DefaultPolicyCenterTest {
    private lateinit var context: android.content.Context

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        context.filesDir.mkdirs()
    }

    @Test
    fun `default state allows download install and upgrade`() {
        val center = DefaultPolicyCenter(
            storageInfoProvider = plentifulStorage(),
            localDataSource = AppLocalDataSource(context),
            runtimeSignalProvider = FakeSignalProvider(allClearSignals()),
        )

        assertTrue(center.canDownload("app-1").allow)
        assertTrue(center.canInstall("app-1").allow)
        assertTrue(center.canUpgrade("app-1").allow)
    }

    @Test
    fun `canDownload rejects with POLICY_NOT_WIFI when runtime wifi off`() {
        val center = DefaultPolicyCenter(
            storageInfoProvider = plentifulStorage(),
            localDataSource = AppLocalDataSource(context),
            runtimeSignalProvider = FakeSignalProvider(allClearSignals(wifi = false)),
        )

        val result = center.canDownload("app-1")
        assertFalse(result.allow)
        assertEquals(BusinessText.POLICY_NOT_WIFI, result.reason)
    }

    @Test
    fun `canInstall rejects with POLICY_NOT_PARKING when not in parking mode`() {
        val center = DefaultPolicyCenter(
            storageInfoProvider = plentifulStorage(),
            localDataSource = AppLocalDataSource(context),
            runtimeSignalProvider = FakeSignalProvider(allClearSignals(parking = false, vehiclePolicyEnabled = true)),
        )

        val result = center.canInstall("app-1")
        assertFalse(result.allow)
        assertEquals(BusinessText.POLICY_NOT_PARKING, result.reason)
    }

    @Test
    fun `canInstall allows generic platform when vehicle signal says not parking`() {
        val center = DefaultPolicyCenter(
            storageInfoProvider = plentifulStorage(),
            localDataSource = AppLocalDataSource(context),
            runtimeSignalProvider = FakeSignalProvider(allClearSignals(parking = false)),
        )

        assertTrue(center.canInstall("app-1").allow)
    }

    @Test
    fun `low storage signal blocks both download and install`() {
        val center = DefaultPolicyCenter(
            storageInfoProvider = plentifulStorage(),
            localDataSource = AppLocalDataSource(context),
            runtimeSignalProvider = FakeSignalProvider(allClearSignals(lowStorage = true)),
        )

        val downloadResult = center.canDownload("app-1")
        assertFalse(downloadResult.allow)
        assertEquals(BusinessText.POLICY_LOW_STORAGE, downloadResult.reason)

        val installResult = center.canInstall("app-1")
        assertFalse(installResult.allow)
        assertEquals(BusinessText.POLICY_LOW_STORAGE, installResult.reason)
    }

    @Test
    fun `canDownload rejects with POLICY_DEVICE_STORAGE_LOW when usable space below threshold`() {
        val center = DefaultPolicyCenter(
            storageInfoProvider = FixedStorageInfoProvider(0L),
            localDataSource = AppLocalDataSource(context),
            runtimeSignalProvider = FakeSignalProvider(allClearSignals()),
        )

        val result = center.canDownload("app-1")
        assertFalse(result.allow)
        assertEquals(BusinessText.POLICY_DEVICE_STORAGE_LOW, result.reason)
    }

    @Test
    fun `getStoredSettings returns the manually persisted settings`() {
        val localDataSource = AppLocalDataSource(context)
        val center = DefaultPolicyCenter(
            storageInfoProvider = plentifulStorage(),
            localDataSource = localDataSource,
            runtimeSignalProvider = FakeSignalProvider(allClearSignals()),
        )

        assertTrue(center.getStoredSettings().wifiConnected)

        val updated = PolicySettings(wifiConnected = false, parkingMode = true, lowStorageMode = false)
        center.updateSettings(updated)

        // updateSettings 同步写回 storedSettingsFlow，立即可以读到新值。
        assertEquals(updated, center.getStoredSettings())
    }

    @Test
    fun `transform 更新基于最新存储值串行叠加`() {
        val center = DefaultPolicyCenter(
            storageInfoProvider = plentifulStorage(),
            localDataSource = AppLocalDataSource(context),
            runtimeSignalProvider = FakeSignalProvider(allClearSignals()),
        )

        center.updateSettings { it.copy(parkingMode = true) }
        center.updateSettings { it.copy(lowStorageMode = true) }

        val stored = center.getStoredSettings()
        assertTrue(stored.parkingMode)
        assertTrue(stored.lowStorageMode)
    }

    @Test
    fun `并发开关切换后磁盘与内存设置保持一致`() {
        val localDataSource = AppLocalDataSource(context)
        val center = DefaultPolicyCenter(
            storageInfoProvider = plentifulStorage(),
            localDataSource = localDataSource,
            runtimeSignalProvider = FakeSignalProvider(allClearSignals()),
        )

        // 4 线程各切换 250 次：串行化后总共 1000 次（偶数次）应回到初始值，
        // 且磁盘与内存流绝不分叉；未串行化时读旧值会丢失切换次数并出现分叉。
        val threads = (1..4).map {
            Thread {
                repeat(250) { center.updateSettings { stored -> stored.copy(wifiConnected = !stored.wifiConnected) } }
            }
        }
        threads.forEach { it.start() }
        threads.forEach { it.join() }

        assertEquals(true, center.getStoredSettings().wifiConnected)
        assertEquals(center.getStoredSettings(), localDataSource.getPolicySettings())
    }

    @Test
    fun `install budget includes package staging and installation copy`() {
        val center = DefaultPolicyCenter(
            storageInfoProvider = FixedStorageInfoProvider(com.xzq.appstore.core.policy.StorageBudget.RESERVE_BYTES + 199),
            localDataSource = AppLocalDataSource(context), runtimeSignalProvider = FakeSignalProvider(allClearSignals()),
        )
        try {
            assertTrue(center.canInstall("app", 99).allow)
            assertFalse(center.canInstall("app", 100).allow)
        } finally { center.close() }
    }

    private fun allClearSignals(
        wifi: Boolean = true,
        parking: Boolean = true,
        lowStorage: Boolean = false,
        vehiclePolicyEnabled: Boolean = false,
    ): PolicyRuntimeSignals = PolicyRuntimeSignals(
        wifiConnected = wifi,
        parkingMode = parking,
        lowStorageMode = lowStorage,
        vehicleInstallPolicyEnabled = vehiclePolicyEnabled,
    )

    private fun plentifulStorage(): StorageInfoProvider = FixedStorageInfoProvider(Long.MAX_VALUE)

    private class FixedStorageInfoProvider(private val bytes: Long) : StorageInfoProvider {
        override fun usableSpaceBytes(): Long = bytes
    }

    private class FakeSignalProvider(signals: PolicyRuntimeSignals) : PolicyRuntimeSignalProvider {
        private val flow = MutableStateFlow(signals)

        override fun observeSignals(): StateFlow<PolicyRuntimeSignals> = flow

        override fun currentSignals(): PolicyRuntimeSignals = flow.value
    }
}
