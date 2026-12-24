package com.bobbypfreely.lpbf.import

import org.xmlpull.v1.XmlPullParser
import org.xmlpull.v1.XmlPullParserFactory
import java.io.BufferedInputStream
import java.io.InputStream
import java.util.zip.GZIPInputStream

/**
 * Drum Rack pad from an Ableton Live (.als) project.
 * Coordinates are UniPad 1-indexed: row 1 = top, 8 = bottom; col 1 = left.
 */
data class DrumPadMapping(
    val chain: Int,
    val row: Int,
    val col: Int,
    val midiNote: Int,
    val sampleFileName: String,
    val rawRelativePath: String,
    val padName: String? = null
) {
    fun toKeySoundLine(loop: Int = 0): String {
        val base = "$chain $row $col $sampleFileName"
        return if (loop > 0) "$base $loop" else base
    }
}

data class AlsImportResult(
    val mappings: List<DrumPadMapping>,
    val keySoundText: String,
    val missingNoteCount: Int
)

/** Streams a GZIP .als and extracts Drum Rack pads into UniPack keySound coordinates. */
object AbletonAlsImporter {

    fun parseDrumRack(
        inputStream: InputStream,
        defaultChain: Int = 1
    ): AlsImportResult {
        val mappings = mutableListOf<DrumPadMapping>()
        var missingNoteCount = 0

        GZIPInputStream(BufferedInputStream(inputStream)).use { gzip ->
            val factory = XmlPullParserFactory.newInstance().apply {
                isNamespaceAware = false
            }
            val parser = factory.newPullParser().apply {
                setInput(gzip, "UTF-8")
            }

            var insideDrumBranch = false
            var branchDepth = 0
            var insideZoneSettings = false
            var insideSampleRef = false
            var insideFileRef = false

            var currentReceivingNote: Int? = null
            var currentRelativePath: String? = null
            var currentSampleName: String? = null
            var currentPadName: String? = null

            var eventType = parser.eventType
            var depth = 0

            while (eventType != XmlPullParser.END_DOCUMENT) {
                when (eventType) {
                    XmlPullParser.START_TAG -> {
                        depth++
                        when (parser.name) {
                            "DrumBranchPreset" -> {
                                insideDrumBranch = true
                                branchDepth = depth
                                currentReceivingNote = null
                                currentRelativePath = null
                                currentSampleName = null
                                currentPadName = null
                            }
                            "ZoneSettings" -> if (insideDrumBranch) insideZoneSettings = true
                            "ReceivingNote" -> if (insideDrumBranch && insideZoneSettings) {
                                parser.getAttributeValue(null, "Value")?.toIntOrNull()?.let { raw ->
                                    currentReceivingNote = raw
                                }
                            }
                            "Name" -> if (insideDrumBranch && currentPadName == null) {
                                currentPadName = parser.getAttributeValue(null, "Value")
                                    ?.takeIf { it.isNotBlank() }
                            }
                            "SampleRef" -> if (insideDrumBranch) insideSampleRef = true
                            "FileRef" -> if (insideSampleRef) insideFileRef = true
                            "RelativePath" -> if (insideFileRef) {
                                currentRelativePath = parser.getAttributeValue(null, "Value")
                            }
                            "Name" -> if (insideFileRef && currentSampleName == null) {
                                currentSampleName = parser.getAttributeValue(null, "Value")
                            }
                        }
                    }
                    XmlPullParser.END_TAG -> {
                        when (parser.name) {
                            "FileRef" -> insideFileRef = false
                            "SampleRef" -> insideSampleRef = false
                            "ZoneSettings" -> insideZoneSettings = false
                            "DrumBranchPreset" -> {
                                if (insideDrumBranch && depth == branchDepth) {
                                    val rawPath = currentRelativePath ?: currentSampleName
                                    val rawNote = currentReceivingNote
                                    if (rawNote != null && !rawPath.isNullOrBlank()) {
                                        // Ableton sometimes stores the note, sometimes 128 - note.
                                        // Keep whichever lands on the 36..99 grid.
                                        val inverted = 128 - rawNote
                                        val midiNote = when {
                                            rawNote in 36..99 -> rawNote
                                            inverted in 36..99 -> inverted
                                            else -> rawNote
                                        }
                                        val coords = midiNoteToLaunchpadCoords(midiNote)
                                        if (coords != null) {
                                            val fileName = sanitizeFileName(rawPath)
                                            mappings.add(
                                                DrumPadMapping(
                                                    chain = defaultChain,
                                                    row = coords.first,
                                                    col = coords.second,
                                                    midiNote = midiNote,
                                                    sampleFileName = fileName,
                                                    rawRelativePath = rawPath,
                                                    padName = currentPadName
                                                )
                                            )
                                        }
                                    } else if (!rawPath.isNullOrBlank()) {
                                        missingNoteCount++
                                    }
                                    insideDrumBranch = false
                                }
                            }
                        }
                        depth--
                    }
                }
                eventType = parser.next()
            }
        }

        val cleanMappings = mappings
            .associateBy { it.row to it.col }
            .values
            .sortedWith(compareBy({ it.row }, { it.col }))

        val keySoundText = buildString {
            cleanMappings.forEach { appendLine(it.toKeySoundLine()) }
        }.trimEnd()

        return AlsImportResult(cleanMappings, keySoundText, missingNoteCount)
    }

    /**
     * Notes 36..99 (C1..D#6) onto an 8x8.
     * 36..67 left half (cols 1-4), 68..99 right half (cols 5-8), bottom-up.
     * Returns 1-indexed (row, col) or null outside the grid.
     */
    fun midiNoteToLaunchpadCoords(midiNote: Int): Pair<Int, Int>? {
        if (midiNote !in 36..99) return null
        val offset = midiNote - 36
        val isRightHalf = offset >= 32
        val localIndex = offset % 32
        val rowFromBottom = localIndex / 4
        val colInHalf = localIndex % 4
        val uniPadRow = 8 - rowFromBottom
        val uniPadCol = if (isRightHalf) colInHalf + 5 else colInHalf + 1
        return uniPadRow to uniPadCol
    }

    private fun sanitizeFileName(rawPath: String): String {
        val normalized = rawPath.replace('\\', '/')
        val fileOnly = normalized.substringAfterLast('/')
        return fileOnly.trim().replace(Regex("\\s+"), "_")
    }
}
