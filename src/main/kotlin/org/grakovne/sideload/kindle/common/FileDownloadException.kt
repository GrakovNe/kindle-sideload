package org.grakovne.sideload.kindle.common

/**
 * Raised when [FileDownloadService.download] could not fetch the file.
 *
 * [retryable] separates a transient failure — the Telegram edge terminating the TLS
 * handshake, a connection reset, a timeout, a 429 or a 5xx — that another attempt can
 * survive, from a rejection of the request itself (a 404 for an expired file link)
 * that no retry will change.
 *
 * The message is token-masked. The failing exception is deliberately not kept as the
 * cause: its message carries the raw bot token, and a cause chain would leak it
 * wherever an exception is logged together with its stack trace.
 */
class FileDownloadException(
    val retryable: Boolean,
    message: String
) : RuntimeException(message)
