package org.grakovne.sideload.kindle.converter.task.periodic

import arrow.core.Either
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import mu.KotlinLogging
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

    init {
        require(queueProperties.maxConcurrentConversions > 0) {
            "converter.queue.max-concurrent-conversions must be positive, but was ${queueProperties.maxConcurrentConversions}"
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
    // conversions the machine only gets slower, so tasks beyond the cap wait here instead of
    // piling up processes. The permit covers the download and the conversion, but not the
    // notification or the status update, so a configured cap of N really does mean at most
    // N conversions in flight at any moment.
    private val concurrencyLimiter = Semaphore(queueProperties.maxConcurrentConversions)

    // Tasks being processed right now. A task keeps its ACTIVE status until the conversion
    // finishes, so without this guard the next poll would pick the same task up again and
    // convert it twice.
    private val inFlight = ConcurrentHashMap.newKeySet<UUID>()

    @Scheduled(fixedDelay = 100)
    fun convertSourceFiles() {
        logger.trace { "Running periodically task ${this.javaClass.simpleName}" }

        taskService
            .fetchTasksForProcessing()
            .filter { inFlight.add(it.id) }
            .forEach { task -> dispatch(task) }
    }

    private fun dispatch(task: ConvertationTask) {
        scope.launch {
            try {
                // only the download+conversion holds the permit: the Telegram delivery
                // (notifyUser, a multi-MB upload) and the status update are not fbc work and
                // must not consume a concurrency slot
                val result = concurrencyLimiter.withPermit { processTask(task) }
                notifyUser(task, result)
                updateStatus(task, result)
            } catch (exception: CancellationException) {
                throw exception
            } catch (exception: Exception) {
                // The task keeps its ACTIVE status and the next poll retries it, like a failed
                // batch used to be retried as a whole; now only this task is affected.
                // Known inherited limitation: a task that fails persistently (e.g. the
                // notification keeps throwing) is retried forever, once per attempt cycle —
                // an attempt counter with a FAILED terminal state would need a schema change
                // and is out of scope here.
                logger.error("Failed to process the convertation task: ${maskTelegramToken(exception)}", exception)
            } finally {
                inFlight.remove(task.id)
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
        downloadService
            .download(task.sourceFileUrl, fileName = task.fileName)
            ?.let { converterService.convertAndCollect(task.userId, it) }
            ?: Either.Left(UnableFetchFile)
    } catch (ex: CancellationException) {
        // a cancellation (e.g. the scope being cancelled on shutdown, surfacing inside the
        // download retries) is not a conversion failure: the task must keep its ACTIVE status
        // and be retried after the restart, not be marked FAILED with a bogus fatal error
        throw ex
    } catch (ex: Exception) {
        logger.error("Fatal error occurred while file convert task: ${maskTelegramToken(ex)}")
        Either.Left(FatalError(maskTelegramToken(ex.stackTraceToString())))
    }

    companion object {
        private val logger = KotlinLogging.logger { }
    }

    // Cancels the scope on shutdown: coroutines waiting at suspension points stop instead of
    // touching beans Spring is already destroying. Cancellation is cooperative — see the
    // comment on the scope for what happens to a conversion blocked on the fbc process.
    override fun destroy() {
        scope.cancel()
    }
}
