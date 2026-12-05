package org.grakovne.sideload.kindle.converter.binary.provider

import org.junit.jupiter.api.Test
import tools.jackson.databind.json.JsonMapper
import tools.jackson.module.kotlin.KotlinModule
import java.time.Instant
import kotlin.test.assertEquals

class GithubReleaseTest {

    private val mapper = JsonMapper.builder()
        .addModule(KotlinModule.Builder().build())
        .build()

    @Test
    fun `deserializes the github release payload with snake case fields`() {
        val json = """
            {
              "published_at": "2026-08-01T00:00:00Z",
              "assets": [
                { "browser_download_url": "https://github.com/release/linux-x64.zip" },
                { "browser_download_url": "https://github.com/release/darwin-arm64.zip" }
              ]
            }
        """.trimIndent()

        val release = mapper.readValue(json, GitHubRelease::class.java)

        assertEquals(Instant.parse("2026-08-01T00:00:00Z"), release.publishedAt)
        assertEquals(
            listOf(
                "https://github.com/release/linux-x64.zip",
                "https://github.com/release/darwin-arm64.zip"
            ),
            release.assets.map { it.browserDownloadUrl }
        )
    }

    @Test
    fun `defaults the assets to an empty list when the release has none`() {
        val release = mapper.readValue(
            """{"published_at":"2026-08-01T00:00:00Z"}""",
            GitHubRelease::class.java
        )

        assertEquals(emptyList(), release.assets)
    }
}
