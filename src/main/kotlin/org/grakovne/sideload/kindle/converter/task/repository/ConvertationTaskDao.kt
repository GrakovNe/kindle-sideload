package org.grakovne.sideload.kindle.converter.task.repository

import org.grakovne.sideload.kindle.converter.task.domain.ConvertationTask
import org.grakovne.sideload.kindle.converter.task.domain.ConvertationTaskStatus
import org.grakovne.sideload.kindle.generated.tables.ConvertationTask.Companion.CONVERTATION_TASK
import org.grakovne.sideload.kindle.generated.tables.records.ConvertationTaskRecord
import org.jooq.DSLContext
import org.springframework.stereotype.Repository
import java.time.Instant
import java.time.LocalDateTime
import java.time.ZoneOffset
import java.util.UUID

@Repository
class ConvertationTaskDao(
    private val dsl: DSLContext
) {

    fun save(task: ConvertationTask): ConvertationTask {
        dsl.insertInto(CONVERTATION_TASK)
            .set(CONVERTATION_TASK.ID, task.id)
            .set(CONVERTATION_TASK.USER_ID, task.userId)
            .set(CONVERTATION_TASK.SOURCE_FILE_URL, task.sourceFileUrl)
            .set(CONVERTATION_TASK.CREATED_AT, toDb(task.createdAt))
            .set(CONVERTATION_TASK.FAIL_REASON, task.failReason)
            .set(CONVERTATION_TASK.STATUS, task.status.name)
            .set(CONVERTATION_TASK.FILE_NAME, task.fileName)
            .onConflict(CONVERTATION_TASK.ID)
            .doUpdate()
            .set(CONVERTATION_TASK.USER_ID, task.userId)
            .set(CONVERTATION_TASK.SOURCE_FILE_URL, task.sourceFileUrl)
            .set(CONVERTATION_TASK.CREATED_AT, toDb(task.createdAt))
            .set(CONVERTATION_TASK.FAIL_REASON, task.failReason)
            .set(CONVERTATION_TASK.STATUS, task.status.name)
            .set(CONVERTATION_TASK.FILE_NAME, task.fileName)
            .execute()
        return task
    }

    fun findByCreatedAtGreaterThanAndCreatedAtLessThan(
        from: Instant,
        to: Instant
    ): List<ConvertationTask> {
        return dsl.selectFrom(CONVERTATION_TASK)
            .where(CONVERTATION_TASK.CREATED_AT.gt(toDb(from)))
            .and(CONVERTATION_TASK.CREATED_AT.lt(toDb(to)))
            .fetch()
            .map { it.toDomain() }
    }

    fun findByStatusInAndCreatedAtLessThan(
        status: List<ConvertationTaskStatus>,
        lastModifiedAt: Instant,
        lockedBefore: Instant
    ): List<ConvertationTask> {
        return dsl.selectFrom(CONVERTATION_TASK)
            .where(CONVERTATION_TASK.STATUS.`in`(status.map { it.name }))
            .and(CONVERTATION_TASK.CREATED_AT.lt(toDb(lastModifiedAt)))
            // tasks claimed by a live worker are hidden; a claim older than lockedBefore
            // belongs to a dead worker and is visible again (its task is stuck otherwise)
            .and(CONVERTATION_TASK.LOCKED_AT.isNull.or(CONVERTATION_TASK.LOCKED_AT.lt(toDb(lockedBefore))))
            // oldest first: a poll claims only as many tasks as there are free slots, so the
            // order decides who goes next — without it a task could be passed over indefinitely
            .orderBy(CONVERTATION_TASK.CREATED_AT.asc())
            .fetch()
            .map { it.toDomain() }
    }

    /**
     * Atomically claims the task for [workerId]: a conditional UPDATE that succeeds only while
     * the task is still ACTIVE and unclaimed (or its claim is stale, older than [lockedBefore]).
     * Of several pollers racing for the same task exactly one gets `true`, so the queue hands
     * every task to a single worker even when several application instances poll it.
     */
    fun claimForProcessing(taskId: UUID, workerId: String, lockedBefore: Instant): Boolean =
        dsl.update(CONVERTATION_TASK)
            .set(CONVERTATION_TASK.LOCKED_BY, workerId)
            .set(CONVERTATION_TASK.LOCKED_AT, toDb(Instant.now()))
            .where(
                CONVERTATION_TASK.ID.eq(taskId)
                    .and(CONVERTATION_TASK.STATUS.eq(ConvertationTaskStatus.ACTIVE.name))
                    .and(
                        CONVERTATION_TASK.LOCKED_AT.isNull
                            .or(CONVERTATION_TASK.LOCKED_AT.lt(toDb(lockedBefore)))
                    )
            )
            .execute() == 1

    /**
     * Gives a claim back without touching the task: only while the task is still ACTIVE, so a
     * task whose processing already finished keeps its terminal status. Used when a worker
     * abandons a task (crash of the coroutine, shutdown) so the next poll retries it right away
     * instead of waiting for the stale claim to expire.
     */
    fun releaseClaim(taskId: UUID): Int =
        dsl.update(CONVERTATION_TASK)
            .setNull(CONVERTATION_TASK.LOCKED_BY)
            .setNull(CONVERTATION_TASK.LOCKED_AT)
            .where(
                CONVERTATION_TASK.ID.eq(taskId)
                    .and(CONVERTATION_TASK.STATUS.eq(ConvertationTaskStatus.ACTIVE.name))
            )
            .execute()

    fun findByStatusAndCreatedAtGreaterThanAndCreatedAtLessThan(
        status: ConvertationTaskStatus,
        from: Instant,
        to: Instant
    ): List<ConvertationTask> {
        return dsl.selectFrom(CONVERTATION_TASK)
            .where(CONVERTATION_TASK.STATUS.eq(status.name))
            .and(CONVERTATION_TASK.CREATED_AT.gt(toDb(from)))
            .and(CONVERTATION_TASK.CREATED_AT.lt(toDb(to)))
            .fetch()
            .map { it.toDomain() }
    }

    fun saveAll(tasks: List<ConvertationTask>) = tasks.forEach { save(it) }

    fun findAll(): List<ConvertationTask> =
        dsl.selectFrom(CONVERTATION_TASK).fetch().map { it.toDomain() }

    fun countByStatus(status: ConvertationTaskStatus): Int =
        dsl.fetchCount(CONVERTATION_TASK, CONVERTATION_TASK.STATUS.eq(status.name))

    fun deleteAll() = dsl.deleteFrom(CONVERTATION_TASK).execute()

    private fun toDb(instant: Instant): LocalDateTime =
        LocalDateTime.ofInstant(instant, ZoneOffset.UTC)

    private fun fromDb(localDateTime: LocalDateTime): Instant =
        localDateTime.toInstant(ZoneOffset.UTC)

    private fun ConvertationTaskRecord.toDomain(): ConvertationTask =
        ConvertationTask(
            id = id!!,
            userId = userId!!,
            sourceFileUrl = sourceFileUrl!!,
            createdAt = fromDb(createdAt!!),
            failReason = failReason,
            status = ConvertationTaskStatus.valueOf(status!!),
            fileName = fileName
        )
}
