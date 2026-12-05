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
		val pack = File(input.parentFile, input.nameWithoutExtension + ".unipack.zip")
		val wrote = writeUnipack(report, pack)
		if (wrote) System.err.println("Wrote ${pack.absolutePath}")
		else System.err.println("No mapped MIDI notes, so no unipack was written")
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

	/**
	 * One MIDI clip is one button. The notes inside it are that button's light show.
	 * Pitch 60 is the bottom-left pad. A second clip that wants the same pad
	 * moves to the next free pad so every show can be pressed.
	 */
	fun writeUnipack(report: Report, dest: File): Boolean {
		val bpm = report.bpm ?: 120.0
		val taken = HashSet<String>()
		data class Show(val name: String, val x: Int, val y: Int, val startBeat: Double, val script: String, val lengthMs: Int)
		val shows = ArrayList<Show>()
		for (clip in report.midiClips.sortedBy { it.arrangementBeat }) {
			val notes = clip.notes.filter { it.buttonX != null && it.buttonY != null && it.velocity > 0 }
				.sortedBy { it.beat }
			if (notes.isEmpty()) continue
			val first = notes.first()
			var x = first.buttonX!!
			var y = first.buttonY!!
			if (!taken.add("$x,$y")) {
				val free = nextFreePad(taken) ?: continue
				System.err.println("Clip \"${clip.name}\" wanted pad ${x},${y} which is taken. Placed at ${free.first},${free.second}.")
				x = free.first
				y = free.second
				taken.add("$x,$y")
			}
			val script = scriptFor(notes, bpm)
			val lengthMs = ((clip.lengthBeats.coerceAtLeast(0.25)) * 60000.0 / bpm).toInt().coerceAtLeast(100)
			shows += Show(clip.name.ifBlank { clip.track }, x, y, clip.arrangementBeat, script, lengthMs)
		}
		if (shows.isEmpty()) return false

		dest.outputStream().use { raw ->
			java.util.zip.ZipOutputStream(raw).use { zip ->
				fun put(path: String, text: String) {
					zip.putNextEntry(java.util.zip.ZipEntry(path))
					zip.write(text.toByteArray(Charsets.UTF_8))
					zip.closeEntry()
				}
				val title = report.fileName.removeSuffix(".als")
				put("info", "\ntitle=$title\nproducerName=LPBF\nbuttonX=8\nbuttonY=8\nchain=1\nsquareButton=true\n")
				val keySound = StringBuilder("\n")
				val auto = StringBuilder("\nchain 1\n")
				var clockBeat = 0.0
				shows.forEachIndexed { i, show ->
					val file = "%03d.wav".format(i + 1)
					keySound.append("1 ").append(padRow(show.y)).append(' ').append(padCol(show.x)).append(' ').append(file).append('\n')
					val gapMs = ((show.startBeat - clockBeat) * 60000.0 / bpm).toInt().coerceAtLeast(0)
					if (gapMs > 0) auto.append("delay ").append(gapMs).append('\n')
					auto.append("on ").append(padRow(show.y)).append(' ').append(padCol(show.x)).append('\n')
					clockBeat = show.startBeat
				}
				put("keySound", keySound.toString())
				put("autoPlay", auto.toString())
				shows.forEachIndexed { i, show ->
					val ledName = "1 ${padRow(show.y)} ${padCol(show.x)} 1"
					put("keyLed/$ledName", "\n" + show.script)
					val wavPath = "sounds/%03d.wav".format(i + 1)
					zip.putNextEntry(java.util.zip.ZipEntry(wavPath))
					zip.write(silentWav(show.lengthMs))
					zip.closeEntry()
				}
			}
		}
		return true
	}

	private fun nextFreePad(taken: Set<String>): Pair<Int, Int>? {
		for (y in 0 until 8) for (x in 0 until 8) {
			if ("$x,$y" !in taken) return x to y
		}
		return null
	}

	private fun scriptFor(notes: List<MidiNote>, bpm: Double): String {
		data class Ev(val t: Int, val on: Boolean, val x: Int, val y: Int, val velocity: Int)
		val events = ArrayList<Ev>()
		for (note in notes) {
			val x = note.buttonX ?: continue
			val y = note.buttonY ?: continue
			val on = (note.beat * 60000.0 / bpm).toInt().coerceAtLeast(0)
			val off = on + (note.durationBeats * 60000.0 / bpm).toInt().coerceAtLeast(1)
			val velocity = note.velocity.coerceIn(1, 127)
			events += Ev(on, true, x, y, velocity)
			events += Ev(off, false, x, y, velocity)
		}
		events.sortWith(compareBy<Ev> { it.t }.thenBy { if (it.on) 1 else 0 })
		val sb = StringBuilder()
		var cursor = 0
		for (event in events) {
			val gap = event.t - cursor
			if (gap > 0) sb.append("d ").append(gap).append('\n')
			cursor = event.t
			val col = padCol(event.x)
			val row = padRow(event.y)
			if (event.on) {
				sb.append("o ").append(row).append(' ').append(col).append(" a ")
					.append(event.velocity).append('\n')
			} else {
				sb.append("f ").append(row).append(' ').append(col).append('\n')
			}
		}
		return sb.toString()
	}

	/** Unipack x is the row from the top. Our pad y is the row from the bottom. */
	private fun padRow(buttonY: Int) = 8 - buttonY

	/** Unipack y is the column from the left. */
	private fun padCol(buttonX: Int) = buttonX + 1

	private fun silentWav(durationMs: Int): ByteArray {
		val rate = 22050
		val samples = (rate * (durationMs.coerceAtLeast(100) / 1000.0)).toInt().coerceAtLeast(rate / 10)
		val dataBytes = samples * 2
		val out = ByteArray(44 + dataBytes)
		fun str(at: Int, s: String) { for (i in s.indices) out[at + i] = s[i].code.toByte() }
		fun le32(at: Int, v: Int) {
			out[at] = v.toByte(); out[at + 1] = (v shr 8).toByte()
			out[at + 2] = (v shr 16).toByte(); out[at + 3] = (v shr 24).toByte()
		}
		fun le16(at: Int, v: Int) { out[at] = v.toByte(); out[at + 1] = (v shr 8).toByte() }
		str(0, "RIFF")
		le32(4, 36 + dataBytes)
		str(8, "WAVE")
		str(12, "fmt ")
		le32(16, 16)
		le16(20, 1)
		le16(22, 1)
		le32(24, rate)
		le32(28, rate * 2)
		le16(32, 2)
		le16(34, 16)
		str(36, "data")
		le32(40, dataBytes)
		return out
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
