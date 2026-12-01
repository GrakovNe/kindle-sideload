package org.grakovne.sideload.kindle.events.internal

import org.grakovne.sideload.kindle.converter.ConvertationError
import org.grakovne.sideload.kindle.converter.ConvertationFinished
import org.grakovne.sideload.kindle.events.core.Event
import java.io.File

data class ConvertationFinishedEvent(
    val userId: String,
    val status: ConvertationFinishedStatus,
    val log: String,
    val output: List<File>,
    val environmentId: String?,
    val failureReason: ConvertationError? = null,
    val chatId: String? = null,
) : Event(ConvertationFinished) {

    /**
     * Where the outcome belongs: the chat the book was requested from. Falls back to the user id,
     * which is the private chat, for tasks submitted before group chats were supported.
     */
    val destinationChatId: String get() = chatId ?: userId
}

enum class ConvertationFinishedStatus {
    SUCCESS,
    FAILED
}
