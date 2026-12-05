package org.grakovne.sideload.kindle.converter.binary.periodic

import arrow.core.Either
import org.grakovne.sideload.kindle.converter.binary.update.ConverterBinaryUpdateService
import org.junit.jupiter.api.Test
import org.mockito.kotlin.mock
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever
import kotlin.test.assertEquals

class ConverterBinaryPeriodicUpdateTaskTest {

    private val updateService: ConverterBinaryUpdateService = mock()
    private val task = ConverterBinaryPeriodicUpdateTask(updateService)

    @Test
    fun `delegates the scheduled check to the update service and reports its outcome`() {
        whenever(updateService.checkAndUpdate()).thenReturn(Either.Right(Unit))

        val result = task.checkAndUpdateBinaries()

        assertEquals(Either.Right(Unit), result)
        verify(updateService).checkAndUpdate()
    }
}
