package com.xzq.appstore.common.ui

import org.junit.Assert.assertEquals
import org.junit.Test

class AppImageLoaderTest {
    @Test
    fun `asset scheme is normalized to Coil android_asset URI`() {
        assertEquals(
            "file:///android_asset/icons/nav_map.png",
            AppImageLoader.normalizeSource("asset://icons/nav_map.png"),
        )
        assertEquals(
            "file:///android_asset/icons/nav_map.png",
            AppImageLoader.normalizeSource("  ASSET:///icons/nav_map.png  "),
        )
        assertEquals("", AppImageLoader.normalizeSource("asset://"))
        assertEquals("https://cdn.example.com/icon.png", AppImageLoader.normalizeSource("https://cdn.example.com/icon.png"))
        assertEquals("/data/local/icon.png", AppImageLoader.normalizeSource("/data/local/icon.png"))
    }
}
