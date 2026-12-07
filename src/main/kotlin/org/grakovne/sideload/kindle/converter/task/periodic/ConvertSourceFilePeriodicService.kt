package org.grakovne.sideload.kindle.converter.task.periodic

import arrow.core.Either
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import mu.KotlinLogging
import org.grakovne.sideload.kindle.common.FileDownloadException
import org.grakovne.sideload.kindle.common.FileDownloadService
import org.grakovne.sideload.kindle.common.maskTelegramToken
import org.grakovne.sideload.kindle.converter.ConversionResult
import org.grakovne.sideload.kindle.converter.ConvertationError
import org.grakovne.sideload.kindle.converter.ConverterService
import org.grakovne.sideload.kindle.converter.FatalError
import org.grakovne.sideload.kindle.converter.UnableFetchFile
import org.grakovne.sideload.kindle.converter.task.configuration.ConvertationQueueProperties
import org.grakovne.sideload.kindle.converter.task.domain.ConvertationTask
import org.grakovne.sideload.kindle.converter.task.domain.ConvertationTaskStatus
import org.grakovne.sideload.kindle.converter.task.service.ConvertationTaskService
import org.grakovne.sideload.kindle.events.core.EventSender
import org.grakovne.sideload.kindle.events.internal.ConvertationFinishedEvent
import org.grakovne.sideload.kindle.events.internal.ConvertationFinishedStatus
import org.springframework.beans.factory.DisposableBean
import org.springframework.scheduling.annotation.Scheduled
import org.springframework.stereotype.Service
import java.time.Duration
import java.time.Instant
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import kotlin.coroutines.cancellation.CancellationException

@Service
class ConvertSourceFilePeriodicService(
    private val downloadService: FileDownloadService,
    private val converterService: ConverterService,
    private val taskService: ConvertationTaskService,
    private val eventSender: EventSender,
    queueProperties: ConvertationQueueProperties
) : DisposableBean {

    private val downloadRetryMaxAge: Duration = queueProperties.downloadRetryMaxAge
    private val downloadRetryBackOff: Duration = queueProperties.downloadRetryBackOff

    init {
        require(queueProperties.maxConcurrentConversions > 0) {
            "converter.queue.max-concurrent-conversions must be positive, but was ${queueProperties.maxConcurrentConversions}"
        }
        require(!downloadRetryMaxAge.isNegative && !downloadRetryMaxAge.isZero) {
            "converter.queue.download-retry-max-age must be positive, but was $downloadRetryMaxAge"
        }
        require(!downloadRetryBackOff.isNegative && !downloadRetryBackOff.isZero) {
            "converter.queue.download-retry-back-off must be positive, but was $downloadRetryBackOff"
        }
    }

    // The scheduled method only fetches and dispatches; the conversions themselves run on this
    // scope. The old runBlocking batch held the scheduler until every task of the batch
    // finished, so new tasks were not picked up at all while any conversion was running (a
    // wedged process, killed only by the 10-minute CliRunner timeout, stalled the whole queue
    // for those minutes).
    //
    // On shutdown the scope is cancelled, which stops coroutines waiting at suspension points
    // (the semaphore, the download retries) from touching beans Spring is already destroying.
    // The cancellation is cooperative: a conversion blocked inside the fbc process wait is not
    // interrupted — it finishes (or hits the CLI timeout) and then the coroutine ends without
    // notifying anybody; its task keeps the ACTIVE status and is picked up again after the
    // restart.
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    // fbc is single-threaded and needs 150-230 MB of RSS; past a handful of concurrent
    // conversions the machine only gets slower, so tasks beyond the cap stay unclaimed in the
    // database queue instead of piling up processes (the poll claims only with a free permit). The permit covers the download and the conversion, but not the
    // notification or the status update, so a configured cap of N really does mean at most
    // N conversions in flight at any moment.
    private val concurrencyLimiter = Semaphore(queueProperties.maxConcurrentConversions)

    // The identity of this instance in the queue: written to convertation_task.locked_by on
    // every claim, so the row itself shows who is processing the task.
    private val workerId: String = UUID.randomUUID().toString()

    // The tasks whose transient download failure was already reported at WARN. A failing task
    // is retried every poll cycle, and the log appender forwards every WARN to the superusers:
    // one WARN per task per process lifetime is the signal, repeating it would spam them. A
    // restart may warn again — persisting this would not be worth it. One UUID per book that
    // ever hit a transient failure: negligible next to the queue itself.
    private val transientFailuresWarned = ConcurrentHashMap.newKeySet<UUID>()

    // When each task that just failed a transient download may be claimed again. An entry
    // exists only while the task is pacing; it is removed as soon as the task reaches a
    // result (a successful conversion or a terminal failure).
    private val nextDownloadRetryAt = ConcurrentHashMap<UUID, Instant>()

    @Scheduled(fixedDelay = 100)
    fun convertSourceFiles() {
        logger.trace { "Running periodically task ${this.javaClass.simpleName}" }

        // No free slot: claiming now would start the claim's clock while the task only waits
        // for a permit, and a long wait would let the claim go stale under a live worker.
        if (concurrencyLimiter.availablePermits == 0) return

        val now = Instant.now()
        val staleBefore = now.minus(STALE_LOCK_AGE)

        for (task in taskService.fetchTasksForProcessing(staleBefore)) {
            // A task in its download-retry backoff stays unclaimed: the list is oldest-first,
            // so claiming a just-failed task again would put it ahead of the healthy tasks
            // behind it, and a group of failing tasks would hold every slot until the retry
            // window burns them out
            val retryAt = nextDownloadRetryAt[task.id]
            if (retryAt != null && retryAt.isAfter(now)) continue

            // A task is claimed only with a permit already in hand, so locked_at marks the start
            // of the actual processing and STALE_LOCK_AGE bounds the processing, not the time
            // spent waiting in the queue. Tasks beyond the free slots stay unclaimed in the
            // database (the queue) and are taken by a later poll or by another instance.
            if (!concurrencyLimiter.tryAcquire()) return

            // The claim is an atomic UPDATE in the database — the place the queue actually
            // lives. Of several pollers (a second instance during a rolling deploy, this
            // one after a restart) exactly one wins each task, so a book is never
            // converted or delivered twice; a task that stays claimed only while its
            // worker is alive is retried once the claim goes stale.
            val claimed = try {
                taskService.claimTaskForProcessing(task.id, workerId, staleBefore)
            } catch (exception: Exception) {
                concurrencyLimiter.release()
                throw exception
            }

            if (claimed) dispatch(task) else concurrencyLimiter.release()
        }
    }

    // Called with a permit already acquired by the poll; the coroutine owns it from here on.
    private fun dispatch(task: ConvertationTask) {
        scope.launch {
            var statusPersisted = false
            try {
                // only the download+conversion holds the permit: the Telegram delivery
                // (notifyUser, a multi-MB upload) and the status update are not fbc work and
                // must not consume a concurrency slot
                val result = try {
                    processTask(task)
                } finally {
                    concurrencyLimiter.release()
                }
                // the task reached a result: it leaves the retry loop, so it no longer needs
                // a backoff or a warn-once state
                nextDownloadRetryAt.remove(task.id)
                transientFailuresWarned.remove(task.id)
                notifyUser(task, result)
                updateStatus(task, result)
                statusPersisted = true
            } catch (exception: CancellationException) {
                throw exception
            } catch (exception: FileDownloadException) {
                // Only the retriable, still-in-window case comes through here: processTask
                // maps both terminal cases (a rejected request, an exhausted retry window)
                // to UnableFetchFile. The task keeps its ACTIVE status, paced by the backoff
                // so it does not take a slot from the healthy tasks behind it; processTask
                // reported the first failure of this task at WARN already, the per-cycle
                // decision stays at DEBUG
                nextDownloadRetryAt[task.id] = Instant.now().plus(downloadRetryBackOff)
                logger.debug { "The task ${task.id} will be retried after a transient download failure" }
            } catch (exception: Exception) {
                // The task keeps its ACTIVE status and the next poll retries it, like a failed
                // batch used to be retried as a whole; now only this task is affected.
                // Known inherited limitation: a task that fails persistently (e.g. the
                // notification keeps throwing) is retried forever, once per attempt cycle —
                // an attempt counter with a FAILED terminal state would need a schema change
                // and is out of scope here.
                logger.error("Failed to process the convertation task: ${maskTelegramToken(exception)}", exception)
            } finally {
                if (!statusPersisted) {
                    // The task is still ACTIVE in the database: give the claim back so the
                    // next poll retries it right away instead of waiting for the stale claim
                    // to expire. The database may already be shutting down — the failure is
                    // not worth a second exception; the stale claim is the fallback.
                    runCatching { taskService.releaseTask(task.id) }
                        .onFailure { logger.warn("Could not release the claim of the task ${task.id}", it) }
                }
            }
        }
    }

    private fun updateStatus(task: ConvertationTask, result: Either<ConvertationError, ConversionResult>) {
        val entity = when (result) {
            is Either.Left -> task.copy(status = ConvertationTaskStatus.FAILED, failReason = result.toString())
            is Either.Right -> task.copy(status = ConvertationTaskStatus.SUCCESS)
        }

        taskService.updateTask(entity)
    }

    private fun notifyUser(task: ConvertationTask, result: Either<ConvertationError, ConversionResult>) {
        val event = result
            .fold(
                ifLeft = { it: ConvertationError ->
                    ConvertationFinishedEvent(
                        userId = task.userId,
                        status = ConvertationFinishedStatus.FAILED,
                        log = if (it is FatalError) "Fatal Error occurred on file processing. " else it.details ?: "",
                        output = emptyList(),
                        environmentId = it.environmentId,
                        failureReason = it
                    )
                },
                ifRight = {
                    ConvertationFinishedEvent(
                        userId = task.userId,
                        status = ConvertationFinishedStatus.SUCCESS,
                        log = it.log,
                        output = it.output,
                        environmentId = it.environmentId
                    )
                }
            )

        eventSender.sendEvent(event)
    }

    private suspend fun processTask(task: ConvertationTask): Either<ConvertationError, ConversionResult> = try {
        converterService.convertAndCollect(
            task.userId,
            downloadService.download(task.sourceFileUrl, fileName = task.fileName)
        )
    } catch (ex: CancellationException) {
        // a cancellation (e.g. the scope being cancelled on shutdown, surfacing inside the
        // download retries) is not a conversion failure: the task must keep its ACTIVE status
        // and be retried after the restart, not be marked FAILED with a bogus fatal error
        throw ex
    } catch (ex: FileDownloadException) {
        if (ex.retryable && task.createdAt.isAfter(Instant.now().minus(downloadRetryMaxAge))) {
            // A transient failure (the Telegram edge dropped the connection, a timeout) must
            // not burn the book: rethrow it, the claim is given back and the next poll
            // retries the task. The WARN goes once per task — the retry loop runs every poll
            // cycle and would otherwise forward a WARN storm to the superusers
            if (transientFailuresWarned.add(task.id)) {
                logger.warn { "Transient download failure on the task ${task.id}, it will be retried: ${ex.message}" }
            }
            throw ex
        }
        // A rejection of the request itself (a 404 for an expired file link), or a transient
        // failure that outlived the retry window: final — FAILED and the user is notified of
        // the failure, instead of a task that keeps failing being retried forever
        if (ex.retryable) {
            logger.warn { "Giving up on the task ${task.id} after repeated transient download failures: ${ex.message}" }
        }
        transientFailuresWarned.remove(task.id)
        Either.Left(UnableFetchFile)
    } catch (ex: Exception) {
        logger.error("Fatal error occurred while file convert task: ${maskTelegramToken(ex)}")
        Either.Left(FatalError(maskTelegramToken(ex.stackTraceToString())))
    }

    companion object {
        private val logger = KotlinLogging.logger { }

        // A claim must outlive the longest legitimate processing of a task: the download
        // (three attempts with a sub-second to ~1s backoff between them) plus the single fbc
        // run, which the CliRunner kills after 10 minutes. A claim older than this belongs to
        // a worker that died mid-conversion, and its task becomes claimable again instead of
        // staying stuck.
        private val STALE_LOCK_AGE: Duration = Duration.ofMinutes(15)
    }

    // Cancels the scope on shutdown: coroutines waiting at suspension points stop instead of
    // touching beans Spring is already destroying. Cancellation is cooperative — see the
    // comment on the scope for what happens to a conversion blocked on the fbc process.
    override fun destroy() {
        scope.cancel()
    }
}
