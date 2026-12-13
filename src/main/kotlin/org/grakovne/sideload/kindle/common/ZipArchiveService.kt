package org.grakovne.sideload.kindle.common

import mu.KotlinLogging
import net.lingala.zip4j.ZipFile
import net.lingala.zip4j.model.UnzipParameters
import org.springframework.stereotype.Service
import java.io.File

@Service
class ZipArchiveService {

    // zip4j extracts symlink entries as real links by default, and they must not point outside the extraction folder
    fun unpack(file: File, where: File) = ZipFile(file)
        .extractAll(where.absolutePath, UnzipParameters().apply { isExtractSymbolicLinks = false })

    companion object {
        private val logger = KotlinLogging.logger { }
    }
}
