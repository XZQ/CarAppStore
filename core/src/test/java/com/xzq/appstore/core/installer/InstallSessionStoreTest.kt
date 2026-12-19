package com.xzq.appstore.core.installer

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test
import java.io.File
import java.nio.file.Files

class InstallSessionStoreTest {
    @Test
    fun `session identity survives reopen with long versionCode`() {
        val path = createTempFile("identity.json")
        val record = InstallSessionRecord(sessionId = 9, appId = "app", packageName = "com.example.app",
            apkPath = "test.apk", targetVersion = "release", targetVersionCode = 4_294_967_297L,
            signerCertificateSha256 = setOf("signer"), status = InstallSessionStatus.COMMITTED, createdAt = 1, updatedAt = 2)
        InstallSessionStore(path).save(record)
        assertEquals(record, InstallSessionStore(path).get(9))
    }

    @Test
    fun `get 会迁移旧数组格式并完成回写`() {
        val storeFile = createTempFile("install-sessions.json")
        storeFile.writeText(
            """
            [
              {
                "sessionId": 7,
                "appId": "app.demo",
                "packageName": "com.demo.app",
                "apkPath": "/tmp/demo.apk",
                "targetVersion": "1.2.0",
                "status": "WRITTEN",
                "progress": 55,
                "createdAt": 100,
                "updatedAt": 200
              }
            ]
            """.trimIndent()
        )
        val store = InstallSessionStore(storeFile)

        val record = store.get(7)
        val persisted = JSONObject(storeFile.readText())

        assertNotNull(record)
        assertEquals(InstallSessionStatus.WRITTEN, record?.status)
        assertEquals(2, persisted.optInt("schemaVersion"))
        assertEquals(0L, record?.targetVersionCode)
        assertEquals(1, persisted.getJSONArray("sessions").length())
    }

    @Test
    fun `类型不符的会话条目按损坏跳过而不是让冷启动对账抛错`() {
        val storeFile = createTempFile("install-sessions-malformed.json")
        storeFile.writeText(
            """
            {
              "schemaVersion": 2,
              "sessions": [
                "not-an-object",
                42,
                {
                  "sessionId": 8,
                  "appId": "app.demo",
                  "packageName": "com.demo.app",
                  "apkPath": "/tmp/demo.apk",
                  "targetVersion": "1.2.0",
                  "status": "COMMITTED",
                  "signerCertificateSha256": ["abc", 7, null, ""],
                  "createdAt": 100,
                  "updatedAt": 200
                }
              ]
            }
            """.trimIndent()
        )
        val store = InstallSessionStore(storeFile)

        val records = store.readAll()

        assertEquals(listOf(8), records.map { it.sessionId })
        assertEquals(setOf("abc"), records.single().signerCertificateSha256)

        // 坏条目不参与读改写：下一次保存后文件里只剩合法记录。
        store.save(records.single().copy(progress = 10))
        assertEquals(listOf(8), store.readAll().map { it.sessionId })
        assertEquals(10, store.readAll().single().progress)
        assertEquals(1, JSONObject(storeFile.readText()).getJSONArray("sessions").length())
    }

    @Test
    fun `clearFailedSessions 只移除失败和可重试会话`() {
        val storeFile = createTempFile("install-sessions-clear.json")
        val store = InstallSessionStore(storeFile)
        store.save(
            InstallSessionRecord(
                sessionId = 1,
                appId = "app.failed",
                packageName = "pkg.failed",
                apkPath = "/tmp/failed.apk",
                targetVersion = "1.0.0",
                status = InstallSessionStatus.FAILED_COMMIT,
                createdAt = 1,
                updatedAt = 2,
            )
        )
        store.save(
            InstallSessionRecord(
                sessionId = 2,
                appId = "app.recovered",
                packageName = "pkg.recovered",
                apkPath = "/tmp/recovered.apk",
                targetVersion = "1.0.0",
                status = InstallSessionStatus.RECOVERED_INTERRUPTED,
                createdAt = 3,
                updatedAt = 4,
            )
        )
        store.save(
            InstallSessionRecord(
                sessionId = 3,
                appId = "app.active",
                packageName = "pkg.active",
                apkPath = "/tmp/active.apk",
                targetVersion = "1.0.0",
                status = InstallSessionStatus.PENDING_USER_ACTION,
                createdAt = 5,
                updatedAt = 6,
            )
        )

        val removed = store.clearFailedSessions()

        assertEquals(2, removed)
        assertNull(store.get(1))
        assertNull(store.get(2))
        assertEquals(InstallSessionStatus.PENDING_USER_ACTION, store.get(3)?.status)
    }

    @Test
    fun `批量 getLatestByAppId 返回每个应用最新的会话`() {
        val store = InstallSessionStore(createTempFile("install-sessions-batch.json"))
        store.save(
            InstallSessionRecord(
                sessionId = 1,
                appId = "app.a",
                packageName = "pkg.a",
                apkPath = "/tmp/a.apk",
                targetVersion = "1.0.0",
                status = InstallSessionStatus.FAILED_COMMIT,
                createdAt = 1,
                updatedAt = 2,
            )
        )
        store.save(
            InstallSessionRecord(
                sessionId = 2,
                appId = "app.a",
                packageName = "pkg.a",
                apkPath = "/tmp/a.apk",
                targetVersion = "1.1.0",
                status = InstallSessionStatus.PENDING_USER_ACTION,
                createdAt = 3,
                updatedAt = 4,
            )
        )
        store.save(
            InstallSessionRecord(
                sessionId = 3,
                appId = "app.b",
                packageName = "pkg.b",
                apkPath = "/tmp/b.apk",
                targetVersion = "2.0.0",
                status = InstallSessionStatus.COMMITTED,
                createdAt = 5,
                updatedAt = 6,
            )
        )

        val latest = store.getLatestByAppId(listOf("app.a", "app.b", "app.missing"))

        assertEquals(2, latest.size)
        assertEquals(2, latest["app.a"]?.sessionId)
        assertEquals(3, latest["app.b"]?.sessionId)
        assertNull(latest["app.missing"])
        // 单应用版本与批量版本保持一致语义。
        assertEquals(2, store.getLatestByAppId("app.a")?.sessionId)
    }

    @Test
    fun `批量 getLatestByAppId 在 updatedAt 平局时保留先出现的记录`() {
        val store = InstallSessionStore(createTempFile("install-sessions-tie.json"))
        store.save(
            InstallSessionRecord(
                sessionId = 1,
                appId = "app.a",
                packageName = "pkg.a",
                apkPath = "/tmp/a.apk",
                targetVersion = "1.0.0",
                status = InstallSessionStatus.COMMITTED,
                createdAt = 1,
                updatedAt = 5,
            )
        )
        store.save(
            InstallSessionRecord(
                sessionId = 2,
                appId = "app.a",
                packageName = "pkg.a",
                apkPath = "/tmp/a.apk",
                targetVersion = "1.1.0",
                status = InstallSessionStatus.COMMITTED,
                createdAt = 2,
                updatedAt = 5,
            )
        )

        // 与单数版 maxByOrNull 平局语义一致：先写入的记录胜出。
        assertEquals(1, store.getLatestByAppId("app.a")?.sessionId)
        assertEquals(1, store.getLatestByAppId(listOf("app.a"))["app.a"]?.sessionId)
    }

    private fun createTempFile(fileName: String): File {
        return Files.createTempDirectory("install-session-store-test").resolve(fileName).toFile()
    }
}
