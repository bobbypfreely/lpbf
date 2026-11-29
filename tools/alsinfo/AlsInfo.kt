package com.bobbypfreely.lpbf.alsinfo

import java.io.BufferedInputStream
import java.io.File
import java.io.InputStream
import java.util.zip.GZIPInputStream
import javax.xml.stream.XMLInputFactory
import javax.xml.stream.XMLStreamConstants
import javax.xml.stream.XMLStreamReader

/**
 * Standalone Ableton .als reader. No Android dependencies.
 *
 * A .als is gzipped XML, sometimes plain XML. This streams it and writes a
 * JSON report: BPM, time signature, song length in beats, locators, and each
 * audio clip's beat length. It does not modify the .als.
 *
 *   kotlinc AlsInfo.kt -include-runtime -d alsinfo.jar
 *   java -jar alsinfo.jar "My Song.als"
 *   java -jar alsinfo.jar "My Song.als" report.json
 *
 * The same [AlsInfo.read] result is what the app can take later.
 */
object AlsInfo {

	data class Locator(val name: String, val beat: Double)

	data class AudioClip(
		val track: String,
		val name: String,
		val file: String,
		val arrangementBeat: Double,
		val startBeat: Double,
		val endBeat: Double,
		val lengthBeats: Double,
		val sampleBeats: Double?,
		val warped: Boolean?,
	)

	data class MidiNote(
		val pitch: Int,
		val velocity: Int,
		val beat: Double,
		val durationBeats: Double,
		val arrangementBeat: Double,
		val buttonX: Int?,
		val buttonY: Int?,
	)

	data class MidiClip(
		val track: String,
		val name: String,
		val arrangementBeat: Double,
		val startBeat: Double,
		val endBeat: Double,
		val lengthBeats: Double,
		val notes: List<MidiNote>,
	)

	data class Track(val name: String, val type: String, val id: String)

	data class Report(
		val fileName: String,
		val live: String,
		val bpm: Double?,
		val bpmSource: String,
		val timeSignature: String,
		val beatMs: Double?,
		val barBeats: Double,
		val songBeats: Double,
		val songBars: Double?,
		val songMs: Double?,
		val locators: List<Locator>,
		val tracks: List<Track>,
		val audioClips: List<AudioClip>,
		val midiClips: List<MidiClip>,
		val warnings: List<String>,
	)

	@JvmStatic
	fun main(args: Array<String>) {
		if (args.isEmpty()) {
			System.err.println("Usage: alsinfo <project.als | project folder> [report.json]")
			kotlin.system.exitProcess(2)
		}
		val input = resolveAls(File(args[0]))
		if (input == null) {
			System.err.println("No .als found at ${args[0]}")
			kotlin.system.exitProcess(1)
		}
		val report = read(input)
		val json = toJson(report)
		val out = if (args.size >= 2) File(args[1]) else File(input.parentFile, input.nameWithoutExtension + ".alsinfo.json")
		out.writeText(json)
		println(json)
		System.err.println("Wrote ${out.absolutePath}")
	}

	fun resolveAls(path: File): File? {
		if (path.isFile && path.name.endsWith(".als", ignoreCase = true)) return path
		if (!path.isDirectory) return null
		val found = path.walkTopDown().maxDepth(4).filter { file ->
			file.isFile && file.name.endsWith(".als", ignoreCase = true) && !isBackup(file)
		}.toList()
		if (found.isEmpty()) return null
		val dirName = path.name.removeSuffix(" Project").removeSuffix(" project")
		return found.minWithOrNull(
			compareBy<File>(
				{ if (it.nameWithoutExtension.equals(dirName, ignoreCase = true)) 0 else 1 },
				{ it.parentFile?.absolutePath?.length ?: 0 },
			)
		)
	}

	fun read(alsFile: File): Report {
		val warnings = ArrayList<String>()
		val locators = ArrayList<Locator>()
		val tracks = ArrayList<Track>()
		val audio = ArrayList<AudioClip>()
		val midi = ArrayList<MidiClip>()

		var live = ""
		var bpm: Double? = null
		var bpmSource = "missing"
		var autoBeat = Double.POSITIVE_INFINITY
		var autoBpm: Double? = null
		var numerator = 4
		var denominator = 4
		var sawTimeSig = false

		val stack = ArrayList<String>(64)
		var inLiveTempo = false
		var inLiveTimeSig = false
		var tempoDepth = -1
		var sigDepth = -1

		var trackName: String? = null
		var trackType: String? = null
		var trackId: String? = null
		var trackDepth = -1
		var captureTrackName = false

		var clipKind: String? = null
		var clipDepth = -1
		var clipTime = 0.0
		var clipStart: Double? = null
		var clipEnd: Double? = null
		var clipName: String? = null
		var sampleStart: Double? = null
		var sampleEnd: Double? = null
		var warped: Boolean? = null
		var noteCount = 0
		val pathParts = ArrayList<String>()
		var fileName: String? = null
		var relativeValue: String? = null
		var inFileRef = false
		var fileDepth = -1
		var locatorTime: Double? = null
		var locatorName: String? = null
		var inLocator = false
		var keyPitch: Int? = null
		data class PendingNote(val beat: Double, val durationBeats: Double, val velocity: Int, val pitch: Int?)
		val keyNotes = ArrayList<PendingNote>()
		val clipNotes = ArrayList<MidiNote>()

		fun flushKey() {
			val start = clipStart ?: 0.0
			for (raw in keyNotes) {
				val pitch = raw.pitch ?: keyPitch ?: -1
				val pad = padFor(pitch)
				clipNotes += MidiNote(
					pitch = pitch,
					velocity = raw.velocity,
					beat = raw.beat,
					durationBeats = raw.durationBeats,
					arrangementBeat = clipTime + (raw.beat - start),
					buttonX = pad?.first,
					buttonY = pad?.second,
				)
			}
			keyNotes.clear()
			keyPitch = null
		}

		fun finishClip() {
			val kind = clipKind ?: return
			val start = clipStart ?: 0.0
			val end = clipEnd ?: start
			val length = (end - start).coerceAtLeast(0.0)
			val name = clipName ?: fileName ?: ""
			val file = when {
				!relativeValue.isNullOrBlank() -> relativeValue!!
				pathParts.isNotEmpty() || !fileName.isNullOrBlank() ->
					(pathParts + listOfNotNull(fileName)).joinToString("/")
				else -> ""
			}
			if (kind == "audio") {
				val sampleBeats = if (sampleStart != null && sampleEnd != null) {
					(sampleEnd!! - sampleStart!!).coerceAtLeast(0.0)
				} else {
					null
				}
				audio += AudioClip(
					track = trackName ?: "",
					name = name,
					file = file,
					arrangementBeat = clipTime,
					startBeat = start,
					endBeat = end,
					lengthBeats = length,
					sampleBeats = sampleBeats,
					warped = warped,
				)
			} else {
				midi += MidiClip(
					track = trackName ?: "",
					name = name,
					arrangementBeat = clipTime,
					startBeat = start,
					endBeat = end,
					lengthBeats = length,
					notes = clipNotes.toList(),
				)
				clipNotes.clear()
			}
			clipKind = null
		}

		openStream(alsFile).use { input ->
			val reader = XMLInputFactory.newFactory().createXMLStreamReader(input)
			while (reader.hasNext()) {
				when (reader.next()) {
					XMLStreamConstants.START_ELEMENT -> {
						val tag = reader.localName
						stack.add(tag)
						val value = attr(reader, "Value")
						val timeAttr = attr(reader, "Time")
						when (tag) {
							"Ableton" -> {
								val major = attr(reader, "MajorVersion") ?: ""
								val minor = attr(reader, "MinorVersion") ?: ""
								val creator = attr(reader, "Creator") ?: ""
								live = if (major.isNotEmpty()) "$major.$minor" else creator
							}
							"Tempo" -> if (parent(stack) == "LiveSet") {
								inLiveTempo = true
								tempoDepth = stack.size
							}
							"Manual" -> if (inLiveTempo && bpm == null && value != null) {
								bpm = value.toDoubleOrNull()
								if (bpm != null) bpmSource = "manual"
							}
							"FloatEvent" -> if (inLiveTempo) {
								val t = (timeAttr ?: attr(reader, "Time"))?.toDoubleOrNull()
								val v = value?.toDoubleOrNull()
								if (t != null && v != null && v in 20.0..999.0 && t < autoBeat) {
									autoBeat = t
									autoBpm = v
								}
							}
							"RemoteableTimeSignature" -> {
								inLiveTimeSig = true
								sigDepth = stack.size
							}
							"Numerator" -> if (inLiveTimeSig && value != null) {
								numerator = value.toIntOrNull() ?: numerator
								sawTimeSig = true
							}
							"Denominator" -> if (inLiveTimeSig && value != null) {
								denominator = value.toIntOrNull() ?: denominator
								sawTimeSig = true
							}
							"MidiTrack", "AudioTrack", "GroupTrack", "ReturnTrack" -> {
								trackType = when (tag) {
									"MidiTrack" -> "midi"
									"AudioTrack" -> "audio"
									"GroupTrack" -> "group"
									else -> "return"
								}
								trackId = attr(reader, "Id") ?: ""
								trackName = null
								trackDepth = stack.size
								captureTrackName = true
							}
							"EffectiveName" -> if (captureTrackName && trackName.isNullOrBlank() && value != null) {
								trackName = value
							}
							"UserName" -> if (captureTrackName && value != null && value.isNotBlank()) {
								trackName = value
							}
							"AudioClip", "MidiClip" -> {
								finishClip()
								clipKind = if (tag == "AudioClip") "audio" else "midi"
								clipDepth = stack.size
								clipTime = timeAttr?.toDoubleOrNull() ?: 0.0
								clipStart = null
								clipEnd = null
								clipName = null
								sampleStart = null
								sampleEnd = null
								warped = null
								noteCount = 0
								keyNotes.clear()
								keyPitch = null
								clipNotes.clear()
								pathParts.clear()
								fileName = null
								relativeValue = null
							}
							"CurrentStart" -> if (clipKind != null && clipStart == null && value != null) {
								clipStart = value.toDoubleOrNull()
							}
							"CurrentEnd" -> if (clipKind != null && clipEnd == null && value != null) {
								clipEnd = value.toDoubleOrNull()
							}
							"Name" -> when {
								inLocator && value != null -> locatorName = value
								clipKind != null && inFileRef && value != null -> fileName = value
								clipKind != null && !inFileRef && value != null && clipName == null -> clipName = value
							}
							"Warp", "IsWarped" -> if (clipKind == "audio" && value != null) {
								warped = value == "true" || value == "1"
							}
							"LoopStart", "HiddenLoopStart" -> if (clipKind == "audio" && value != null && sampleStart == null) {
								sampleStart = value.toDoubleOrNull()
							}
							"LoopEnd", "HiddenLoopEnd", "OutMarker" -> if (clipKind == "audio" && value != null) {
								val n = value.toDoubleOrNull()
								if (n != null && (sampleEnd == null || tag == "HiddenLoopEnd")) sampleEnd = n
							}
							"FileRef" -> if (clipKind != null) {
								inFileRef = true
								fileDepth = stack.size
							}
							"RelativePath" -> if (inFileRef && value != null) relativeValue = value
							"RelativePathElement" -> if (inFileRef) {
								val dir = attr(reader, "Dir")
								if (!dir.isNullOrBlank()) pathParts.add(dir)
							}
							"MidiKey" -> if (clipKind == "midi" && value != null) {
								keyPitch = value.toIntOrNull()
							}
							"MidiNoteEvent" -> if (clipKind == "midi" && attr(reader, "IsEnabled") != "false") {
								val beat = timeAttr?.toDoubleOrNull() ?: 0.0
								val duration = attr(reader, "Duration")?.toDoubleOrNull() ?: 0.0
								val velocity = attr(reader, "Velocity")?.toIntOrNull() ?: 0
								val stamped = attr(reader, "Note")?.toIntOrNull()
									?: attr(reader, "MidiNote")?.toIntOrNull()
								keyNotes += PendingNote(beat, duration, velocity, stamped ?: keyPitch)
							}
							"Locator" -> {
								inLocator = true
								locatorTime = null
								locatorName = null
							}
							"Time" -> if (inLocator && value != null) locatorTime = value.toDoubleOrNull()
						}
					}
					XMLStreamConstants.END_ELEMENT -> {
						val tag = reader.localName
						when (tag) {
							"Tempo" -> if (stack.size == tempoDepth) inLiveTempo = false
							"RemoteableTimeSignature" -> if (stack.size == sigDepth) inLiveTimeSig = false
							"MidiTrack", "AudioTrack", "GroupTrack", "ReturnTrack" -> if (stack.size == trackDepth) {
								tracks += Track(trackName ?: "", trackType ?: "", trackId ?: "")
								captureTrackName = false
								trackName = null
							}
							"AudioClip", "MidiClip" -> if (stack.size == clipDepth) {
								flushKey()
								finishClip()
							}
							"KeyTrack" -> if (clipKind == "midi") flushKey()
							"FileRef" -> if (stack.size == fileDepth) inFileRef = false
							"Locator" -> if (inLocator) {
								locators += Locator(locatorName ?: "", locatorTime ?: 0.0)
								inLocator = false
							}
						}
						if (stack.isNotEmpty()) stack.removeAt(stack.lastIndex)
					}
				}
			}
			reader.close()
		}

		if (bpm == null && autoBpm != null) {
			bpm = autoBpm
			bpmSource = "automation"
		}
		if (bpm == null) warnings += "No tempo found"
		if (!sawTimeSig) warnings += "No time signature, assumed 4/4"
		if (audio.isEmpty()) warnings += "No audio clips"

		val barBeats = numerator * (4.0 / denominator.coerceAtLeast(1))
		val ends = ArrayList<Double>()
		audio.forEach { ends += it.arrangementBeat + it.lengthBeats }
		midi.forEach { ends += it.arrangementBeat + it.lengthBeats }
		locators.forEach { ends += it.beat }
		val songBeats = ends.maxOrNull() ?: 0.0
		val beatMs = bpm?.let { 60000.0 / it }
		val songMs = if (beatMs != null) songBeats * beatMs else null
		val songBars = if (barBeats > 0) songBeats / barBeats else null

		return Report(
			fileName = alsFile.name,
			live = live,
			bpm = bpm,
			bpmSource = bpmSource,
			timeSignature = "$numerator/$denominator",
			beatMs = beatMs,
			barBeats = barBeats,
			songBeats = songBeats,
			songBars = songBars,
			songMs = songMs,
			locators = locators.sortedBy { it.beat },
			tracks = tracks,
			audioClips = audio.sortedBy { it.arrangementBeat },
			midiClips = midi.sortedBy { it.arrangementBeat },
			warnings = warnings,
		)
	}

	/** C4 / note 60 is the bottom-left pad. Null outside 60..123. */
	private fun padFor(note: Int): Pair<Int, Int>? {
		if (note !in 60..123) return null
		val index = note - 60
		val bank = index / 16
		val within = index % 16
		val col = within % 4
		val row = within / 4
		val originX = if (bank >= 2) 4 else 0
		val originY = if (bank == 1 || bank == 3) 4 else 0
		return (originX + col) to (originY + row)
	}

	private fun parent(stack: List<String>): String? =
		if (stack.size >= 2) stack[stack.size - 2] else null

	private fun attr(reader: XMLStreamReader, name: String): String? {
		for (i in 0 until reader.attributeCount) {
			if (reader.getAttributeLocalName(i) == name) return reader.getAttributeValue(i)
		}
		return null
	}

	private fun isBackup(file: File): Boolean {
		var dir = file.parentFile
		while (dir != null) {
			if (dir.name.equals("Backup", ignoreCase = true)) return true
			dir = dir.parentFile
		}
		return false
	}

	private fun openStream(alsFile: File): InputStream {
		val raw = BufferedInputStream(alsFile.inputStream())
		raw.mark(4)
		val b0 = raw.read()
		val b1 = raw.read()
		raw.reset()
		return if (b0 == 0x1f && b1 == 0x8b) GZIPInputStream(raw) else raw
	}

	fun toJson(report: Report): String {
		val sb = StringBuilder()
		sb.append("{\n")
		field(sb, "file", report.fileName)
		field(sb, "live", report.live)
		num(sb, "bpm", report.bpm)
		field(sb, "bpmSource", report.bpmSource)
		field(sb, "timeSignature", report.timeSignature)
		num(sb, "beatMs", report.beatMs)
		num(sb, "barBeats", report.barBeats)
		num(sb, "songBeats", report.songBeats)
		num(sb, "songBars", report.songBars)
		num(sb, "songMs", report.songMs)
		sb.append("  \"locators\": [\n")
		report.locators.forEachIndexed { i, loc ->
			sb.append("    {\"name\": ${q(loc.name)}, \"beat\": ${n(loc.beat)}}")
			sb.append(if (i == report.locators.lastIndex) "\n" else ",\n")
		}
		sb.append("  ],\n")
		sb.append("  \"tracks\": [\n")
		report.tracks.forEachIndexed { i, t ->
			sb.append("    {\"name\": ${q(t.name)}, \"type\": ${q(t.type)}, \"id\": ${q(t.id)}}")
			sb.append(if (i == report.tracks.lastIndex) "\n" else ",\n")
		}
		sb.append("  ],\n")
		sb.append("  \"audioClips\": [\n")
		report.audioClips.forEachIndexed { i, c ->
			sb.append("    {")
			sb.append("\"track\": ${q(c.track)}, ")
			sb.append("\"name\": ${q(c.name)}, ")
			sb.append("\"file\": ${q(c.file)}, ")
			sb.append("\"arrangementBeat\": ${n(c.arrangementBeat)}, ")
			sb.append("\"startBeat\": ${n(c.startBeat)}, ")
			sb.append("\"endBeat\": ${n(c.endBeat)}, ")
			sb.append("\"lengthBeats\": ${n(c.lengthBeats)}, ")
			sb.append("\"sampleBeats\": ${c.sampleBeats?.let { n(it) } ?: "null"}, ")
			sb.append("\"warped\": ${c.warped ?: "null"}")
			sb.append("}")
			sb.append(if (i == report.audioClips.lastIndex) "\n" else ",\n")
		}
		sb.append("  ],\n")
		sb.append("  \"midiClips\": [\n")
		report.midiClips.forEachIndexed { i, c ->
			sb.append("    {")
			sb.append("\"track\": ${q(c.track)}, ")
			sb.append("\"name\": ${q(c.name)}, ")
			sb.append("\"arrangementBeat\": ${n(c.arrangementBeat)}, ")
			sb.append("\"startBeat\": ${n(c.startBeat)}, ")
			sb.append("\"endBeat\": ${n(c.endBeat)}, ")
			sb.append("\"lengthBeats\": ${n(c.lengthBeats)}, \"notes\": [")
			c.notes.forEachIndexed { ni, note ->
				val ms = report.bpm?.let { note.durationBeats * 60000.0 / it }
				if (ni > 0) sb.append(", ")
				sb.append("{\"pitch\": ${note.pitch}, ")
				sb.append("\"velocity\": ${note.velocity}, ")
				sb.append("\"beat\": ${n(note.beat)}, ")
				sb.append("\"durationBeats\": ${n(note.durationBeats)}, ")
				sb.append("\"durationMs\": ${ms?.let { n(it) } ?: "null"}, ")
				sb.append("\"arrangementBeat\": ${n(note.arrangementBeat)}, ")
				sb.append("\"buttonX\": ${note.buttonX ?: "null"}, ")
				sb.append("\"buttonY\": ${note.buttonY ?: "null"}}")
			}
			sb.append("]}")
			sb.append(if (i == report.midiClips.lastIndex) "\n" else ",\n")
		}
		sb.append("  ],\n")
		sb.append("  \"warnings\": [")
		sb.append(report.warnings.joinToString(", ") { q(it) })
		sb.append("]\n}\n")
		return sb.toString()
	}

	private fun field(sb: StringBuilder, key: String, value: String) {
		sb.append("  \"").append(key).append("\": ").append(q(value)).append(",\n")
	}

	private fun num(sb: StringBuilder, key: String, value: Double?) {
		sb.append("  \"").append(key).append("\": ").append(value?.let { n(it) } ?: "null").append(",\n")
	}

	private fun n(v: Double): String {
		val r = Math.round(v * 1000.0) / 1000.0
		return if (r == Math.rint(r)) r.toLong().toString() else r.toString()
	}

	private fun q(s: String): String {
		val out = StringBuilder("\"")
		for (ch in s) {
			when (ch) {
				'\\' -> out.append("\\\\")
				'"' -> out.append("\\\"")
				'\n' -> out.append("\\n")
				'\r' -> out.append("\\r")
				'\t' -> out.append("\\t")
				else -> out.append(ch)
			}
		}
		out.append('"')
		return out.toString()
	}
}
