package com.bobbypfreely.lpbf.import

import org.xmlpull.v1.XmlPullParser
import org.xmlpull.v1.XmlPullParserFactory
import java.io.BufferedInputStream
import java.io.InputStream
import java.util.zip.GZIPInputStream

enum class AlsSourceType {
    DRUM_RACK,
    INSTRUMENT_RACK_OR_SIMPLER,
    AUDIO_CLIP
}

/**
 * Represents a single sound extracted from an Ableton Live (.als) project.
 */
data class DrumPadMapping(
    val chain: Int,
    val row: Int,             // UniPad 1-indexed row (1 = top, 8 = bottom)
    val col: Int,             // UniPad 1-indexed col (1 = left, 8 = right)
    val midiNote: Int,        // Standard MIDI note (36..99) or auto-assigned slot
    val sampleFileName: String,
    val rawRelativePath: String,
    val padName: String? = null,
    val sourceType: AlsSourceType = AlsSourceType.DRUM_RACK
) {
    /** Formats directly as a UniPad keySound line: `<chain> <row> <col> <filename>` */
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

/**
 * Universal streaming Ableton .als XML importer.
 * Checks for:
 *  1. Drum Racks (<DrumBranchPreset>)
 *  2. Instrument Racks / Simpler / Sampler (<InstrumentBranchPreset>, <OriginalSimpler>, <MultiSampler>)
 *  3. Audio Clips (<AudioClip>) when no pad rack is used
 */
object AbletonAlsImporter {

    fun parseDrumRack(
        inputStream: InputStream,
        defaultChain: Int = 1
    ): AlsImportResult {
        val drumRackMappings = mutableListOf<DrumPadMapping>()
        val simplerMappings = mutableListOf<DrumPadMapping>()
        val audioClipPaths = mutableListOf<Pair<String, String?>>() // Pair(rawPath, clipName)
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

            // Instrument Rack / Simpler / Sampler state
            var insideSimpler = false
            var simplerDepth = 0

            // Audio Clip state
            var insideAudioClip = false
            var audioClipDepth = 0

            var insideZoneSettings = false
            var insideSampleRef = false
            var insideFileRef = false

            var currentReceivingNote: Int? = null
            var currentKeyRangeMin: Int? = null
            var currentRelativePath: String? = null
            var currentSampleName: String? = null
            var currentPadName: String? = null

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
                                currentSampleName = null
                                currentPadName = null
                            }

                            "OriginalSimpler", "MultiSampler", "InstrumentBranchPreset" -> {
                                if (!insideDrumBranch && !insideSimpler) {
                                    insideSimpler = true
                                    simplerDepth = depth
                                    currentKeyRangeMin = null
                                    currentRelativePath = null
                                    currentSampleName = null
                                    currentPadName = null
                                }
                            }

                            "AudioClip" -> {
                                if (!insideDrumBranch && !insideSimpler) {
                                    insideAudioClip = true
                                    audioClipDepth = depth
                                    currentRelativePath = null
                                    currentSampleName = null
                                    currentPadName = null
                                }
                            }

                            "ZoneSettings" -> if (insideDrumBranch || insideSimpler) {
                                insideZoneSettings = true
                            }

                            "ReceivingNote" -> if (insideDrumBranch && insideZoneSettings) {
                                parser.getAttributeValue(null, "Value")?.toIntOrNull()?.let {
                                    currentReceivingNote = it
                                }
                            }

                            "KeyRange" -> if (insideSimpler) {
                                // Some Instrument Racks store MIDI range in <Min Value="36"/> inside <KeyRange>
                            }

                            "Min" -> if (insideSimpler && currentKeyRangeMin == null) {
                                parser.getAttributeValue(null, "Value")?.toIntOrNull()?.let {
                                    if (it in 0..127) currentKeyRangeMin = it
                                }
                            }

                            "Name" -> if ((insideDrumBranch || insideSimpler || insideAudioClip) && !insideFileRef && currentPadName == null) {
                                currentPadName = parser.getAttributeValue(null, "Value")
                                    ?.takeIf { it.isNotBlank() }
                            }

                            "SampleRef" -> if (insideDrumBranch || insideSimpler || insideAudioClip) {
                                insideSampleRef = true
                            }

                            "FileRef" -> if (insideSampleRef) {
                                insideFileRef = true
                            }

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
                                if (insideDrumBranch && depth == drumBranchDepth) {
                                    val rawPath = currentRelativePath ?: currentSampleName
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
                                                    padName = currentPadName,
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

                            "OriginalSimpler", "MultiSampler", "InstrumentBranchPreset" -> {
                                if (insideSimpler && depth == simplerDepth) {
                                    val rawPath = currentRelativePath ?: currentSampleName
                                    if (!rawPath.isNullOrBlank()) {
                                        val midiNote = currentKeyRangeMin ?: -1
                                        val coords = if (midiNote in 36..99) {
                                            midiNoteToLaunchpadCoords(midiNote)
                                        } else null

                                        simplerMappings.add(
                                            DrumPadMapping(
                                                chain = defaultChain,
                                                row = coords?.first ?: -1,
                                                col = coords?.second ?: -1,
                                                midiNote = midiNote,
                                                sampleFileName = sanitizeFileName(rawPath),
                                                rawRelativePath = rawPath,
                                                padName = currentPadName,
                                                sourceType = AlsSourceType.INSTRUMENT_RACK_OR_SIMPLER
                                            )
                                        )
                                    }
                                    insideSimpler = false
                                }
                            }

                            "AudioClip" -> {
                                if (insideAudioClip && depth == audioClipDepth) {
                                    val rawPath = currentRelativePath ?: currentSampleName
                                    if (!rawPath.isNullOrBlank()) {
                                        audioClipPaths.add(rawPath to currentPadName)
                                    }
                                    insideAudioClip = false
                                }
                            }
                        }
                        depth--
                    }
                }
                eventType = parser.next()
            }
        }

        // Priority: 1. Drum Racks -> 2. Instrument Racks/Simpler -> 3. Raw Audio Clips
        val (selectedMappings, detectedSource) = when {
            drumRackMappings.isNotEmpty() -> {
                drumRackMappings
                    .associateBy { it.row to it.col }
                    .values
                    .sortedWith(compareBy({ it.row }, { it.col })) to "Drum Rack"
            }

            simplerMappings.isNotEmpty() -> {
                // Auto-assign sequential grid coordinates for any Simpler/Instrument Rack without a MIDI note
                var nextSlot = 0
                val assigned = simplerMappings.distinctBy { it.sampleFileName }.map { item ->
                    if (item.row in 1..8 && item.col in 1..8) {
                        item
                    } else {
                        val row = (nextSlot / 8) + 1
                        val col = (nextSlot % 8) + 1
                        nextSlot++
                        item.copy(row = row.coerceAtMost(8), col = col)
                    }
                }.take(64)
                assigned to "Instrument Rack / Simpler"
            }

            audioClipPaths.isNotEmpty() -> {
                val mappedClips = audioClipPaths
                    .distinctBy { sanitizeFileName(it.first) }
                    .take(64)
                    .mapIndexed { index, (rawPath, clipName) ->
                        val row = (index / 8) + 1
                        val col = (index % 8) + 1
                        DrumPadMapping(
                            chain = defaultChain,
                            row = row,
                            col = col,
                            midiNote = 36 + index,
                            sampleFileName = sanitizeFileName(rawPath),
                            rawRelativePath = rawPath,
                            padName = clipName,
                            sourceType = AlsSourceType.AUDIO_CLIP
                        )
                    }
                mappedClips to "Audio Clips"
            }

            else -> emptyList<DrumPadMapping>() to "None found"
        }

        val keySoundText = buildString {
            selectedMappings.forEach { mapping ->
                appendLine(mapping.toKeySoundLine())
            }
        }.trimEnd()

        return AlsImportResult(
            mappings = selectedMappings,
            keySoundText = keySoundText,
            missingNoteCount = missingNoteCount,
            detectedSource = detectedSource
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