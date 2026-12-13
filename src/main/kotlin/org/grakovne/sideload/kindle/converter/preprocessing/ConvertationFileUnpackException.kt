package org.grakovne.sideload.kindle.converter.preprocessing

// the reason of this exception is shown to the user as the failure reason of the task
class ConvertationFileUnpackException(
    val reason: String,
    cause: Throwable? = null
) : RuntimeException(reason, cause)
