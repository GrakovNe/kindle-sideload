package org.grakovne.sideload.kindle.converter.binary.reference.repository

import org.grakovne.sideload.kindle.TestDatabase
import org.grakovne.sideload.kindle.converter.binary.reference.domain.ConverterBinaryReference
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import java.time.Instant
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame

class ConverterBinaryReferenceDaoTest : TestDatabase() {

    @Autowired
    private lateinit var referenceDao: ConverterBinaryReferenceDao

    @Test
    fun `saves a reference and finds it as the latest`() {
        val publishedAt = Instant.parse("2026-01-02T03:04:05.123456Z")
        val reference = ConverterBinaryReference(UUID.randomUUID(), publishedAt)

        val saved = referenceDao.save(reference)

        assertSame(reference, saved)
        val latest = referenceDao.findLatest()
        assertNotNull(latest)
        assertEquals(reference.id, latest.id)
        assertEquals(publishedAt, latest.publishedAt)
    }

    @Test
    fun `overwrites the stored row when the same id is saved again`() {
        val id = UUID.randomUUID()
        referenceDao.save(ConverterBinaryReference(id, Instant.parse("2026-01-01T00:00:00Z")))

        val newer = Instant.parse("2026-02-01T00:00:00Z")
        referenceDao.save(ConverterBinaryReference(id, newer))

        val latest = referenceDao.findLatest()
        assertNotNull(latest)
        assertEquals(id, latest.id)
        assertEquals(newer, latest.publishedAt)
    }

    @Test
    fun `skips rows without a published date when looking for the latest`() {
        // published_at is nullable in the schema while the domain field is not, so seed the
        // NULL row directly; a newer dated row must win over it despite ORDER BY ... DESC.
        dsl.execute(
            "insert into converter_binary_reference (id, published_at) values (?, null)",
            UUID.randomUUID()
        )
        val dated = Instant.parse("2020-01-01T00:00:00Z")
        referenceDao.save(ConverterBinaryReference(UUID.randomUUID(), dated))

        val latest = referenceDao.findLatest()

        assertNotNull(latest)
        assertEquals(dated, latest.publishedAt)
    }

    @Test
    fun `finds nothing when the table is empty`() {
        assertNull(referenceDao.findLatest())
    }
}
