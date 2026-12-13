package org.grakovne.sideload.kindle.converter.task.periodic

import arrow.core.Either
import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import kotlinx.coroutines.runBlocking
import org.grakovne.sideload.kindle.common.FileDownloadException
import org.grakovne.sideload.kindle.common.FileDownloadService
import org.grakovne.sideload.kindle.converter.ConversionResult
import org.grakovne.sideload.kindle.converter.ConverterService
import org.grakovne.sideload.kindle.converter.FatalError
import org.grakovne.sideload.kindle.converter.UnableConvertFile
import org.grakovne.sideload.kindle.converter.UnableFetchFile
import org.grakovne.sideload.kindle.converter.UnableUnpackFile
import org.grakovne.sideload.kindle.converter.preprocessing.ConvertationFilePreprocessingService
import org.grakovne.sideload.kindle.converter.preprocessing.ConvertationFileUnpackException
import org.grakovne.sideload.kindle.converter.task.configuration.ConvertationQueueProperties
import org.grakovne.sideload.kindle.converter.task.domain.ConvertationTask
import org.grakovne.sideload.kindle.converter.task.domain.ConvertationTaskStatus
import org.grakovne.sideload.kindle.converter.task.service.ConvertationTaskService
import org.grakovne.sideload.kindle.events.core.EventSender
import org.grakovne.sideload.kindle.events.internal.ConvertationFinishedEvent
import org.grakovne.sideload.kindle.events.internal.ConvertationFinishedStatus
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.mockito.Mockito.after
import org.mockito.Mockito.timeout
import org.mockito.kotlin.any
import org.mockito.kotlin.argumentCaptor
import org.mockito.kotlin.eq
import org.mockito.kotlin.inOrder
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.times
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever
import org.slf4j.LoggerFactory
import java.io.File
import java.time.Duration
import java.time.Instant
import java.util.UUID
import java.util.concurrent.CancellationException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class ConvertSourceFilePeriodicServiceTest {

    @TempDir
    lateinit var tempDir: File

    private val downloadService: FileDownloadService = mock()
    private val converterService: ConverterService = mock()
    private val taskService: ConvertationTaskService = mock()
    private val eventSender: EventSender = mock()
    private val preprocessingService: ConvertationFilePreprocessingService = mock()

    private lateinit var sut: ConvertSourceFilePeriodicService
    private lateinit var downloaded: File

    private val claimedBySut = ConcurrentHashMap.newKeySet<UUID>()

    @BeforeEach
    fun setUp() {
        sut = newService(maxConcurrentConversions = 4)
        downloaded = File(tempDir, "book.fb2").apply { writeText("book content") }
        whenever(taskService.claimTaskForProcessing(any(), any(), any()))
            .thenAnswer { claimedBySut.add(it.getArgument(0)) }
        whenever(preprocessingService.preprocess(any())).thenAnswer { it.arguments[0] }
    }

    private fun newService(
        maxConcurrentConversions: Int,
        downloadRetryMaxAge: Duration? = null,
        downloadRetryBackOff: Duration? = null
    ) = ConvertSourceFilePeriodicService(
        downloadService,
        converterService,
        taskService,
        eventSender,
        preprocessingService,
        ConvertationQueueProperties().apply {
            this.maxConcurrentConversions = maxConcurrentConversions
            downloadRetryMaxAge?.let { this.downloadRetryMaxAge = it }
            downloadRetryBackOff?.let { this.downloadRetryBackOff = it }
        }
    )

    @Test
    fun `converts the downloaded file and marks the task as successful`() {
        whenever(taskService.fetchTasksForProcessing(any())).thenReturn(listOf(task()))
        runBlocking { whenever(downloadService.download(any<String>(), any<String>(), any())).thenReturn(downloaded) }
        whenever(converterService.convertAndCollect(any<String>(), any<File>()))
            .thenReturn(Either.Right(ConversionResult("all good", "env-1", listOf(downloaded))))

        sut.convertSourceFiles()

        val events = argumentCaptor<ConvertationFinishedEvent>()
        verify(eventSender, timeout(AWAIT_MILLIS)).sendEvent(events.capture())
        val event = events.firstValue
        assertEquals(ConvertationFinishedStatus.SUCCESS, event.status)
        assertEquals("all good", event.log)
        assertEquals(listOf(downloaded), event.output)
        assertEquals("env-1", event.environmentId)
        assertEquals(null, event.failureReason)

        val tasks = argumentCaptor<ConvertationTask>()
        verify(taskService, timeout(AWAIT_MILLIS)).updateTask(tasks.capture())
        assertEquals(ConvertationTaskStatus.SUCCESS, tasks.firstValue.status)
    }

    @Test
    fun `preprocesses the downloaded file and converts the file preprocessing returned`() {
        val unpacked = File(tempDir, "unpacked.fb2").apply { writeText("unpacked content") }
        whenever(taskService.fetchTasksForProcessing(any())).thenReturn(listOf(task()))
        runBlocking { whenever(downloadService.download(any<String>(), any<String>(), any())).thenReturn(downloaded) }
        whenever(preprocessingService.preprocess(downloaded)).thenReturn(unpacked)
        whenever(converterService.convertAndCollect(any<String>(), any<File>()))
            .thenReturn(Either.Right(ConversionResult("all good", "env-1", listOf(unpacked))))

        sut.convertSourceFiles()

        verify(converterService, timeout(AWAIT_MILLIS)).convertAndCollect(any<String>(), eq(unpacked))

        val order = inOrder(preprocessingService, converterService)
        order.verify(preprocessingService).preprocess(downloaded)
        order.verify(converterService).convertAndCollect(any<String>(), eq(unpacked))
    }

    @Test
    fun `marks the task as failed with the reason when the source file cannot be unpacked`() {
        whenever(taskService.fetchTasksForProcessing(any())).thenReturn(listOf(task()))
        runBlocking { whenever(downloadService.download(any<String>(), any<String>(), any())).thenReturn(downloaded) }
        whenever(preprocessingService.preprocess(downloaded))
            .thenThrow(ConvertationFileUnpackException("The archive must contain a single fb2 file"))

        sut.convertSourceFiles()

        val events = argumentCaptor<ConvertationFinishedEvent>()
        verify(eventSender, timeout(AWAIT_MILLIS)).sendEvent(events.capture())
        val event = events.firstValue
        assertEquals(ConvertationFinishedStatus.FAILED, event.status)
        assertEquals("The archive must contain a single fb2 file", event.log)
        assertEquals(UnableUnpackFile("The archive must contain a single fb2 file"), event.failureReason)

        val tasks = argumentCaptor<ConvertationTask>()
        verify(taskService, timeout(AWAIT_MILLIS)).updateTask(tasks.capture())
        assertEquals(ConvertationTaskStatus.FAILED, tasks.firstValue.status)
        assertTrue(tasks.firstValue.failReason.orEmpty().contains("The archive must contain a single fb2 file"))
    }

    @Test
    fun `marks the task as failed and reports the conversion error`() {
        whenever(taskService.fetchTasksForProcessing(any())).thenReturn(listOf(task()))
        runBlocking { whenever(downloadService.download(any<String>(), any<String>(), any())).thenReturn(downloaded) }
        whenever(converterService.convertAndCollect(any<String>(), any<File>()))
            .thenReturn(Either.Left(UnableConvertFile("boom", "env-1")))

        sut.convertSourceFiles()

        val events = argumentCaptor<ConvertationFinishedEvent>()
        verify(eventSender, timeout(AWAIT_MILLIS)).sendEvent(events.capture())
        val event = events.firstValue
        assertEquals(ConvertationFinishedStatus.FAILED, event.status)
        assertEquals("boom", event.log)
        assertEquals(UnableConvertFile("boom", "env-1"), event.failureReason)

        val tasks = argumentCaptor<ConvertationTask>()
        verify(taskService, timeout(AWAIT_MILLIS)).updateTask(tasks.capture())
        assertEquals(ConvertationTaskStatus.FAILED, tasks.firstValue.status)
        assertTrue(tasks.firstValue.failReason.orEmpty().contains("UnableConvertFile"))
        assertTrue(tasks.firstValue.failReason.orEmpty().contains("boom"))
    }

    @Test
    fun `reports a fatal error with a dedicated message when the conversion throws`() {
        whenever(taskService.fetchTasksForProcessing(any())).thenReturn(listOf(task()))
        runBlocking { whenever(downloadService.download(any<String>(), any<String>(), any())).thenReturn(downloaded) }
        whenever(converterService.convertAndCollect(any<String>(), any<File>()))
            .thenThrow(IllegalStateException("unexpected"))

        sut.convertSourceFiles()

        val events = argumentCaptor<ConvertationFinishedEvent>()
        verify(eventSender, timeout(AWAIT_MILLIS)).sendEvent(events.capture())
        val event = events.firstValue
        assertEquals(ConvertationFinishedStatus.FAILED, event.status)
        assertEquals("Fatal Error occurred on file processing. ", event.log)
        val reason = event.failureReason
        assertTrue(reason is FatalError)
        assertTrue(reason.details.contains("unexpected"))
    }

    @Test
    fun `reports an unable to fetch error when the download is permanently rejected`() {
        whenever(taskService.fetchTasksForProcessing(any())).thenReturn(listOf(task()))
        runBlocking {
            whenever(downloadService.download(any<String>(), any<String>(), any()))
                .thenThrow(FileDownloadException(retryable = false, message = "404 for an expired file link"))
        }

        sut.convertSourceFiles()

        val events = argumentCaptor<ConvertationFinishedEvent>()
        verify(eventSender, timeout(AWAIT_MILLIS)).sendEvent(events.capture())
        assertEquals(ConvertationFinishedStatus.FAILED, events.firstValue.status)
        assertEquals("", events.firstValue.log)
        assertEquals(UnableFetchFile, events.firstValue.failureReason)

        val tasks = argumentCaptor<ConvertationTask>()
        verify(taskService, timeout(AWAIT_MILLIS)).updateTask(tasks.capture())
        assertEquals(ConvertationTaskStatus.FAILED, tasks.firstValue.status)
    }

    @Test
    fun `keeps the task active and gives the claim back when the download fails transiently`() {
        val task = task()
        whenever(taskService.fetchTasksForProcessing(any())).thenReturn(listOf(task))
        runBlocking {
            whenever(downloadService.download(any<String>(), any<String>(), any()))
                .thenThrow(FileDownloadException(retryable = true, message = "Remote host terminated the handshake"))
        }

        sut.convertSourceFiles()

        verify(taskService, after(AWAIT_MILLIS).never()).updateTask(any<ConvertationTask>())
        verify(eventSender, after(AWAIT_MILLIS).never()).sendEvent(any<ConvertationFinishedEvent>())
        verify(taskService, timeout(AWAIT_MILLIS)).releaseTask(task.id)
    }

    @Test
    fun `gives up on a task whose transient download failure outlives the retry window`() {
        sut = newService(maxConcurrentConversions = 4, downloadRetryMaxAge = Duration.ofHours(1))
        val task = task().copy(createdAt = Instant.now().minus(Duration.ofHours(2)))
        whenever(taskService.fetchTasksForProcessing(any())).thenReturn(listOf(task))
        runBlocking {
            whenever(downloadService.download(any<String>(), any<String>(), any()))
                .thenThrow(FileDownloadException(retryable = true, message = "the connection keeps dropping"))
        }

        sut.convertSourceFiles()

        val events = argumentCaptor<ConvertationFinishedEvent>()
        verify(eventSender, timeout(AWAIT_MILLIS)).sendEvent(events.capture())
        assertEquals(ConvertationFinishedStatus.FAILED, events.firstValue.status)
        assertEquals(UnableFetchFile, events.firstValue.failureReason)

        val tasks = argumentCaptor<ConvertationTask>()
        verify(taskService, timeout(AWAIT_MILLIS)).updateTask(tasks.capture())
        assertEquals(ConvertationTaskStatus.FAILED, tasks.firstValue.status)
    }

    @Test
    fun `warns about a transient download failure once per task and retries it quietly afterwards`() {
        sut = newService(maxConcurrentConversions = 4, downloadRetryBackOff = Duration.ofMillis(100))
        val task = task()
        whenever(taskService.fetchTasksForProcessing(any())).thenReturn(listOf(task))
        runBlocking {
            whenever(downloadService.download(any<String>(), any<String>(), any()))
                .thenThrow(FileDownloadException(retryable = true, message = "the connection keeps dropping"))
        }

        val events = captureLogEvents {
            sut.convertSourceFiles()
            verify(taskService, timeout(AWAIT_MILLIS)).releaseTask(task.id)

            Thread.sleep(300)
            claimedBySut.remove(task.id)
            sut.convertSourceFiles()
            verify(taskService, timeout(AWAIT_MILLIS).times(2)).releaseTask(task.id)
        }

        val warnings = events.filter { it.first == Level.WARN }
        assertEquals(
            1,
            warnings.size,
            "a task that keeps failing must produce exactly one WARN, got: ${warnings.map { it.second }}"
        )
        assertTrue(warnings.single().second.contains(task.id.toString()))

        val retryDecisions = events.filter {
            it.second.contains("will be retried after a transient download failure")
        }
        assertEquals(2, retryDecisions.size, "every failed cycle must log its retry decision")
        assertTrue(
            retryDecisions.all { it.first == Level.DEBUG },
            "the per-cycle retry decision must stay at DEBUG, not WARN"
        )
    }

    @Test
    fun `paces a task that keeps failing so it does not starve the healthy tasks behind it`() {
        sut = newService(maxConcurrentConversions = 1)
        val failing = task("https://example.com/failing.fb2").copy(createdAt = Instant.now().minusSeconds(60))
        val healthy = task("https://example.com/healthy.fb2")
        whenever(taskService.fetchTasksForProcessing(any())).thenReturn(listOf(failing, healthy))
        runBlocking {
            whenever(downloadService.download(eq(failing.sourceFileUrl), any<String>(), any()))
                .thenThrow(FileDownloadException(retryable = true, message = "the connection keeps dropping"))
            whenever(downloadService.download(eq(healthy.sourceFileUrl), any<String>(), any())).thenReturn(downloaded)
        }
        whenever(converterService.convertAndCollect(any<String>(), any<File>()))
            .thenReturn(Either.Right(ConversionResult("all good", "env-1", listOf(downloaded))))

        sut.convertSourceFiles()
        verify(taskService, timeout(AWAIT_MILLIS)).releaseTask(failing.id)

        sut.convertSourceFiles()

        verify(converterService, timeout(AWAIT_MILLIS)).convertAndCollect(any<String>(), any<File>())
        val tasks = argumentCaptor<ConvertationTask>()
        verify(taskService, timeout(AWAIT_MILLIS)).updateTask(tasks.capture())
        assertEquals(ConvertationTaskStatus.SUCCESS, tasks.firstValue.status)
        verify(taskService, times(1)).claimTaskForProcessing(eq(failing.id), any(), any())
    }

    @Test
    fun `leaves the task untouched when the download is cancelled`() {
        val task = task()
        whenever(taskService.fetchTasksForProcessing(any())).thenReturn(listOf(task))
        runBlocking {
            whenever(downloadService.download(any<String>(), any<String>(), any()))
                .thenThrow(CancellationException("the scope was cancelled"))
        }

        sut.convertSourceFiles()

        verify(taskService, after(AWAIT_MILLIS).never()).updateTask(any<ConvertationTask>())
        verify(eventSender, after(AWAIT_MILLIS).never()).sendEvent(any<ConvertationFinishedEvent>())
        verify(taskService, timeout(AWAIT_MILLIS)).releaseTask(task.id)
    }

    @Test
    fun `does not dispatch a task that another worker has claimed`() {
        val task = task()
        whenever(taskService.fetchTasksForProcessing(any())).thenReturn(listOf(task))
        whenever(taskService.claimTaskForProcessing(eq(task.id), any(), any())).thenReturn(false)

        sut.convertSourceFiles()

        verify(converterService, after(AWAIT_MILLIS).never()).convertAndCollect(any<String>(), any<File>())
        verify(eventSender, after(AWAIT_MILLIS).never()).sendEvent(any<ConvertationFinishedEvent>())
        verify(taskService, after(AWAIT_MILLIS).never()).updateTask(any<ConvertationTask>())
    }

    @Test
    fun `does not send events when there is nothing to process`() {
        whenever(taskService.fetchTasksForProcessing(any())).thenReturn(emptyList())

        sut.convertSourceFiles()

        verify(eventSender, never()).sendEvent(any<ConvertationFinishedEvent>())
        verify(taskService, never()).updateTask(any<ConvertationTask>())
    }

    @Test
    fun `keeps picking up new tasks while a previous conversion is still running`() {
        val first = task("https://example.com/first.fb2")
        val second = task("https://example.com/second.fb2")
        val firstFile = File(tempDir, "first.fb2").apply { writeText("first book") }
        val secondFile = File(tempDir, "second.fb2").apply { writeText("second book") }
        val firstStarted = CountDownLatch(1)
        val releaseFirst = CountDownLatch(1)
        val secondStarted = CountDownLatch(1)
        val firstDownloads = AtomicInteger()

        whenever(taskService.fetchTasksForProcessing(any()))
            .thenReturn(listOf(first))
            .thenReturn(listOf(first, second))

        runBlocking {
            whenever(downloadService.download(eq(first.sourceFileUrl), any<String>(), any())).thenAnswer {
                firstDownloads.incrementAndGet()
                firstStarted.countDown()
                releaseFirst.await(AWAIT_SECONDS, TimeUnit.SECONDS)
                firstFile
            }
            whenever(downloadService.download(eq(second.sourceFileUrl), any<String>(), any())).thenAnswer {
                secondStarted.countDown()
                secondFile
            }
        }
        whenever(converterService.convertAndCollect(any<String>(), any<File>()))
            .thenReturn(Either.Right(ConversionResult("all good", "env-1", listOf(downloaded))))

        sut.convertSourceFiles()
        assertTrue(firstStarted.await(AWAIT_MILLIS, TimeUnit.MILLISECONDS), "the first conversion did not start")

        val pollStartedAt = System.nanoTime()
        sut.convertSourceFiles()
        val pollElapsedMillis = (System.nanoTime() - pollStartedAt) / 1_000_000
        assertTrue(
            pollElapsedMillis < BLOCKING_POLL_LIMIT_MILLIS,
            "the poll blocked for $pollElapsedMillis ms while a conversion was running"
        )

        assertTrue(secondStarted.await(AWAIT_MILLIS, TimeUnit.MILLISECONDS), "the second task was not picked up")

        releaseFirst.countDown()

        verify(taskService, timeout(AWAIT_MILLIS).times(2)).updateTask(any())
        assertEquals(1, firstDownloads.get(), "the in-flight task was dispatched again")
        verify(converterService, times(1)).convertAndCollect(any<String>(), eq(firstFile))
        verify(converterService, times(1)).convertAndCollect(any<String>(), eq(secondFile))
    }

    @Test
    fun `runs no more conversions than the configured limit at the same time`() {
        val limit = 2
        sut = newService(maxConcurrentConversions = limit)
        val tasks = (1..5).map { task() }
        whenever(taskService.fetchTasksForProcessing(any())).thenReturn(tasks)

        val running = AtomicInteger()
        val maxObserved = AtomicInteger()
        val limitReached = CountDownLatch(limit)
        val release = CountDownLatch(1)

        runBlocking { whenever(downloadService.download(any<String>(), any<String>(), any())).thenReturn(downloaded) }
        whenever(converterService.convertAndCollect(any<String>(), any<File>())).thenAnswer {
            val current = running.incrementAndGet()
            maxObserved.accumulateAndGet(current) { a, b -> maxOf(a, b) }
            limitReached.countDown()
            release.await(AWAIT_SECONDS, TimeUnit.SECONDS)
            running.decrementAndGet()
            Either.Right(ConversionResult("all good", "env-1", listOf(downloaded)))
        }

        sut.convertSourceFiles()

        assertTrue(limitReached.await(AWAIT_MILLIS, TimeUnit.MILLISECONDS), "the conversions did not start")

        repeat(3) { sut.convertSourceFiles() }
        verify(taskService, times(limit)).claimTaskForProcessing(any(), any(), any())

        release.countDown()

        val deadline = System.currentTimeMillis() + AWAIT_MILLIS
        while (claimedBySut.size < tasks.size && System.currentTimeMillis() < deadline) {
            sut.convertSourceFiles()
            Thread.sleep(10)
        }

        verify(taskService, timeout(AWAIT_MILLIS).times(5)).updateTask(any())
        assertEquals(limit, maxObserved.get())
    }

    @Test
    fun `rejects a non-positive concurrency limit at startup`() {
        val exception = assertFailsWith<IllegalArgumentException> {
            newService(maxConcurrentConversions = 0)
        }

        assertTrue(exception.message.orEmpty().contains("max-concurrent-conversions"))
    }

    private fun captureLogEvents(action: () -> Unit): List<Pair<Level, String>> {
        val logger = LoggerFactory.getLogger(ConvertSourceFilePeriodicService::class.java) as Logger
        val previousLevel = logger.level
        logger.level = Level.DEBUG
        val appender = ListAppender<ILoggingEvent>()
        appender.start()
        logger.addAppender(appender)

        try {
            action()
        } finally {
            logger.detachAppender(appender)
            logger.level = previousLevel
        }

        return appender.list.map { it.level to it.formattedMessage }
    }

    private fun task(sourceFileUrl: String = "https://example.com/book.fb2") = ConvertationTask(
        id = UUID.randomUUID(),
        userId = "user-1",
        sourceFileUrl = sourceFileUrl,
        createdAt = Instant.now(),
        failReason = null,
        status = ConvertationTaskStatus.ACTIVE,
        fileName = "book.fb2"
    )

    companion object {
        private const val AWAIT_MILLIS = 5_000L
        private const val AWAIT_SECONDS = 30L

        private const val BLOCKING_POLL_LIMIT_MILLIS = 2_000L
    }
}
