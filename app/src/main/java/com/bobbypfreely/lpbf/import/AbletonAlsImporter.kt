package com.bobbypfreely.lpbf.import

import org.xmlpull.v1.XmlPullParser
import org.xmlpull.v1.XmlPullParserFactory
import java.io.BufferedInputStream
import java.io.ByteArrayInputStream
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
     * Natural numeric filename sort (000.wav -> 001.wav -> ...),
     * starting bottom-left (8,1) across to (8,8), then moving up row by row to (1,8).
     */
    FILENAME_ORDER,

    /**
     * Ascending MIDI note order (RootKey / KeyRange Min / ReceivingNote),
     * starting bottom-left (8,1) across to (8,8), then moving up row by row to (1,8).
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

data class AlsParseOutput(
    val drumRackMappings: List<DrumPadMapping>,
    val multiSampleMappings: List<DrumPadMapping>,
    val missingNoteCount: Int
)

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

    internal val audioRegex = Regex(".*\\.(wav|mp3|ogg|flac|aif|aiff|m4a)$", RegexOption.IGNORE_CASE)
    private val leadingDigitsRegex = Regex("^\\d+")

    fun parseDrumRack(
        inputStream: InputStream,
        defaultChain: Int = 1,
        layout: MappingLayout = MappingLayout.FILENAME_ORDER
    ): AlsImportResult {
        val xmlBytes = GZIPInputStream(BufferedInputStream(inputStream)).use { it.readBytes() }

        val (detectedVersion, creatorString) = detectHeader(xmlBytes)

        val parsed = when (detectedVersion) {
            AbletonVersion.LIVE_9 -> Live9AlsParser.parse(xmlBytes, defaultChain)
            AbletonVersion.LIVE_10 -> Live10AlsParser.parse(xmlBytes, defaultChain)
            AbletonVersion.LIVE_11 -> Live11AlsParser.parse(xmlBytes, defaultChain)
            AbletonVersion.LIVE_12 -> Live12AlsParser.parse(xmlBytes, defaultChain)
            AbletonVersion.UNKNOWN -> Live12AlsParser.parse(xmlBytes, defaultChain)
        }

        val (rawSelected, source) = when {
            parsed.drumRackMappings.isNotEmpty() ->
                parsed.drumRackMappings to "Drum Rack (${detectedVersion.label})"
            parsed.multiSampleMappings.isNotEmpty() ->
                parsed.multiSampleMappings to "MultiSamplePart (${detectedVersion.label})"
            else ->
                emptyList<DrumPadMapping>() to "None found (${detectedVersion.label})"
        }

        val laidOut = applyLayout(rawSelected, layout)

        val keySoundText = buildString {
            laidOut.forEach { appendLine(it.toKeySoundLine()) }
        }.trimEnd()

        return AlsImportResult(
            mappings = laidOut,
            keySoundText = keySoundText,
            missingNoteCount = parsed.missingNoteCount,
            detectedSource = source,
            layoutUsed = layout,
            detectedVersion = detectedVersion,
            creatorString = creatorString
        )
    }

    private fun detectHeader(xmlBytes: ByteArray): Pair<AbletonVersion, String> {
        val factory = XmlPullParserFactory.newInstance().apply { isNamespaceAware = false }
        val parser = factory.newPullParser().apply {
            setInput(ByteArrayInputStream(xmlBytes), "UTF-8")
        }

        var eventType = parser.eventType
        while (eventType != XmlPullParser.END_DOCUMENT) {
            if (eventType == XmlPullParser.START_TAG && parser.name == "Ableton") {
                val major = parser.getAttributeValue(null, "MajorVersion").orEmpty()
                val minor = parser.getAttributeValue(null, "MinorVersion").orEmpty()
                val creator = parser.getAttributeValue(null, "Creator").orEmpty()
                val version = detectAbletonVersion(major, minor, creator)
                return version to creator
            }
            eventType = parser.next()
        }
        return AbletonVersion.UNKNOWN to ""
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

    internal fun newParser(xmlBytes: ByteArray): XmlPullParser {
        return XmlPullParserFactory.newInstance()
            .apply { isNamespaceAware = false }
            .newPullParser()
            .apply { setInput(ByteArrayInputStream(xmlBytes), "UTF-8") }
    }

    internal fun sanitizeFileName(rawPath: String): String {
        val normalized = rawPath.replace('\\', '/')
        return normalized.substringAfterLast('/')
            .trim()
            .replace(Regex("\\s+"), "_")
    }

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
                        // Bottom-left (8,1) across to (8,8), then up row by row to (1,8)
                        item.copy(row = 8 - (index / 8), col = (index % 8) + 1)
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
                        // Bottom-left (8,1) across to (8,8), then up row by row to (1,8)
                        item.copy(row = 8 - (index / 8), col = (index % 8) + 1)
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

                // Fill any remaining unmapped items bottom-left (8,1) up to (1,8)
                val occupied = withCoords.map { it.row to it.col }.toMutableSet()
                var nextSlot = 0
                for (item in unmapped) {
                    while (nextSlot < 64) {
                        val r = 8 - (nextSlot / 8)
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
                    .sortedWith(compareBy({ -it.row }, { it.col }))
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
}