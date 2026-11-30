package org.grakovne.sideload.kindle.stk.email.task.domain

import java.time.Instant

/**
 * The user has already sent [limit] books during the current UTC day. [resetAt] is the start of the
 * next UTC day, when the allowance is granted again.
 */
data class DailyLimitExhausted(
    val limit: Int,
    val resetAt: Instant
) : TransferEmailError
