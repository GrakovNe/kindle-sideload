package org.grakovne.sideload.kindle.telegram.navigation

import org.grakovne.sideload.kindle.stk.email.task.domain.DailyLimitExhausted
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter

// The allowance is granted again at UTC midnight. Users are told the clock time in UTC instead of
// a local time, because the application does not know the timezone of a Kindle browser.
private val resetAtFormatter: DateTimeFormatter = DateTimeFormatter
    .ofPattern("HH:mm 'UTC'")
    .withZone(ZoneOffset.UTC)

fun DailyLimitExhausted.toStkLimitExhaustedMessage() = StkLimitExhaustedMessage(
    limit = limit,
    resetAt = resetAtFormatter.format(resetAt)
)
