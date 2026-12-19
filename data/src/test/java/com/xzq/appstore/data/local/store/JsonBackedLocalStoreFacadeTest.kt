package com.xzq.appstore.data.local.store

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

class JsonBackedLocalStoreFacadeTest {
    @Test
    fun `installed versionCode survives reopening structured store`() {
        val path = createTempFile("installed.json")
        val installed = com.xzq.appstore.data.local.entity.InstalledAppEntity("app", "com.example.app", "App", "release", 4_294_967_297L)
        JsonBackedLocalStoreFacade(path).saveInstalledApp(installed)
        assertEquals(listOf(installed), JsonBackedLocalStoreFacade(path).getInstalledApps())
    }

    @Test
    fun `读取旧结构化 store 时会补齐 schemaVersion 并丢弃旧分片 section`() {
        val storeFile = createTempFile("structured-store.json")
        storeFile.writeText(
            """
            {
              "installedApps": {},
              "downloadTasks": {
                "app.demo": {
                  "taskId": "task-1",
                  "appId": "app.demo",
                  "status": "COMPLETED",
                  "progress": 100,
                  "targetFilePath": "/tmp/app-demo.apk",
                  "downloadedBytes": 2048,
                  "totalBytes": 2048,
                  "createdAt": 1,
                  "updatedAt": 2
                }
              },
              "downloadSegments": {
                "app.demo": [
                  {
                    "segmentId": "seg-1",
                    "taskId": "task-1",
                    "index": 0,
                    "startByte": 0,
                    "endByte": 2047,
                    "downloadedBytes": 2048,
                    "status": "COMPLETED",
                    "tmpFilePath": "/tmp/seg-1.tmp",
                    "createdAt": 1,
                    "updatedAt": 2
                  }
                ]
              },
              "downloadArtifactRefs": {},
              "installSessions": {},
              "settings": {}
            }
            """.trimIndent()
        )
        val facade = JsonBackedLocalStoreFacade(storeFile)

        val task = facade.getDownloadTask("app.demo")
        val persisted = JSONObject(storeFile.readText())

        assertNotNull(task)
        assertEquals("task-1", task?.taskId)
        assertEquals(2, persisted.optInt("schemaVersion"))
        // 分片由 core DownloadStore 独立落盘，旧结构化 store 遗留的分片 section 不再迁移。
        assertFalse(persisted.has("downloadSegments"))
    }

    @Test
    fun `非对象条目按缺失处理而不是解码成空实体`() {
        val storeFile = createTempFile("structured-store-malformed.json")
        storeFile.writeText(
            """
            {
              "schemaVersion": 2,
              "installedApps": {"app.demo": "not-an-object"},
              "downloadTasks": {"app.demo": 42},
              "downloadSegments": {},
              "downloadArtifactRefs": {},
              "settings": {"policy_settings": "not-json"}
            }
            """.trimIndent(),
        )
        val facade = JsonBackedLocalStoreFacade(storeFile)

        assertNull(facade.getDownloadTask("app.demo"))
        assertNull(facade.getSetting("policy_settings"))
        assertTrue(facade.getAllDownloadTasks().isEmpty())
        assertTrue(facade.getInstalledApps().isEmpty())
    }

    private fun createTempFile(fileName: String): File {
        return Files.createTempDirectory("structured-store-test").resolve(fileName).toFile()
    }
}
