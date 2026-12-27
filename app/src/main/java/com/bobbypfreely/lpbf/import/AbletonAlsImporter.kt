package com.bobbypfreely.lpbf.import

import org.xmlpull.v1.XmlPullParser
import org.xmlpull.v1.XmlPullParserFactory
import java.io.BufferedInputStream
import java.io.ByteArrayInputStream
import java.io.File
import java.io.FileInputStream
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
    /** Orders pads chronologically by the first time their MIDI note fires in the song. */
    FIRST_PLAYED_ORDER,
    FILENAME_ORDER,
    ROW_BY_ROW_MIDI_NOTE,
    SPLIT_4X8_DRUM_RACK
}

data class PadLaunchEvent(
    val midiNote: Int,
    val timeBeats: Double,
    val durationBeats: Double = 0.25,
    val velocity: Int = 100,
    val row: Int = -1,
    val col: Int = -1,
    val sampleFileName: String = ""
)

data class LightshowEvent(
    val trackName: String,
    val midiNote: Int,
    val timeBeats: Double,
    val durationBeats: Double,
    val velocity: Int,   // In Launchpad lightshows, velocity (0..127) maps directly to LED color
    val row: Int = -1,
    val col: Int = -1
)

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
    val timeline: List<PadLaunchEvent>,
    val lightshowEvents: List<LightshowEvent> = emptyList(),
    val keySoundText: String,
    val missingNoteCount: Int,
    val detectedSource: String,
    val layoutUsed: MappingLayout,
    val detectedVersion: AbletonVersion = AbletonVersion.UNKNOWN,
    val creatorString: String = "",
    val stoppedAtSample: String? = null,
    val scannedMidiFileCount: Int = 0
)

/**
 * Lightweight, zero-dependency Standard MIDI File (.mid/.midi) parser for external lightshow files.
 */
object StandardMidiFileParser {

    fun findMidiFilesNearAls(alsFile: File): List<File> {
        val rootDir = alsFile.parentFile ?: return emptyList()
        if (!rootDir.exists() || !rootDir.isDirectory) return emptyList()
        return rootDir.walkTopDown()
            .onEnter { dir -> !dir.name.startsWith(".") && dir.name != "Backup" && dir.name != "__MACOSX" }
            .filter { file ->
                file.isFile && (file.extension.equals("mid", true) || file.extension.equals("midi", true))
            }
            .sortedBy { it.absolutePath.lowercase() }
            .toList()
    }

    fun parseMidiFile(file: File): List<LightshowEvent> {
        return try {
            val bytes = file.readBytes()
            parseMidiBytes(bytes, file.nameWithoutExtension)
        } catch (_: Exception) {
            emptyList()
        }
    }

    fun parseMidiBytes(bytes: ByteArray, defaultTrackName: String): List<LightshowEvent> {
        if (bytes.size < 14) return emptyList()
        if (bytes[0] != 'M'.code.toByte() || bytes[1] != 'T'.code.toByte() ||
            bytes[2] != 'h'.code.toByte() || bytes[3] != 'd'.code.toByte()
        ) return emptyList()

        val headerLen = readInt32(bytes, 4)
        val numTracks = readUInt16(bytes, 10)
        val division = readUInt16(bytes, 12)
        val ticksPerQuarter = if ((division and 0x8000) == 0 && division > 0) division.toDouble() else 480.0

        val events = mutableListOf<LightshowEvent>()
        var offset = 8 + headerLen

        for (t in 0 until numTracks) {
            if (offset + 8 > bytes.size) break
            if (bytes[offset] != 'M'.code.toByte() || bytes[offset + 1] != 'T'.code.toByte() ||
                bytes[offset + 2] != 'r'.code.toByte() || bytes[offset + 3] != 'k'.code.toByte()
            ) break

            val trackLen = readInt32(bytes, offset + 4)
            offset += 8
            val trackEnd = (offset + trackLen).coerceAtMost(bytes.size)

            var pos = offset
            var currentTick = 0L
            var runningStatus = 0
            var trackName = defaultTrackName
            val activeNotes = mutableMapOf<Int, Pair<Long, Int>>() // note -> (startTick, velocity)

            while (pos < trackEnd) {
                val (delta, nextPos) = readVarLen(bytes, pos, trackEnd)
                pos = nextPos
                currentTick += delta
                if (pos >= trackEnd) break

                var status = bytes[pos].toInt() and 0xFF
                if (status < 0x80) {
                    status = runningStatus
                } else {
                    pos++
                    if (status < 0xF0) runningStatus = status
                }

                when {
                    status == 0xFF -> {
                        if (pos >= trackEnd) break
                        val metaType = bytes[pos++].toInt() and 0xFF
                        val (lenLong, dataPos) = readVarLen(bytes, pos, trackEnd)
                        val len = lenLong.toInt()
                        pos = dataPos
                        if (metaType == 0x03 && len > 0 && pos + len <= trackEnd) {
                            val name = String(bytes, pos, len, Charsets.UTF_8).trim()
                            if (name.isNotEmpty()) trackName = name
                        }
                        pos = (pos + len).coerceAtMost(trackEnd)
                    }
                    status == 0xF0 || status == 0xF7 -> {
                        val (lenLong, dataPos) = readVarLen(bytes, pos, trackEnd)
                        val len = lenLong.toInt()
                        pos = (dataPos + len).coerceAtMost(trackEnd)
                    }
                    (status and 0xF0) == 0x90 -> { // Note On
                        if (pos + 2 > trackEnd) break
                        val note = bytes[pos++].toInt() and 0x7F
                        val vel = bytes[pos++].toInt() and 0x7F
                        if (vel > 0) {
                            activeNotes[note] = currentTick to vel
                        } else {
                            flushNote(activeNotes, note, currentTick, ticksPerQuarter, trackName, events)
                        }
                    }
                    (status and 0xF0) == 0x80 -> { // Note Off
                        if (pos + 2 > trackEnd) break
                        val note = bytes[pos++].toInt() and 0x7F
                        pos++ // velocity
                        flushNote(activeNotes, note, currentTick, ticksPerQuarter, trackName, events)
                    }
                    (status and 0xF0) == 0xA0 || (status and 0xF0) == 0xB0 || (status and 0xF0) == 0xE0 -> {
                        pos = (pos + 2).coerceAtMost(trackEnd)
                    }
                    (status and 0xF0) == 0xC0 || (status and 0xF0) == 0xD0 -> {
                        pos = (pos + 1).coerceAtMost(trackEnd)
                    }
                    else -> break
                }
            }

            // Close any hanging notes at track end
            for (note in activeNotes.keys.toList()) {
                flushNote(activeNotes, note, currentTick, ticksPerQuarter, trackName, events)
            }

            offset = trackEnd
        }

        return events.sortedWith(compareBy({ it.timeBeats }, { it.midiNote }))
    }

    private fun flushNote(
        activeNotes: MutableMap<Int, Pair<Long, Int>>,
        note: Int,
        endTick: Long,
        ticksPerQuarter: Double,
        trackName: String,
        out: MutableList<LightshowEvent>
    ) {
        val started = activeNotes.remove(note) ?: return
        val startBeats = started.first / ticksPerQuarter
        val durationBeats = ((endTick - started.first).coerceAtLeast(1L)) / ticksPerQuarter
        val coords = AbletonAlsImporter.midiNoteToLaunchpadCoords(note)
        out.add(
            LightshowEvent(
                trackName = trackName,
                midiNote = note,
                timeBeats = startBeats,
                durationBeats = durationBeats,
                velocity = started.second,
                row = coords?.first ?: -1,
                col = coords?.second ?: -1
            )
        )
    }

    private fun readInt32(b: ByteArray, off: Int): Int =
        ((b[off].toInt() and 0xFF) shl 24) or
            ((b[off + 1].toInt() and 0xFF) shl 16) or
            ((b[off + 2].toInt() and 0xFF) shl 8) or
            (b[off + 3].toInt() and 0xFF)

    private fun readUInt16(b: ByteArray, off: Int): Int =
        ((b[off].toInt() and 0xFF) shl 8) or (b[off + 1].toInt() and 0xFF)

    private fun readVarLen(b: ByteArray, start: Int, limit: Int): Pair<Long, Int> {
        var value = 0L
        var pos = start
        while (pos < limit) {
            val byte = b[pos++].toInt() and 0xFF
            value = (value shl 7) or (byte and 0x7F).toLong()
            if ((byte and 0x80) == 0) break
        }
        return value to pos
    }
}

object AlsTimelineParser {

    private val lightshowTrackHints = listOf("light", "led", "color", "colour", "lp", "launchpad", "visual", "fx")

    fun parseTimeline(
        xmlBytes: ByteArray,
        mappings: List<DrumPadMapping>
    ): List<PadLaunchEvent> {
        val midiEvents = mutableListOf<PadLaunchEvent>()
        val audioEvents = mutableListOf<PadLaunchEvent>()
        val noteByFileName = mappings
            .filter { it.midiNote in 0..127 }
            .associate { it.sampleFileName.lowercase() to it.midiNote }

        val parser = AbletonAlsImporter.newParser(xmlBytes)

        var inMidiClip = false
        var inAudioClip = false
        var clipStartTime = 0.0
        var inKeyTracks = false
        var currentMidiKey = -1

        var eventType = parser.eventType
        while (eventType != XmlPullParser.END_DOCUMENT) {
            when (eventType) {
                XmlPullParser.START_TAG -> {
                    when (parser.name) {
                        "MidiClip" -> {
                            inMidiClip = true
                            clipStartTime = parser.getAttributeValue(null, "Time")
                                ?.toDoubleOrNull() ?: 0.0
                        }
                        "AudioClip" -> {
                            inAudioClip = true
                            clipStartTime = parser.getAttributeValue(null, "Time")
                                ?.toDoubleOrNull() ?: 0.0
                        }
                        "KeyTracks" -> if (inMidiClip) inKeyTracks = true
                        "MidiKey" -> if (inKeyTracks) {
                            currentMidiKey = parser.getAttributeValue(null, "Value")
                                ?.toIntOrNull() ?: -1
                        }
                        "MidiNoteEvent" -> if (inKeyTracks && currentMidiKey in 0..127) {
                            val relTime = parser.getAttributeValue(null, "Time")
                                ?.toDoubleOrNull() ?: 0.0
                            val duration = parser.getAttributeValue(null, "Duration")
                                ?.toDoubleOrNull() ?: 0.25
                            val velocity = parser.getAttributeValue(null, "Velocity")
                                ?.toFloatOrNull()?.toInt() ?: 100
                            val isEnabled = parser.getAttributeValue(null, "IsEnabled")
                                ?.toBooleanStrictOrNull() ?: true
                            if (isEnabled) {
                                midiEvents.add(
                                    PadLaunchEvent(
                                        midiNote = currentMidiKey,
                                        timeBeats = clipStartTime + relTime,
                                        durationBeats = duration,
                                        velocity = velocity
                                    )
                                )
                            }
                        }
                        "Name" -> if (inAudioClip) {
                            val rawVal = parser.getAttributeValue(null, "Value").orEmpty()
                            if (AbletonAlsImporter.audioRegex.matches(rawVal)) {
                                val cleanName = AbletonAlsImporter.sanitizeFileName(rawVal)
                                val mappedNote = noteByFileName[cleanName.lowercase()] ?: -1
                                if (mappedNote in 0..127) {
                                    audioEvents.add(
                                        PadLaunchEvent(
                                            midiNote = mappedNote,
                                            timeBeats = clipStartTime,
                                            sampleFileName = cleanName
                                        )
                                    )
                                }
                            }
                        }
                    }
                }
                XmlPullParser.END_TAG -> {
                    when (parser.name) {
                        "MidiKey" -> currentMidiKey = -1
                        "KeyTracks" -> inKeyTracks = false
                        "MidiClip" -> {
                            inMidiClip = false
                            inKeyTracks = false
                            currentMidiKey = -1
                            clipStartTime = 0.0
                        }
                        "AudioClip" -> {
                            inAudioClip = false
                            clipStartTime = 0.0
                        }
                    }
                }
            }
            eventType = parser.next()
        }

        val chosen = if (midiEvents.isNotEmpty()) midiEvents else audioEvents
        return chosen.sortedWith(compareBy({ it.timeBeats }, { it.midiNote }))
    }

    fun parseLightshowEvents(xmlBytes: ByteArray): List<LightshowEvent> {
        val allEvents = mutableListOf<LightshowEvent>()
        val parser = AbletonAlsImporter.newParser(xmlBytes)

        var inMidiTrack = false
        var trackDepth = 0
        var inTrackName = false
        var currentTrackName = ""
        var inMidiClip = false
        var clipStartTime = 0.0
        var inKeyTracks = false
        var currentMidiKey = -1

        var eventType = parser.eventType
        while (eventType != XmlPullParser.END_DOCUMENT) {
            when (eventType) {
                XmlPullParser.START_TAG -> {
                    when (parser.name) {
                        "MidiTrack" -> {
                            inMidiTrack = true
                            trackDepth = parser.depth
                            currentTrackName = ""
                        }
                        "Name" -> if (inMidiTrack && parser.depth == trackDepth + 1) {
                            inTrackName = true
                        }
                        "EffectiveName", "UserName" -> if (inTrackName && currentTrackName.isBlank()) {
                            val value = parser.getAttributeValue(null, "Value").orEmpty().trim()
                            if (value.isNotEmpty()) currentTrackName = value
                        }
                        "MidiClip" -> if (inMidiTrack) {
                            inMidiClip = true
                            clipStartTime = parser.getAttributeValue(null, "Time")
                                ?.toDoubleOrNull() ?: 0.0
                        }
                        "KeyTracks" -> if (inMidiClip) inKeyTracks = true
                        "MidiKey" -> if (inKeyTracks) {
                            currentMidiKey = parser.getAttributeValue(null, "Value")
                                ?.toIntOrNull() ?: -1
                        }
                        "MidiNoteEvent" -> if (inMidiTrack && inKeyTracks && currentMidiKey in 0..127) {
                            val relTime = parser.getAttributeValue(null, "Time")
                                ?.toDoubleOrNull() ?: 0.0
                            val duration = parser.getAttributeValue(null, "Duration")
                                ?.toDoubleOrNull() ?: 0.25
                            val velocity = parser.getAttributeValue(null, "Velocity")
                                ?.toFloatOrNull()?.toInt() ?: 0
                            val isEnabled = parser.getAttributeValue(null, "IsEnabled")
                                ?.toBooleanStrictOrNull() ?: true
                            if (isEnabled && velocity > 0) {
                                val coords = AbletonAlsImporter.midiNoteToLaunchpadCoords(currentMidiKey)
                                allEvents.add(
                                    LightshowEvent(
                                        trackName = currentTrackName.ifBlank { "MIDI Track" },
                                        midiNote = currentMidiKey,
                                        timeBeats = clipStartTime + relTime,
                                        durationBeats = duration,
                                        velocity = velocity,
                                        row = coords?.first ?: -1,
                                        col = coords?.second ?: -1
                                    )
                                )
                            }
                        }
                    }
                }
                XmlPullParser.END_TAG -> {
                    when (parser.name) {
                        "Name" -> if (inTrackName) inTrackName = false
                        "MidiKey" -> currentMidiKey = -1
                        "KeyTracks" -> inKeyTracks = false
                        "MidiClip" -> {
                            inMidiClip = false
                            inKeyTracks = false
                            currentMidiKey = -1
                            clipStartTime = 0.0
                        }
                        "MidiTrack" -> if (inMidiTrack && parser.depth == trackDepth) {
                            inMidiTrack = false
                            inTrackName = false
                            inMidiClip = false
                            inKeyTracks = false
                            currentTrackName = ""
                            currentMidiKey = -1
                        }
                    }
                }
            }
            eventType = parser.next()
        }

        val matchingLightTracks = allEvents.filter { ev ->
            val lower = ev.trackName.lowercase()
            lightshowTrackHints.any { hint -> lower.contains(hint) }
        }

        val chosen = if (matchingLightTracks.isNotEmpty()) matchingLightTracks else allEvents
        return chosen.sortedWith(compareBy({ it.timeBeats }, { it.midiNote }))
    }
}

object AbletonAlsImporter {

    internal val audioRegex = Regex(".*\\.(wav|mp3|ogg|flac|aif|aiff|m4a)$", RegexOption.IGNORE_CASE)
    private val leadingDigitsRegex = Regex("^\\d+")

    /**
     * Convenience overload: pass the .als File directly and it will automatically scan
     * the same directory and all subfolders for external .mid / .midi lightshow files.
     */
    fun parseDrumRack(
        alsFile: File,
        defaultChain: Int = 1,
        layout: MappingLayout = MappingLayout.FIRST_PLAYED_ORDER
    ): AlsImportResult {
        val midiFiles = StandardMidiFileParser.findMidiFilesNearAls(alsFile)
        return FileInputStream(alsFile).use { stream ->
            parseDrumRack(stream, defaultChain, layout, midiFiles)
        }
    }

    fun parseDrumRack(
        inputStream: InputStream,
        defaultChain: Int = 1,
        layout: MappingLayout = MappingLayout.FIRST_PLAYED_ORDER,
        externalMidiFiles: List<File> = emptyList()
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

        // Step 1: Import lightshow events from inline ALS MIDI tracks + any external .mid files in subfolders
        val inlineLightshow = AlsTimelineParser.parseLightshowEvents(xmlBytes)
        val externalLightshow = externalMidiFiles.flatMap { StandardMidiFileParser.parseMidiFile(it) }
        val rawLightshow = (externalLightshow + inlineLightshow)
            .sortedWith(compareBy({ it.timeBeats }, { it.midiNote }))

        // Step 2: Parse timeline (MIDI clips, with AudioClip fallback)
        val rawTimeline = AlsTimelineParser.parseTimeline(xmlBytes, rawSelected)

        // Step 3: Map audio up until the first missing lightshow pad (never shifting/reordering later notes)
        val (laidOut, stoppedAtSample) = applyLayout(rawSelected, layout, rawTimeline, rawLightshow)

        val finalByNote = laidOut
            .filter { it.midiNote in 0..127 }
            .associateBy { it.midiNote }

        val linkedTimeline = rawTimeline.map { event ->
            val mapped = finalByNote[event.midiNote]
            if (mapped != null) {
                event.copy(
                    row = mapped.row,
                    col = mapped.col,
                    sampleFileName = mapped.sampleFileName
                )
            } else {
                event
            }
        }

        val keySoundText = buildString {
            laidOut.forEach { appendLine(it.toKeySoundLine()) }
        }.trimEnd()

        return AlsImportResult(
            mappings = laidOut,
            timeline = linkedTimeline,
            lightshowEvents = rawLightshow,
            keySoundText = keySoundText,
            missingNoteCount = parsed.missingNoteCount,
            detectedSource = source,
            layoutUsed = layout,
            detectedVersion = detectedVersion,
            creatorString = creatorString,
            stoppedAtSample = stoppedAtSample,
            scannedMidiFileCount = externalMidiFiles.size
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
        layout: MappingLayout,
        timeline: List<PadLaunchEvent>,
        lightshowEvents: List<LightshowEvent>
    ): Pair<List<DrumPadMapping>, String?> {
        if (items.isEmpty()) return emptyList<DrumPadMapping>() to null
        val unique = items.distinctBy { it.sampleFileName }

        val lightshowNotes = lightshowEvents.map { it.midiNote }.toSet()

        return when (layout) {
            MappingLayout.FIRST_PLAYED_ORDER -> {
                val ordered = unique.sortedWith(
                    compareBy<DrumPadMapping> { if (it.midiNote in 0..127) it.midiNote else Int.MAX_VALUE }
                        .thenBy { extractNumericPrefix(it.sampleFileName) }
                )

                val mapped = mutableListOf<DrumPadMapping>()
                var stoppedAt: String? = null

                for (item in ordered) {
                    if (lightshowNotes.isNotEmpty() && item.midiNote !in lightshowNotes) {
                        stoppedAt = item.sampleFileName
                        break
                    }
                    val coords = midiNoteToLaunchpadCoords(item.midiNote)
                    if (coords != null) {
                        mapped.add(item.copy(row = coords.first, col = coords.second))
                    } else {
                        stoppedAt = item.sampleFileName
                        break
                    }
                }
                mapped to stoppedAt
            }

            MappingLayout.FILENAME_ORDER -> {
                val ordered = unique.sortedWith(
                    compareBy<DrumPadMapping> { extractNumericPrefix(it.sampleFileName) }
                        .thenBy { it.sampleFileName.lowercase() }
                )
                val mapped = mutableListOf<DrumPadMapping>()
                var stoppedAt: String? = null
                for ((index, item) in ordered.take(64).withIndex()) {
                    if (lightshowNotes.isNotEmpty() && item.midiNote !in lightshowNotes) {
                        stoppedAt = item.sampleFileName
                        break
                    }
                    mapped.add(item.copy(row = (index / 8) + 1, col = (index % 8) + 1))
                }
                mapped to stoppedAt
            }

            MappingLayout.ROW_BY_ROW_MIDI_NOTE -> {
                val ordered = unique.sortedWith(
                    compareBy<DrumPadMapping> { if (it.midiNote in 0..127) it.midiNote else Int.MAX_VALUE }
                        .thenBy { extractNumericPrefix(it.sampleFileName) }
                )
                val mapped = mutableListOf<DrumPadMapping>()
                var stoppedAt: String? = null
                for ((index, item) in ordered.take(64).withIndex()) {
                    if (lightshowNotes.isNotEmpty() && item.midiNote !in lightshowNotes) {
                        stoppedAt = item.sampleFileName
                        break
                    }
                    mapped.add(item.copy(row = (index / 8) + 1, col = (index % 8) + 1))
                }
                mapped to stoppedAt
            }

            MappingLayout.SPLIT_4X8_DRUM_RACK -> {
                val mapped = mutableListOf<DrumPadMapping>()
                var stoppedAt: String? = null

                for (item in unique) {
                    if (lightshowNotes.isNotEmpty() && item.midiNote !in lightshowNotes) {
                        stoppedAt = item.sampleFileName
                        break
                    }
                    val coords = midiNoteToLaunchpadCoords(item.midiNote)
                    if (coords != null) {
                        mapped.add(item.copy(row = coords.first, col = coords.second))
                    } else {
                        stoppedAt = item.sampleFileName
                        break
                    }
                }
                mapped
                    .associateBy { it.row to it.col }
                    .values
                    .sortedWith(compareBy({ it.row }, { it.col })) to stoppedAt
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