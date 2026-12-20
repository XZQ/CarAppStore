package com.xzq.appstore.app

import android.os.Looper
import android.widget.Button
import com.xzq.appstore.R
import com.xzq.appstore.common.navigation.CatalogSection
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], application = App::class, qualifiers = "w360dp-h800dp")
@LooperMode(LooperMode.Mode.PAUSED)
class MainNavigationStateTest {
    @Test fun `back navigation and recreation restore selected destination and home clears stale history`() {
        val app = RuntimeEnvironment.getApplication() as App
        runBlocking { app.appContainer.awaitReady() }
        val controller = Robolectric.buildActivity(MainActivity::class.java).setup()
        fun drain() { shadowOf(Looper.getMainLooper()).idle(); controller.get().supportFragmentManager.executePendingTransactions() }
        try {
            drain()
            var activity = controller.get()
            activity.openCatalog(CatalogSection.Software); drain()
            assertTrue(activity.findViewById<Button>(R.id.btnNavSoftware).isSelected)
            activity.openDetail("test.app"); drain()
            activity.supportFragmentManager.popBackStackImmediate(); drain()
            assertTrue(activity.findViewById<Button>(R.id.btnNavSoftware).isSelected)
            controller.recreate(); drain()
            activity = controller.get()
            assertTrue(activity.findViewById<Button>(R.id.btnNavSoftware).isSelected)
            activity.openHome(); drain()
            assertEquals(0, activity.supportFragmentManager.backStackEntryCount)
            assertTrue(activity.findViewById<Button>(R.id.btnNavHome).isSelected)
        } finally {
            controller.pause().stop().destroy()
            runBlocking { app.appContainer.shutdown() }
        }
    }

    @Test @Config(qualifiers = "sw900dp-w1200dp-h900dp-land")
    fun `task centers do not select the catalog rail buttons on the desktop shell`() {
        val app = RuntimeEnvironment.getApplication() as App
        runBlocking { app.appContainer.awaitReady() }
        val controller = Robolectric.buildActivity(MainActivity::class.java).setup()
        fun drain() { shadowOf(Looper.getMainLooper()).idle(); controller.get().supportFragmentManager.executePendingTransactions() }
        try {
            drain()
            val activity = controller.get()
            // 升级 / 安装中心在导航栏没有专属入口，不能借用「分类」「排行」按钮的选中态。
            activity.openUpgradeManager(); drain()
            assertFalse(activity.findViewById<Button>(R.id.btnNavCategory).isSelected)
            activity.openInstallManager(); drain()
            assertFalse(activity.findViewById<Button>(R.id.btnNavRank).isSelected)
            activity.openCatalog(CatalogSection.Category); drain()
            assertTrue(activity.findViewById<Button>(R.id.btnNavCategory).isSelected)
        } finally {
            controller.pause().stop().destroy()
            runBlocking { app.appContainer.shutdown() }
        }
    }
}
