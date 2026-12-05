package org.grakovne.sideload.kindle

import org.junit.jupiter.api.Test
import java.io.File
import kotlin.test.assertTrue

/**
 * JUnit 5 silently ignores `@Test` methods that return a value instead of `void`.
 *
 * In Kotlin this happens by accident when a test uses an expression body
 * (`fun test() = runBlocking { ... }`) and its last expression is not `Unit` — for
 * example a trailing Mockito `verify(...)`, which returns the mocked method's type
 * (`ShelfReference`, `Either<...>`, ...). Kotlin infers that type as the function's
 * return type, the compiled method is no longer `void`, and Jupiter drops it without
 * a word — the build stays green while the test never runs.
 *
 * This guard scans every compiled test class and fails the build if any `@Test`
 * method has a non-void return type, so such silent skips cannot come back.
 */
class TestMethodReturnTypeGuardTest {

    @Test
    fun `every JUnit Jupiter test method must return void`() {
        val root = testClassesRoot()
        val offenders = mutableListOf<String>()

        root.walkTopDown()
            .filter { it.isFile && it.extension == "class" }
            .forEach { classFile ->
                val className = classFile
                    .toRelativeString(root)
                    .removeSuffix(".class")
                    .replace(File.separatorChar, '.')

                // initialize = false: we only need the method signatures, never the side effects
                val clazz = runCatching { Class.forName(className, false, javaClass.classLoader) }.getOrNull()
                    ?: return@forEach

                clazz.declaredMethods
                    .filter { it.isAnnotationPresent(Test::class.java) && it.returnType != java.lang.Void.TYPE }
                    .forEach { offenders += "${clazz.name}.${it.name}() -> ${it.returnType.name}" }
            }

        assertTrue(
            offenders.isEmpty(),
            "JUnit 5 silently skips @Test methods that return a value. " +
                "Give them an explicit ': Unit' return type or a block body, or end the body with an assertion:\n" +
                offenders.sorted().joinToString("\n")
        )
    }

    private fun testClassesRoot(): File {
        val codeSource = javaClass.protectionDomain.codeSource
            ?: error("Cannot determine the test classes root: the code source is null")
        val root = File(codeSource.location.toURI())
        require(root.isDirectory) { "The test classes root is not a directory: $root" }
        return root
    }
}
