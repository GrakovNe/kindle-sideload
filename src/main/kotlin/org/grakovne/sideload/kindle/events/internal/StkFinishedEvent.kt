package org.grakovne.sideload.kindle.events.internal

import org.grakovne.sideload.kindle.converter.StkFinished
import org.grakovne.sideload.kindle.events.core.Event

data class StkFinishedEvent(
    val userId: String,
    val status: StkFinishedStatus,
    val chatId: String? = null,
) : Event(StkFinished) {

    /** See [ConvertationFinishedEvent.destinationChatId]. */
    val destinationChatId: String get() = chatId ?: userId
}

enum class StkFinishedStatus {
    SUCCESS,
    FAILED
}
