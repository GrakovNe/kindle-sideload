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
    private val preprocessingService: ConvertationFilePreprocessingService,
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

    // cancellation is cooperative: a blocked conversion finishes and is picked up after restart
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val concurrencyLimiter = Semaphore(queueProperties.maxConcurrentConversions)

    private val workerId: String = UUID.randomUUID().toString()

    private val transientFailuresWarned = ConcurrentHashMap.newKeySet<UUID>()

    private val nextDownloadRetryAt = ConcurrentHashMap<UUID, Instant>()

    @Scheduled(fixedDelay = 100)
    fun convertSourceFiles() {
        logger.trace { "Running periodically task ${this.javaClass.simpleName}" }

        if (concurrencyLimiter.availablePermits == 0) return

        val now = Instant.now()
        val staleBefore = now.minus(STALE_LOCK_AGE)

        for (task in taskService.fetchTasksForProcessing(staleBefore)) {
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
                nextDownloadRetryAt[task.id] = Instant.now().plus(downloadRetryBackOff)
                logger.debug { "The task ${task.id} will be retried after a transient download failure" }
            } catch (exception: Exception) {
                logger.error("Failed to process the convertation task: ${maskTelegramToken(exception)}", exception)
            } finally {
                if (!statusPersisted) {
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
        val book = downloadService.download(task.sourceFileUrl, fileName = task.fileName, taskId = task.id)
        val source = preprocessingService.preprocess(book)
        converterService.convertAndCollect(task.userId, source)
    } catch (ex: CancellationException) {
        // a cancellation is not a conversion failure: the task must stay retryable, not FAILED
        throw ex
    } catch (ex: FileDownloadException) {
        if (ex.retryable && task.createdAt.isAfter(Instant.now().minus(downloadRetryMaxAge))) {
            if (transientFailuresWarned.add(task.id)) {
                logger.warn { "Transient download failure on the task ${task.id}, it will be retried: ${ex.message}" }
            }
            throw ex
        }
        if (ex.retryable) {
            logger.warn { "Giving up on the task ${task.id} after repeated transient download failures: ${ex.message}" }
        }
        transientFailuresWarned.remove(task.id)
        Either.Left(UnableFetchFile)
    } catch (ex: ConvertationFileUnpackException) {
        logger.warn { "Unable to unpack the source file of the task ${task.id}: ${ex.reason}" }
        Either.Left(UnableUnpackFile(ex.reason))
    } catch (ex: Exception) {
        logger.error("Fatal error occurred while file convert task: ${maskTelegramToken(ex)}")
        Either.Left(FatalError(maskTelegramToken(ex.stackTraceToString())))
    }

    companion object {
        private val logger = KotlinLogging.logger { }

        // the CliRunner kills the fbc run after 10 minutes, so legitimate processing fits here
        private val STALE_LOCK_AGE: Duration = Duration.ofMinutes(15)
    }

    override fun destroy() {
        scope.cancel()
    }
}
