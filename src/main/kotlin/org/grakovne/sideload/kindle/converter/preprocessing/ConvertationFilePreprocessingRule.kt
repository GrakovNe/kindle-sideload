package org.grakovne.sideload.kindle.converter.preprocessing

import java.io.File

// A small pre-conversion fix of the book file; apply may throw, the orchestrating service isolates the failure.
interface ConvertationFilePreprocessingRule {

    fun isApplicable(file: File): Boolean

    fun apply(file: File)
}
