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

    // conversions run here so the scheduler is never held by a wedged fbc process; shutdown
    // cancellation is cooperative — a conversion blocked on fbc finishes, its task stays
    // ACTIVE and is picked up again after the restart
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    // the permit covers the download and the conversion, not the delivery or the status
    // update, so a cap of N really means at most N conversions in flight
    private val concurrencyLimiter = Semaphore(queueProperties.maxConcurrentConversions)

    private val workerId: String = UUID.randomUUID().toString()

    // WARN-once per task: a failing task is retried every poll cycle and every WARN is
    // forwarded to the superusers; a restart may warn again, persisting this is not worth it
    private val transientFailuresWarned = ConcurrentHashMap.newKeySet<UUID>()

    private val nextDownloadRetryAt = ConcurrentHashMap<UUID, Instant>()

    @Scheduled(fixedDelay = 100)
    fun convertSourceFiles() {
        logger.trace { "Running periodically task ${this.javaClass.simpleName}" }

        // claiming without a free permit would start the claim's clock while the task only
        // waits, and a stale claim under a live worker risks processing the task twice
        if (concurrencyLimiter.availablePermits == 0) return

        val now = Instant.now()
        val staleBefore = now.minus(STALE_LOCK_AGE)

        for (task in taskService.fetchTasksForProcessing(staleBefore)) {
            // the list is oldest-first: a just-failed task would otherwise be claimed ahead
            // of the healthy tasks behind it, every cycle
            val retryAt = nextDownloadRetryAt[task.id]
            if (retryAt != null && retryAt.isAfter(now)) continue

            if (!concurrencyLimiter.tryAcquire()) return

            val claimed = try {
                taskService.claimTaskForProcessing(task.id, workerId, staleBefore)
            } catch (exception: Exception) {
                concurrencyLimiter.release()
                throw exception
            }

            if (claimed) dispatch(task) else concurrencyLimiter.release()
        }
    }

    private fun dispatch(task: ConvertationTask) {
        scope.launch {
            var statusPersisted = false
            try {
                // only the download+conversion holds the permit: the Telegram delivery
                // (a multi-MB upload) and the status update must not consume a slot
                val result = try {
                    processTask(task)
                } finally {
                    concurrencyLimiter.release()
                }
                nextDownloadRetryAt.remove(task.id)
                transientFailuresWarned.remove(task.id)
                notifyUser(task, result)
                updateStatus(task, result)
                statusPersisted = true
            } catch (exception: CancellationException) {
                throw exception
            } catch (exception: FileDownloadException) {
                // only the retriable, still-in-window case reaches here: processTask maps
                // both terminal cases to UnableFetchFile
                nextDownloadRetryAt[task.id] = Instant.now().plus(downloadRetryBackOff)
                logger.debug { "The task ${task.id} will be retried after a transient download failure" }
            } catch (exception: Exception) {
                // the task keeps ACTIVE and the next poll retries it. Known inherited
                // limitation: a task failing for other reasons is retried forever; a
                // terminal counter would need a schema change
                logger.error("Failed to process the convertation task: ${maskTelegramToken(exception)}", exception)
            } finally {
                if (!statusPersisted) {
                    // give the claim back so the next poll retries the still-ACTIVE task
                    // right away; the DB may already be shutting down, stale claim is the
                    // fallback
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
        // a cancellation is not a conversion failure: the task must stay retryable, not FAILED
        throw ex
    } catch (ex: FileDownloadException) {
        if (ex.retryable && task.createdAt.isAfter(Instant.now().minus(downloadRetryMaxAge))) {
            // a transient failure must not burn the book; WARN once per task, the retry loop
            // runs every poll cycle
            if (transientFailuresWarned.add(task.id)) {
                logger.warn { "Transient download failure on the task ${task.id}, it will be retried: ${ex.message}" }
            }
            throw ex
        }
        // a request rejected by the server itself, or a transient failure that outlived the
        // retry window: terminal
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

        // must outlive the longest legitimate processing: download retries plus the fbc run,
        // which the CliRunner kills after 10 minutes
        private val STALE_LOCK_AGE: Duration = Duration.ofMinutes(15)
    }

    override fun destroy() {
        scope.cancel()
    }
}
