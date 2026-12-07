package org.grakovne.sideload.kindle.common

import com.ibm.icu.text.Transliterator
import kotlinx.coroutines.delay
import mu.KotlinLogging
import org.apache.commons.lang3.RandomStringUtils
import org.springframework.http.HttpMethod
import org.springframework.stereotype.Service
import org.springframework.util.StreamUtils
import org.springframework.web.client.RestClientResponseException
import org.springframework.web.client.RestTemplate
import java.io.File
import java.io.FileOutputStream
import java.net.URI
import java.util.Locale
import kotlin.coroutines.cancellation.CancellationException
import kotlin.random.Random

@Service
class FileDownloadService(
    private val restTemplate: RestTemplate
) {

    suspend fun download(link: String, fileName: String? = null): File = withRetry(link) {
        tryDownload(link, fileName) ?: error("the download response carried no body")
    }

    private fun tryDownload(link: String, fileName: String?): File? = restTemplate.execute(
        URI.create(link),
        HttpMethod.GET,
        null,
        {
            val name = link.substringAfterLast("/")

            val file = when (fileName) {
                null -> File.createTempFile(RandomStringUtils.randomAlphabetic(3), "_$name")
                else -> createSafeTempFile(fileName)
            }

            logger.debug { "Created empty temporary file: ${file.absoluteFile}" }

            StreamUtils.copy(it.body, FileOutputStream(file))
            logger.debug { "Content from ${maskTelegramToken(link)} successfully downloaded to ${file.absoluteFile}" }

            file
        }
    )

    private suspend fun <T> withRetry(link: String, operation: () -> T): T {
        var lastException: Exception? = null

        repeat(MAX_RETRY_ATTEMPTS) { attempt ->
            try {
                logger.debug { "Attempt ${attempt + 1} of $MAX_RETRY_ATTEMPTS to download file" }
                return operation()
            } catch (ex: CancellationException) {
                // rethrow: retrying a cancellation would turn a shutdown into a bogus download failure
                throw ex
            } catch (ex: Exception) {
                if (!ex.isTransient()) {
                    // stays at WARN though the exhaustion below is DEBUG: a permanent failure ends
                    // the task at once, so this fires once per download and never cycles
                    logger.warn { "Download of ${maskTelegramToken(link)} rejected permanently: ${maskTelegramToken(ex.message)}" }
                    throw FileDownloadException(retryable = false, failureMessage(link, attempt + 1, ex))
                }

                lastException = ex
                logger.debug { "Attempt ${attempt + 1} of $MAX_RETRY_ATTEMPTS failed due to: ${maskTelegramToken(ex.message)}" }
            }

            if (attempt < MAX_RETRY_ATTEMPTS - 1) {
                delay(backoffMillis(attempt))
            }
        }

        // DEBUG, not WARN: this runs once per task retry cycle and every WARN is forwarded
        // to the superusers; the WARN-level decision belongs to the callers
        logger.debug { "All $MAX_RETRY_ATTEMPTS attempts failed to download from remote. Last exception: ${maskTelegramToken(lastException?.toString())}" }
        throw FileDownloadException(retryable = true, failureMessage(link, MAX_RETRY_ATTEMPTS, lastException))
    }

    private fun Throwable.isTransient(): Boolean = when (this) {
        is RestClientResponseException -> !statusCode.is4xxClientError || statusCode.value() == TOO_MANY_REQUESTS
        else -> true
    }

    // jitter: tasks failing together must not retry in lockstep into the same burst
    private fun backoffMillis(attempt: Int): Long {
        val base = RETRY_BACKOFF_BASE_MS shl attempt
        return (base * (BACKOFF_JITTER_FLOOR + Random.nextDouble() * BACKOFF_JITTER_SPAN)).toLong()
    }

    private fun failureMessage(link: String, attempts: Int, last: Throwable?): String =
        "Download of ${maskTelegramToken(link)} failed after $attempts attempt(s): ${maskTelegramToken(last?.toString())}"

    fun createSafeTempFile(originalName: String?): File {
        val name = originalName?.trim().orEmpty().ifEmpty { "file" }

        val dot = name.lastIndexOf('.')
        val base = if (dot > 0) name.substring(0, dot) else name
        val ext = if (dot > 0) name.substring(dot).lowercase(Locale.ROOT) else ""

        val safeName = Transliterator
            .getInstance("Any-Latin; Latin-ASCII")
            .transliterate(base)
            .lowercase(Locale.ROOT)
            .replace("[^a-z0-9]+".toRegex(), "_")
            .replace("_+".toRegex(), "_")
            .trim('_')
            .ifEmpty { "file" } + ext
            .replace("[^a-z0-9.]".toRegex(), "")
            .replace("\\.+".toRegex(), ".")

        return File(System.getProperty("java.io.tmpdir"), safeName)
    }

    companion object {
        private val logger = KotlinLogging.logger { }
        private const val MAX_RETRY_ATTEMPTS = 3
        private const val RETRY_BACKOFF_BASE_MS = 500L
        private const val BACKOFF_JITTER_FLOOR = 0.75
        private const val BACKOFF_JITTER_SPAN = 0.5
        private const val TOO_MANY_REQUESTS = 429
    }
}
