package org.grakovne.sideload.kindle.stk.email.task.service

import arrow.core.Either
import org.grakovne.sideload.kindle.stk.email.task.domain.DailyLimitExhausted
import org.grakovne.sideload.kindle.stk.email.task.domain.TransferEmailError
import org.grakovne.sideload.kindle.stk.email.task.domain.TransferEmailTask
import org.grakovne.sideload.kindle.stk.email.task.domain.TransferEmailTaskStatus
import org.grakovne.sideload.kindle.stk.email.task.repository.TransferEmailTaskDao
import org.grakovne.sideload.kindle.telegram.ConfigurationProperties
import org.springframework.stereotype.Service
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneOffset
import java.util.UUID

@Service
class TransferEmailTaskService(
    private val repository: TransferEmailTaskDao,
    private val configurationProperties: ConfigurationProperties
) {

    fun updateTask(task: TransferEmailTask) = repository
        .save(task)
        .let { Either.Right(Unit) }

    fun submitTask(
        userId: String,
        environmentId: String,
        chatId: String? = null,
    ): Either<TransferEmailError, Unit> {
        val entity = TransferEmailTask(
            id = UUID.randomUUID(),
            userId = userId,
            environmentId = environmentId,
            createdAt = Instant.now(),
            status = TransferEmailTaskStatus.ACTIVE,
            failReason = null,
            chatId = chatId,
        )

        val today = LocalDate.now(ZoneOffset.UTC)
        val userTodayTasks = findByUserAndDate(userId, today).size
        val limit = configurationProperties.userStkDailyLimit

        if (userTodayTasks >= limit) {
            return Either.Left(
                DailyLimitExhausted(
                    limit = limit,
                    resetAt = today.plusDays(1).atStartOfDay(ZoneOffset.UTC).toInstant()
                )
            )
        }

        return repository
            .save(entity)
            .let { Either.Right(Unit) }
    }

    fun fetchLatestForProcessing(): TransferEmailTask? =
        repository
            .findByStatusInAndCreatedAtLessThan(listOf(TransferEmailTaskStatus.ACTIVE), Instant.now())
            .firstOrNull()

    private fun findByUserAndDate(
        userId: String,
        date: LocalDate
    ): List<TransferEmailTask> {
        val startOfDay = date.atStartOfDay(ZoneOffset.UTC).toInstant()
        val endOfDay = date.plusDays(1).atStartOfDay(ZoneOffset.UTC).toInstant()

        return repository.findByUserIdAndCreatedAtBetween(userId, startOfDay, endOfDay)
    }
}
