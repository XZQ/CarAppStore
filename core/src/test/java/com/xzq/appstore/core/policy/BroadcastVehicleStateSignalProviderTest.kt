package com.xzq.appstore.core.policy

import android.app.Application
import android.content.Intent
import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class BroadcastVehicleStateSignalProviderTest {
    @Test
    fun `updates parking and power state from broadcast without permission and unregisters on close`() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val action = "com.example.oem.VEHICLE_STATE"
        val provider = BroadcastVehicleStateSignalProvider(
            context = app,
            action = action,
            parkingExtraName = "parking",
            powerExtraName = "power",
        )
        try {
            val wrapper = shadowOf(app).registeredReceivers.first { it.intentFilter.hasAction(action) }
            assertNull(wrapper.broadcastPermission)
            assertFalse(provider.currentVehicleState().parkingMode)

            app.sendBroadcast(
                Intent(action).setPackage(app.packageName).apply {
                    putExtra("parking", "parked")
                    putExtra("power", 1)
                },
            )
            shadowOf(Looper.getMainLooper()).idle()

            assertTrue(provider.currentVehicleState().parkingMode)
            assertEquals(true, provider.currentVehicleState().powerOn)
        } finally {
            provider.close()
        }

        app.sendBroadcast(
            Intent(action).setPackage(app.packageName).apply {
                putExtra("parking", "driving")
            },
        )
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue(provider.currentVehicleState().parkingMode)
    }

    @Test
    fun `registers exported OEM receiver guarded by configured broadcast permission`() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val action = "com.example.oem.VEHICLE_STATE_PROTECTED"
        val permission = "com.example.oem.permission.VEHICLE_SIGNAL"
        shadowOf(app).grantPermissions(permission)
        val provider = BroadcastVehicleStateSignalProvider(
            context = app,
            action = action,
            parkingExtraName = "parking",
            broadcastPermission = permission,
        )
        try {
            val wrapper = shadowOf(app).registeredReceivers.first { it.intentFilter.hasAction(action) }
            assertEquals(permission, wrapper.broadcastPermission)

            app.sendBroadcast(
                Intent(action).apply {
                    putExtra("parking", true)
                },
            )
            shadowOf(Looper.getMainLooper()).idle()

            assertTrue(provider.currentVehicleState().parkingMode)
        } finally {
            provider.close()
        }
    }
}
