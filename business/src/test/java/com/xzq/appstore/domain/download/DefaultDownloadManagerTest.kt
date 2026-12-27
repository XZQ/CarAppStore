package com.xzq.appstore.domain.download

import com.xzq.appstore.core.downloader.DownloadEvent
import com.xzq.appstore.core.downloader.DownloadExecutionControl
import com.xzq.appstore.core.downloader.DownloadFailureCode
import com.xzq.appstore.core.downloader.DownloadRemoteMeta
import com.xzq.appstore.core.downloader.DownloadRequest
import com.xzq.appstore.core.downloader.FileDownloader
import com.xzq.appstore.core.logger.AppLogger
import com.xzq.appstore.core.tracker.EventTracker
import com.xzq.appstore.data.model.AppDetail
import com.xzq.appstore.data.model.AppInfo
import com.xzq.appstore.data.model.AppPlatform
import com.xzq.appstore.data.model.DownloadPreferences
import com.xzq.appstore.data.model.DownloadTaskRecord
import com.xzq.appstore.data.model.InstalledApp
import com.xzq.appstore.data.model.PolicySettings
import com.xzq.appstore.data.model.UpgradeInfo
import com.xzq.appstore.data.repository.AppRepository
import com.xzq.appstore.domain.policy.PolicyCenter
import com.xzq.appstore.domain.policy.PolicyResult
import com.xzq.appstore.domain.state.DefaultStateCenter
import com.xzq.appstore.data.model.DownloadStatus
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class DefaultDownloadManagerTest {
    @Test
    fun `并发偏好变换不会丢失更新`() = runBlocking {
        val harness = TestHarness()
        val initialMaxRetryCount = harness.manager.getPreferences().maxAutoRetryCount
        harness.repository.preferenceOperationDelayMs = 1L
        val dispatcher = Executors.newFixedThreadPool(8).asCoroutineDispatcher()
        try {
            val updates = (1..100).map {
                async(dispatcher) {
                    harness.manager.updatePreferences { it.copy(maxAutoRetryCount = it.maxAutoRetryCount + 1) }
                }
            }
            withTimeout(5_000) { updates.awaitAll() }
            assertEquals(initialMaxRetryCount + 100, harness.manager.getPreferences().maxAutoRetryCount)
        } finally {
            dispatcher.close()
            harness.manager.close()
        }
    }

    @Test
    fun `redownload after invalid APK exposes pause resume and install actions`() = runBlocking {
        val harness = TestHarness()
        harness.stateCenter.updateDownload(TEST_APP_ID, DownloadStatus.FAILED, errorCode = "APK_INVALID")
        harness.stateCenter.updateInstall(TEST_APP_ID, com.xzq.appstore.data.model.InstallStatus.FAILED)
        harness.manager.startDownload(TEST_APP_ID)
        waitUntil { harness.stateCenter.snapshot(TEST_APP_ID).downloadStatus == DownloadStatus.RUNNING }
        assertEquals(com.xzq.appstore.data.model.PrimaryAction.PAUSE, harness.stateCenter.snapshot(TEST_APP_ID).primaryAction)
        harness.manager.pauseDownload(TEST_APP_ID)
        assertEquals(com.xzq.appstore.data.model.PrimaryAction.RESUME, harness.stateCenter.snapshot(TEST_APP_ID).primaryAction)
        harness.manager.resumeDownload(TEST_APP_ID)
        waitUntil { harness.stateCenter.snapshot(TEST_APP_ID).downloadStatus == DownloadStatus.COMPLETED }
        assertEquals(com.xzq.appstore.data.model.PrimaryAction.INSTALL, harness.stateCenter.snapshot(TEST_APP_ID).primaryAction)
        harness.manager.close()
    }

    @Test
    fun `checksum 失败后重试会先清理引擎分片缓存再重新下载`() = runBlocking {
        val harness = TestHarness(configureRepository = {
            saveDownloadPreferences(DownloadPreferences(autoResumeOnLaunch = false, autoRetryEnabled = false))
            saveDownloadTask(
                buildDownloadTaskRecord(DownloadStatus.FAILED, 100, "", TEST_TOTAL_BYTES, TEST_TOTAL_BYTES, 1)
                    .copy(failureCode = DownloadFailureCode.CHECKSUM_MISMATCH.name),
            )
        })

        harness.manager.startDownload(TEST_APP_ID)
        assertTrue(harness.downloader.startedLatch.await(TIMEOUT_SECONDS, TimeUnit.SECONDS))

        // 产物级失败不能让续传逻辑复用已完成分片：必须先清缓存，否则会零网络请求合并出同一份坏产物。
        assertTrue(harness.downloader.clearedTaskIds.contains("download-$TEST_APP_ID"))
        harness.manager.cancelDownload(TEST_APP_ID)
        waitUntil { harness.repository.getDownloadTask(TEST_APP_ID)?.status == DownloadStatus.CANCELED }
        harness.manager.close()
    }

    @Test
    fun `安装判定产物不可信后重新下载会先清理引擎分片缓存`() = runBlocking {
        val harness = TestHarness(configureRepository = {
            saveDownloadPreferences(DownloadPreferences(autoResumeOnLaunch = false, autoRetryEnabled = false))
            saveDownloadTask(
                buildDownloadTaskRecord(DownloadStatus.FAILED, 0, "", 0, TEST_TOTAL_BYTES, 1)
                    .copy(failureCode = "APK_INVALID"),
            )
        })

        harness.manager.startDownload(TEST_APP_ID)
        assertTrue(harness.downloader.startedLatch.await(TIMEOUT_SECONDS, TimeUnit.SECONDS))

        assertTrue(harness.downloader.clearedTaskIds.contains("download-$TEST_APP_ID"))
        harness.manager.cancelDownload(TEST_APP_ID)
        waitUntil { harness.repository.getDownloadTask(TEST_APP_ID)?.status == DownloadStatus.CANCELED }
        harness.manager.close()
    }

    @Test
    fun `网络失败后重试保留分片缓存走续传而不是全量重下`() = runBlocking {
        val harness = TestHarness(configureRepository = {
            saveDownloadPreferences(DownloadPreferences(autoResumeOnLaunch = false, autoRetryEnabled = false))
            saveDownloadTask(
                buildDownloadTaskRecord(DownloadStatus.FAILED, 40, "", TEST_DOWNLOADED_BYTES, TEST_TOTAL_BYTES, 1)
                    .copy(failureCode = DownloadFailureCode.NETWORK_INTERRUPTED.name),
            )
        })

        harness.manager.startDownload(TEST_APP_ID)
        assertTrue(harness.downloader.startedLatch.await(TIMEOUT_SECONDS, TimeUnit.SECONDS))

        // 网络类失败的分片字节可信，续传是正确行为：不能误清缓存导致全量重下。
        assertTrue(harness.downloader.clearedTaskIds.isEmpty())
        harness.manager.cancelDownload(TEST_APP_ID)
        waitUntil { harness.repository.getDownloadTask(TEST_APP_ID)?.status == DownloadStatus.CANCELED }
        harness.manager.close()
    }

    @Test
    fun `cache cleanup skips installer lease and clears engine files after release`() = runBlocking {
        val access = com.xzq.appstore.domain.install.ApkArtifactAccess()
        val harness = TestHarness(artifactAccess = access)
        harness.manager.startDownload(TEST_APP_ID)
        harness.manager.pauseDownload(TEST_APP_ID)
        harness.manager.resumeDownload(TEST_APP_ID)
        waitUntil { harness.repository.getDownloadTask(TEST_APP_ID)?.status == DownloadStatus.COMPLETED }
        access.tryUse(TEST_APP_ID) {
            assertEquals(0, harness.manager.clearCompletedTasks())
            assertNotNull(harness.repository.getDownloadTask(TEST_APP_ID))
        }
        assertEquals(1, harness.manager.clearCompletedTasks())
        assertTrue(harness.downloader.clearedTaskIds.contains("download-$TEST_APP_ID"))
        assertNull(harness.repository.getDownloadTask(TEST_APP_ID))
        harness.manager.close()
    }

    @Test
    fun `host rejection fails the persisted task before engine starts`() = runBlocking {
        val host = RecordingHost(fail = true)
        val harness = TestHarness(executionHost = host)
        harness.manager.startDownload(TEST_APP_ID)
        assertEquals(DownloadStatus.FAILED, harness.repository.getDownloadTask(TEST_APP_ID)?.status)
        assertEquals(0, harness.downloader.startCount.get())
        harness.manager.close()
    }

    @Test
    fun `pause all releases running and queued host leases once`() = runBlocking {
        val host = RecordingHost()
        val harness = TestHarness(maxConcurrentDownloads = 1, executionHost = host)
        harness.manager.startDownload(TEST_APP_ID)
        harness.manager.startDownload("queued.app")
        assertEquals(setOf(TEST_APP_ID, "queued.app"), host.acquired.toSet())
        withTimeout(1_000) { harness.manager.pauseAllDownloads() }
        assertEquals(DownloadStatus.PAUSED, harness.repository.getDownloadTask(TEST_APP_ID)?.status)
        assertEquals(DownloadStatus.PAUSED, harness.repository.getDownloadTask("queued.app")?.status)
        assertEquals(2, host.released.size)
        assertEquals(host.acquired.toSet(), host.released.toSet())
        harness.manager.close()
        assertEquals(2, host.released.size)
    }

    @Test
    fun `network policy change stops active transfers`() = runBlocking {
        val harness = TestHarness(maxConcurrentDownloads = 1)
        harness.manager.startDownload(TEST_APP_ID)
        harness.manager.startDownload("queued.app")
        harness.policy.updateSettings(PolicySettings(wifiConnected = false))
        waitUntil { harness.repository.getDownloadTask(TEST_APP_ID)?.status == DownloadStatus.PAUSED }
        assertEquals(DownloadStatus.PAUSED, harness.repository.getDownloadTask("queued.app")?.status)
        assertEquals(1, harness.downloader.startCount.get())
        harness.manager.close()
    }

    @Test
    fun `system recovery resumes interrupted work without resuming manually paused tasks`() = runBlocking {
        val harness = TestHarness(configureRepository = {
            saveDownloadTask(buildDownloadTaskRecord(DownloadStatus.RUNNING, 0, "", 0, TEST_TOTAL_BYTES, 0))
            saveDownloadTask(buildDownloadTaskRecord(DownloadStatus.PAUSED, 0, "", 0, TEST_TOTAL_BYTES, 0).copy(appId = "manual", taskId = "download-manual"))
        })
        assertEquals(0, harness.downloader.startCount.get())
        harness.manager.resumeInterruptedDownloads()
        assertEquals(1, harness.downloader.startCount.get())
        assertEquals(DownloadStatus.PAUSED, harness.repository.getDownloadTask("manual")?.status)
        harness.manager.close()
    }

    @Test
    fun `queued task persists and pause resume cancel return while slot remains busy`() = runBlocking {
        val harness = TestHarness(maxConcurrentDownloads = 1)
        harness.manager.startDownload(TEST_APP_ID)
        harness.manager.startDownload("queued.app")
        assertEquals(DownloadStatus.WAITING, harness.repository.getDownloadTask("queued.app")?.status)
        assertEquals(1, harness.downloader.startCount.get())
        withTimeout(1_000) {
            harness.manager.pauseDownload("queued.app")
            assertEquals(DownloadStatus.PAUSED, harness.repository.getDownloadTask("queued.app")?.status)
            harness.manager.resumeDownload("queued.app")
            assertEquals(DownloadStatus.WAITING, harness.repository.getDownloadTask("queued.app")?.status)
            harness.manager.cancelDownload("queued.app")
        }
        assertEquals(DownloadStatus.CANCELED, harness.repository.getDownloadTask("queued.app")?.status)
        assertEquals(1, harness.downloader.startCount.get())
        harness.manager.cancelDownload(TEST_APP_ID)
        waitUntil { harness.repository.getDownloadTask(TEST_APP_ID)?.status == DownloadStatus.CANCELED }
    }

    @Test
    fun `removing queued task prevents it from starting or reappearing`() = runBlocking {
        val harness = TestHarness(maxConcurrentDownloads = 1)
        harness.manager.startDownload(TEST_APP_ID)
        harness.manager.startDownload("queued.app")
        withTimeout(1_000) { harness.manager.removeTask("queued.app", clearFile = true) }
        assertNull(harness.repository.getDownloadTask("queued.app"))
        harness.manager.cancelDownload(TEST_APP_ID)
        waitUntil { harness.repository.getDownloadTask(TEST_APP_ID)?.status == DownloadStatus.CANCELED }
        assertEquals(1, harness.downloader.startCount.get())
        assertNull(harness.repository.getDownloadTask("queued.app"))
    }
    @Test
    fun `preparation failures terminate waiting and preserve throwable diagnostics`() = runBlocking {
        val failure = IOException("catalog item removed")
        val harness = TestHarness(configureRepository = { detailFailure = failure })
        harness.manager.startDownload(TEST_APP_ID)
        waitUntil { harness.stateCenter.snapshot(TEST_APP_ID).downloadStatus == DownloadStatus.FAILED }
        assertEquals("catalog item removed", harness.stateCenter.snapshot(TEST_APP_ID).errorMessage)
        assertSame(failure, harness.logger.lastFailure)
        assertEquals(0, harness.downloader.startCount.get())

        harness.repository.detailFailure = null
        harness.manager.startDownload(TEST_APP_ID)
        assertTrue(harness.downloader.startedLatch.await(TIMEOUT_SECONDS, TimeUnit.SECONDS))
        harness.manager.cancelDownload(TEST_APP_ID)
        waitUntil { harness.repository.getDownloadTask(TEST_APP_ID)?.status == DownloadStatus.CANCELED }
    }

    @Test
    fun `file preparation failure does not escape background job`() = runBlocking {
        val failure = IOException("disk unavailable")
        val harness = TestHarness(configureRepository = { fileFailure = failure })
        harness.manager.startDownload(TEST_APP_ID)
        waitUntil { harness.stateCenter.snapshot(TEST_APP_ID).downloadStatus == DownloadStatus.FAILED }
        assertSame(failure, harness.logger.lastFailure)
        assertEquals(0, harness.downloader.startCount.get())
    }

    @Test
    fun `startDownload blocks catalog entries for other platforms`() = runBlocking {
        val harness = TestHarness(configureRepository = {
            supportedPlatforms = setOf(AppPlatform.IOS)
        })

        harness.manager.startDownload(TEST_APP_ID)
        waitUntil { harness.stateCenter.snapshot(TEST_APP_ID).downloadStatus == DownloadStatus.FAILED }

        assertEquals(0, harness.downloader.startCount.get())
        assertEquals("PLATFORM_UNSUPPORTED", harness.stateCenter.snapshot(TEST_APP_ID).errorCode)
    }

    @Test
    fun `startDownload 重复触发时只会启动一个活动任务`() = runBlocking {
        val harness = TestHarness()

        harness.manager.startDownload(TEST_APP_ID)
        harness.manager.startDownload(TEST_APP_ID)

        assertTrue(harness.downloader.startedLatch.await(TIMEOUT_SECONDS, TimeUnit.SECONDS))
        waitUntil { harness.downloader.startCount.get() == 1 }

        harness.manager.cancelDownload(TEST_APP_ID)
        waitUntil {
            harness.repository.getDownloadTask(TEST_APP_ID)?.status == DownloadStatus.CANCELED
        }

        assertEquals(1, harness.downloader.startCount.get())
    }

    @Test
    fun `连续相同进度的 Running 事件在节流窗口内只落盘一次`() = runBlocking {
        val harness = TestHarness(runningEventCount = 5)

        harness.manager.startDownload(TEST_APP_ID)
        assertTrue(harness.downloader.startedLatch.await(TIMEOUT_SECONDS, TimeUnit.SECONDS))
        waitUntil { harness.stateCenter.snapshot(TEST_APP_ID).downloadStatus == DownloadStatus.RUNNING }
        harness.manager.cancelDownload(TEST_APP_ID)
        waitUntil { harness.repository.getDownloadTask(TEST_APP_ID)?.status == DownloadStatus.CANCELED }

        // 5 个相同进度的 Running 事件在节流窗口内只触发一次 RUNNING 态落盘。
        assertEquals(1, harness.repository.runningPersistCount.get())
    }

    @Test
    fun `pause 后 cancel 会升级停止原因并最终落盘为已取消`() = runBlocking {
        val harness = TestHarness()
        val gate = CompletableDeferred<Unit>()
        harness.downloader.stopEmissionGate = gate
        harness.manager.startDownload(TEST_APP_ID)
        assertTrue(harness.downloader.startedLatch.await(TIMEOUT_SECONDS, TimeUnit.SECONDS))

        // 先暂停并在下载器真正观察到暂停后立刻取消；取消必须把停止原因升级为 CANCELED，
        // 否则任务收尾会把持久化记录和页面状态覆盖回 PAUSED。
        harness.manager.pauseDownload(TEST_APP_ID)
        assertTrue(harness.downloader.firstStopSeenLatch.await(TIMEOUT_SECONDS, TimeUnit.SECONDS))
        harness.manager.cancelDownload(TEST_APP_ID)
        gate.complete(Unit)

        waitUntil { harness.repository.getDownloadTask(TEST_APP_ID)?.status == DownloadStatus.CANCELED }
        assertEquals(DownloadStatus.CANCELED, harness.stateCenter.snapshot(TEST_APP_ID).downloadStatus)
        assertTrue(harness.downloader.clearedTaskIds.contains("download-$TEST_APP_ID"))
        harness.manager.close()
    }

    @Test
    fun `pauseDownload 会让底层下载停止并保留已下载进度`() = runBlocking {
        val harness = TestHarness()

        harness.manager.startDownload(TEST_APP_ID)
        assertTrue(harness.downloader.startedLatch.await(TIMEOUT_SECONDS, TimeUnit.SECONDS))
        waitUntil {
            harness.repository.getDownloadTask(TEST_APP_ID)?.status == DownloadStatus.RUNNING
        }

        harness.manager.pauseDownload(TEST_APP_ID)
        waitUntil {
            harness.repository.getDownloadTask(TEST_APP_ID)?.status == DownloadStatus.PAUSED &&
                harness.stateCenter.snapshot(TEST_APP_ID).downloadStatus == DownloadStatus.PAUSED
        }

        val task = requireNotNull(harness.repository.getDownloadTask(TEST_APP_ID))
        assertEquals(DownloadStatus.PAUSED, task.status)
        assertEquals(TEST_DOWNLOADED_BYTES.toInt() * 100 / TEST_TOTAL_BYTES.toInt(), task.progress)
        assertEquals(TEST_DOWNLOADED_BYTES, task.downloadedBytes)
        assertEquals(DownloadStatus.PAUSED, harness.stateCenter.snapshot(TEST_APP_ID).downloadStatus)
    }

    @Test
    fun `cancelDownload 会让底层下载停止并清空本地产物引用`() = runBlocking {
        val harness = TestHarness()

        harness.repository.saveDownloadedApk(TEST_APP_ID, File(harness.workDir, "stale.apk").absolutePath)

        harness.manager.startDownload(TEST_APP_ID)
        assertTrue(harness.downloader.startedLatch.await(TIMEOUT_SECONDS, TimeUnit.SECONDS))
        waitUntil {
            harness.repository.getDownloadTask(TEST_APP_ID)?.status == DownloadStatus.RUNNING
        }

        harness.manager.cancelDownload(TEST_APP_ID)
        waitUntil {
            harness.repository.getDownloadTask(TEST_APP_ID)?.status == DownloadStatus.CANCELED
        }

        val task = requireNotNull(harness.repository.getDownloadTask(TEST_APP_ID))
        assertEquals(DownloadStatus.CANCELED, task.status)
        assertEquals(0, task.progress)
        assertEquals(DownloadFailureCode.USER_CANCELED.name, task.failureCode)
        // 分片由下载引擎自行落盘，取消后必须清掉引擎侧缓存，避免续传时复用旧分片。
        assertTrue(harness.downloader.clearedTaskIds.contains("download-$TEST_APP_ID"))
        assertNull(harness.repository.getDownloadedApk(TEST_APP_ID))
    }

    @Test
    fun `resumeDownload 会基于已保存进度继续下载直到完成`() = runBlocking {
        val harness = TestHarness()

        harness.manager.startDownload(TEST_APP_ID)
        assertTrue(harness.downloader.startedLatch.await(TIMEOUT_SECONDS, TimeUnit.SECONDS))
        waitUntil {
            harness.repository.getDownloadTask(TEST_APP_ID)?.status == DownloadStatus.RUNNING
        }

        harness.manager.pauseDownload(TEST_APP_ID)
        waitUntil {
            harness.repository.getDownloadTask(TEST_APP_ID)?.status == DownloadStatus.PAUSED
        }

        harness.manager.resumeDownload(TEST_APP_ID)
        waitUntil {
            harness.repository.getDownloadTask(TEST_APP_ID)?.status == DownloadStatus.COMPLETED
        }

        val task = requireNotNull(harness.repository.getDownloadTask(TEST_APP_ID))
        assertEquals(DownloadStatus.COMPLETED, task.status)
        assertEquals(100, task.progress)
        assertEquals(TEST_TOTAL_BYTES, task.downloadedBytes)
        assertEquals(2, harness.downloader.startCount.get())
        assertNotNull(harness.repository.getDownloadedApk(TEST_APP_ID))
        assertEquals(DownloadStatus.COMPLETED, harness.stateCenter.snapshot(TEST_APP_ID).downloadStatus)
    }

    @Test
    fun `冷启动恢复时会把运行中任务归一化为暂停且不自动启动`() = runBlocking {
        val harness = TestHarness(
            configureRepository = {
                saveDownloadPreferences(DownloadPreferences(autoResumeOnLaunch = false, autoRetryEnabled = true, maxAutoRetryCount = 2))
                val targetFile = createPartialDownloadFileForTest()
                saveDownloadTask(
                    buildDownloadTaskRecord(
                        status = DownloadStatus.RUNNING,
                        progress = 1,
                        targetFilePath = targetFile.absolutePath,
                        downloadedBytes = 1L,
                        totalBytes = TEST_TOTAL_BYTES,
                        retryCount = 0,
                    ),
                )
            },
        )

        waitUntil {
            harness.repository.getDownloadTask(TEST_APP_ID)?.status == DownloadStatus.PAUSED &&
                harness.stateCenter.snapshot(TEST_APP_ID).downloadStatus == DownloadStatus.PAUSED
        }

        val task = requireNotNull(harness.repository.getDownloadTask(TEST_APP_ID))
        assertEquals(DownloadStatus.PAUSED, task.status)
        assertEquals(TEST_DOWNLOADED_BYTES, task.downloadedBytes)
        assertEquals(TEST_DOWNLOADED_BYTES.toInt() * 100 / TEST_TOTAL_BYTES.toInt(), task.progress)
        assertEquals(0, harness.downloader.startCount.get())
        assertEquals(DownloadStatus.PAUSED, harness.stateCenter.snapshot(TEST_APP_ID).downloadStatus)
    }

    @Test
    fun `冷启动恢复时会在开启自动恢复后继续执行暂停任务`() = runBlocking {
        val harness = TestHarness(
            configureRepository = {
                saveDownloadPreferences(DownloadPreferences(autoResumeOnLaunch = true, autoRetryEnabled = true, maxAutoRetryCount = 2))
                val targetFile = createPartialDownloadFileForTest()
                saveDownloadTask(
                    buildDownloadTaskRecord(
                        status = DownloadStatus.PAUSED,
                        progress = 40,
                        targetFilePath = targetFile.absolutePath,
                        downloadedBytes = TEST_DOWNLOADED_BYTES,
                        totalBytes = TEST_TOTAL_BYTES,
                        retryCount = 0,
                    ),
                )
            },
        )

        waitUntil {
            harness.repository.getDownloadTask(TEST_APP_ID)?.status == DownloadStatus.COMPLETED
        }

        val task = requireNotNull(harness.repository.getDownloadTask(TEST_APP_ID))
        assertEquals(1, harness.downloader.startCount.get())
        assertEquals(DownloadStatus.COMPLETED, task.status)
        assertEquals(100, task.progress)
    }

    @Test
    fun `冷启动恢复时会在开启自动重试后重试失败任务`() = runBlocking {
        val harness = TestHarness(
            configureRepository = {
                saveDownloadPreferences(DownloadPreferences(autoResumeOnLaunch = false, autoRetryEnabled = true, maxAutoRetryCount = 2))
                val targetFile = createPartialDownloadFileForTest()
                saveDownloadTask(
                    buildDownloadTaskRecord(
                        status = DownloadStatus.FAILED,
                        progress = 40,
                        targetFilePath = targetFile.absolutePath,
                        downloadedBytes = TEST_DOWNLOADED_BYTES,
                        totalBytes = TEST_TOTAL_BYTES,
                        retryCount = 1,
                    ),
                )
            },
        )

        waitUntil {
            harness.repository.getDownloadTask(TEST_APP_ID)?.status == DownloadStatus.COMPLETED
        }

        val task = requireNotNull(harness.repository.getDownloadTask(TEST_APP_ID))
        assertEquals(1, harness.downloader.startCount.get())
        assertEquals(DownloadStatus.COMPLETED, task.status)
        assertEquals(100, task.progress)
    }

    @Test
    fun `冷启动恢复时会把丢失 APK 的已完成任务纠正为失败态`() = runBlocking {
        val harness = TestHarness(
            configureRepository = {
                saveDownloadPreferences(DownloadPreferences(autoResumeOnLaunch = false, autoRetryEnabled = false, maxAutoRetryCount = 2))
                val missingTargetFile = File(createMissingDownloadFilePathForTest())
                saveDownloadedApk(TEST_APP_ID, missingTargetFile.absolutePath)
                saveDownloadTask(
                    buildDownloadTaskRecord(
                        status = DownloadStatus.COMPLETED,
                        progress = 100,
                        targetFilePath = missingTargetFile.absolutePath,
                        downloadedBytes = TEST_TOTAL_BYTES,
                        totalBytes = TEST_TOTAL_BYTES,
                        retryCount = 0,
                    ),
                )
            },
        )

        waitUntil {
            harness.repository.getDownloadTask(TEST_APP_ID)?.status == DownloadStatus.FAILED &&
                harness.stateCenter.snapshot(TEST_APP_ID).downloadStatus == DownloadStatus.FAILED
        }

        val task = requireNotNull(harness.repository.getDownloadTask(TEST_APP_ID))
        assertEquals(0, harness.downloader.startCount.get())
        assertEquals(DownloadStatus.FAILED, task.status)
        assertEquals(DownloadFailureCode.FILE_MISSING.name, task.failureCode)
        assertEquals(DownloadStatus.FAILED, harness.stateCenter.snapshot(TEST_APP_ID).downloadStatus)
    }

    @Test
    fun `REMOTE_FILE_CHANGED 后重试会清除旧 eTag、lastModified 与进度并重新拉取`() = runBlocking {
        val harness = TestHarness(
            configureRepository = {
                saveDownloadPreferences(DownloadPreferences(autoResumeOnLaunch = false, autoRetryEnabled = false, maxAutoRetryCount = 2))
                saveDownloadTask(
                    buildDownloadTaskRecord(
                        status = DownloadStatus.FAILED,
                        progress = 40,
                        targetFilePath = getOrCreateDownloadFile(TEST_APP_ID).absolutePath,
                        downloadedBytes = TEST_DOWNLOADED_BYTES,
                        totalBytes = TEST_TOTAL_BYTES,
                        retryCount = 1,
                    ).copy(
                        failureCode = DownloadFailureCode.REMOTE_FILE_CHANGED.name,
                        failureMessage = DownloadFailureCode.REMOTE_FILE_CHANGED.displayText,
                        eTag = "\"v1\"",
                        lastModified = "Mon, 01 Jan 2026 00:00:00 GMT",
                    ),
                )
            },
        )

        harness.manager.startDownload(TEST_APP_ID)
        assertTrue(harness.downloader.startedLatch.await(TIMEOUT_SECONDS, TimeUnit.SECONDS))
        val request = requireNotNull(harness.downloader.lastRequest)
        assertEquals(listOf("download-$TEST_APP_ID"), harness.downloader.clearedTaskIds)
        assertEquals(null, request.eTag)
        assertEquals(null, request.lastModified)
        assertEquals(0L, request.downloadedBytes)
        assertEquals(0L, request.totalBytes)
        harness.manager.pauseDownload(TEST_APP_ID)
    }

    @Test
    fun `cancelDownload 会清除旧 eTag 与 lastModified，避免后续重新下载误判远端变更`() = runBlocking {
        val harness = TestHarness(
            configureRepository = {
                saveDownloadPreferences(DownloadPreferences(autoResumeOnLaunch = false, autoRetryEnabled = false, maxAutoRetryCount = 2))
                saveDownloadTask(
                    buildDownloadTaskRecord(
                        status = DownloadStatus.PAUSED,
                        progress = 40,
                        targetFilePath = getOrCreateDownloadFile(TEST_APP_ID).absolutePath,
                        downloadedBytes = TEST_DOWNLOADED_BYTES,
                        totalBytes = TEST_TOTAL_BYTES,
                        retryCount = 0,
                    ).copy(
                        eTag = "\"v1\"",
                        lastModified = "Mon, 01 Jan 2026 00:00:00 GMT",
                    ),
                )
            },
        )

        harness.manager.cancelDownload(TEST_APP_ID)

        val canceled = requireNotNull(harness.repository.getDownloadTask(TEST_APP_ID))
        assertEquals(DownloadStatus.CANCELED, canceled.status)
        assertEquals(null, canceled.eTag)
        assertEquals(null, canceled.lastModified)
    }

    /** 等待条件成立，避免后台下载协程的异步写回造成断言竞争。 */
    private suspend fun waitUntil(predicate: suspend () -> Boolean) {
        repeat(MAX_WAIT_RETRY_COUNT) {
            if (predicate()) {
                return
            }
            delay(POLL_DELAY_MS)
        }
        throw AssertionError("condition not satisfied within timeout")
    }

    /** 创建默认的下载任务记录，供不同恢复场景复用。 */
    private fun buildDownloadTaskRecord(
        status: DownloadStatus,
        progress: Int,
        targetFilePath: String,
        downloadedBytes: Long,
        totalBytes: Long,
        retryCount: Int,
    ): DownloadTaskRecord = DownloadTaskRecord(
        taskId = "download-$TEST_APP_ID",
        appId = TEST_APP_ID,
        status = status,
        progress = progress,
        targetFilePath = targetFilePath,
        downloadedBytes = downloadedBytes,
        totalBytes = totalBytes,
        failureCode = if (status == DownloadStatus.FAILED) DownloadFailureCode.NETWORK_INTERRUPTED.name else null,
        failureMessage = if (status == DownloadStatus.FAILED) DownloadFailureCode.NETWORK_INTERRUPTED.displayText else null,
        retryCount = retryCount,
        downloadUrl = "https://example.com/test.apk",
        eTag = null,
        lastModified = null,
        checksumType = null,
        checksumValue = null,
        createdAt = 1L,
        updatedAt = 1L,
    )

    /** 测试下载管理器时使用的依赖集合。 */
    private class TestHarness(
        /** 初始化下载管理器前预置仓库状态。 */
        configureRepository: suspend FakeRepository.() -> Unit = {},
        /** 下载器替身每次启动发射的 Running 事件数量。 */
        runningEventCount: Int = 1,
        maxConcurrentDownloads: Int = 3,
        executionHost: DownloadExecutionHost = DownloadExecutionHost.InProcess,
        artifactAccess: com.xzq.appstore.domain.install.ApkArtifactAccess = com.xzq.appstore.domain.install.ApkArtifactAccess(),
    ) {
        /** 每个测试对应的临时工作目录。 */
        val workDir: File = Files.createTempDirectory("download-manager-test").toFile()

        /** 供下载管理器读写持久化状态的仓库替身。 */
        val repository = FakeRepository(workDir)

        /** 当前测试使用的状态中心实现。 */
        val stateCenter = DefaultStateCenter()
        val logger = QuietLogger()
        val policy = AllowAllPolicyCenter()

        /** 可控的下载器替身，用于模拟运行中、暂停和取消。 */
        val downloader = ControllableFileDownloader(runningEventCount)

        /** 让后台下载协程在测试线程上确定性执行的调度器。 */
        val dispatcher = Dispatchers.Unconfined

        /** 被测下载管理器实例。 */
        val manager: DefaultDownloadManager

        init {
            runBlocking {
                repository.configureRepository()
            }
            manager = DefaultDownloadManager(
                repository = repository,
                stateCenter = stateCenter,
                policyCenter = policy,
                fileDownloader = downloader,
                logger = logger,
                tracker = QuietTracker(),
                dispatcher = dispatcher,
                maxConcurrentDownloads = maxConcurrentDownloads,
                executionHost = executionHost,
                artifactAccess = artifactAccess,
            )
        }
    }

    private class RecordingHost(private val fail: Boolean = false) : DownloadExecutionHost {
        val acquired = mutableListOf<String>()
        val released = mutableListOf<String>()
        override suspend fun acquire(appId: String) {
            if (fail) error("host unavailable")
            acquired += appId
        }
        override suspend fun release(appId: String) { released += appId }
    }

    /** 允许所有下载动作通过的策略中心替身。 */
    private class AllowAllPolicyCenter : PolicyCenter {
        /** 测试策略流。 */
        private val settingsFlow = MutableStateFlow(PolicySettings())

        override fun canDownload(appId: String): PolicyResult = PolicyResult(allow = true)

        override fun canInstall(appId: String): PolicyResult = PolicyResult(allow = true)

        override fun canUpgrade(appId: String): PolicyResult = PolicyResult(allow = true)

        override fun observeSettings() = settingsFlow

        override fun getSettings(): PolicySettings = settingsFlow.value

        override fun getStoredSettings(): PolicySettings = settingsFlow.value

        override fun updateSettings(settings: PolicySettings) {
            settingsFlow.value = settings
        }
    }

    /** 静默日志器，避免 JVM 单测中触发 Android Log。 */
    private class QuietLogger : AppLogger() {
        var lastFailure: Throwable? = null
        override fun d(tag: String, message: String) = Unit
        override fun w(tag: String, message: String, throwable: Throwable?) { lastFailure = throwable }
    }

    /** 静默打点器，避免 JVM 单测中触发 Android Log。 */
    private class QuietTracker : EventTracker() {
        override fun track(event: String) = Unit
    }

    /** 可控下载器，用来模拟长时间运行并响应暂停/取消指令。 */
    private class ControllableFileDownloader(
        /** 每次启动后连续发射的 Running 事件数量，用于验证进度落盘节流。 */
        private val runningEventCount: Int = 1,
    ) : FileDownloader {
        val clearedTaskIds = mutableListOf<String>()
        @Volatile var lastRequest: DownloadRequest? = null
        override suspend fun clearTaskCache(taskId: String) { clearedTaskIds += taskId }
        /** 实际启动下载流程的次数。 */
        val startCount = AtomicInteger(0)

        /** 首次进入下载流程时发出的信号。 */
        val startedLatch = CountDownLatch(1)

        /** 首次观察到停止请求时发出的信号，用于构造暂停后取消的竞态窗口。 */
        val firstStopSeenLatch = CountDownLatch(1)

        /** 非空时：观察到停止请求后先等待该门闩，再以当时的最新停止原因发射 Stopped。 */
        var stopEmissionGate: CompletableDeferred<Unit>? = null

        override suspend fun download(request: DownloadRequest, control: DownloadExecutionControl, onEvent: suspend (DownloadEvent) -> Unit) {
            lastRequest = request
            startCount.incrementAndGet()
            startedLatch.countDown()
            val resumedBytes = if (request.downloadedBytes >= TEST_DOWNLOADED_BYTES) {
                TEST_TOTAL_BYTES
            } else {
                TEST_DOWNLOADED_BYTES
            }
            onEvent(DownloadEvent.Waiting)
            onEvent(DownloadEvent.MetaReady(DownloadRemoteMeta(contentLength = TEST_TOTAL_BYTES, supportsRange = true)))
            repeat(runningEventCount.coerceAtLeast(1)) {
                onEvent(DownloadEvent.Running(downloadedBytes = resumedBytes, totalBytes = TEST_TOTAL_BYTES, speedBytesPerSec = TEST_SPEED_BYTES_PER_SECOND))
            }

            if (resumedBytes == TEST_TOTAL_BYTES) {
                onEvent(DownloadEvent.Completed(file = request.targetFile, totalBytes = TEST_TOTAL_BYTES))
                return
            }

            while (true) {
                val stopReason = control.currentStopReason()
                if (stopReason != null) {
                    firstStopSeenLatch.countDown()
                    stopEmissionGate?.await()
                    // 发射时以最新停止原因为准：暂停可以被后续取消请求升级。
                    onEvent(DownloadEvent.Stopped(
                        reason = control.currentStopReason() ?: stopReason,
                        downloadedBytes = resumedBytes, totalBytes = TEST_TOTAL_BYTES,
                    ))
                    return
                }
                delay(POLL_DELAY_MS)
            }
        }
    }

    /** 仅覆盖当前测试所需行为的仓库替身。 */
    private class FakeRepository(
        /** 当前测试专用的工作目录。 */
        private val workDir: File,
    ) : AppRepository {
        /** 当前测试应用详情。 */
        private val detail = AppDetail(
            appId = TEST_APP_ID,
            packageName = "com.nio.test",
            name = "Test App",
            description = "download manager test",
            versionName = "1.0.0",
            apkUrl = "https://example.com/test.apk",
        )

        /** 当前测试目录声明的平台集合。 */
        var supportedPlatforms: Set<AppPlatform> = setOf(AppPlatform.ANDROID)
        var detailFailure: Exception? = null
        var fileFailure: Exception? = null

        /** 下载任务记录表。 */
        private val downloadTasks = linkedMapOf<String, DownloadTaskRecord>()

        /** RUNNING 态落盘次数，用于验证进度节流。 */
        val runningPersistCount = AtomicInteger(0)

        /** 已缓存 APK 路径表。 */
        private val downloadedApkPaths = linkedMapOf<String, String>()

        /** staged 升级目标版本表。 */
        private val stagedUpgradeVersions = linkedMapOf<String, String>()

        /** 下载偏好配置。 */
        private var downloadPreferences = DownloadPreferences()

        /** 并发测试中放大读取与落盘之间的竞态窗口。 */
        var preferenceOperationDelayMs = 0L

        override suspend fun getHomeApps(): List<AppInfo> = emptyList()

        override suspend fun getAppDetail(appId: String): AppDetail {
            detailFailure?.let { throw it }
            return detail.copy(supportedPlatforms = supportedPlatforms)
        }

        override suspend fun getInstalledApps(): List<InstalledApp> = emptyList()

        override suspend fun markInstalled(appId: String) = Unit

        override suspend fun saveDownloadedApk(appId: String, apkPath: String) {
            downloadedApkPaths[appId] = apkPath
        }

        override suspend fun getDownloadedApk(appId: String): String? = downloadedApkPaths[appId]

        override suspend fun clearDownloadedApk(appId: String) {
            downloadedApkPaths.remove(appId)
        }

        override suspend fun getUpgradeInfo(appId: String): UpgradeInfo = UpgradeInfo(
            appId = appId,
            latestVersion = "1.0.1",
            hasUpgrade = true,
        )

        override suspend fun stageUpgrade(appId: String, versionName: String) {
            stagedUpgradeVersions[appId] = versionName
        }

        override suspend fun peekStagedUpgradeVersion(appId: String): String? = stagedUpgradeVersions[appId]

        override suspend fun clearStagedUpgrade(appId: String) {
            stagedUpgradeVersions.remove(appId)
        }

        override suspend fun saveDownloadTask(record: DownloadTaskRecord) {
            if (record.status == DownloadStatus.RUNNING) {
                runningPersistCount.incrementAndGet()
            }
            downloadTasks[record.appId] = record
        }

        override suspend fun getDownloadTask(appId: String): DownloadTaskRecord? = downloadTasks[appId]

        override suspend fun getAllDownloadTasks(): List<DownloadTaskRecord> = downloadTasks.values.toList()

        override suspend fun removeDownloadTask(appId: String) {
            downloadTasks.remove(appId)
        }

        override suspend fun getOrCreateDownloadFile(appId: String): File {
            fileFailure?.let { throw it }
            val downloadsDir = File(workDir, "downloads").apply { mkdirs() }
            return File(downloadsDir, "$appId.apk")
        }

        /** 创建一份用于恢复测试的半下载 APK 文件。 */
        suspend fun createPartialDownloadFileForTest(): File = getOrCreateDownloadFile(TEST_APP_ID).apply {
            parentFile?.mkdirs()
            writeBytes(ByteArray(TEST_DOWNLOADED_BYTES.toInt()) { 1 })
        }

        /** 创建一条不存在的 APK 路径，用于模拟失效的完成记录。 */
        fun createMissingDownloadFilePathForTest(): String = File(workDir, "downloads/missing-$TEST_APP_ID.apk").absolutePath

        override suspend fun getDownloadPreferences(): DownloadPreferences {
            delay(preferenceOperationDelayMs)
            return downloadPreferences
        }

        override suspend fun saveDownloadPreferences(preferences: DownloadPreferences) {
            delay(preferenceOperationDelayMs)
            downloadPreferences = preferences
        }

        override fun getPolicySettings(): PolicySettings = PolicySettings()

        override fun openApp(packageName: String): Boolean = false
    }

    @Test(expected = IllegalArgumentException::class)
    fun `startDownload 空白 appId 抛异常`() = runBlocking {
        val harness = TestHarness()
        harness.manager.startDownload("")
    }

    @Test(expected = IllegalArgumentException::class)
    fun `pauseDownload 空白 appId 抛异常`() = runBlocking {
        val harness = TestHarness()
        harness.manager.pauseDownload("")
    }

    @Test(expected = IllegalArgumentException::class)
    fun `resumeDownload 空白 appId 抛异常`() = runBlocking {
        val harness = TestHarness()
        harness.manager.resumeDownload("")
    }

    @Test(expected = IllegalArgumentException::class)
    fun `cancelDownload 空白 appId 抛异常`() = runBlocking {
        val harness = TestHarness()
        harness.manager.cancelDownload("")
    }

    @Test(expected = IllegalArgumentException::class)
    fun `removeTask 空白 appId 抛异常`() = runBlocking {
        val harness = TestHarness()
        harness.manager.removeTask("", clearFile = false)
    }

    private companion object {
        /** 测试应用统一使用的 appId。 */
        const val TEST_APP_ID = "demo.app"

        /** 模拟下载总字节数。 */
        const val TEST_TOTAL_BYTES = 1_000L

        /** 模拟已下载字节数。 */
        const val TEST_DOWNLOADED_BYTES = 400L

        /** 模拟下载速度。 */
        const val TEST_SPEED_BYTES_PER_SECOND = 128L

        /** 等待异步状态收敛时的单次轮询间隔。 */
        const val POLL_DELAY_MS = 20L

        /** 等待异步条件时允许的最大轮询次数。 */
        const val MAX_WAIT_RETRY_COUNT = 100

        /** CountDownLatch 等待超时时间。 */
        const val TIMEOUT_SECONDS = 3L
    }
}
