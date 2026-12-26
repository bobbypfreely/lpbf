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

enum class AbletonVersion(val label: String) {
    LIVE_9("Ableton Live 9"),
    LIVE_10("Ableton Live 10"),
    LIVE_11("Ableton Live 11"),
    LIVE_12("Ableton Live 12"),
    UNKNOWN("Unknown Ableton Version")
}

/**
 * Controls how extracted Ableton samples are laid out on the 8x8 UniPad grid (rows 1..8, cols 1..8).
 */
enum class MappingLayout {
    /**
     * Natural numeric filename sort (e.g., 000.wav -> 001.wav -> ... -> 010.wav),
     * laid out row-by-row from top-left (1,1) to bottom-right (8,8).
     */
    FILENAME_ORDER,

    /**
     * Ascending MIDI note order (RootKey / KeyRange Min / ReceivingNote),
     * laid out row-by-row from top-left (1,1) to bottom-right (8,8).
     */
    ROW_BY_ROW_MIDI_NOTE,

    /**
     * Standard Launchpad User 1 / Drum Rack split-half layout:
     * Notes 36..67 -> Left 4x8 half (cols 1..4, bottom row 8 up to top row 1)
     * Notes 68..99 -> Right 4x8 half (cols 5..8, bottom row 8 up to top row 1)
     */
    SPLIT_4X8_DRUM_RACK
}

data class DrumPadMapping(
    val chain: Int,
    val row: Int,             // UniPad 1-indexed row (1 = top, 8 = bottom)
    val col: Int,             // UniPad 1-indexed col (1 = left, 8 = right)
    val midiNote: Int,        // Standard MIDI note (0..127), or -1 if missing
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
    val detectedSource: String,
    val layoutUsed: MappingLayout,
    val detectedVersion: AbletonVersion = AbletonVersion.UNKNOWN,
    val creatorString: String = ""
)

object AbletonAlsImporter {

    private val audioRegex = Regex(".*\\.(wav|mp3|ogg|flac|aif|aiff|m4a)$", RegexOption.IGNORE_CASE)
    private val leadingDigitsRegex = Regex("^\\d+")

    fun parseDrumRack(
        inputStream: InputStream,
        defaultChain: Int = 1,
        layout: MappingLayout = MappingLayout.FILENAME_ORDER
    ): AlsImportResult {
        val drumRackMappings = mutableListOf<DrumPadMapping>()
        val multiSampleMappings = mutableListOf<DrumPadMapping>()
        var missingNoteCount = 0

        var detectedVersion = AbletonVersion.UNKNOWN
        var creatorString = ""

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

            // MultiSamplePart state (Live 9/10/11/12 Sampler & Simpler)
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
            var currentAbsolutePath: String? = null
            var currentFileName: String? = null
            var currentPartName: String? = null

            var eventType = parser.eventType
            while (eventType != XmlPullParser.END_DOCUMENT) {
                when (eventType) {
                    XmlPullParser.START_TAG -> {
                        depth++
                        when (parser.name) {
                            "Ableton" -> {
                                val major = parser.getAttributeValue(null, "MajorVersion").orEmpty()
                                val minor = parser.getAttributeValue(null, "MinorVersion").orEmpty()
                                val creator = parser.getAttributeValue(null, "Creator").orEmpty()
                                creatorString = creator
                                detectedVersion = detectAbletonVersion(major, minor, creator)
                            }

                            "DrumBranchPreset" -> {
                                insideDrumBranch = true
                                drumBranchDepth = depth
                                currentReceivingNote = null
                                currentRelativePath = null
                                currentAbsolutePath = null
                                currentFileName = null
                                currentPartName = null
                            }

                            "MultiSamplePart" -> {
                                insideMultiSample = true
                                multiSampleDepth = depth
                                currentKeyMin = null
                                currentRootKey = null
                                currentRelativePath = null
                                currentAbsolutePath = null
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
                                val v = parser.getAttributeValue(null, "Value")
                                if (!v.isNullOrBlank()) {
                                    currentRelativePath = v
                                }
                            }

                            // Live 10/11/12 often stores full path under "Path" when RelativePath is empty
                            "Path" -> if (insideFileRef && currentAbsolutePath == null) {
                                val v = parser.getAttributeValue(null, "Value")
                                if (!v.isNullOrBlank()) {
                                    currentAbsolutePath = v
                                }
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
                                    val rawPath = pickBestSamplePath(
                                        relativePath = currentRelativePath,
                                        absolutePath = currentAbsolutePath,
                                        fileName = currentFileName,
                                        partName = currentPartName,
                                        version = detectedVersion
                                    )
                                    val rawNote = currentReceivingNote
                                    if (rawNote != null && !rawPath.isNullOrBlank()) {
                                        drumRackMappings.add(
                                            DrumPadMapping(
                                                chain = defaultChain,
                                                row = -1,
                                                col = -1,
                                                midiNote = normalizeReceivingNote(rawNote, detectedVersion),
                                                sampleFileName = sanitizeFileName(rawPath),
                                                rawRelativePath = rawPath,
                                                padName = currentPartName,
                                                sourceType = AlsSourceType.DRUM_RACK
                                            )
                                        )
                                    } else if (!rawPath.isNullOrBlank()) {
                                        missingNoteCount++
                                    }
                                    insideDrumBranch = false
                                }
                            }

                            "MultiSamplePart" -> {
                                if (insideMultiSample && depth == multiSampleDepth) {
                                    val rawPath = pickBestSamplePath(
                                        relativePath = currentRelativePath,
                                        absolutePath = currentAbsolutePath,
                                        fileName = currentFileName,
                                        partName = currentPartName,
                                        version = detectedVersion
                                    )
                                    val midiNote = currentKeyMin ?: currentRootKey

                                    if (!rawPath.isNullOrBlank()) {
                                        multiSampleMappings.add(
                                            DrumPadMapping(
                                                chain = defaultChain,
                                                row = -1,
                                                col = -1,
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

        val (rawSelected, source) = when {
            drumRackMappings.isNotEmpty() -> drumRackMappings to "Drum Rack (${detectedVersion.label})"
            multiSampleMappings.isNotEmpty() -> multiSampleMappings to "MultiSamplePart (${detectedVersion.label})"
            else -> emptyList<DrumPadMapping>() to "None found (${detectedVersion.label})"
        }

        val laidOut = applyLayout(rawSelected, layout)

        val keySoundText = buildString {
            laidOut.forEach { appendLine(it.toKeySoundLine()) }
        }.trimEnd()

        return AlsImportResult(
            mappings = laidOut,
            keySoundText = keySoundText,
            missingNoteCount = missingNoteCount,
            detectedSource = source,
            layoutUsed = layout,
            detectedVersion = detectedVersion,
            creatorString = creatorString
        )
    }

    private fun detectAbletonVersion(major: String, minor: String, creator: String): AbletonVersion {
        val c = creator.lowercase()
        return when {
            c.contains("live 12") || minor.startsWith("12.") -> AbletonVersion.LIVE_12
            c.contains("live 11") || minor.startsWith("11.") -> AbletonVersion.LIVE_11
            c.contains("live 10") || minor.startsWith("10.") -> AbletonVersion.LIVE_10
            c.contains("live 9") || minor.startsWith("9.") || major == "4" -> AbletonVersion.LIVE_9
            else -> AbletonVersion.UNKNOWN
        }
    }

    private fun pickBestSamplePath(
        relativePath: String?,
        absolutePath: String?,
        fileName: String?,
        partName: String?,
        version: AbletonVersion
    ): String? {
        return when (version) {
            AbletonVersion.LIVE_9 -> {
                relativePath?.takeIf { it.isNotBlank() }
                    ?: fileName?.takeIf { it.isNotBlank() }
                    ?: absolutePath?.takeIf { it.isNotBlank() }
                    ?: partName?.takeIf { audioRegex.matches(it) }
            }
            AbletonVersion.LIVE_10,
            AbletonVersion.LIVE_11,
            AbletonVersion.LIVE_12,
            AbletonVersion.UNKNOWN -> {
                relativePath?.takeIf { it.isNotBlank() }
                    ?: absolutePath?.takeIf { it.isNotBlank() }
                    ?: fileName?.takeIf { it.isNotBlank() }
                    ?: partName?.takeIf { audioRegex.matches(it) }
            }
        }
    }

    private fun normalizeReceivingNote(rawNote: Int, version: AbletonVersion): Int {
        // Ableton stores Drum Rack ReceivingNote inverted as (128 - midiNote) across Live 9-12
        return when (version) {
            AbletonVersion.LIVE_9,
            AbletonVersion.LIVE_10,
            AbletonVersion.LIVE_11,
            AbletonVersion.LIVE_12,
            AbletonVersion.UNKNOWN -> 128 - rawNote
        }
    }

    /**
     * Re-assigns (row, col) coordinates using the chosen [MappingLayout].
     */
    private fun applyLayout(
        items: List<DrumPadMapping>,
        layout: MappingLayout
    ): List<DrumPadMapping> {
        if (items.isEmpty()) return emptyList()
        val unique = items.distinctBy { it.sampleFileName }

        return when (layout) {
            MappingLayout.FILENAME_ORDER -> {
                unique
                    .sortedWith(
                        compareBy<DrumPadMapping> { extractNumericPrefix(it.sampleFileName) }
                            .thenBy { it.sampleFileName.lowercase() }
                    )
                    .take(64)
                    .mapIndexed { index, item ->
                        item.copy(row = (index / 8) + 1, col = (index % 8) + 1)
                    }
            }

            MappingLayout.ROW_BY_ROW_MIDI_NOTE -> {
                unique
                    .sortedWith(
                        compareBy<DrumPadMapping> { if (it.midiNote in 0..127) it.midiNote else Int.MAX_VALUE }
                            .thenBy { extractNumericPrefix(it.sampleFileName) }
                    )
                    .take(64)
                    .mapIndexed { index, item ->
                        item.copy(row = (index / 8) + 1, col = (index % 8) + 1)
                    }
            }

            MappingLayout.SPLIT_4X8_DRUM_RACK -> {
                val withCoords = mutableListOf<DrumPadMapping>()
                val unmapped = mutableListOf<DrumPadMapping>()

                for (item in unique) {
                    val coords = midiNoteToLaunchpadCoords(item.midiNote)
                    if (coords != null) {
                        withCoords.add(item.copy(row = coords.first, col = coords.second))
                    } else {
                        unmapped.add(item)
                    }
                }

                // Fill any remaining unmapped items into open grid slots row-by-row
                val occupied = withCoords.map { it.row to it.col }.toMutableSet()
                var nextSlot = 0
                for (item in unmapped) {
                    while (nextSlot < 64) {
                        val r = (nextSlot / 8) + 1
                        val c = (nextSlot % 8) + 1
                        nextSlot++
                        if (occupied.add(r to c)) {
                            withCoords.add(item.copy(row = r, col = c))
                            break
                        }
                    }
                }

                withCoords
                    .associateBy { it.row to it.col }
                    .values
                    .sortedWith(compareBy({ it.row }, { it.col }))
            }
        }
    }

    private fun extractNumericPrefix(fileName: String): Int {
        return leadingDigitsRegex.find(fileName)?.value?.toIntOrNull() ?: Int.MAX_VALUE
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