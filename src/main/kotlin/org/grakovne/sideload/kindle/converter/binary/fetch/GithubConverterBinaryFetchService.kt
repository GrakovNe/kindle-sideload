package org.grakovne.sideload.kindle.converter.binary.fetch

import arrow.core.Either
import arrow.core.flatMap
import mu.KotlinLogging
import org.grakovne.sideload.kindle.converter.binary.configuration.ConverterSourceProperties
import org.grakovne.sideload.kindle.converter.binary.provider.GitHubRelease
import org.grakovne.sideload.kindle.converter.binary.reference.domain.BinaryError
import org.grakovne.sideload.kindle.converter.binary.unpack.ArchivedBinaryUnpackService
import org.springframework.http.HttpMethod
import org.springframework.http.converter.HttpMessageConversionException
import org.springframework.stereotype.Service
import org.springframework.util.StreamUtils
import org.springframework.web.client.RestClientException
import org.springframework.web.client.RestTemplate
import java.io.File
import java.io.FileOutputStream
import java.time.Instant

@Service
class GithubConverterBinaryFetchService(
    private val restTemplate: RestTemplate,
    private val sourceProperties: ConverterSourceProperties,
    private val archivedBinaryUnpackService: ArchivedBinaryUnpackService
) : ConverterBinaryFetchService {

    private fun fetchReleases(): Either<BinaryError, GitHubRelease> {
        logger.info { "Checking newest versions of Binary at GitHub" }
        val release = try {
            restTemplate.getForEntity(sourceProperties.releasesUrl, GitHubRelease::class.java).body
        } catch (exception: RestClientException) {
            logFetchFailure(exception)
            return Either.Left(BinaryError.UNABLE_TO_FETCH_BINARY)
        } catch (exception: HttpMessageConversionException) {
            logFetchFailure(exception)
            return Either.Left(BinaryError.UNABLE_TO_FETCH_BINARY)
        }
        return release
            ?.let {
                logger.info { "Newest versions of Binary checked. Latest version has been published at: ${it.publishedAt}" }
                Either.Right(it)
            }
            ?: Either
                .Left(BinaryError.UNABLE_TO_FETCH_BINARY_NO_CONTENT)
                .also { logger.error { "Unable to check newest versions of Binary. See details: $it" } }
    }

    private fun logFetchFailure(exception: Exception) {
        logger.warn(
            "Unable to check newest versions of Binary at ${sourceProperties.releasesUrl}: ${exception.message}",
            exception
        )
    }

    override fun fetchLatestPublishedAt() = fetchReleases().map { it.publishedAt }

    override fun fetchForPlatform(
        platform: String
    ): Either<BinaryError, Instant> {
        val releases = fetchReleases()

        val downloadLink = releases
            .onRight { logger.info { "Fetching latest version of Binary for $platform" } }
            .map { it.assets }
            .map { it.filter { asset -> asset.browserDownloadUrl.endsWith(binaryFileExtension) } }
            .map {
                it
                    .find { asset -> asset.browserDownloadUrl.contains(platform) }
                    ?.browserDownloadUrl
                    ?: return Either
                        .Left(BinaryError.UNABLE_TO_FETCH_BINARY_NO_REQUIRED_PLATFORM)
                        .also { logger.error { "Unable to find Binary for $platform, failing" } }
            }
            .fold(
                ifLeft = { return Either.Left(it) },
                ifRight = { it }
            )

        logger.info { "Fetching Binary file by url: $downloadLink" }
        val downloaded = try {
            restTemplate.execute(
                downloadLink,
                HttpMethod.GET,
                null,
                {
                    val file = File.createTempFile("kindle_sideload_binary", binaryFileExtension)
                    StreamUtils.copy(it.body, FileOutputStream(file))
                    file
                }
            )
        } catch (exception: RestClientException) {
            logger.warn(
                "Unable to download Binary file from $downloadLink: ${exception.message}",
                exception
            )
            return Either.Left(BinaryError.UNABLE_TO_FETCH_BINARY)
        }
        return downloaded
            ?.also { logger.info { "Fetched Binary file by url: $downloadLink" } }
            ?.let { archivedBinaryUnpackService.unpack(it) }
            ?.onRight { logger.info { "Saved unpacked Binary file" } }
            ?.flatMap { releases.map { it.publishedAt } }
            ?: return Either
                .Left(BinaryError.UNABLE_TO_STORE_BINARY)
                .also { logger.error { "Unable to store Binary locally. See details: $it" } }
    }

    companion object {
        private val binaryFileExtension = ".zip"
        private val logger = KotlinLogging.logger { }
    }
}
