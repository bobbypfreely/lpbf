package com.bobbypfreely.lpbf.import

import org.xmlpull.v1.XmlPullParser
import org.xmlpull.v1.XmlPullParserFactory
import java.io.BufferedInputStream
import java.io.InputStream
import java.util.zip.GZIPInputStream

enum class AlsSourceType {
    DRUM_RACK,
    MULTI_SAMPLE_PART
}

data class DrumPadMapping(
    val chain: Int,
    val row: Int,             // UniPad 1-indexed row (1 = top, 8 = bottom)
    val col: Int,             // UniPad 1-indexed col (1 = left, 8 = right)
    val midiNote: Int,        // Standard MIDI note (36 = C1 .. 99 = D#6)
    val sampleFileName: String,
    val rawRelativePath: String,
    val padName: String? = null,
    val sourceType: AlsSourceType = AlsSourceType.MULTI_SAMPLE_PART
) {
    fun toKeySoundLine(loop: Int = 0): String {
        val base = "$chain $row $col $sampleFileName"
        return if (loop > 0) "$base $loop" else base
    }
}

data class AlsImportResult(
    val mappings: List<DrumPadMapping>,
    val keySoundText: String,
    val missingNoteCount: Int,
    val detectedSource: String
)

object AbletonAlsImporter {

    private val audioRegex = Regex(".*\\.(wav|mp3|ogg|flac|aif|aiff|m4a)$", RegexOption.IGNORE_CASE)

    fun parseDrumRack(
        inputStream: InputStream,
        defaultChain: Int = 1
    ): AlsImportResult {
        val drumRackMappings = mutableListOf<DrumPadMapping>()
        val multiSampleMappings = mutableListOf<DrumPadMapping>()
        var missingNoteCount = 0

        GZIPInputStream(BufferedInputStream(inputStream)).use { gzip ->
            val factory = XmlPullParserFactory.newInstance().apply {
                isNamespaceAware = false
            }
            val parser = factory.newPullParser().apply {
                setInput(gzip, "UTF-8")
            }

            var depth = 0

            // Drum Rack state
            var insideDrumBranch = false
            var drumBranchDepth = 0

            // MultiSamplePart state (used by Live 9 Sampler / Launchpad covers)
            var insideMultiSample = false
            var multiSampleDepth = 0

            var insideZoneSettings = false
            var insideKeyRange = false
            var insideSampleRef = false
            var insideFileRef = false

            var currentReceivingNote: Int? = null
            var currentKeyMin: Int? = null
            var currentRootKey: Int? = null
            var currentRelativePath: String? = null
            var currentFileName: String? = null
            var currentPartName: String? = null

            var eventType = parser.eventType
            while (eventType != XmlPullParser.END_DOCUMENT) {
                when (eventType) {
                    XmlPullParser.START_TAG -> {
                        depth++
                        when (parser.name) {
                            "DrumBranchPreset" -> {
                                insideDrumBranch = true
                                drumBranchDepth = depth
                                currentReceivingNote = null
                                currentRelativePath = null
                                currentFileName = null
                                currentPartName = null
                            }

                            "MultiSamplePart" -> {
                                insideMultiSample = true
                                multiSampleDepth = depth
                                currentKeyMin = null
                                currentRootKey = null
                                currentRelativePath = null
                                currentFileName = null
                                currentPartName = null
                            }

                            "ZoneSettings" -> if (insideDrumBranch) insideZoneSettings = true
                            "KeyRange" -> if (insideMultiSample) insideKeyRange = true
                            "SampleRef" -> if (insideDrumBranch || insideMultiSample) insideSampleRef = true
                            "FileRef" -> if (insideSampleRef) insideFileRef = true

                            "ReceivingNote" -> if (insideDrumBranch && insideZoneSettings) {
                                parser.getAttributeValue(null, "Value")?.toIntOrNull()?.let {
                                    currentReceivingNote = it
                                }
                            }

                            "Min" -> if (insideMultiSample && insideKeyRange && currentKeyMin == null) {
                                parser.getAttributeValue(null, "Value")?.toIntOrNull()?.let {
                                    currentKeyMin = it
                                }
                            }

                            "RootKey" -> if (insideMultiSample && currentRootKey == null) {
                                parser.getAttributeValue(null, "Value")?.toIntOrNull()?.let {
                                    currentRootKey = it
                                }
                            }

                            "RelativePath" -> if (insideFileRef) {
                                currentRelativePath = parser.getAttributeValue(null, "Value")
                            }

                            "Name" -> {
                                val v = parser.getAttributeValue(null, "Value")
                                if (!v.isNullOrBlank()) {
                                    if (insideFileRef && currentFileName == null) {
                                        currentFileName = v
                                    } else if ((insideDrumBranch || insideMultiSample) && !insideFileRef && currentPartName == null) {
                                        currentPartName = v
                                    }
                                }
                            }
                        }
                    }

                    XmlPullParser.END_TAG -> {
                        when (parser.name) {
                            "FileRef" -> insideFileRef = false
                            "SampleRef" -> insideSampleRef = false
                            "ZoneSettings" -> insideZoneSettings = false
                            "KeyRange" -> insideKeyRange = false

                            "DrumBranchPreset" -> {
                                if (insideDrumBranch && depth == drumBranchDepth) {
                                    val rawPath = currentRelativePath ?: currentFileName
                                    val rawNote = currentReceivingNote
                                    if (rawNote != null && !rawPath.isNullOrBlank()) {
                                        val midiNote = 128 - rawNote
                                        val coords = midiNoteToLaunchpadCoords(midiNote)
                                        if (coords != null) {
                                            drumRackMappings.add(
                                                DrumPadMapping(
                                                    chain = defaultChain,
                                                    row = coords.first,
                                                    col = coords.second,
                                                    midiNote = midiNote,
                                                    sampleFileName = sanitizeFileName(rawPath),
                                                    rawRelativePath = rawPath,
                                                    padName = currentPartName,
                                                    sourceType = AlsSourceType.DRUM_RACK
                                                )
                                            )
                                        }
                                    } else if (!rawPath.isNullOrBlank()) {
                                        missingNoteCount++
                                    }
                                    insideDrumBranch = false
                                }
                            }

                            "MultiSamplePart" -> {
                                if (insideMultiSample && depth == multiSampleDepth) {
                                    // Prefer FileRef Name/RelativePath, fall back to MultiSamplePart Name if it ends with .wav etc.
                                    val rawPath = currentRelativePath
                                        ?.takeIf { it.isNotBlank() }
                                        ?: currentFileName?.takeIf { it.isNotBlank() }
                                        ?: currentPartName?.takeIf { audioRegex.matches(it) }

                                    val midiNote = currentKeyMin ?: currentRootKey

                                    if (!rawPath.isNullOrBlank()) {
                                        val coords = midiNote?.let { midiNoteToLaunchpadCoords(it) }
                                        multiSampleMappings.add(
                                            DrumPadMapping(
                                                chain = defaultChain,
                                                row = coords?.first ?: -1,
                                                col = coords?.second ?: -1,
                                                midiNote = midiNote ?: -1,
                                                sampleFileName = sanitizeFileName(rawPath),
                                                rawRelativePath = rawPath,
                                                padName = currentPartName,
                                                sourceType = AlsSourceType.MULTI_SAMPLE_PART
                                            )
                                        )
                                    }
                                    insideMultiSample = false
                                }
                            }
                        }
                        depth--
                    }
                }
                eventType = parser.next()
            }
        }

        val (selected, source) = when {
            drumRackMappings.isNotEmpty() -> {
                drumRackMappings
                    .associateBy { it.row to it.col }
                    .values
                    .sortedWith(compareBy({ it.row }, { it.col })) to "Drum Rack"
            }

            multiSampleMappings.isNotEmpty() -> {
                var nextSlot = 0
                val mapped = multiSampleMappings
                    .distinctBy { it.sampleFileName }
                    .map { item ->
                        if (item.row in 1..8 && item.col in 1..8) {
                            item
                        } else {
                            val row = (nextSlot / 8) + 1
                            val col = (nextSlot % 8) + 1
                            nextSlot++
                            item.copy(row = row.coerceAtMost(8), col = col)
                        }
                    }
                    .take(64)
                    .sortedWith(compareBy({ it.row }, { it.col }))
                mapped to "MultiSamplePart (Live 9 Sampler)"
            }

            else -> emptyList<DrumPadMapping>() to "None found"
        }

        val keySoundText = buildString {
            selected.forEach { appendLine(it.toKeySoundLine()) }
        }.trimEnd()

        return AlsImportResult(
            mappings = selected,
            keySoundText = keySoundText,
            missingNoteCount = missingNoteCount,
            detectedSource = source
        )
    }

    fun midiNoteToLaunchpadCoords(midiNote: Int): Pair<Int, Int>? {
        if (midiNote !in 36..99) return null
        val offset = midiNote - 36
        val isRightHalf = offset >= 32
        val localIndex = offset % 32
        val rowFromBottom = localIndex / 4
        val colInHalf = localIndex % 4
        return (8 - rowFromBottom) to (if (isRightHalf) colInHalf + 5 else colInHalf + 1)
    }

    private fun sanitizeFileName(rawPath: String): String {
        val normalized = rawPath.replace('\\', '/')
        return normalized.substringAfterLast('/')
            .trim()
            .replace(Regex("\\s+"), "_")
    }
}