package com.xzq.appstore.core.tracker

import com.xzq.appstore.core.logger.AppLogger
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

class EventReporterTest {
    @Test
    fun `EventTracker routes debug output through AppLogger`() {
        val messages = mutableListOf<String>()
        val logger = object : AppLogger() {
            override fun d(tag: String, message: String) {
                messages += "$tag:$message"
            }
        }

        EventTracker(logger = logger).track("download_start_demo")

        assertEquals(listOf("EventTracker:download_start_demo"), messages)
    }

    @Test
    fun `FileEventTracker routes persistence failure through AppLogger`() {
        val directory = Files.createTempDirectory("event-tracker").toFile()
        val failures = mutableListOf<Throwable?>()
        val logger = object : AppLogger() {
            override fun d(tag: String, message: String) = Unit

            override fun w(tag: String, message: String, throwable: Throwable?) {
                failures += throwable
            }
        }

        // Unconfined 作用域让落盘在调用线程内联执行，保证同步断言语义。
        FileEventTracker(directory, logger = logger, writeScope = CoroutineScope(Dispatchers.Unconfined)).track("install_start_demo")

        assertEquals(1, failures.size)
        assertTrue(failures.single() != null)
    }

    @Test
    fun `NoOpEventReporter reports success`() {
        val result = NoOpEventReporter.report(listOf(TrackedEvent(1L, "x")))
        assertTrue(result)
    }

    @Test
    fun `FileEventTracker forwards tracked events to reporter`() {
        val file = Files.createTempDirectory("event-tracker").toFile().resolve("events.tsv")
        val recorded = mutableListOf<TrackedEvent>()
        val reporter = object : EventReporter {
            override fun report(events: List<TrackedEvent>): Boolean {
                recorded.addAll(events)
                return true
            }
        }
        val tracker = FileEventTracker(file, reporter, clock = { 1_000L })

        tracker.track("download_start_demo")

        assertEquals(1, recorded.size)
        assertEquals(1_000L, recorded[0].timestamp)
        assertEquals("download_start_demo", recorded[0].payload)
    }

    @Test
    fun `FileEventTracker swallows reporter failure without breaking local write`() {
        val file = Files.createTempDirectory("event-tracker").toFile().resolve("events.tsv")
        val warnings = mutableListOf<String>()
        val logger = object : AppLogger() {
            override fun d(tag: String, message: String) = Unit

            override fun w(tag: String, message: String, throwable: Throwable?) {
                warnings += message
            }
        }
        val reporter = object : EventReporter {
            override fun report(events: List<TrackedEvent>): Boolean = throw IllegalStateException("network down")
        }
        val tracker = FileEventTracker(file, reporter, clock = { 2_000L }, logger = logger, writeScope = CoroutineScope(Dispatchers.Unconfined))

        tracker.track("install_ok_demo")

        val text = file.readText(Charsets.UTF_8)
        assertTrue(text.contains("install_ok_demo"))
        assertTrue(warnings.single().contains("network down"))
    }

    @Test
    fun `被拒绝的事件会随下一次上报重试`() {
        val file = Files.createTempDirectory("event-tracker").toFile().resolve("events.tsv")
        val batches = mutableListOf<List<TrackedEvent>>()
        var accept = false
        val reporter = object : EventReporter {
            override fun report(events: List<TrackedEvent>): Boolean {
                batches += events.toList()
                return accept
            }
        }
        val tracker = FileEventTracker(file, reporter, clock = { 1_000L }, writeScope = CoroutineScope(Dispatchers.Unconfined))

        tracker.track("first_event")
        assertEquals(1, tracker.pendingEventCount())

        accept = true
        tracker.track("second_event")

        assertEquals(listOf("first_event", "second_event"), batches.last().map { it.payload })
        assertEquals(0, tracker.pendingEventCount())
    }

    @Test
    fun `待重试队列有上限并丢弃最旧事件`() {
        val file = Files.createTempDirectory("event-tracker").toFile().resolve("events.tsv")
        val reporter = object : EventReporter {
            override fun report(events: List<TrackedEvent>): Boolean = false
        }
        val tracker = FileEventTracker(file, reporter, clock = { 1_000L }, writeScope = CoroutineScope(Dispatchers.Unconfined))

        repeat(205) { index -> tracker.track("event_$index") }

        assertEquals("长时间上报失败时内存必须有界", 200, tracker.pendingEventCount())
    }

    @Test
    fun `并发 forward 串行上报且不重复或误删事件`() {
        val firstReportEntered = CountDownLatch(1)
        val releaseFirstReport = CountDownLatch(1)
        val secondForwardStarted = CountDownLatch(1)
        val secondReportEntered = CountDownLatch(1)
        val batches = java.util.Collections.synchronizedList(mutableListOf<List<TrackedEvent>>())
        val reporter = object : EventReporter {
            override fun report(events: List<TrackedEvent>): Boolean {
                batches += events.toList()
                if (events.singleOrNull()?.payload == "first_event") {
                    firstReportEntered.countDown()
                    check(releaseFirstReport.await(5, TimeUnit.SECONDS))
                } else if (events.singleOrNull()?.payload == "second_event") {
                    secondReportEntered.countDown()
                }
                return true
            }
        }
        val tracker = object : EventTracker(reporter) {
            fun forwardEvent(event: TrackedEvent) = forward(event)
        }
        val executor = Executors.newFixedThreadPool(2)
        try {
            val first = executor.submit { tracker.forwardEvent(TrackedEvent(1L, "first_event")) }
            assertTrue(firstReportEntered.await(5, TimeUnit.SECONDS))
            val second = executor.submit {
                secondForwardStarted.countDown()
                tracker.forwardEvent(TrackedEvent(2L, "second_event"))
            }
            assertTrue(secondForwardStarted.await(5, TimeUnit.SECONDS))
            assertFalse("首个批次上报期间不应进入第二个 reporter", secondReportEntered.await(100, TimeUnit.MILLISECONDS))

            releaseFirstReport.countDown()
            first.get(5, TimeUnit.SECONDS)
            second.get(5, TimeUnit.SECONDS)

            assertEquals(listOf(listOf("first_event"), listOf("second_event")), batches.map { batch -> batch.map { it.payload } })
            assertEquals(0, tracker.pendingEventCount())
        } finally {
            releaseFirstReport.countDown()
            executor.shutdownNow()
            assertTrue(executor.awaitTermination(5, TimeUnit.SECONDS))
        }
    }

    @Test
    fun `FileEventTracker warns when reporter rejects event batch`() {
        val file = Files.createTempDirectory("event-tracker").toFile().resolve("events.tsv")
        val warnings = mutableListOf<String>()
        val logger = object : AppLogger() {
            override fun d(tag: String, message: String) = Unit

            override fun w(tag: String, message: String, throwable: Throwable?) {
                warnings += message
            }
        }
        val reporter = object : EventReporter {
            override fun report(events: List<TrackedEvent>): Boolean = false
        }

        FileEventTracker(file, reporter, logger = logger).track("install_rejected_demo")

        assertTrue(warnings.single().contains("rejected"))
    }
}
