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

    private lateinit var sut: ConvertSourceFilePeriodicService
    private lateinit var downloaded: File

    // Mimics the database claim: a task is handed to this worker exactly once — a re-claim of
    // a task it already holds fails, like the conditional UPDATE in ConvertationTaskDao does
    private val claimedBySut = ConcurrentHashMap.newKeySet<UUID>()

    @BeforeEach
    fun setUp() {
        sut = newService(maxConcurrentConversions = 4)
        downloaded = File(tempDir, "book.fb2").apply { writeText("book content") }
        whenever(taskService.claimTaskForProcessing(any(), any(), any()))
            .thenAnswer { claimedBySut.add(it.getArgument(0)) }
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
        ConvertationQueueProperties().apply {
            this.maxConcurrentConversions = maxConcurrentConversions
            downloadRetryMaxAge?.let { this.downloadRetryMaxAge = it }
            downloadRetryBackOff?.let { this.downloadRetryBackOff = it }
        }
    )

    @Test
    fun `converts the downloaded file and marks the task as successful`() {
        whenever(taskService.fetchTasksForProcessing(any())).thenReturn(listOf(task()))
        runBlocking { whenever(downloadService.download(any<String>(), any<String>())).thenReturn(downloaded) }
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
    fun `marks the task as failed and reports the conversion error`() {
        whenever(taskService.fetchTasksForProcessing(any())).thenReturn(listOf(task()))
        runBlocking { whenever(downloadService.download(any<String>(), any<String>())).thenReturn(downloaded) }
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
        runBlocking { whenever(downloadService.download(any<String>(), any<String>())).thenReturn(downloaded) }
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
            whenever(downloadService.download(any<String>(), any<String>()))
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
            whenever(downloadService.download(any<String>(), any<String>()))
                .thenThrow(FileDownloadException(retryable = true, message = "Remote host terminated the handshake"))
        }

        sut.convertSourceFiles()

        // a transient download failure (the Telegram edge dropped the connection) must not
        // burn the book: no FAILED status, no failure notification — the claim is given back
        // and the next poll retries the task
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
            whenever(downloadService.download(any<String>(), any<String>()))
                .thenThrow(FileDownloadException(retryable = true, message = "the connection keeps dropping"))
        }

        sut.convertSourceFiles()

        // a transient failure that outlives the retry window is permanent in practice (the
        // Telegram file link itself is only guaranteed for an hour): the task must reach the
        // terminal state — FAILED and the user asked to send the file again — instead of a
        // task that keeps failing being retried forever, once per poll cycle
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
        // a short backoff so the second poll cycle can run inside the test
        sut = newService(maxConcurrentConversions = 4, downloadRetryBackOff = Duration.ofMillis(100))
        val task = task()
        whenever(taskService.fetchTasksForProcessing(any())).thenReturn(listOf(task))
        runBlocking {
            whenever(downloadService.download(any<String>(), any<String>()))
                .thenThrow(FileDownloadException(retryable = true, message = "the connection keeps dropping"))
        }

        val events = captureLogEvents {
            sut.convertSourceFiles()
            verify(taskService, timeout(AWAIT_MILLIS)).releaseTask(task.id)

            // the next poll picks the task up again once its backoff has passed, as it does
            // in production
            Thread.sleep(300)
            claimedBySut.remove(task.id)
            sut.convertSourceFiles()
            verify(taskService, timeout(AWAIT_MILLIS).times(2)).releaseTask(task.id)
        }

        // the log appender forwards every WARN to the superusers: a task that keeps failing
        // must not message them once per poll cycle, one WARN per task is the signal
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
        // oldest first, like the database queue returns them: the failing task is ahead
        whenever(taskService.fetchTasksForProcessing(any())).thenReturn(listOf(failing, healthy))
        runBlocking {
            whenever(downloadService.download(eq(failing.sourceFileUrl), any<String>()))
                .thenThrow(FileDownloadException(retryable = true, message = "the connection keeps dropping"))
            whenever(downloadService.download(eq(healthy.sourceFileUrl), any<String>())).thenReturn(downloaded)
        }
        whenever(converterService.convertAndCollect(any<String>(), any<File>()))
            .thenReturn(Either.Right(ConversionResult("all good", "env-1", listOf(downloaded))))

        sut.convertSourceFiles()
        verify(taskService, timeout(AWAIT_MILLIS)).releaseTask(failing.id)

        // the failing task is in its backoff: the single slot must go to the healthy task
        // behind it, instead of the failing task reclaiming the oldest-first position again
        sut.convertSourceFiles()

        verify(converterService, timeout(AWAIT_MILLIS)).convertAndCollect(any<String>(), any<File>())
        val tasks = argumentCaptor<ConvertationTask>()
        verify(taskService, timeout(AWAIT_MILLIS)).updateTask(tasks.capture())
        assertEquals(ConvertationTaskStatus.SUCCESS, tasks.firstValue.status)
        // claims happen synchronously inside the poll, so right after the second poll the
        // count is final: the failing task must not have been claimed again during its
        // backoff (in production the re-claim would succeed — the release above freed it)
        verify(taskService, times(1)).claimTaskForProcessing(eq(failing.id), any(), any())
    }

    @Test
    fun `leaves the task untouched when the download is cancelled`() {
        val task = task()
        whenever(taskService.fetchTasksForProcessing(any())).thenReturn(listOf(task))
        runBlocking {
            whenever(downloadService.download(any<String>(), any<String>()))
                .thenThrow(CancellationException("the scope was cancelled"))
        }

        sut.convertSourceFiles()

        // a cancellation (e.g. the scope being cancelled on shutdown) must not turn into a
        // FAILED status or a bogus fatal message: the task keeps its ACTIVE status and is
        // retried after the restart. No destroy() here: the mock throws the cancellation
        // deterministically, while cancelling the scope could prevent the coroutine from
        // starting at all and make this assertion vacuous.
        verify(taskService, after(AWAIT_MILLIS).never()).updateTask(any<ConvertationTask>())
        verify(eventSender, after(AWAIT_MILLIS).never()).sendEvent(any<ConvertationFinishedEvent>())
        // the claim is given back, so the next poll retries the task right away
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
            whenever(downloadService.download(eq(first.sourceFileUrl), any<String>())).thenAnswer {
                firstDownloads.incrementAndGet()
                firstStarted.countDown()
                releaseFirst.await(AWAIT_SECONDS, TimeUnit.SECONDS)
                firstFile
            }
            whenever(downloadService.download(eq(second.sourceFileUrl), any<String>())).thenAnswer {
                secondStarted.countDown()
                secondFile
            }
        }
        whenever(converterService.convertAndCollect(any<String>(), any<File>()))
            .thenReturn(Either.Right(ConversionResult("all good", "env-1", listOf(downloaded))))

        sut.convertSourceFiles()
        assertTrue(firstStarted.await(AWAIT_MILLIS, TimeUnit.MILLISECONDS), "the first conversion did not start")

        // the poll must return while the first conversion is still blocked, ...
        val pollStartedAt = System.nanoTime()
        sut.convertSourceFiles()
        val pollElapsedMillis = (System.nanoTime() - pollStartedAt) / 1_000_000
        assertTrue(
            pollElapsedMillis < BLOCKING_POLL_LIMIT_MILLIS,
            "the poll blocked for $pollElapsedMillis ms while a conversion was running"
        )

        // ... and the next poll picks the new task up instead of waiting for the first one
        assertTrue(secondStarted.await(AWAIT_MILLIS, TimeUnit.MILLISECONDS), "the second task was not picked up")

        releaseFirst.countDown()

        verify(taskService, timeout(AWAIT_MILLIS).times(2)).updateTask(any())
        // the in-flight task was not picked up and converted a second time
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

        runBlocking { whenever(downloadService.download(any<String>(), any<String>())).thenReturn(downloaded) }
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

        // the slots are busy: further polls must not claim the waiting tasks, otherwise their
        // claims would age while they only wait for a permit and could go stale under a live worker
        repeat(3) { sut.convertSourceFiles() }
        verify(taskService, times(limit)).claimTaskForProcessing(any(), any(), any())

        release.countDown()

        // the remaining tasks are claimed by later polls, as slots free up
        val deadline = System.currentTimeMillis() + AWAIT_MILLIS
        while (claimedBySut.size < tasks.size && System.currentTimeMillis() < deadline) {
            sut.convertSourceFiles()
            Thread.sleep(10)
        }

        verify(taskService, timeout(AWAIT_MILLIS).times(5)).updateTask(any())
        // the semaphore caps the concurrency: every task ran, but never more than the limit at once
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
        // the test runtime logs at INFO by default; DEBUG is needed to observe the per-cycle
        // retry decisions the assertions below count, and the level is restored afterwards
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
        // the retry window is anchored at the creation, so the fixture tasks must be fresh
        // unless a test is specifically about the window having expired
        createdAt = Instant.now(),
        failReason = null,
        status = ConvertationTaskStatus.ACTIVE,
        fileName = "book.fb2"
    )

    companion object {
        // the conversions are dispatched in the background, so the assertions wait for them
        private const val AWAIT_MILLIS = 5_000L
        private const val AWAIT_SECONDS = 30L

        // a poll that blocks on the conversions themselves would take at least this long
        private const val BLOCKING_POLL_LIMIT_MILLIS = 2_000L
    }
}
