package org.grakovne.sideload.kindle.converter.task.periodic

import arrow.core.Either
import kotlinx.coroutines.runBlocking
import org.grakovne.sideload.kindle.TestDatabase
import org.grakovne.sideload.kindle.common.FileDownloadService
import org.grakovne.sideload.kindle.common.mail.MailSendingService
import org.grakovne.sideload.kindle.converter.ConverterService
import org.grakovne.sideload.kindle.converter.FatalError
import org.grakovne.sideload.kindle.converter.preprocessing.ConvertationFilePreprocessingService
import org.grakovne.sideload.kindle.converter.task.configuration.ConvertationQueueProperties
import org.grakovne.sideload.kindle.converter.task.domain.ConvertationTaskStatus
import org.grakovne.sideload.kindle.converter.task.repository.ConvertationTaskDao
import org.grakovne.sideload.kindle.converter.task.service.ConvertationTaskService
import org.grakovne.sideload.kindle.events.core.EventSender
import org.grakovne.sideload.kindle.events.internal.ConvertationFinishedEvent
import org.grakovne.sideload.kindle.user.reference.service.UserService
import org.junit.jupiter.api.Test
import org.mockito.kotlin.any
import org.mockito.kotlin.times
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.test.context.bean.override.mockito.MockitoBean
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * The conversion queue lives in the database (the ACTIVE status is the queue), so the guarantee
 * "a task is processed exactly once" has to hold across every poller of that queue — a second
 * application instance during a rolling deploy, or the same instance after a restart. This test
 * reproduces the race: two workers poll the same database while the first one is already
 * converting a task; the task must be converted (and delivered) exactly once.
 */
class ConvertSourceFilePeriodicServiceRaceTest : TestDatabase() {

    @MockitoBean
    private lateinit var converterService: ConverterService

    @MockitoBean
    private lateinit var downloadService: FileDownloadService

    @MockitoBean
    private lateinit var mailSendingService: MailSendingService

    @MockitoBean
    private lateinit var eventSender: EventSender

    @MockitoBean
    private lateinit var preprocessingService: ConvertationFilePreprocessingService

    @Autowired
    private lateinit var firstWorker: ConvertSourceFilePeriodicService

    @Autowired
    private lateinit var taskService: ConvertationTaskService

    @Autowired
    private lateinit var taskDao: ConvertationTaskDao

    @Autowired
    private lateinit var userService: UserService

    @Autowired
    private lateinit var queueProperties: ConvertationQueueProperties

    @Test
    fun `processes a task exactly once when a second worker polls during its conversion`() {
        val user = userService.fetchOrCreateUser("race-user", "en")
        taskService.submitTask(user, "https://example.com/race-book.fb2", "race-book.fb2")

        val conversionStarted = CountDownLatch(1)
        val releaseConversion = CountDownLatch(1)
        val conversions = AtomicInteger()
        whenever(converterService.convertAndCollect(any<String>(), any<File>())).thenAnswer {
            conversions.incrementAndGet()
            conversionStarted.countDown()
            releaseConversion.await(30, TimeUnit.SECONDS)
            Either.Left(FatalError("mocked conversion"))
        }
        runBlocking { whenever(downloadService.download(any<String>(), any<String>(), any())).thenReturn(File("book.fb2")) }
        whenever(preprocessingService.preprocess(any())).thenAnswer { it.arguments[0] }

        // the second worker is what a second application instance sees: the same database, its
        // own in-memory state. It must not pick up the task the first worker is converting.
        val secondWorker = ConvertSourceFilePeriodicService(
            downloadService,
            converterService,
            taskService,
            eventSender,
            preprocessingService,
            queueProperties
        )

        try {
            firstWorker.convertSourceFiles()
            assertTrue(
                conversionStarted.await(30, TimeUnit.SECONDS),
                "the first worker did not start the conversion"
            )

            // the task is still ACTIVE in the database: the first conversion is running
            secondWorker.convertSourceFiles()

            releaseConversion.countDown()
            awaitTerminalStatus()

            assertEquals(
                1,
                conversions.get(),
                "the same task was converted more than once: two pollers of the queue " +
                    "processed it in parallel"
            )
            verify(eventSender, times(1)).sendEvent(any<ConvertationFinishedEvent>())
        } finally {
            releaseConversion.countDown()
            secondWorker.destroy()
        }
    }

    private fun awaitTerminalStatus() {
        val deadline = System.currentTimeMillis() + 30_000
        while (System.currentTimeMillis() < deadline) {
            val status = taskDao.findAll().single().status
            if (status != ConvertationTaskStatus.ACTIVE) {
                return
            }
            Thread.sleep(20)
        }
        error("the task did not reach a terminal status within 30s")
    }
}
