package org.grakovne.sideload.kindle.converter.binary.reference.domain

enum class BinaryError {
    UNABLE_TO_FETCH_BINARY,
    UNABLE_TO_FETCH_BINARY_NO_CONTENT,
    UNABLE_TO_FETCH_BINARY_NO_REQUIRED_PLATFORM,
    NO_NEWEST_VERSIONS,
    UNABLE_TO_UNPACK_BINARY,
    UNABLE_TO_STORE_BINARY
}
