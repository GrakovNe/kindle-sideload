package org.grakovne.sideload.kindle.benchmark

import com.pengrad.telegrambot.TelegramBot
import com.pengrad.telegrambot.request.SendDocument
import com.pengrad.telegrambot.request.SendMessage
import com.pengrad.telegrambot.response.SendResponse
import kotlinx.coroutines.runBlocking
import mu.KotlinLogging
import org.grakovne.sideload.kindle.KindleSideloadApplication
import org.grakovne.sideload.kindle.NoOpScheduling
import org.grakovne.sideload.kindle.common.FileDownloadService
import org.grakovne.sideload.kindle.common.mail.MailSendingService
import org.grakovne.sideload.kindle.converter.task.domain.ConvertationTask
import org.grakovne.sideload.kindle.converter.task.domain.ConvertationTaskStatus
import org.grakovne.sideload.kindle.converter.task.periodic.ConvertSourceFilePeriodicService
import org.grakovne.sideload.kindle.converter.task.repository.ConvertationTaskDao
import org.grakovne.sideload.kindle.converter.task.service.ConvertationTaskService
import org.grakovne.sideload.kindle.user.common.OutputFormat
import org.grakovne.sideload.kindle.user.preferences.service.UserPreferencesService
import org.grakovne.sideload.kindle.user.reference.service.UserService
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledIfSystemProperty
import org.mockito.kotlin.any
import org.mockito.kotlin.mock
import org.mockito.kotlin.whenever
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.test.context.bean.override.mockito.MockitoBean
import java.io.File
import java.time.Duration
import java.time.Instant
import java.util.Collections
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * The conversion acceptance benchmark: measures the user-facing critical path — from the moment
 * the task is submitted (the user's "convert this book") to the moment the bot sends the converted
 * file and reports back — through the real pipeline: the real queue in PostgreSQL, the real
 * periodic worker, the real environment deployment (including the bundled default configuration),
 * the real fbc binary and the real event bus. Only the outside world is mocked: Telegram (the
 * outgoing requests are captured with their timestamps), the book download (the sample book is
 * served from a local directory) and SMTP.
 *
 * Run it explicitly on each branch/worktree to compare the arms:
 *
 * ```
 * ./gradlew test --tests "*ConversionAcceptanceBenchmarkTest" -Dbenchmark.enabled=true -Dbenchmark.arm=new
 * ```
 *
 * Prerequisites (the benchmark does not fetch anything itself — the binary auto-updater is
 * parked by NoOpScheduling):
 * - the fbc binary must already be at `<benchmark.runtimeDir>/fb2_converter/fbc` (copy it from
 *   a machine where the app downloaded it, or run the app once);
 * - the sample books must be in `<benchmark.books.dir>` (test-book.fb2, big-text.fb2,
 *   album.fb2, dirty.fb2).
 *
 * Both paths can be overridden from the Gradle command line with -Dbenchmark.runtimeDir=... and
 * -Dbenchmark.books.dir=... (build.gradle.kts forwards them into the test JVM).
 *
 * The results land in `build/benchmark-results-<arm>.txt`. Everything the benchmark creates
 * (the temporary environments, the user configurations) stays outside the repository under the
 * `benchmark.runtimeDir` system property (default /tmp/opencode/bench-runtime); the sample
 * books come from `benchmark.books.dir` (default /tmp/opencode/fb2cng-research/bench).
 *
 * The critical path endpoint is the last captured bot request for the conversion (the converted
 * file plus the report message); the task status flip is recorded alongside as a cross-check.
 * The Telegram download/upload network time is identical in both arms and is modelled separately
 * in the report from the recorded output sizes.
 */
@EnabledIfSystemProperty(named = "benchmark.enabled", matches = "true")
@SpringBootTest(
    classes = [KindleSideloadApplication::class, NoOpScheduling::class],
    properties = [
        "converter.binary.binaryPersistencePath=\${benchmark.runtimeDir:/tmp/opencode/bench-runtime}/fb2_converter",
        "environment.temporaryFolder=\${benchmark.runtimeDir:/tmp/opencode/bench-runtime}/temporary_user_environments",
        "user.converter.configuration.path=\${benchmark.runtimeDir:/tmp/opencode/bench-runtime}/user_configurations"
    ]
)
class ConversionAcceptanceBenchmarkTest {

    @MockitoBean
    private lateinit var bot: TelegramBot

    @MockitoBean
    private lateinit var downloadService: FileDownloadService

    @MockitoBean
    private lateinit var mailSendingService: MailSendingService

    @Autowired
    private lateinit var convertSourceFilePeriodicService: ConvertSourceFilePeriodicService

    @Autowired
    private lateinit var taskService: ConvertationTaskService

    @Autowired
    private lateinit var userService: UserService

    @Autowired
    private lateinit var userPreferencesService: UserPreferencesService

    @Autowired
    private lateinit var convertationTaskRepository: ConvertationTaskDao

    private data class Sample(val key: String, val fileName: String)

    private data class BotRequest(val kind: String, val at: Instant, val detail: String, val sizeBytes: Long)

    private val botRequests = Collections.synchronizedList(mutableListOf<BotRequest>())

    private val samples = listOf(
        Sample("test-book", "test-book.fb2"),
        Sample("big-text", "big-text.fb2"),
        Sample("album", "album.fb2"),
        Sample("dirty", "dirty.fb2")
    )

    private val formats = listOf(OutputFormat.EPUB, OutputFormat.AZW3)

    private var userCounter = 900_000

    @Test
    fun `measure the conversion critical path`() {
        val arm = System.getProperty("benchmark.arm") ?: "unknown"
        val booksDir = File(System.getProperty("benchmark.books.dir") ?: "/tmp/opencode/fb2cng-research/bench")
        val results = StringBuilder()

        val processors = Runtime.getRuntime().availableProcessors()
        val maxHeapMiB = Runtime.getRuntime().maxMemory() / 1024 / 1024
        results.appendLine("# arm=$arm")
        results.appendLine("# machine: $processors logical processors, $maxHeapMiB MiB max heap")
        results.appendLine("# books: ${samples.joinToString { it.fileName }} from ${booksDir.absolutePath}")
        results.appendLine("# columns: scenario;sample;format;run;status;critical_path_ms;last_bot_request_ms;output_bytes")

        // the @Scheduled worker is parked in tests; drive it with the same fixedDelay semantics
        // (the next poll runs 100 ms after the previous one finished, exactly like the real scheduler)
        val driver = Executors.newSingleThreadScheduledExecutor { runnable ->
            Thread(runnable, "benchmark-worker-driver").apply { isDaemon = true }
        }
        driver.scheduleWithFixedDelay(
            {
                runCatching { convertSourceFilePeriodicService.convertSourceFiles() }
                    .onFailure { error -> logger.error("the worker poll failed", error) }
            },
            0,
            100,
            TimeUnit.MILLISECONDS
        )

        try {
            mockTelegram()
            mockDownload(booksDir)

            warmUp()
            soloScenarios(results)
            lateArrivalScenario(results)
        } finally {
            driver.shutdownNow()
        }

        val file = File("build/benchmark-results-$arm.txt")
        file.writeText(results.toString())
        println(results)
        println("benchmark results written to ${file.absolutePath}")
    }

    // ------------------------------------------------------------------ scenarios

    private fun warmUp() {
        // one discarded conversion per book and format: warms the JVM, the OS page cache, the
        // converter binary and the configuration deployment before anything is measured
        samples.forEach { sample ->
            formats.forEach { format ->
                val result = soloRun(sample, format)
                require(result.status == ConvertationTaskStatus.SUCCESS) {
                    "the warm-up conversion of ${sample.fileName} to $format failed: ${result.failReason}"
                }
            }
        }
    }

    private fun soloScenarios(results: StringBuilder) {
        samples.forEach { sample ->
            formats.forEach { format ->
                (1..MEASURED_RUNS).forEach { run ->
                    val result = soloRun(sample, format)
                    val reason = result.failReason?.let { ";$it" } ?: ""
                    results.appendLine(
                        "solo;${sample.key};$format;$run;${result.status};" +
                            "${result.criticalPathMs};${result.lastBotRequestMs};${result.outputBytes}$reason"
                    )
                }
            }
        }
    }

    private fun lateArrivalScenario(results: StringBuilder) {
        // the analysis' head-of-line case: one big book is already converting when four more
        // arrive; the old worker picks the late ones up only after the whole batch finishes,
        // the new one within a poll cycle
        val userId = newUser()
        userPreferencesService.updateOutputFormat(userId, OutputFormat.EPUB)
        botRequests.clear()

        val inFlight = submit(userId, albumSample(), "inflight")
        awaitConversionStarted()

        val late = (1..4).map { submit(userId, bigTextSample(), "late$it") }

        val inFlightFinished = awaitCompleted(inFlight.id)
        results.appendLine(
            "late;album;EPUB;inflight;${inFlight.statusOf()};${millisBetween(inFlight.createdAt, inFlightFinished)};-;-"
        )
        late.forEach { task ->
            val finished = awaitCompleted(task.id)
            val tag = task.fileName.orEmpty().removeSuffix(".fb2").removePrefix("big-text-")
            results.appendLine(
                "late;big-text;EPUB;$tag;${task.statusOf()};${millisBetween(task.createdAt, finished)};-;-"
            )
        }

        botRequests.filter { it.kind == "document" }.forEach {
            results.appendLine("# late document sent: ${it.detail} at +${millisBetween(inFlight.createdAt, it.at)} ms, ${it.sizeBytes} bytes")
        }
    }

    // ------------------------------------------------------------------ runs

    private data class SoloResult(
        val status: ConvertationTaskStatus,
        val criticalPathMs: Long,
        val lastBotRequestMs: Long,
        val outputBytes: Long,
        val failReason: String?
    )

    private fun soloRun(sample: Sample, format: OutputFormat): SoloResult {
        val userId = newUser()
        userPreferencesService.updateOutputFormat(userId, format)
        botRequests.clear()

        val task = submit(userId, sample, "run")
        val finishedAt = awaitCompleted(task.id)
        val documents = botRequests.filter { it.kind == "document" }

        return SoloResult(
            status = task.statusOf(),
            criticalPathMs = millisBetween(task.createdAt, finishedAt),
            lastBotRequestMs = botRequests.maxOfOrNull { it.at }?.let { millisBetween(task.createdAt, it) } ?: -1,
            outputBytes = documents.sumOf { it.sizeBytes },
            failReason = task.failReason?.replace('\n', ' ')?.take(160)
        )
    }

    private fun submit(userId: String, sample: Sample, tag: String): ConvertationTask {
        val fileName = "${sample.key}-$tag.fb2"
        taskService.submitTask(
            userService.fetchUser(userId),
            "https://example.com/benchmark/${sample.key}.fb2",
            fileName
        )
        // the user is unique per run, so this pins down exactly the task just submitted
        // without relying on any ordering of findAll()
        return convertationTaskRepository.findAll().first { it.userId == userId && it.fileName == fileName }
    }

    private fun ConvertationTask.statusOf() =
        convertationTaskRepository.findAll().first { it.id == id }.status

    private fun awaitCompleted(taskId: UUID): Instant {
        val deadline = System.currentTimeMillis() + TASK_TIMEOUT_SECONDS * 1000
        while (System.currentTimeMillis() < deadline) {
            val status = convertationTaskRepository.findAll().first { it.id == taskId }.status
            if (status != ConvertationTaskStatus.ACTIVE) {
                return Instant.now()
            }
            Thread.sleep(5)
        }
        error("the task $taskId did not complete within ${TASK_TIMEOUT_SECONDS}s")
    }

    private fun awaitConversionStarted() {
        // the conversion is in flight once the fbc process of this environment is running;
        // match the absolute path of the benchmark's own binary (not a bare "fbc" substring)
        // and tolerate processes whose command line we are not allowed to read
        val binaryPath = File(
            System.getProperty("benchmark.runtimeDir") ?: "/tmp/opencode/bench-runtime",
            "fb2_converter/fbc"
        ).absolutePath
        val deadline = System.currentTimeMillis() + TASK_TIMEOUT_SECONDS * 1000
        while (System.currentTimeMillis() < deadline) {
            val running = ProcessHandle.allProcesses().use { stream ->
                stream.anyMatch { handle ->
                    runCatching { handle.info().commandLine().orElse("").contains(binaryPath) }
                        .getOrDefault(false)
                }
            }
            if (running) {
                return
            }
            Thread.sleep(20)
        }
        error("no fbc process appeared within ${TASK_TIMEOUT_SECONDS}s")
    }

    private fun millisBetween(from: Instant, to: Instant): Long = Duration.between(from, to).toMillis()

    private fun newUser(): String {
        val userId = (++userCounter).toString()
        userService.fetchOrCreateUser(userId, "en")
        return userId
    }

    private fun albumSample() = samples.first { it.key == "album" }

    private fun bigTextSample() = samples.first { it.key == "big-text" }

    // ------------------------------------------------------------------ mocks

    private fun mockTelegram() {
        val ok: SendResponse = mock()
        whenever(ok.isOk).thenReturn(true)
        whenever(bot.execute(any<SendMessage>())).thenAnswer { invocation ->
            val message = invocation.getArgument<SendMessage>(0)
            botRequests.add(BotRequest("message", Instant.now(), (message.text ?: "").take(80), -1))
            ok
        }
        whenever(bot.execute(any<SendDocument>())).thenAnswer { invocation ->
            val document = invocation.getArgument<SendDocument>(0)
            val file = document.contentFile
            botRequests.add(BotRequest("document", Instant.now(), file?.name ?: "?", file?.length() ?: -1))
            ok
        }
    }

    private fun mockDownload(booksDir: File) {
        runBlocking {
            whenever(downloadService.download(any<String>(), any<String>(), any())).thenAnswer { invocation ->
                val url = invocation.getArgument<String>(0)
                val sample = samples.first { url.contains("/${it.key}.fb2") }
                File(booksDir, sample.fileName)
            }
        }
    }

    companion object {
        private val logger = KotlinLogging.logger {}

        private const val MEASURED_RUNS = 3
        private const val TASK_TIMEOUT_SECONDS = 300L
    }
}


