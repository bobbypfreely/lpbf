package com.bobbypfreely.lpbf.import

import android.content.Context
import android.net.Uri
import androidx.documentfile.provider.DocumentFile
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream

/** Summary returned after copying Ableton samples into UniPack/sounds/. */
data class SampleRelinkResult(
    val copiedCount: Int,
    val missingSamples: List<DrumPadMapping>,
    val failedCopies: List<Pair<DrumPadMapping, String>>
) {
    val isComplete: Boolean
        get() = missingSamples.isEmpty() && failedCopies.isEmpty()
}

/**
 * Walks a user-picked Ableton project folder once and copies every sample
 * referenced by [AbletonAlsImporter] into `<uniPackDir>/sounds/`.
 */
object AbletonSampleRelinker {

    private val audioExtensions = setOf("wav", "mp3", "ogg", "flac", "aif", "aiff", "m4a")

    suspend fun relinkAndCopySamples(
        context: Context,
        abletonFolderTreeUri: Uri,
        importResult: AlsImportResult,
        uniPackDir: File,
        onProgress: ((current: Int, total: Int, fileName: String) -> Unit)? = null
    ): SampleRelinkResult = withContext(Dispatchers.IO) {
        val rootDoc = DocumentFile.fromTreeUri(context, abletonFolderTreeUri)
            ?: return@withContext SampleRelinkResult(
                copiedCount = 0,
                missingSamples = importResult.mappings,
                failedCopies = emptyList()
            )

        val soundsDir = File(uniPackDir, "sounds").apply { if (!exists()) mkdirs() }

        val byRelativePath = mutableMapOf<String, DocumentFile>()
        val byFileName = mutableMapOf<String, DocumentFile>()
        indexAudioFiles(rootDoc, "", byRelativePath, byFileName)

        var copiedCount = 0
        val missingSamples = mutableListOf<DrumPadMapping>()
        val failedCopies = mutableListOf<Pair<DrumPadMapping, String>>()

        val uniqueMappings = importResult.mappings.distinctBy { it.sampleFileName }
        val total = uniqueMappings.size

        uniqueMappings.forEachIndexed { index, mapping ->
            onProgress?.invoke(index + 1, total, mapping.sampleFileName)
            val sourceDoc = findMatchingDocument(mapping, byRelativePath, byFileName)
            if (sourceDoc == null) {
                missingSamples.add(mapping)
                return@forEachIndexed
            }
            val destFile = File(soundsDir, mapping.sampleFileName)
            try {
                copyDocumentToFile(context, sourceDoc.uri, destFile)
                copiedCount++
            } catch (e: Exception) {
                failedCopies.add(mapping to (e.message ?: "Unknown copy error"))
            }
        }

        SampleRelinkResult(copiedCount, missingSamples, failedCopies)
    }

    private fun indexAudioFiles(
        dir: DocumentFile,
        currentRelativePath: String,
        byRelativePath: MutableMap<String, DocumentFile>,
        byFileName: MutableMap<String, DocumentFile>
    ) {
        val children = dir.listFiles()
        for (child in children) {
            val name = child.name ?: continue
            val relPath = if (currentRelativePath.isEmpty()) name.lowercase()
            else "$currentRelativePath/${name.lowercase()}"
            if (child.isDirectory) {
                indexAudioFiles(child, relPath, byRelativePath, byFileName)
            } else if (child.isFile) {
                val ext = name.substringAfterLast('.', "").lowercase()
                if (ext in audioExtensions) {
                    byRelativePath.putIfAbsent(relPath, child)
                    byFileName.putIfAbsent(name.lowercase(), child)
                }
            }
        }
    }

    private fun findMatchingDocument(
        mapping: DrumPadMapping,
        byRelativePath: Map<String, DocumentFile>,
        byFileName: Map<String, DocumentFile>
    ): DocumentFile? {
        val normalizedRaw = mapping.rawRelativePath.replace('\\', '/').trimStart('/').lowercase()
        byRelativePath[normalizedRaw]?.let { return it }
        if (normalizedRaw.contains('/')) {
            byRelativePath.entries.firstOrNull { (indexedPath, _) ->
                indexedPath.endsWith("/$normalizedRaw") || indexedPath == normalizedRaw
            }?.value?.let { return it }
        }
        val rawFileName = normalizedRaw.substringAfterLast('/')
        byFileName[rawFileName]?.let { return it }
        return byFileName[mapping.sampleFileName.lowercase()]
    }

    private fun copyDocumentToFile(context: Context, sourceUri: Uri, destFile: File) {
        val input = context.contentResolver.openInputStream(sourceUri)
            ?: error("Unable to open InputStream for $sourceUri")
        input.use { inStream ->
            FileOutputStream(destFile).use { outStream ->
                inStream.copyTo(outStream, bufferSize = 16 * 1024)
            }
        }
    }
}
