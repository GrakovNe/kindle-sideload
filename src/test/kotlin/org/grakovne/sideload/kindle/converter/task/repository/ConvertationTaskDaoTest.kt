package org.grakovne.sideload.kindle.converter.task.repository

import org.grakovne.sideload.kindle.TestDatabase
import org.grakovne.sideload.kindle.converter.task.domain.ConvertationTask
import org.grakovne.sideload.kindle.converter.task.domain.ConvertationTaskStatus
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import java.time.Instant
import java.time.LocalDateTime
import java.time.ZoneOffset
import java.util.Collections
import java.util.UUID
import java.util.concurrent.CountDownLatch
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class ConvertationTaskDaoTest : TestDatabase() {

    @Autowired
    lateinit var dao: ConvertationTaskDao

    @Test
    fun `finds tasks created within the given window`() {
        dao.saveAll(
            listOf(
                task(createdAt = Instant.parse("2026-08-01T00:00:00Z")),
                task(createdAt = Instant.parse("2026-08-03T00:00:00Z")),
                task(createdAt = Instant.parse("2026-08-05T00:00:00Z"))
            )
        )

        val found = dao.findByCreatedAtGreaterThanAndCreatedAtLessThan(
            Instant.parse("2026-08-02T00:00:00Z"),
            Instant.parse("2026-08-04T00:00:00Z")
        )

        val createdAt = found.map { it.createdAt }
        assertOnly(listOf(Instant.parse("2026-08-03T00:00:00Z")), createdAt)
    }

    @Test
    fun `finds active tasks created before the given instant`() {
        dao.saveAll(
            listOf(
                task(createdAt = Instant.parse("2026-08-01T00:00:00Z"), status = ConvertationTaskStatus.ACTIVE),
                task(createdAt = Instant.parse("2026-08-02T00:00:00Z"), status = ConvertationTaskStatus.ACTIVE),
                task(createdAt = Instant.parse("2026-08-03T00:00:00Z"), status = ConvertationTaskStatus.SUCCESS),
                task(createdAt = Instant.parse("2026-08-04T00:00:00Z"), status = ConvertationTaskStatus.ACTIVE)
            )
        )

        val found = dao.findByStatusInAndCreatedAtLessThan(
            listOf(ConvertationTaskStatus.ACTIVE),
            Instant.parse("2026-08-04T00:00:00Z"),
            SEE_ALL_LOCKS_OLDER_THAN
        )

        val createdAt = found.map { it.createdAt }
        assertOnly(
            listOf(
                Instant.parse("2026-08-01T00:00:00Z"),
                Instant.parse("2026-08-02T00:00:00Z")
            ),
            createdAt
        )
    }

    @Test
    fun `finds nothing when there are no matching tasks`() {
        dao.save(task(createdAt = Instant.parse("2026-08-01T00:00:00Z"), status = ConvertationTaskStatus.SUCCESS))

        val found = dao.findByStatusInAndCreatedAtLessThan(
            listOf(ConvertationTaskStatus.ACTIVE),
            Instant.parse("2026-08-04T00:00:00Z"),
            SEE_ALL_LOCKS_OLDER_THAN
        )

        assertOnly(emptyList(), found.map { it.createdAt })
    }

    @Test
    fun `hides a task claimed by a live worker from the fetch`() {
        val task = task()
        dao.save(task)
        assertTrue(dao.claimForProcessing(task.id, "worker-1", Instant.now().minusSeconds(60)))

        val found = dao.findByStatusInAndCreatedAtLessThan(
            listOf(ConvertationTaskStatus.ACTIVE),
            Instant.now().plusSeconds(60),
            Instant.now().minusSeconds(60)
        )

        assertOnlyIds(emptyList(), found.map { it.id })
    }

    @Test
    fun `shows a task whose claim went stale and lets another worker claim it`() {
        val task = task()
        dao.save(task)
        val staleBefore = Instant.now().minusSeconds(60)
        assertTrue(dao.claimForProcessing(task.id, "dead-worker", staleBefore))
        // simulate the worker dying: age the claim beyond the stale boundary
        dsl.update(TABLE)
            .set(TABLE.LOCKED_AT, LocalDateTime.ofInstant(Instant.now().minusSeconds(3600), ZoneOffset.UTC))
            .where(TABLE.ID.eq(task.id))
            .execute()

        val found = dao.findByStatusInAndCreatedAtLessThan(
            listOf(ConvertationTaskStatus.ACTIVE),
            Instant.now().plusSeconds(60),
            Instant.now()
        )
        assertOnlyIds(listOf(task.id), found.map { it.id })

        assertTrue(dao.claimForProcessing(task.id, "worker-2", Instant.now()))
    }

    @Test
    fun `claims a task for exactly one of several racing workers`() {
        val task = task()
        dao.save(task)
        // a boundary in the past: a claim made just now is fresh and must block the rivals
        val staleBefore = Instant.now().minusSeconds(60)

        val start = CountDownLatch(1)
        val results = Collections.synchronizedList(mutableListOf<Boolean>())
        val workers = (1..8).map { index ->
            Thread {
                start.await()
                results.add(dao.claimForProcessing(task.id, "worker-$index", staleBefore))
            }
        }
        workers.forEach { it.start() }
        start.countDown()
        workers.forEach { it.join(10_000) }

        assertEquals(1, results.count { it }, "exactly one worker must win the claim, got $results")
    }

    @Test
    fun `release gives the claim back while the task is active`() {
        val task = task()
        dao.save(task)
        assertTrue(dao.claimForProcessing(task.id, "worker-1", Instant.now()))

        assertEquals(1, dao.releaseClaim(task.id))

        val found = dao.findByStatusInAndCreatedAtLessThan(
            listOf(ConvertationTaskStatus.ACTIVE),
            Instant.now().plusSeconds(60),
            Instant.now()
        )
        assertOnlyIds(listOf(task.id), found.map { it.id })
        assertTrue(dao.claimForProcessing(task.id, "worker-2", Instant.now()))
    }

    @Test
    fun `release does not touch a task that already finished`() {
        val task = task(status = ConvertationTaskStatus.SUCCESS)
        dao.save(task)

        assertEquals(0, dao.releaseClaim(task.id))
        assertEquals(ConvertationTaskStatus.SUCCESS, dao.findAll().single().status)
    }

    private fun assertOnly(expected: List<Instant>, actual: List<Instant>) {
        if (expected.sorted() != actual.sorted()) {
            throw AssertionError("expected $expected but was $actual")
        }
    }

    private fun assertOnlyIds(expected: List<UUID>, actual: List<UUID>) {
        if (expected.sorted() != actual.sorted()) {
            throw AssertionError("expected $expected but was $actual")
        }
    }

    private fun task(
        createdAt: Instant = Instant.parse("2026-08-01T00:00:00Z"),
        status: ConvertationTaskStatus = ConvertationTaskStatus.ACTIVE
    ) = ConvertationTask(
        id = UUID.randomUUID(),
        userId = "user-1",
        sourceFileUrl = "https://example.com/book.fb2",
        createdAt = createdAt,
        failReason = null,
        status = status,
        fileName = "book.fb2"
    )

    companion object {
        private val TABLE = org.grakovne.sideload.kindle.generated.tables.ConvertationTask.CONVERTATION_TASK

        // a boundary in the far future: every claim, fresh or stale, counts as stale, so the
        // fetch sees all the tasks regardless of the locks
        private val SEE_ALL_LOCKS_OLDER_THAN = Instant.parse("2999-01-01T00:00:00Z")
    }
}
