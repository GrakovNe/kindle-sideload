package org.grakovne.sideload.kindle.converter.task.service

import arrow.core.Either
import mu.KotlinLogging
import org.grakovne.sideload.kindle.common.maskTelegramToken
import org.grakovne.sideload.kindle.converter.ConvertationError
import org.grakovne.sideload.kindle.converter.task.domain.ConvertationTask
import org.grakovne.sideload.kindle.converter.task.domain.ConvertationTaskStatus
import org.grakovne.sideload.kindle.converter.task.repository.ConvertationTaskDao
import org.grakovne.sideload.kindle.user.reference.domain.User
import org.springframework.stereotype.Service
import java.time.Instant
import java.util.UUID

@Service
class ConvertationTaskService(
    private val repository: ConvertationTaskDao
) {

    fun fetchTasks(from: Instant, to: Instant) = repository.findByCreatedAtGreaterThanAndCreatedAtLessThan(from, to)

    fun updateTask(task: ConvertationTask) = repository
        .also { logger.debug { "Updating periodic task: ${maskTelegramToken(task)}" } }
        .save(task)
        .let { Either.Right(Unit) }

    fun submitTask(
        user: User,
        sourceFileUrl: String,
        fileName: String
    ): Either<ConvertationError, Unit> {
        val entity = ConvertationTask(
            id = UUID.randomUUID(),
            userId = user.id,
            sourceFileUrl = sourceFileUrl,
            createdAt = Instant.now(),
            status = ConvertationTaskStatus.ACTIVE,
            failReason = null,
            fileName = fileName
        )

        return repository
            .also { logger.debug { "Submitting to queue a new one convertation task: ${maskTelegramToken(entity)}" } }
            .save(entity)
            .let { Either.Right(Unit) }
    }

    /**
     * The tasks a worker may pick up: ACTIVE and either unclaimed or claimed by a worker that
     * died ([lockedBefore] is the stale-claim boundary). Workers then claim each task atomically
     * before processing it, so a task is handed to exactly one poller.
     */
    fun fetchTasksForProcessing(lockedBefore: Instant) =
        repository.findByStatusInAndCreatedAtLessThan(
            listOf(ConvertationTaskStatus.ACTIVE),
            Instant.now(),
            lockedBefore
        )

    fun claimTaskForProcessing(taskId: UUID, workerId: String, lockedBefore: Instant): Boolean =
        repository.claimForProcessing(taskId, workerId, lockedBefore)

    fun releaseTask(taskId: UUID) =
        repository.releaseClaim(taskId)

    /**
     * The number of tasks in the queue right now, claimed or not: the worker's poll hides
     * claimed tasks, so "is the queue drained" has to count the ACTIVE rows themselves.
     */
    fun countActiveTasks(): Int = repository.countByStatus(ConvertationTaskStatus.ACTIVE)

    companion object {
        private val logger = KotlinLogging.logger { }
    }
}
