package org.grakovne.sideload.kindle.common

// no cause on purpose: the message of the failing exception carries the raw bot token
class FileDownloadException(
    val retryable: Boolean,
    message: String
) : RuntimeException(message)
