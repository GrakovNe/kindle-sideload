package org.grakovne.sideload.kindle.common

// no cause on purpose: the failing exception's message carries the raw bot token, and a
// cause chain would leak it wherever the exception is logged with its stack trace
class FileDownloadException(
    val retryable: Boolean,
    message: String
) : RuntimeException(message)
