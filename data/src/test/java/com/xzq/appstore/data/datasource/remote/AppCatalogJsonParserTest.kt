package com.xzq.appstore.data.datasource.remote

import com.xzq.appstore.core.downloader.DownloadSourcePolicy
import com.xzq.appstore.data.model.AppPlatform
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Test

class AppCatalogJsonParserTest {

    @Test
    fun `parse rejects missing null or incorrectly typed apps while allowing explicit empty catalog`() {
        listOf("{}", "{\"error\":\"temporary\"}", "{\"apps\":null}", "{\"apps\":{}}", "{\"apps\":\"[]\"}").forEach { body ->
            assertThrows(IllegalArgumentException::class.java) { AppCatalogJsonParser.parse(body) }
        }
        assertEquals(emptyList<RemoteCatalogItem>(), AppCatalogJsonParser.parse("{\"apps\":[]}"))
    }

    @Test
    fun `parseResponse 会解析目录字段与搜索关键词`() {
        val response = AppCatalogJsonParser.parseResponse(TEST_CATALOG_JSON)

        assertEquals(1, response.apps.size)
        val item = response.apps.first()
        assertEquals("nav.map", item.appId)
        assertEquals("地图导航", item.category)
        assertEquals(listOf("导航", "路况", "充电"), item.searchKeywords)
        assertEquals("asset://icons/nav_map.png", item.iconUrl)
        assertEquals("asset://banners/nav_map.png", item.bannerUrl)
        assertEquals(listOf("asset://screens/nav_map_1.png", "asset://screens/nav_map_2.png"), item.screenshotUrls)
        assertEquals("2.3.0", item.latestVersion)
        assertEquals("https://download.example.com/nav.map.apk", item.apkUrl)
        assertEquals("SHA-256", item.checksumType)
        assertEquals(TEST_CHECKSUM, item.checksumValue)
        assertEquals(DownloadSourcePolicy.DIRECT_HTTP, item.sourcePolicy)
        assertEquals(CatalogListingState.ROLLBACK, item.listingState)
        assertEquals(60, item.rolloutPercent)
        assertEquals(listOf("carappstore-test"), item.allowedChannels)
        assertEquals(listOf("carappstore-legacy"), item.blockedChannels)
        assertEquals("2.0.5", item.rollbackVersion)
        assertEquals(setOf(AppPlatform.ANDROID), item.supportedPlatforms)
    }

    @Test
    fun `parse 会映射为远端目录模型`() {
        val catalog = AppCatalogJsonParser.parse(TEST_CATALOG_JSON)

        assertEquals(1, catalog.size)
        val item = catalog.first()
        assertEquals("nav.map", item.appId)
        assertEquals("com.nio.map", item.appInfo.packageName)
        assertEquals("asset://icons/nav_map.png", item.appInfo.iconUrl)
        assertEquals("asset://banners/nav_map.png", item.appDetail.bannerUrl)
        assertEquals("https://download.example.com/nav.map.apk", item.appDetail.apkUrl)
        assertEquals("2.0.5", item.appDetail.versionName)
        assertEquals("2.0.5", item.appInfo.versionName)
        assertEquals("2.0.5", item.upgradeInfo.latestVersion)
        assertEquals(false, item.upgradeInfo.hasUpgrade)
        assertEquals(TEST_CHECKSUM, item.appDetail.checksumValue)
        assertEquals("适配座舱导航场景", item.appInfo.recommendedReason)
        assertEquals("蔚来地图团队", item.appDetail.developerName)
        assertEquals("新增沿途充电推荐", item.upgradeInfo.changelog)
        assertEquals(setOf(AppPlatform.ANDROID), item.appDetail.supportedPlatforms)
        assertEquals(true, item.appDetail.currentPlatformSupported)
    }

    @Test
    fun `评分文案按契约取前导数值，无法识别或超出范围视为未评分`() {
        fun ratingOf(ratingText: String): Double? = AppCatalogJsonParser.parse(
            TEST_CATALOG_JSON.replace("\"ratingText\": \"4.8 分\"", "\"ratingText\": \"$ratingText\""),
        ).single().appInfo.rating

        assertEquals(4.8, ratingOf("4.8 分") ?: -1.0, 0.0)
        assertEquals(4.5, ratingOf(" 4.5") ?: -1.0, 0.0)
        assertNull(ratingOf("暂无评分"))
        assertNull(ratingOf("5.5 分"))
        assertNull(ratingOf(""))
    }

    @Test
    fun `parse explicit other platforms does not fall back to Android`() {
        val catalog = AppCatalogJsonParser.parse(
            """
            {
              "apps": [
                {
                  "appId": "other.platform.app",
                  "packageName": "",
                  "supportedPlatforms": ["ios", "windows", "future-os"],
                  "name": "Other Platform App",
                  "description": "Not installable on Android",
                  "versionName": "1.0.0"
                }
              ]
            }
            """.trimIndent(),
        )

        val detail = catalog.single().appDetail
        assertEquals(setOf(AppPlatform.IOS, AppPlatform.WINDOWS), detail.supportedPlatforms)
        assertEquals(false, detail.currentPlatformSupported)
    }

    @Test(expected = IllegalArgumentException::class)
    fun `parse Android catalog item still requires a valid package name`() {
        AppCatalogJsonParser.parse(
            """
            {
              "apps": [
                {
                  "appId": "android.app",
                  "packageName": "",
                  "supportedPlatforms": ["android"],
                  "name": "Android App",
                  "description": "Missing package",
                  "versionName": "1.0.0"
                }
              ]
            }
            """.trimIndent(),
        )
    }

    @Test
    fun `parseResponse 会解析版本代码并规范化签名摘要`() {
        val item = AppCatalogJsonParser.parseResponse(identityCatalog()).apps.single()

        assertEquals(TEST_VERSION_CODE, item.versionCode)
        assertEquals(listOf(TEST_SIGNER.lowercase()), item.signerCertificateSha256)
    }

    @Test
    fun `parse 会把 APK 身份元数据映射到详情模型`() {
        val detail = AppCatalogJsonParser.parse(identityCatalog()).single().appDetail

        assertEquals(TEST_VERSION_CODE, detail.versionCode)
        assertEquals(listOf(TEST_SIGNER.lowercase()), detail.signerCertificateSha256)
    }

    @Test(expected = IllegalArgumentException::class)
    fun `parseResponse 拒绝路径穿越 appId`() {
        AppCatalogJsonParser.parseResponse(identityCatalog(appId = "../../escape"))
    }

    @Test(expected = IllegalArgumentException::class)
    fun `parseResponse 拒绝非法包名`() {
        AppCatalogJsonParser.parseResponse(identityCatalog(packageName = "../package"))
    }

    @Test(expected = IllegalArgumentException::class)
    fun `parseResponse 拒绝重复 appId`() {
        AppCatalogJsonParser.parseResponse(twoItemCatalog(secondAppId = TEST_APP_ID))
    }

    @Test(expected = IllegalArgumentException::class)
    fun `parseResponse 拒绝重复 packageName`() {
        AppCatalogJsonParser.parseResponse(twoItemCatalog(secondPackageName = TEST_PACKAGE_NAME))
    }

    @Test(expected = IllegalArgumentException::class)
    fun `parseResponse 拒绝非法签名摘要`() {
        AppCatalogJsonParser.parseResponse(identityCatalog(signer = "not-a-sha256"))
    }

    @Test
    fun `严格策略拒绝缺少签名摘要的目录且宽松策略放行`() {
        val withoutSigner = JSONObject(identityCatalog()).apply {
            getJSONArray("apps").getJSONObject(0).remove("signerCertificateSha256")
        }.toString()

        assertThrows(IllegalArgumentException::class.java) { AppCatalogJsonParser.parse(withoutSigner) }
        val relaxed = AppCatalogJsonParser.parse(withoutSigner, AppCatalogTrustPolicy.RELAXED)
        assertEquals(emptyList<String>(), relaxed.single().appDetail.signerCertificateSha256)
    }

    @Test
    fun `严格策略拒绝 versionCode 为零的目录且宽松策略放行`() {
        val zeroVersion = JSONObject(identityCatalog()).apply {
            getJSONArray("apps").getJSONObject(0).put("versionCode", 0)
        }.toString()

        assertThrows(IllegalArgumentException::class.java) { AppCatalogJsonParser.parse(zeroVersion) }
        val relaxed = AppCatalogJsonParser.parse(zeroVersion, AppCatalogTrustPolicy.RELAXED)
        assertEquals(0L, relaxed.single().appDetail.versionCode)
    }

    @Test
    fun `目录拒绝下载链路不支持的校验算法`() {
        val unsupported = JSONObject(identityCatalog()).apply {
            getJSONArray("apps").getJSONObject(0).put("checksumType", "SHA-512")
        }.toString()

        assertThrows(IllegalArgumentException::class.java) { AppCatalogJsonParser.parse(unsupported) }
    }

    @Test
    fun `目录拒绝与算法长度错配的校验摘要`() {
        val mismatched = JSONObject(identityCatalog()).apply {
            getJSONArray("apps").getJSONObject(0).put("checksumType", "SHA-256").put("checksumValue", "abc123")
        }.toString()

        assertThrows(IllegalArgumentException::class.java) { AppCatalogJsonParser.parse(mismatched) }
    }

    @Test
    fun `目录拒绝只有摘要值没有算法的条目`() {
        val valueOnly = JSONObject(identityCatalog()).apply {
            getJSONArray("apps").getJSONObject(0).put("checksumValue", TEST_CHECKSUM)
        }.toString()

        assertThrows(IllegalArgumentException::class.java) { AppCatalogJsonParser.parse(valueOnly) }
    }

    @Test
    fun `目录接受 MD5 与只声明算法不带摘要值的条目`() {
        val md5 = JSONObject(identityCatalog()).apply {
            getJSONArray("apps").getJSONObject(0).put("checksumType", "MD5").put("checksumValue", "d41d8cd98f00b204e9800998ecf8427e")
        }.toString()
        assertEquals("MD5", AppCatalogJsonParser.parse(md5).single().appDetail.checksumType)

        val typeOnly = JSONObject(identityCatalog()).apply {
            getJSONArray("apps").getJSONObject(0).put("checksumType", "SHA-256")
        }.toString()
        assertNull(AppCatalogJsonParser.parse(typeOnly).single().appDetail.checksumValue)
    }

    @Test
    fun `目录拒绝显式非数组类型的列表字段`() {
        val fields = listOf(
            "supportedPlatforms",
            "signerCertificateSha256",
            "screenshotUrls",
            "searchKeywords",
            "allowedChannels",
            "blockedChannels",
        )
        fields.forEach { field ->
            listOf(JSONObject.NULL, "[]", JSONObject(), 1, true).forEach { value ->
                assertThrows("$field 不应接受 $value", IllegalArgumentException::class.java) {
                    AppCatalogJsonParser.parse(catalogWithField(field, value))
                }
            }
        }
    }

    @Test
    fun `目录拒绝列表中的非字符串元素`() {
        listOf("supportedPlatforms", "signerCertificateSha256", "screenshotUrls", "searchKeywords", "allowedChannels", "blockedChannels")
            .forEach { field ->
                assertThrows(IllegalArgumentException::class.java) {
                    AppCatalogJsonParser.parse(catalogWithField(field, JSONArray().put(1).put(true).put(JSONObject.NULL)))
                }
            }
    }

    @Test
    fun `目录拒绝未知或类型错误的下载策略与上架状态`() {
        mapOf("sourcePolicy" to "FUTURE_POLICY", "listingState" to "FUTURE_STATE").forEach { (field, value) ->
            assertThrows(IllegalArgumentException::class.java) {
                AppCatalogJsonParser.parse(catalogWithField(field, value))
            }
        }
        listOf("sourcePolicy", "listingState").forEach { field ->
            listOf(JSONObject.NULL, 1, true, JSONObject(), JSONArray()).forEach { value ->
                assertThrows(IllegalArgumentException::class.java) {
                    AppCatalogJsonParser.parse(catalogWithField(field, value))
                }
            }
        }
    }

    @Test
    fun `目录保留可选字段缺省时的兼容默认值`() {
        val item = AppCatalogJsonParser.parseResponse(identityCatalog()).apps.single()

        assertEquals(setOf(AppPlatform.ANDROID), item.supportedPlatforms)
        assertEquals(emptyList<String>(), item.screenshotUrls)
        assertEquals(emptyList<String>(), item.searchKeywords)
        assertEquals(emptyList<String>(), item.allowedChannels)
        assertEquals(emptyList<String>(), item.blockedChannels)
        assertNull(item.sourcePolicy)
        assertEquals(CatalogListingState.ACTIVE, item.listingState)
    }

    private fun catalogWithField(name: String, value: Any): String {
        val item = JSONObject(identityCatalog()).getJSONArray("apps").getJSONObject(0)
        item.put(name, value)
        return JSONObject().put("apps", JSONArray().put(item)).toString()
    }

    private fun identityCatalog(
        appId: String = TEST_APP_ID,
        packageName: String = TEST_PACKAGE_NAME,
        signer: String = TEST_SIGNER,
    ): String = """
        {
          "apps": [
            {
              "appId": "$appId",
              "packageName": "$packageName",
              "name": "安全测试应用",
              "description": "测试 APK 身份元数据",
              "versionName": "2.3.0",
              "versionCode": $TEST_VERSION_CODE,
              "category": "工具",
              "editorialTag": "测试",
              "latestVersion": "2.3.0",
              "apkUrl": "https://download.example.com/security.apk",
              "signerCertificateSha256": ["$signer"],
              "hasUpgrade": false,
              "changelog": ""
            }
          ]
        }
    """.trimIndent()

    private fun twoItemCatalog(
        secondAppId: String = "second.app",
        secondPackageName: String = "com.example.second",
    ): String {
        val first = JSONObject(identityCatalog()).getJSONArray("apps").getJSONObject(0)
        val second = JSONObject(first.toString()).apply {
            put("appId", secondAppId)
            put("packageName", secondPackageName)
        }
        return JSONObject().put("apps", JSONArray().put(first).put(second)).toString()
    }

    private companion object {
        const val TEST_APP_ID = "nav.map"
        const val TEST_PACKAGE_NAME = "com.nio.map"
        const val TEST_VERSION_CODE = 230L
        const val TEST_SIGNER = "AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA"
        const val TEST_CHECKSUM = "abc1230000000000000000000000000000000000000000000000000000000000"

        /** 测试目录响应。 */
        const val TEST_CATALOG_JSON = """
            {
              "apps": [
                {
                  "appId": "nav.map",
                  "packageName": "com.nio.map",
                  "name": "NIO Map",
                  "description": "车机地图导航",
                  "versionName": "2.1.0",
                  "versionCode": 210,
                  "signerCertificateSha256": ["AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA"],
                  "category": "地图导航",
                  "editorialTag": "通勤推荐",
                  "iconUrl": "asset://icons/nav_map.png",
                  "bannerUrl": "asset://banners/nav_map.png",
                  "screenshotUrls": ["asset://screens/nav_map_1.png", "asset://screens/nav_map_2.png"],
                  "recommendedReason": "适配座舱导航场景",
                  "searchKeywords": ["导航", "路况", "充电"],
                  "developerName": "蔚来地图团队",
                  "ratingText": "4.8 分",
                  "sizeText": "128 MB",
                  "lastUpdatedText": "2026-04-16",
                  "compatibilitySummary": "支持 Banyan 2.4 及以上",
                  "permissionsSummary": "位置、网络、蓝牙",
                  "updateSummary": "优化弱网路径规划",
                  "latestVersion": "2.3.0",
                  "apkUrl": "https://download.example.com/nav.map.apk",
                  "checksumType": "SHA-256",
                  "checksumValue": "$TEST_CHECKSUM",
                  "sourcePolicy": "DIRECT_HTTP",
                  "listingState": "ROLLBACK",
                  "rolloutPercent": 60,
                  "allowedChannels": ["carappstore-test"],
                  "blockedChannels": ["carappstore-legacy"],
                  "rollbackVersion": "2.0.5",
                  "hasUpgrade": true,
                  "changelog": "新增沿途充电推荐"
                }
              ]
            }
        """
    }
}
