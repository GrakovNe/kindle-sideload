package org.grakovne.sideload.kindle.telegram.state.repository

import org.grakovne.sideload.kindle.generated.tables.UserActivityState.Companion.USER_ACTIVITY_STATE
import org.grakovne.sideload.kindle.generated.tables.records.UserActivityStateRecord
import org.grakovne.sideload.kindle.telegram.state.domain.UserActivityState
import org.jooq.DSLContext
import org.springframework.stereotype.Repository
import java.time.Instant
import java.time.LocalDateTime
import java.time.ZoneOffset

@Repository
class UserActivityStateDao(
    private val dsl: DSLContext
) {

    fun save(state: UserActivityState): UserActivityState {
        dsl.insertInto(USER_ACTIVITY_STATE)
            .set(USER_ACTIVITY_STATE.ID, state.id)
            .set(USER_ACTIVITY_STATE.USER_ID, state.userId)
            .set(USER_ACTIVITY_STATE.ACTIVITY_STATE, state.activityState)
            .set(USER_ACTIVITY_STATE.CREATED_AT, toDb(state.createdAt))
            .onConflict(USER_ACTIVITY_STATE.ID)
            .doUpdate()
            .set(USER_ACTIVITY_STATE.USER_ID, state.userId)
            .set(USER_ACTIVITY_STATE.CREATED_AT, toDb(state.createdAt))
            .set(USER_ACTIVITY_STATE.ACTIVITY_STATE, state.activityState)
            .execute()
        return state
    }

    fun findByUserIdOrderByCreatedAtDesc(userId: String): List<UserActivityState> {
        return dsl.selectFrom(USER_ACTIVITY_STATE)
            .where(USER_ACTIVITY_STATE.USER_ID.eq(userId))
            .orderBy(USER_ACTIVITY_STATE.CREATED_AT.desc())
            .fetch()
            .map { it.toDomain() }
    }

    fun findAll(): List<UserActivityState> =
        dsl.selectFrom(USER_ACTIVITY_STATE).fetch().map { it.toDomain() }

    private fun toDb(instant: Instant): LocalDateTime =
        LocalDateTime.ofInstant(instant, ZoneOffset.UTC)

    private fun fromDb(localDateTime: LocalDateTime): Instant =
        localDateTime.toInstant(ZoneOffset.UTC)

    private fun UserActivityStateRecord.toDomain(): UserActivityState =
        UserActivityState(
            id = id!!,
            userId = userId!!,
            activityState = activityState!!,
            createdAt = fromDb(createdAt!!)
        )
}
