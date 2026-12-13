package org.grakovne.sideload.kindle.common

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Nested
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.mockito.kotlin.any
import org.mockito.kotlin.isNull
import org.mockito.kotlin.mock
import org.mockito.kotlin.whenever
import org.slf4j.LoggerFactory
import org.springframework.boot.restclient.RestTemplateBuilder
import org.springframework.http.HttpMethod
import org.springframework.http.HttpStatusCode
import org.springframework.http.client.ClientHttpResponse
import org.springframework.web.client.HttpClientErrorException
import org.springframework.web.client.HttpServerErrorException
import org.springframework.web.client.ResourceAccessException
import org.springframework.web.client.ResponseExtractor
import org.springframework.web.client.RestTemplate
import java.io.ByteArrayInputStream
import java.io.File
import java.io.IOException
import java.io.OutputStream
import java.net.ServerSocket
import java.net.SocketException
import java.net.URI
import java.net.http.HttpConnectTimeoutException
import java.util.UUID
import java.util.concurrent.CancellationException
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class FileDownloadServiceTest {

    private val restTemplate: RestTemplate = mock()
    private val sut = FileDownloadService(restTemplate)

    private fun mockHttpBody(content: ByteArray): ClientHttpResponse {
        val response: ClientHttpResponse = mock()
        whenever(response.body).thenReturn(ByteArrayInputStream(content))
        return response
    }

    private fun bindNextDownload(body: ClientHttpResponse) {
        whenever(
            restTemplate.execute(
                any<URI>(),
                any<HttpMethod>(),
                isNull(),
                any<ResponseExtractor<*>>()
            )
        ).thenAnswer { invocation ->
            @Suppress("UNCHECKED_CAST")
            val extractor = invocation.getArgument(3, ResponseExtractor::class.java)
            @Suppress("UNCHECKED_CAST")
            (extractor as ResponseExtractor<ClientHttpResponse>).extractData(body)
        }
    }

    @Test
    fun `download writes the body content into the requested file`() = runTest {
        bindNextDownload(mockHttpBody("fake epub content".toByteArray()))

        val result = sut.download("https://example.com/books/My%20Book.EPUB", "My Book.EPUB")

        assertNotNull(result)
        assertEquals("my_book.epub", result.name)
        assertEquals("fake epub content", result.readText())
        assertTrue(result.delete())
    }

    @Test
    fun `download without a file name creates a random temporary file with the source suffix`() = runTest {
        bindNextDownload(mockHttpBody("downloaded".toByteArray()))

        val result = sut.download("https://example.com/books/Secret.DOC")

        assertNotNull(result)
        assertTrue(result.name.endsWith("_Secret.DOC"))
        assertTrue(result.absolutePath.startsWith(File(System.getProperty("java.io.tmpdir")).path))
        assertEquals("downloaded", result.readText())
        assertTrue(result.delete())
    }

    @Test
    fun `download retries transient failures before succeeding`() = runTest {
        var attempts = 0
        whenever(
            restTemplate.execute(
                any<URI>(),
                any<HttpMethod>(),
                isNull(),
                any<ResponseExtractor<*>>()
            )
        ).thenAnswer { invocation ->
            attempts++
            if (attempts < 2) throw ResourceAccessException("network is down", SocketException("connection reset"))
            @Suppress("UNCHECKED_CAST")
            val extractor = invocation.getArgument(3, ResponseExtractor::class.java)
            @Suppress("UNCHECKED_CAST")
            (extractor as ResponseExtractor<ClientHttpResponse>)
                .extractData(mockHttpBody("recovered".toByteArray()))
        }

        val result = sut.download("https://example.com/a.txt", "a.txt")

        assertEquals(2, attempts)
        assertNotNull(result)
        assertEquals("recovered", result.readText())
        assertTrue(result.delete())
    }

    @Test
    fun `download gives up after exhausting all retries`() = runTest {
        var attempts = 0
        whenever(
            restTemplate.execute(
                any<URI>(),
                any<HttpMethod>(),
                isNull(),
                any<ResponseExtractor<*>>()
            )
        ).thenAnswer {
            attempts++
            throw ResourceAccessException("always down", SocketException("connection reset"))
        }

        val exception = assertFailsWith<FileDownloadException> { sut.download("https://example.com/a.txt", "a.txt") }

        assertTrue(exception.retryable, "a network failure must be reported as retryable")
        assertEquals(3, attempts)
    }

    @Test
    fun `the exception of an exhausted download masks the bot token`() = runTest {
        val token = "6586219940:AAF8repTIYK_mb9xBjsM-yDySV4PAYNnxD0"
        val link = "https://api.telegram.org/file/bot$token/documents/file_7195.fb2"
        whenever(
            restTemplate.execute(
                any<URI>(),
                any<HttpMethod>(),
                isNull(),
                any<ResponseExtractor<*>>()
            )
        ).thenThrow(
            ResourceAccessException("I/O error on GET request for \"$link\": Remote host terminated the handshake")
        )

        val exception = assertFailsWith<FileDownloadException> { sut.download(link) }

        assertFalse(token in exception.message.orEmpty(), "the exception message must not carry the raw token")
        assertTrue("file/bot***/documents/file_7195.fb2" in exception.message.orEmpty())
    }

    @Test
    fun `does not retry when the server rejects the request itself`() = runTest {
        var attempts = 0
        whenever(
            restTemplate.execute(
                any<URI>(),
                any<HttpMethod>(),
                isNull(),
                any<ResponseExtractor<*>>()
            )
        ).thenAnswer {
            attempts++
            throw HttpClientErrorException(HttpStatusCode.valueOf(404), "Not Found")
        }

        val exception = assertFailsWith<FileDownloadException> { sut.download("https://example.com/a.txt", "a.txt") }

        assertFalse(exception.retryable, "a 404 for an expired file link will not change with a retry")
        assertEquals(1, attempts, "a permanent rejection must fail fast, without retrying")
    }

    @Test
    fun `retries when the server rate limits the download`() = runTest {
        var attempts = 0
        whenever(
            restTemplate.execute(
                any<URI>(),
                any<HttpMethod>(),
                isNull(),
                any<ResponseExtractor<*>>()
            )
        ).thenAnswer { invocation ->
            attempts++
            if (attempts < 3) throw HttpClientErrorException(HttpStatusCode.valueOf(429), "Too Many Requests")
            @Suppress("UNCHECKED_CAST")
            val extractor = invocation.getArgument(3, ResponseExtractor::class.java)
            @Suppress("UNCHECKED_CAST")
            (extractor as ResponseExtractor<ClientHttpResponse>)
                .extractData(mockHttpBody("recovered".toByteArray()))
        }

        val result = sut.download("https://example.com/a.txt", "a.txt")

        assertEquals(3, attempts, "a 429 is a transient failure and must be retried")
        assertNotNull(result)
        assertEquals("recovered", result.readText())
        assertTrue(result.delete())
    }

    @Test
    fun `retries when the server fails with a 5xx`() = runTest {
        var attempts = 0
        whenever(
            restTemplate.execute(
                any<URI>(),
                any<HttpMethod>(),
                isNull(),
                any<ResponseExtractor<*>>()
            )
        ).thenAnswer { invocation ->
            attempts++
            if (attempts < 3) throw HttpServerErrorException(HttpStatusCode.valueOf(500), "Internal Server Error")
            @Suppress("UNCHECKED_CAST")
            val extractor = invocation.getArgument(3, ResponseExtractor::class.java)
            @Suppress("UNCHECKED_CAST")
            (extractor as ResponseExtractor<ClientHttpResponse>)
                .extractData(mockHttpBody("recovered".toByteArray()))
        }

        val result = sut.download("https://example.com/a.txt", "a.txt")

        assertEquals(3, attempts, "a 5xx is a transient failure and must be retried")
        assertNotNull(result)
        assertEquals("recovered", result.readText())
        assertTrue(result.delete())
    }

    @Test
    fun `retries when the server answers 408`() = runTest {
        var attempts = 0
        whenever(
            restTemplate.execute(
                any<URI>(),
                any<HttpMethod>(),
                isNull(),
                any<ResponseExtractor<*>>()
            )
        ).thenAnswer { invocation ->
            attempts++
            if (attempts < 3) throw HttpClientErrorException(HttpStatusCode.valueOf(408), "Request Timeout")
            @Suppress("UNCHECKED_CAST")
            val extractor = invocation.getArgument(3, ResponseExtractor::class.java)
            @Suppress("UNCHECKED_CAST")
            (extractor as ResponseExtractor<ClientHttpResponse>)
                .extractData(mockHttpBody("recovered".toByteArray()))
        }

        val result = sut.download("https://example.com/a.txt", "a.txt")

        assertEquals(3, attempts, "a 408 is a transient failure and must be retried")
        assertNotNull(result)
        assertEquals("recovered", result.readText())
        assertTrue(result.delete())
    }

    @Test
    fun `does not retry a malformed url`() = runTest {
        val exception = assertFailsWith<FileDownloadException> { sut.download("https://exa mple.com/%zz", "a.txt") }

        assertFalse(exception.retryable, "a malformed url will not become valid with a retry")
    }

    @Test
    fun `does not retry a failure of the local file write`() = runTest {
        var attempts = 0
        whenever(
            restTemplate.execute(
                any<URI>(),
                any<HttpMethod>(),
                isNull(),
                any<ResponseExtractor<*>>()
            )
        ).thenAnswer { invocation ->
            attempts++
            @Suppress("UNCHECKED_CAST")
            val extractor = invocation.getArgument(3, ResponseExtractor::class.java)
            (extractor as ResponseExtractor<File>).extractData(mockHttpBody("content".toByteArray()))
        }

        // a directory at the target path makes the write fail like a read-only mount would
        val fileName = "blocked_" + (System.nanoTime() % 1_000_000) + ".txt"
        val blocked = File(System.getProperty("java.io.tmpdir"), fileName)
        assertTrue(blocked.mkdirs())

        try {
            val exception = assertFailsWith<FileDownloadException> { sut.download("https://example.com/a.txt", fileName) }

            assertFalse(exception.retryable, "a local write failure will not heal with a retry")
            assertEquals(1, attempts)
        } finally {
            runCatching { blocked.delete() }
        }
    }

    @Test
    fun `retries the connect timeout of the jdk http client`() = runTest {
        var attempts = 0
        whenever(
            restTemplate.execute(
                any<URI>(),
                any<HttpMethod>(),
                isNull(),
                any<ResponseExtractor<*>>()
            )
        ).thenAnswer { invocation ->
            attempts++
            if (attempts < 3) throw ResourceAccessException("I/O error", HttpConnectTimeoutException("connect timed out"))
            @Suppress("UNCHECKED_CAST")
            val extractor = invocation.getArgument(3, ResponseExtractor::class.java)
            @Suppress("UNCHECKED_CAST")
            (extractor as ResponseExtractor<ClientHttpResponse>)
                .extractData(mockHttpBody("recovered".toByteArray()))
        }

        val result = sut.download("https://example.com/a.txt", "a.txt")

        assertEquals(3, attempts, "a client timeout is a transient failure and must be retried")
        assertNotNull(result)
        assertEquals("recovered", result.readText())
        assertTrue(result.delete())
    }

    @Test
    fun `retries a bare io failure of the jdk http client`() = runTest {
        var attempts = 0
        whenever(
            restTemplate.execute(
                any<URI>(),
                any<HttpMethod>(),
                isNull(),
                any<ResponseExtractor<*>>()
            )
        ).thenAnswer { invocation ->
            attempts++
            if (attempts < 3) throw ResourceAccessException("I/O error", IOException("HTTP/1.1 header parser received no bytes"))
            @Suppress("UNCHECKED_CAST")
            val extractor = invocation.getArgument(3, ResponseExtractor::class.java)
            @Suppress("UNCHECKED_CAST")
            (extractor as ResponseExtractor<ClientHttpResponse>)
                .extractData(mockHttpBody("recovered".toByteArray()))
        }

        val result = sut.download("https://example.com/a.txt", "a.txt")

        assertEquals(3, attempts, "a transport failure without a socket cause is still transient")
        assertNotNull(result)
        assertEquals("recovered", result.readText())
        assertTrue(result.delete())
    }

    @Test
    fun `two tasks downloading the same file name get separate files`() = runTest {
        var attempts = 0
        whenever(
            restTemplate.execute(
                any<URI>(),
                any<HttpMethod>(),
                isNull(),
                any<ResponseExtractor<*>>()
            )
        ).thenAnswer { invocation ->
            attempts++
            @Suppress("UNCHECKED_CAST")
            val extractor = invocation.getArgument(3, ResponseExtractor::class.java)
            @Suppress("UNCHECKED_CAST")
            (extractor as ResponseExtractor<ClientHttpResponse>)
                .extractData(mockHttpBody("task $attempts content".toByteArray()))
        }

        val first = sut.download("https://example.com/a.fb2", "book.fb2", UUID.randomUUID())
        val second = sut.download("https://example.com/a.fb2", "book.fb2", UUID.randomUUID())

        assertNotEquals(first.path, second.path, "two tasks must not write into one file")
        assertEquals("book.fb2", first.name, "the file name reaches the user and must stay clean")
        assertEquals("book.fb2", second.name, "the file name reaches the user and must stay clean")
        assertEquals("task 1 content", first.readText())
        assertEquals("task 2 content", second.readText())
        assertTrue(first.delete() && first.parentFile.delete())
        assertTrue(second.delete() && second.parentFile.delete())
    }

    @Test
    fun `a fileName-less download lands in the task directory`() = runTest {
        whenever(
            restTemplate.execute(
                any<URI>(),
                any<HttpMethod>(),
                isNull(),
                any<ResponseExtractor<*>>()
            )
        ).thenAnswer { invocation ->
            @Suppress("UNCHECKED_CAST")
            val extractor = invocation.getArgument(3, ResponseExtractor::class.java)
            @Suppress("UNCHECKED_CAST")
            (extractor as ResponseExtractor<ClientHttpResponse>)
                .extractData(mockHttpBody("legacy content".toByteArray()))
        }

        val taskId = UUID.randomUUID()
        val result = sut.download("https://example.com/books.zip", null, taskId)

        // the extracted book is written next to the download under a sender-controlled name:
        // a shared tmpdir would let two such tasks truncate each other's book
        assertEquals("task_" + taskId.toString().replace("-", ""), result.parentFile.name)
        assertEquals("legacy content", result.readText())
        assertTrue(result.delete() && result.parentFile.delete())
    }

    @Test
    fun `deletes the partial file when the connection drops mid-stream`() = runTest {
        // every read entry point drops after the first bytes, whichever one the copy uses
        var delivered = false
        val brokenBody = object : ByteArrayInputStream("partially downloaded bytes".toByteArray()) {
            override fun read(b: ByteArray, off: Int, len: Int): Int {
                if (delivered) throw SocketException("connection reset")
                delivered = true
                return super.read(b, off, minOf(len, 4))
            }

            override fun transferTo(out: OutputStream): Long {
                out.write("partial".toByteArray())
                throw SocketException("connection reset")
            }
        }
        whenever(
            restTemplate.execute(
                any<URI>(),
                any<HttpMethod>(),
                isNull(),
                any<ResponseExtractor<*>>()
            )
        ).thenAnswer { invocation ->
            @Suppress("UNCHECKED_CAST")
            val extractor = invocation.getArgument(3, ResponseExtractor::class.java)
            val response: ClientHttpResponse = mock()
            whenever(response.body).thenReturn(brokenBody)
            try {
                (extractor as ResponseExtractor<File>).extractData(response)
            } catch (ex: SocketException) {
                // RestTemplate wraps every IOException from the extractor, so mimic the production shape
                throw ResourceAccessException("I/O error while extracting the response", ex)
            }
        }

        val fileName = "partial_" + (System.nanoTime() % 1_000_000) + ".fb2"
        val partial = sut.createSafeTempFile(fileName)

        val exception = assertFailsWith<FileDownloadException> { sut.download("https://example.com/a.fb2", fileName) }

        assertTrue(exception.retryable)
        assertFalse(partial.exists(), "a half-downloaded file must not be left behind")
    }

    @Test
    fun `an exhausted download keeps every failure at DEBUG and never warns`() = runTest {
        whenever(
            restTemplate.execute(
                any<URI>(),
                any<HttpMethod>(),
                isNull(),
                any<ResponseExtractor<*>>()
            )
        ).thenThrow(ResourceAccessException("always down", SocketException("connection reset")))

        val events = captureLogEvents { runCatching { sut.download("https://example.com/a.txt", "a.txt") } }

        val warnings = events.filter { it.first == Level.WARN }
        assertTrue(warnings.isEmpty(), "the retry loop must not log at WARN, got: ${warnings.map { it.second }}")

        val attemptFailures = events.filter { it.second.contains("failed due to") }
        assertEquals(3, attemptFailures.size)
        assertTrue(
            attemptFailures.all { it.first == Level.DEBUG },
            "a failed attempt that is retried must log at DEBUG, not WARN"
        )
        assertTrue(
            events.any { it.second.contains("All 3 attempts failed") && it.first == Level.DEBUG },
            "the exhaustion of all attempts must still be logged, at DEBUG"
        )
    }

    @Test
    fun `propagates the cancellation instead of retrying it`() = runTest {
        var attempts = 0
        whenever(
            restTemplate.execute(
                any<URI>(),
                any<HttpMethod>(),
                isNull(),
                any<ResponseExtractor<*>>()
            )
        ).thenAnswer {
            attempts++
            throw CancellationException("the scope was cancelled")
        }

        assertFailsWith<CancellationException> { sut.download("https://example.com/a.txt", "a.txt") }

        assertEquals(1, attempts)
    }

    @Test
    @Timeout(20)
    fun `download requests an already encoded link without encoding it once more`() = runTest {
        val server = ServerSocket(0)
        val requestLine = CompletableFuture<String>()
        Thread {
            runCatching {
                server.accept().use { socket ->
                    requestLine.complete(socket.getInputStream().bufferedReader().readLine().orEmpty())

                    val body = "ok".toByteArray()
                    socket.getOutputStream().use { output ->
                        output.write("HTTP/1.1 200 OK\r\nContent-Length: ${body.size}\r\nConnection: close\r\n\r\n".toByteArray())
                        output.write(body)
                        output.flush()
                    }
                }
            }
        }.apply { isDaemon = true }.start()

        try {
            val link = "http://127.0.0.1:${server.localPort}/file/botTOKEN/documents/file_7195.fb2%20%281%29"

            val result = FileDownloadService(RestTemplateBuilder().build()).download(link)

            assertNotNull(result)
            assertEquals("GET /file/botTOKEN/documents/file_7195.fb2%20%281%29 HTTP/1.1", requestLine.get(10, TimeUnit.SECONDS))
            assertTrue(result.delete())
        } finally {
            runCatching { server.close() }
        }
    }

    @Test
    fun `failures are logged without the bot token of the source link`() = runTest {
        val token = "6586219940:AAF8repTIYK_mb9xBjsM-yDySV4PAYNnxD0"
        val link = "https://api.telegram.org/file/bot$token/documents/file_7195.fb2%20%281%29"
        whenever(
            restTemplate.execute(
                any<URI>(),
                any<HttpMethod>(),
                isNull(),
                any<ResponseExtractor<*>>()
            )
        ).thenThrow(
            HttpClientErrorException(
                HttpStatusCode.valueOf(404),
                "Not Found on GET request for \"$link\""
            )
        )

        val messages = captureLogs { runCatching { sut.download(link, "book.fb2") } }

        assertTrue(messages.isNotEmpty())
        assertFalse(messages.any { token in it })
        assertTrue(messages.any { "file/bot***/documents/file_7195.fb2%20%281%29" in it })
    }

    private suspend fun captureLogs(action: suspend () -> Unit): List<String> =
        captureLogEvents(action).map { it.second }

    private suspend fun captureLogEvents(action: suspend () -> Unit): List<Pair<Level, String>> {
        val logger = LoggerFactory.getLogger(FileDownloadService::class.java) as Logger
        val previousLevel = logger.level
        logger.level = Level.DEBUG
        val appender = ListAppender<ILoggingEvent>()
        appender.start()
        logger.addAppender(appender)

        try {
            action()
        } finally {
            logger.detachAppender(appender)
            logger.level = previousLevel
        }

        return appender.list.map { it.level to it.formattedMessage }
    }

    @Nested
    inner class CreateSafeTempFileTest {

        private val tmpDir = System.getProperty("java.io.tmpdir")

        @Test
        fun `preserves the latin base and lowercases the extension`() {
            assertFileName("my_file.epub", "my-file.EPUB")
        }

        @Test
        fun `transliterates cyrillic into latin`() {
            assertFileName("moj_fajl.epub", "Мой файл.EPUB")
        }

        @Test
        fun `leaves a trailing dot when the extension has no latin letters`() {
            assertFileName("kniga.", "книга.ДОК")
        }

        @Test
        fun `replaces unsafe characters with a single separator`() {
            assertFileName("bad_name_with_spaces_txt", "bad/name with spaces!!txt")
            assertFileName("my_book_v2_name.txt", "my book (v2)!!name.TXT")
        }

        @Test
        fun `strips unsafe characters from the extension`() {
            assertFileName("file_name.zip", "file..name.ZIP!")
        }

        @Test
        fun `treats every dot in the base as a separator keeping only the last one`() {
            assertFileName("archive_tar.gz", "archive.tar.gz")
        }

        @Test
        fun `uses a default name for null, blank and dot-less bases`() {
            assertFileName("file", null)
            assertFileName("file", "   ")
            assertFileName("report", "report")
        }

        @Test
        fun `puts the task id into the folder and keeps the file name clean`() {
            val taskId = UUID.randomUUID()

            val file = sut.createSafeTempFile("my-file.EPUB", taskId)

            assertEquals(File(File(tmpDir, "task_${taskId.toString().replace("-", "")}"), "my_file.epub"), file)
        }

        @Test
        fun `keeps two tasks that carry the same file name apart`() {
            val first = sut.createSafeTempFile("book.fb2", UUID.randomUUID())
            val second = sut.createSafeTempFile("book.fb2", UUID.randomUUID())

            assertNotEquals(first.path, second.path)
            assertEquals("book.fb2", first.name)
            assertEquals("book.fb2", second.name)
        }

        @Test
        fun `keeps the path stable for retries of the same task`() {
            val taskId = UUID.randomUUID()

            assertEquals(sut.createSafeTempFile("book.fb2", taskId), sut.createSafeTempFile("book.fb2", taskId))
        }

        @Test
        fun `returns a file inside the system temporary folder`() {
            val file = sut.createSafeTempFile("book.epub")
            assertEquals(File(tmpDir), file.parentFile)
        }

        @Test
        fun `creation is side-effect free and points at a not-yet-existing file`() {
            val randomBase = "side_effect_free_" + (System.nanoTime() % 1_000_000)
            val file = sut.createSafeTempFile("$randomBase.epub")

            assertEquals(File(tmpDir, "$randomBase.epub"), file)
            assertFalse(file.exists())
        }

        private fun assertFileName(expectedName: String, originalName: String?) {
            assertEquals(File(tmpDir, expectedName), sut.createSafeTempFile(originalName))
        }
    }
}
