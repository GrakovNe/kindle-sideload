package org.grakovne.sideload.kindle.common

import mu.KotlinLogging
import net.lingala.zip4j.ZipFile
import net.lingala.zip4j.model.ZipParameters
import org.springframework.stereotype.Service
import java.io.File

@Service
class ZipArchiveService {

    fun unpack(file: File, where: File) = ZipFile(file).extractAll(where.absolutePath)

    // addFolder names the entries after the folder itself, so every file is added under its path
    // relative to content, keeping the archive layout unchanged
    fun pack(content: File, archive: File) = ZipFile(archive).use { zip ->
        content.walkTopDown()
            .filter { it.isFile }
            .forEach { file ->
                val parameters = ZipParameters().apply {
                    fileNameInZip = file.relativeTo(content).invariantSeparatorsPath
                }

                file.inputStream().use { zip.addStream(it, parameters) }
            }
    }

    companion object {
        private val logger = KotlinLogging.logger { }
    }
}
