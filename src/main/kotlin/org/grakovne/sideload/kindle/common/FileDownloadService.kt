package org.grakovne.sideload.kindle.common

import com.ibm.icu.text.Transliterator
import kotlinx.coroutines.delay
import mu.KotlinLogging
import org.apache.commons.lang3.RandomStringUtils
import org.springframework.http.HttpMethod
import org.springframework.stereotype.Service
import org.springframework.web.client.ResourceAccessException
import org.springframework.web.client.RestClientResponseException
import org.springframework.web.client.RestTemplate
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.net.URI
import java.util.Locale
import java.util.UUID
import kotlin.coroutines.cancellation.CancellationException
import kotlin.random.Random

@Service
class FileDownloadService(
    private val restTemplate: RestTemplate
) {

    suspend fun download(link: String, fileName: String? = null, taskId: UUID? = null): File = withRetry(link) {
        tryDownload(link, fileName, taskId) ?: error("the download response carried no body")
    }

    private fun tryDownload(link: String, fileName: String?, taskId: UUID?): File? = restTemplate.execute(
        URI.create(link),
        HttpMethod.GET,
        null,
        {
            val name = link.substringAfterLast("/")

            val file = try {
                when (fileName) {
                    null -> {
                        // legacy fileName-less tasks: extraction writes a sender-controlled name beside the download, a shared tmpdir would collide
                        val dir = taskDirectory(taskId)
                        dir.mkdirs()
                        File.createTempFile(RandomStringUtils.randomAlphabetic(3), "_$name", dir)
                    }

                    else -> createSafeTempFile(fileName, taskId).also { file -> file.parentFile.mkdirs() }
                }
            } catch (ex: IOException) {
                throw LocalDownloadException(ex)
            }

            logger.debug { "Created empty temporary file: ${file.absoluteFile}" }

            val body = it.body
            try {
                copyToLocal(body, file)
            } catch (ex: Exception) {
                runCatching { file.delete() }
                throw ex
            }
            logger.debug { "Content from ${maskTelegramToken(link)} successfully downloaded to ${file.absoluteFile}" }

            file
        }
    )

    // the read side is the network and propagates untouched for the template to wrap; only
    // the write side is tagged, so a full disk is not retried as a network failure
    private fun copyToLocal(body: InputStream, file: File) {
        val out = try {
            file.outputStream()
        } catch (ex: IOException) {
            throw LocalDownloadException(ex)
        }
        out.use { stream ->
            val buffer = ByteArray(COPY_BUFFER_SIZE)
            while (true) {
                val count = body.read(buffer)
                if (count < 0) break
                try {
                    stream.write(buffer, 0, count)
                } catch (ex: IOException) {
                    throw LocalDownloadException(ex)
                }
            }
        }
    }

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
                    // WARN is safe here: a permanent rejection ends the task, so it fires once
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

        // DEBUG, not WARN: the log appender forwards every WARN to the superusers
        logger.debug { "All $MAX_RETRY_ATTEMPTS attempts failed to download from remote. Last exception: ${maskTelegramToken(lastException?.toString())}" }
        throw FileDownloadException(retryable = true, failureMessage(link, MAX_RETRY_ATTEMPTS, lastException))
    }

    // the template wraps every network failure into ResourceAccessException; local file
    // failures are tagged LocalDownloadException before that, so everything else is permanent
    private fun Throwable.isTransient(): Boolean = when (this) {
        is RestClientResponseException ->
            statusCode.is5xxServerError || statusCode.value() == TOO_MANY_REQUESTS || statusCode.value() == REQUEST_TIMEOUT

        is ResourceAccessException -> true

        else -> false
    }

    private fun backoffMillis(attempt: Int): Long {
        val base = RETRY_BACKOFF_BASE_MS shl attempt
        return (base * (BACKOFF_JITTER_FLOOR + Random.nextDouble() * BACKOFF_JITTER_SPAN)).toLong()
    }

    private fun failureMessage(link: String, attempts: Int, last: Throwable?): String =
        "Download of ${maskTelegramToken(link)} failed after $attempts attempt(s): ${maskTelegramToken(last?.toString())}"

    fun createSafeTempFile(originalName: String?, taskId: UUID? = null): File {
        val name = originalName?.trim().orEmpty().ifEmpty { "file" }

        val dot = name.lastIndexOf('.')
        val base = if (dot > 0) name.substring(0, dot) else name
        val ext = if (dot > 0) name.substring(dot).lowercase(Locale.ROOT) else ""

        val safeBase = Transliterator
            .getInstance("Any-Latin; Latin-ASCII")
            .transliterate(base)
            .lowercase(Locale.ROOT)
            .replace("[^a-z0-9]+".toRegex(), "_")
            .replace("_+".toRegex(), "_")
            .trim('_')
            .ifEmpty { "file" }

        val safeExt = ext
            .replace("[^a-z0-9.]".toRegex(), "")
            .replace("\\.+".toRegex(), ".")

        // the task id goes into the folder, not the name: the file name reaches the user as the book name
        return File(taskDirectory(taskId), safeBase + safeExt)
    }

    private fun taskDirectory(taskId: UUID?): File {
        val tmpDir = File(System.getProperty("java.io.tmpdir"))
        return taskId?.let { File(tmpDir, "task_${it.toString().replace("-", "")}") } ?: tmpDir
    }

    companion object {
        private val logger = KotlinLogging.logger { }
        private const val MAX_RETRY_ATTEMPTS = 3
        private const val RETRY_BACKOFF_BASE_MS = 500L
        private const val BACKOFF_JITTER_FLOOR = 0.75
        private const val BACKOFF_JITTER_SPAN = 0.5
        private const val TOO_MANY_REQUESTS = 429
        private const val REQUEST_TIMEOUT = 408
        private const val COPY_BUFFER_SIZE = 8192
    }
}

// a RuntimeException on purpose: RestTemplate wraps every IOException from the extractor
// into ResourceAccessException, and the wrapped failure would be indistinguishable
private class LocalDownloadException(cause: Throwable) : RuntimeException(cause)
