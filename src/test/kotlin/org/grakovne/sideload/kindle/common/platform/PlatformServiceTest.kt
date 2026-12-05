package org.grakovne.sideload.kindle.common.platform

import org.apache.commons.lang3.SystemUtils
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Only the branch that matches the host running the tests is exercised here —
 * this test suite is designed to run on 64-bit macOS / Linux dev machines and CI.
 * The other branches (Windows, 32-bit) are guarded by the same `SystemUtils` /
 * system-property reads and are not host-reachable without an OS switch.
 *
 * `sun.arch.data.model` and `os.arch` are read through `System.getProperty` on
 * every call, so the Linux-specific branches can be driven by overriding those
 * properties; the `SystemUtils.IS_OS_*` checks are static and host-bound.
 */
class PlatformServiceTest {

    private val sut = PlatformService()

    private var originalDataModel: String? = null
    private var originalArch: String? = null

    @BeforeEach
    fun rememberHostProperties() {
        originalDataModel = System.getProperty("sun.arch.data.model")
        originalArch = System.getProperty("os.arch")
    }

    @AfterEach
    fun restoreHostProperties() {
        restore("sun.arch.data.model", originalDataModel)
        restore("os.arch", originalArch)
    }

    private fun restore(key: String, value: String?) {
        if (value == null) System.clearProperty(key) else System.setProperty(key, value)
    }

    @Test
    fun `returns the platform binary name for the current 64-bit host`() {
        val expected = when {
            SystemUtils.IS_OS_MAC -> "darwin-arm64"

            SystemUtils.IS_OS_LINUX -> when {
                System.getProperty("os.arch").contains("arm") ||
                    System.getProperty("os.arch").contains("aarch64") -> "linux-arm64"

                System.getProperty("os.arch").contains("amd64") ||
                    System.getProperty("os.arch").contains("x86_64") -> "linux-amd64"

                else -> unsupportedHost()
            }

            else -> unsupportedHost()
        }

        val result = sut.fetchPlatformName()

        assertTrue(result.isRight())
        assertEquals(expected, result.getOrNull())
    }

    @Test
    fun `reports the 32-bit linux binary on a 32-bit data model`() {
        assumeTrue(SystemUtils.IS_OS_LINUX)
        System.setProperty("sun.arch.data.model", "32")

        val result = sut.fetchPlatformName()

        assertEquals("linux-i386", result.getOrNull())
    }

    @Test
    fun `reports an unsupported error for a data model that is neither 32 nor 64`() {
        assumeTrue(!SystemUtils.IS_OS_WINDOWS)
        System.setProperty("sun.arch.data.model", "8")

        val result = sut.fetchPlatformName()

        assertTrue(result.isLeft())
        assertEquals(
            PlatformError.ONLY_64_BIT_PLATFORM_ARE_SUPPORTED_EXCEPT_LINUX,
            result.fold(ifLeft = { it }, ifRight = { error("expected an unsupported platform") })
        )
    }

    @Test
    fun `reports the arm64 linux binary for arm architectures`() {
        assumeTrue(SystemUtils.IS_OS_LINUX)
        System.setProperty("sun.arch.data.model", "64")

        System.setProperty("os.arch", "armv7l")
        assertEquals("linux-arm64", sut.fetchPlatformName().getOrNull())

        System.setProperty("os.arch", "aarch64")
        assertEquals("linux-arm64", sut.fetchPlatformName().getOrNull())
    }

    @Test
    fun `reports the amd64 linux binary for the x86_64 architecture`() {
        assumeTrue(SystemUtils.IS_OS_LINUX)
        System.setProperty("sun.arch.data.model", "64")
        System.setProperty("os.arch", "x86_64")

        assertEquals("linux-amd64", sut.fetchPlatformName().getOrNull())
    }

    @Test
    fun `reports an undefined linux platform for an unknown architecture`() {
        assumeTrue(SystemUtils.IS_OS_LINUX)
        System.setProperty("sun.arch.data.model", "64")
        System.setProperty("os.arch", "ppc64")

        val result = sut.fetchPlatformName()

        assertTrue(result.isLeft())
        assertEquals(
            PlatformError.UNABLE_TO_DEFINE_LINUX_PLATFORM,
            result.fold(ifLeft = { it }, ifRight = { error("expected an undefined platform") })
        )
    }

    private fun unsupportedHost(): Nothing =
        throw AssertionError("This test can only run on 64-bit macOS or Linux hosts")
}
