package com.bobbypfreely.lpbf.viewmodel

import androidx.lifecycle.LiveData
import androidx.lifecycle.MutableLiveData
import androidx.lifecycle.ViewModel
import com.bobbypfreely.lpbf.audio.DecodedAudio
import com.bobbypfreely.lpbf.lightshow.LightshowColorWheel
import com.bobbypfreely.lpbf.lightshow.Pattern
import com.bobbypfreely.lpbf.marking.ButtonRef
import com.bobbypfreely.lpbf.marking.MarkingSession
import com.bobbypfreely.lpbf.ui.PadInputListener
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

data class CapPromptState(
	val gapMs: Int,
	val maxMs: Int,
	val button: ButtonRef?,
	val requestedStopMs: Int,
)

class ProjectViewModel : ViewModel(), PadInputListener {

	private val _decodedAudio = MutableLiveData<DecodedAudio?>(null)
	val decodedAudio: LiveData<DecodedAudio?> = _decodedAudio

	private val _markingSession = MutableLiveData<MarkingSession?>(null)
	val markingSession: LiveData<MarkingSession?> = _markingSession

	/** Chronological pad presses from Unipack autoPlay (empty if pack has none). */
	private val _autoPlay = MutableLiveData<List<com.bobbypfreely.lpbf.unipack.AutoPlayPress>>(emptyList())
	val autoPlay: LiveData<List<com.bobbypfreely.lpbf.unipack.AutoPlayPress>> = _autoPlay

	/** UniPad-style element list for AP playback (on/off/chain/delay). */
	private val _autoPlayElements = MutableLiveData<List<com.bobbypfreely.lpbf.unipack.AutoPlayElement>>(emptyList())
	val autoPlayElements: LiveData<List<com.bobbypfreely.lpbf.unipack.AutoPlayElement>> = _autoPlayElements

	/** Exact autoPlay file text from an imported Unipack (on/off/delay performance score). */
	var importedAutoPlayRaw: String? = null

	/** Exact keySound file from imported pack — multi-hit queue order must not be rebuilt. */
	var importedKeySoundRaw: String? = null

	/** Original sound file names in segment/keySound order (e.g. "kick.wav", "001.wav"). */
	private val importedSoundNames = ArrayList<String>()

	/** Per-pad discrete WAV paths from Unipack import (keySound order = occurrence). */
	private val padSoundPaths = HashMap<com.bobbypfreely.lpbf.marking.ButtonRef, List<String>>()

	fun setPadSoundPaths(map: Map<com.bobbypfreely.lpbf.marking.ButtonRef, List<String>>) {
		padSoundPaths.clear()
		padSoundPaths.putAll(map)
		logDebug("Pad sound files: ${map.values.sumOf { it.size }} path(s) on ${map.size} pad(s)")
	}

	fun storeImportedKeySoundRaw(text: String?) {
		importedKeySoundRaw = text?.takeIf { it.isNotBlank() }
		if (importedKeySoundRaw != null) logDebug("keySound raw preserved for export (${importedKeySoundRaw!!.length} chars)")
	}

	fun setImportedSoundNames(names: List<String>) {
		importedSoundNames.clear()
		importedSoundNames.addAll(names)
	}

	fun soundPathFor(button: com.bobbypfreely.lpbf.marking.ButtonRef, occurrenceIndex: Int): String? {
		val list = padSoundPaths[button] ?: return null
		if (list.isEmpty()) return null
		return list[occurrenceIndex % list.size]
	}

	fun clearPadSoundPaths() {
		padSoundPaths.clear()
		importedSoundNames.clear()
	}

	fun setAutoPlay(
		presses: List<com.bobbypfreely.lpbf.unipack.AutoPlayPress>,
		rawText: String? = null,
		elements: List<com.bobbypfreely.lpbf.unipack.AutoPlayElement> = emptyList(),
	) {
		_autoPlay.value = presses
		_autoPlayElements.value = elements
		if (rawText != null) {
			importedAutoPlayRaw = rawText.ifBlank { null }
		}
		val note = buildString {
			if (presses.isEmpty()) append(" (none — labels fall back to map order)")
			if (elements.isNotEmpty()) append(" elements=${elements.size}")
			if (!importedAutoPlayRaw.isNullOrBlank()) append(" [raw preserved for export]")
		}
		logDebug("AutoPlay: ${presses.size} presses$note")
	}

	fun setAutoPlayProgram(program: com.bobbypfreely.lpbf.unipack.AutoPlayProgram) {
		setAutoPlay(program.presses, program.rawText, program.elements)
	}

	fun clearImportedAutoPlayRaw() {
		importedAutoPlayRaw = null
	}


	/** When true, pad labels prefer AutoPlay press order (if present). Toggleable from UI. */
	private val _autoPlayEnabled = MutableLiveData(true)
	val autoPlayEnabled: LiveData<Boolean> = _autoPlayEnabled

	fun toggleAutoPlayEnabled() {
		val next = !(_autoPlayEnabled.value ?: true)
		_autoPlayEnabled.value = next
		logDebug("AutoPlay labels -> ${if (next) "ON" else "OFF"}")
	}

	fun setAutoPlayEnabled(enabled: Boolean) {
		_autoPlayEnabled.value = enabled
	}

	/** Guide mode: highlight next pad in AutoPlay (or map order) until user presses it. */
	private val _guideMode = MutableLiveData(false)
	val guideMode: LiveData<Boolean> = _guideMode
	private var guideIndex: Int = 0

	fun toggleGuideMode() {
		val next = !(_guideMode.value ?: false)
		_guideMode.value = next
		if (next) {
			guideIndex = 0
			logDebug("Guide mode ON — highlighting next pad")
		} else {
			logDebug("Guide mode OFF")
		}
	}

	fun setGuideMode(on: Boolean) {
		_guideMode.value = on
		if (on) guideIndex = 0
	}

	/** Next pad (x,y) for guide highlight, or null if done / empty. Uses active chain filter. */
	fun nextGuidePad(): Pair<Int, Int>? {
		if (_guideMode.value != true) return null
		val chain = _currentChain.value ?: 0
		val presses = _autoPlay.value.orEmpty().filter { it.button.chain == chain }
		if (presses.isNotEmpty()) {
			if (guideIndex >= presses.size) return null
			val b = presses[guideIndex].button
			return b.x to b.y
		}
		// Fallback: mapped segments on this chain in order
		val session = _markingSession.value ?: return null
		val mapped = session.segments().mapNotNull { it.button }.filter { it.chain == chain }
		if (mapped.isEmpty() || guideIndex >= mapped.size) return null
		val b = mapped[guideIndex]
		return b.x to b.y
	}

	fun advanceGuideIfMatch(x: Int, y: Int) {
		if (_guideMode.value != true) return
		val next = nextGuidePad() ?: return
		if (next.first == x && next.second == y) {
			guideIndex += 1
			logDebug("Guide advanced to step $guideIndex")
			// Optional: auto-off when finished
			val chain = _currentChain.value ?: 0
			val presses = _autoPlay.value.orEmpty().filter { it.button.chain == chain }
			val total = if (presses.isNotEmpty()) presses.size
				else (_markingSession.value?.segments()?.mapNotNull { it.button }?.count { it.chain == chain } ?: 0)
			if (guideIndex >= total) {
				logDebug("Guide complete")
			}
		}
	}

	private val _connectedDeviceName = MutableLiveData<String?>(null)
	val connectedDeviceName: LiveData<String?> = _connectedDeviceName

	private val _capPrompt = MutableLiveData<CapPromptState?>(null)
	val capPrompt: LiveData<CapPromptState?> = _capPrompt

	private val _segmentVersion = MutableLiveData(0)
	val segmentVersion: LiveData<Int> = _segmentVersion

	/** Bumps when a new track/import replaces the previous — MainActivity releases audio voices. */
	private val _trackGeneration = MutableLiveData(0)
	val trackGeneration: LiveData<Int> = _trackGeneration

	private fun bumpTrackGeneration() {
		_trackGeneration.value = (_trackGeneration.value ?: 0) + 1
	}

	private val debugLogBuilder = StringBuilder()
	private val _debugLog = MutableLiveData<String>()
	val debugLog: LiveData<String> = _debugLog

	fun logDebug(msg: String) {
		synchronized(debugLogBuilder) {
			debugLogBuilder.append(msg).append('\n')
			if (debugLogBuilder.length > 8000) {
				debugLogBuilder.delete(0, debugLogBuilder.length - 4000)
			}
			_debugLog.postValue(debugLogBuilder.toString())
		}
	}

	var cachedFilePath: String? = null
	var currentProjectId: String? = null

	/** Drop the PCM and pad players before another song is decoded. */
	fun releaseTrackMemory() {
		_decodedAudio.value = null
		bumpTrackGeneration()
	}

	fun setDecodedAudio(audio: DecodedAudio, filePath: String) {
		_decodedAudio.value = null
		cachedFilePath = filePath
		_decodedAudio.value = audio
		_markingSession.value = MarkingSession(audio.totalDurationMs)
		_autoPlay.value = emptyList()
		_autoPlayElements.value = emptyList()
		importedAutoPlayRaw = null
		importedKeySoundRaw = null
		importedSoundNames.clear()
		padSoundPaths.clear()
		bumpTrackGeneration()
		notifySegmentsChanged()
	}

	fun setConnectedDeviceName(name: String?) {
		_connectedDeviceName.value = name
	}

	fun notifySegmentsChanged() {
		_segmentVersion.value = (_segmentVersion.value ?: 0) + 1
	}

	fun dropMark(atMs: Int) {
		val session = _markingSession.value ?: run {
			logDebug("dropMark($atMs) but no MarkingSession -- import a track first")
			return
		}
		if (session.isSpliced) return
		// Clamp to track length: at END, Exo can report past duration and used to crash.
		val duration = _decodedAudio.value?.totalDurationMs ?: Int.MAX_VALUE
		val clamped = atMs.coerceIn(0, duration)
		logDebug("dropMark(raw=$atMs clamped=$clamped), lastMark=${session.lastMarkMs()} duration=$duration")
		if (clamped <= session.lastMarkMs()) {
			// Insert inside an existing segment instead of ignoring.
			val inserted = session.insertMark(clamped, null)
			if (inserted != null) {
				logDebug("Inserted mark at $clamped (split segment $inserted)")
				notifySegmentsChanged()
			} else {
				logDebug("Ignored: $clamped not inside any segment (lastMark=${session.lastMarkMs()})")
			}
			return
		}
		when (val result = session.recordMark(clamped, null)) {
			is MarkingSession.RecordResult.Committed -> notifySegmentsChanged()
			is MarkingSession.RecordResult.ExceedsCap -> {
				// gap==0 means already marked to end — not a real over-cap
				if (result.gapMs <= 0) {
					logDebug("Ignored: already at end of track")
					return
				}
				_capPrompt.value = CapPromptState(result.gapMs, result.maxMs, null, clamped)
			}
		}
	}


	/**
	 * Apply a Drum Rack map from AbletonAlsImporter. No lights.
	 * Gemini coords are 1-indexed, row 1 = top. Our grid is 0-indexed, x=0 = bottom.
	 * So x = 8 - row, y = col - 1. C1 (row 8, col 1) lands at (0, 0).
	 */
	fun applyDrumRack(pads: List<Pair<com.bobbypfreely.lpbf.marking.ButtonRef, String?>>, keySoundText: String) {
		val session = MarkingSession(60_000)
		val paths = HashMap<com.bobbypfreely.lpbf.marking.ButtonRef, List<String>>()
		val presses = ArrayList<com.bobbypfreely.lpbf.unipack.AutoPlayPress>()
		var cursor = 0
		pads.forEachIndexed { i, (button, path) ->
			val end = (cursor + 1000).coerceAtMost(60_000)
			session.recordMark(end, button)
			cursor = end
			if (!path.isNullOrBlank()) paths[button] = listOf(path)
			presses.add(com.bobbypfreely.lpbf.unipack.AutoPlayPress(button, i * 1000, 0))
		}
		_markingSession.value = session
		setPadSoundPaths(paths)
		storeImportedKeySoundRaw(keySoundText)
		setAutoPlay(presses, keySoundText, emptyList())
		setAutoPlayEnabled(true)
		notifySegmentsChanged()
		logDebug("Drum rack: ${pads.size} pad(s), ${paths.size} with a sample")
	}

	/**
	 * MIDI is the map. Each note is a pad and the end of a cut.
	 * Beats become ms with the project BPM. A gap before a note stays unmapped.
	 */
	fun applyMidiTimeline(
		timeline: List<com.bobbypfreely.lpbf.import.PadLaunchEvent>,
		pads: List<Pair<ButtonRef, String?>>,
		keySoundText: String,
		bpm: Double,
		trackDurationMs: Int,
	): Int {
		val duration = trackDurationMs.coerceAtLeast(1)
		val session = MarkingSession(duration)
		fun beatsToMs(beats: Double): Int {
			if (bpm <= 0.0 || beats.isNaN()) return 0
			val ms = beats * 60000.0 / bpm
			if (ms.isNaN() || ms.isInfinite()) return 0
			return ms.toInt().coerceIn(0, duration)
		}
		fun buttonFor(row: Int, col: Int): ButtonRef? {
			if (row !in 1..8 || col !in 1..8) return null
			return ButtonRef(chain = 0, x = (8 - row).coerceIn(0, 7), y = (col - 1).coerceIn(0, 7))
		}
		val events = timeline.sortedBy { it.timeBeats }
		var mapped = 0
		val presses = ArrayList<com.bobbypfreely.lpbf.unipack.AutoPlayPress>()
		val seen = HashMap<ButtonRef, Int>()
		for (i in events.indices) {
			if (session.lastMarkMs() >= duration) break
			val ev = events[i]
			val start = beatsToMs(ev.timeBeats)
			val nextStart = if (i + 1 < events.size) beatsToMs(events[i + 1].timeBeats) else duration
			val naturalEnd = start + beatsToMs(ev.durationBeats).coerceAtLeast(1)
			val end = minOf(maxOf(naturalEnd, start + 1), if (nextStart > start) nextStart else duration, duration)
			val button = buttonFor(ev.row, ev.col)
			if (start > session.lastMarkMs()) {
				when (session.recordMark(start, null)) {
					is MarkingSession.RecordResult.ExceedsCap -> session.resolveCapPlaceAnyway(start, null)
					else -> {}
				}
			}
			if (end <= session.lastMarkMs()) continue
			when (session.recordMark(end, button)) {
				is MarkingSession.RecordResult.ExceedsCap -> session.resolveCapPlaceAnyway(end, button)
				else -> {}
			}
			if (button != null) {
				mapped++
				val occ = seen.getOrDefault(button, 0)
				seen[button] = occ + 1
				presses.add(com.bobbypfreely.lpbf.unipack.AutoPlayPress(button, start, occ))
			}
		}
		if (session.lastMarkMs() < duration) {
			when (session.recordMark(duration, null)) {
				is MarkingSession.RecordResult.ExceedsCap -> session.resolveCapPlaceAnyway(duration, null)
				else -> {}
			}
		}
		val paths = HashMap<ButtonRef, List<String>>()
		for ((button, path) in pads) {
			if (!path.isNullOrBlank()) paths[button] = listOf(path)
		}
		_markingSession.value = session
		setPadSoundPaths(paths)
		storeImportedKeySoundRaw(keySoundText)
		setAutoPlay(presses, keySoundText, emptyList())
		setAutoPlayEnabled(true)
		notifySegmentsChanged()
		logDebug("MIDI map: ${events.size} note(s), $mapped on a pad, ${paths.size} with a sample")
		return mapped
	}

	/**
	 * Full track + MIDI notes. Each note is a cut of the song, mapped to its pad.
	 * Cut 1 starts at the beginning. No PCM. Playback uses the file slice.
	 */
	fun applyMidiCuts(
		events: List<com.bobbypfreely.lpbf.import.LightshowEvent>,
		bpm: Double,
		trackDurationMs: Int,
	): Int {
		val duration = trackDurationMs.coerceAtLeast(1)
		val session = MarkingSession(duration)
		fun beatsToMs(beats: Double): Int {
			if (bpm <= 0.0 || beats.isNaN()) return 0
			val ms = beats * 60000.0 / bpm
			if (ms.isNaN() || ms.isInfinite()) return 0
			return ms.toInt().coerceIn(0, duration)
		}
		fun buttonFor(row: Int, col: Int) =
			if (row in 1..8 && col in 1..8) ButtonRef(0, (8 - row).coerceIn(0, 7), (col - 1).coerceIn(0, 7)) else null

		data class Note(val start: Int, val end: Int, val button: ButtonRef, val velocity: Int, val x: Int, val y: Int)

		val notes = events.mapNotNull { ev ->
			val button = buttonFor(ev.row, ev.col) ?: return@mapNotNull null
			val start = beatsToMs(ev.timeBeats)
			val end = (start + beatsToMs(ev.durationBeats).coerceAtLeast(50)).coerceAtMost(duration)
			Note(start, end, button, ev.velocity.coerceIn(1, 127), button.x, button.y)
		}.sortedBy { it.start }

		if (notes.isEmpty()) {
			logDebug("MIDI cuts: no mappable notes")
			return 0
		}

		// Group notes that start within 120ms into one clip hit.
		// Clip boundaries come from the lightshow, not arbitrary windows.
		val hits = mutableListOf<MutableList<Note>>()
		for (n in notes) {
			if (hits.isEmpty() || n.start > hits.last().first().start + 120) {
				hits.add(mutableListOf(n))
			} else {
				hits.last().add(n)
			}
		}

		// Each hit becomes one cut that lasts until the next hit (or note end).
		val cuts = mutableListOf<Triple<Int, Int, List<Note>>>()
		for (i in hits.indices) {
			val hit = hits[i]
			val start = hit.first().start
			val nextStart = if (i + 1 < hits.size) hits[i + 1].first().start else duration
			val naturalEnd = hit.maxOf { it.end }
			val end = maxOf(naturalEnd, start + 1).coerceAtMost(nextStart).coerceAtMost(duration)
			if (end > start) cuts.add(Triple(start, end, hit))
		}

		// Cap so a dense lightshow doesn't flood the timeline.
		val limited = if (cuts.size > 64) cuts.take(64) else cuts

		var mapped = 0
		val presses = ArrayList<com.bobbypfreely.lpbf.unipack.AutoPlayPress>()
		val seen = HashMap<ButtonRef, Int>()

		if (limited.isNotEmpty() && limited.first().first > 0) {
			when (session.recordMark(limited.first().first, null)) {
				is MarkingSession.RecordResult.ExceedsCap -> session.resolveCapPlaceAnyway(limited.first().first, null)
				else -> {}
			}
		}

		for ((start, end, hit) in limited) {
			if (session.lastMarkMs() >= duration) break
			if (start > session.lastMarkMs()) {
				when (session.recordMark(start, null)) {
					is MarkingSession.RecordResult.ExceedsCap -> session.resolveCapPlaceAnyway(start, null)
					else -> {}
				}
			}
			val primary = hit.maxByOrNull { it.velocity }?.button ?: hit.first().button
			val cutEnd = end.coerceAtMost(duration).coerceAtLeast(session.lastMarkMs() + 1)
			if (cutEnd <= session.lastMarkMs()) continue
			val result = when (val r = session.recordMark(cutEnd, primary)) {
				is MarkingSession.RecordResult.ExceedsCap -> session.resolveCapPlaceAnyway(cutEnd, primary)
				else -> r
			}
			val segIndex = when (result) {
				is MarkingSession.RecordResult.Committed -> result.segmentIndex
				else -> session.segmentCount - 1
			}

			// Build a light pattern from the notes in this hit, normalized to the cut.
			val cutLen = (cutEnd - start).coerceAtLeast(1)
			val frames = mutableListOf<com.bobbypfreely.lpbf.lightshow.Keyframe>()
			for (n in hit) {
				val on = ((n.start - start).toFloat() / cutLen).coerceIn(0f, 1f)
				val off = ((n.end - start).toFloat() / cutLen).coerceIn(on, 1f)
				frames.add(com.bobbypfreely.lpbf.lightshow.Keyframe(on, n.x, n.y, true, n.velocity))
				if (off > on) frames.add(com.bobbypfreely.lpbf.lightshow.Keyframe(off, n.x, n.y, false, 1))
			}
			if (frames.isNotEmpty() && segIndex >= 0) {
				session.assignPattern(segIndex, com.bobbypfreely.lpbf.lightshow.Pattern("als", frames))
			}

			mapped++
			val occ = seen.getOrDefault(primary, 0)
			seen[primary] = occ + 1
			presses.add(com.bobbypfreely.lpbf.unipack.AutoPlayPress(primary, start, occ))
		}

		if (session.lastMarkMs() < duration) {
			when (session.recordMark(duration, null)) {
				is MarkingSession.RecordResult.ExceedsCap -> session.resolveCapPlaceAnyway(duration, null)
				else -> {}
			}
		}
		_markingSession.value = session
		clearPadSoundPaths()
		setAutoPlay(presses, null, emptyList())
		setAutoPlayEnabled(true)
		notifySegmentsChanged()
		val uniquePads = notes.map { it.button }.distinct().size
		logDebug("Lightshow cuts: ${notes.size} notes, $uniquePads pads -> ${limited.size} clips, $mapped mapped, track ${duration}ms")
		return mapped
	}


	/** Places Ableton slices in order. Each cut's button is the drum-rack pad, not the next one. */
	fun applyAlsCuts(cuts: List<com.bobbypfreely.lpbf.waveform.AlsReader.LaidCut>): Int {
		val session = _markingSession.value ?: return 0
		val duration = _decodedAudio.value?.totalDurationMs ?: return 0
		var placed = 0
		for (cut in cuts) {
			if (session.lastMarkMs() >= duration) break
			val end = cut.endMs.coerceIn(session.lastMarkMs() + 1, duration)
			if (end <= session.lastMarkMs()) continue
			val button = cut.pad?.let { com.bobbypfreely.lpbf.marking.ButtonRef(it.chain, it.x, it.y) }
			val index = when (val result = session.recordMark(end, button)) {
				is com.bobbypfreely.lpbf.marking.MarkingSession.RecordResult.Committed -> result.segmentIndex
				is com.bobbypfreely.lpbf.marking.MarkingSession.RecordResult.ExceedsCap ->
					session.resolveCapPlaceAnyway(end, button).segmentIndex
			}
			if (cut.pattern != null) session.assignPattern(index, cut.pattern)
			if (button != null) placed++
		}
		notifySegmentsChanged()
		return placed
	}

	enum class PlaceMode { EDIT, PLAY, HYBRID }
	enum class UiMode { PLAY, EDIT, HYBRID, LIGHTS }

	private val _placeMode = MutableLiveData(PlaceMode.PLAY)
	val placeMode: LiveData<PlaceMode> = _placeMode

	private val _uiMode = MutableLiveData(UiMode.PLAY)
	val uiMode: LiveData<UiMode> = _uiMode

	fun setPlaceMode(mode: PlaceMode) {
		_placeMode.value = mode
	}

	fun enterUiMode(mode: UiMode) {
		when (mode) {
			UiMode.PLAY -> {
				isLightshowTabActive = false
				isPlaceTabActive = true
				deselectLightshowSegment()
				remapSource = null
				setPlaceMode(PlaceMode.PLAY)
			}
			UiMode.EDIT -> {
				isLightshowTabActive = false
				isPlaceTabActive = true
				deselectLightshowSegment()
				setPlaceMode(PlaceMode.EDIT)
			}
			UiMode.HYBRID -> {
				isLightshowTabActive = false
				isPlaceTabActive = true
				deselectLightshowSegment()
				setPlaceMode(PlaceMode.HYBRID)
			}
			UiMode.LIGHTS -> {
				isPlaceTabActive = false
				isLightshowTabActive = true
				setPlaceMode(PlaceMode.PLAY)
			}
		}
		if (mode != UiMode.LIGHTS) setLightTricks(false)
		_uiMode.value = mode
		placingCuts = false
		logDebug("UiMode -> $mode")
	}

	private val _currentChain = MutableLiveData(0)
	val currentChain: LiveData<Int> = _currentChain

	fun setCurrentChain(chain: Int) {
		_currentChain.value = chain.coerceIn(0, 7)
	}

	var isPlaceTabActive: Boolean = false

	data class PreviewRequest(
		val startMs: Int,
		val endMs: Int,
		val pattern: Pattern? = null,
		val x: Int = -1,
		val y: Int = -1,
		val stackIndex: Int = 0,
		val stackTotal: Int = 1,
	)
	private val _previewRequest = MutableLiveData<PreviewRequest?>(null)
	val previewRequest: LiveData<PreviewRequest?> = _previewRequest

	fun clearPreviewRequest() {
		_previewRequest.value = null
	}

	private val previewCycleIndex = HashMap<ButtonRef, Int>()

	override fun onPadDown(x: Int, y: Int) {
		if (isLightshowTabActive) {
			if (_selectedLightshowSegment.value != null) {
				_lightshowPadPress.value = LightshowPadPress(x, y, currentColorVelocity())
			} else {
				selectLightshowPad(x, y)
			}
			return
		}
		if (!isPlaceTabActive) {
			logDebug("Pad DOWN ($x,$y) ignored -- not on Place or Lightshow tab")
			return
		}
		when (_placeMode.value) {
			PlaceMode.PLAY -> previewPad(x, y)
			PlaceMode.HYBRID -> assignAndPreview(x, y)
			PlaceMode.EDIT -> if (placingCuts) assignNextSegment(x, y) else editPad(x, y)
			else -> assignNextSegment(x, y)
		}
	}

	override fun onPadUp(x: Int, y: Int) {}

	override fun onChainTouch(c: Int, upDown: Boolean) {
		if (!upDown) return
		if (isLightshowTabActive) {
			if (_selectedLightshowSegment.value != null) {
				setColorHueSlot(c)
			} else {
				setCurrentChain(c)
			}
			return
		}
		if (isPlaceTabActive) {
			setCurrentChain(c)
		}
	}

	fun assignNextSegment(x: Int, y: Int) {
		val session = _markingSession.value ?: return
		if (session.isSpliced) return
		val nextIndex = (0 until session.segmentCount).firstOrNull { session.segment(it).button == null }
		if (nextIndex == null) {
			logDebug("Pad ($x,$y): all cuts already assigned -- nothing left to auto-advance to")
			return
		}
		val chain = _currentChain.value ?: 0
		val button = ButtonRef(chain = chain, x = x, y = y)
		session.reassignButton(nextIndex, button)
		val stack = session.segments().count { it.button == button }
		logDebug("Assigned cut ${nextIndex + 1} -> chain $chain pad ($x,$y) [stack=$stack]")
		notifySegmentsChanged()
	}


	/** EDIT mode pad hit: */
	private fun editPad(x: Int, y: Int) {
		val session = _markingSession.value ?: return
		if (session.isSpliced) return
		val chain = _currentChain.value ?: 0
		val button = ButtonRef(chain = chain, x = x, y = y)

		val source = remapSource
		if (source != null) {
			if (source == button) {
				remapSource = null
				logDebug("Remap cancelled (same pad)")
				notifySegmentsChanged()
				return
			}
			val moved = movePadStack(source, button)
			remapSource = null
			logDebug("Moved $moved cut(s) from (${source.x},${source.y}) -> ($x,$y)")
			notifySegmentsChanged()
			return
		}

		val onPad = session.segments().withIndex().filter { it.value.button == button }
		if (onPad.isNotEmpty()) {
			// LIFO unmap
			val (segIndex, _) = onPad.last()
			session.reassignButton(segIndex, null)
			logDebug("Unmapped cut ${segIndex + 1} from pad ($x,$y) — ${onPad.size - 1} left on pad")
			notifySegmentsChanged()
			return
		}
		assignNextSegment(x, y)
	}

	/** Pad whose stack will move on the next EDIT tap (null = normal unmap/assign). */
	var remapSource: ButtonRef? = null
		private set

	/** Arm remap: next EDIT pad tap receives this pad's full stack. Tap same pad to cancel. */
	fun beginRemapFromPad(x: Int, y: Int) {
		val chain = _currentChain.value ?: 0
		val button = ButtonRef(chain, x, y)
		val session = _markingSession.value ?: return
		val count = session.segments().count { it.button == button }
		if (count == 0) {
			logDebug("Remap: pad ($x,$y) is empty")
			remapSource = null
			return
		}
		remapSource = button
		logDebug("Remap armed: ($x,$y) [$count cut(s)] — tap destination pad")
	}

	fun cancelRemap() {
		remapSource = null
	}

	/** Remove one cut from pad (LIFO). Returns true if something was unmapped. */
	fun unmapOneOnPad(x: Int, y: Int): Boolean {
		val session = _markingSession.value ?: return false
		val button = ButtonRef(_currentChain.value ?: 0, x, y)
		val onPad = session.segments().withIndex().filter { it.value.button == button }
		if (onPad.isEmpty()) return false
		val (segIndex, _) = onPad.last()
		session.reassignButton(segIndex, null)
		notifySegmentsChanged()
		logDebug("Unmapped cut ${segIndex + 1} from ($x,$y)")
		return true
	}

	/** Clear every cut on this pad (cuts stay in the session, just unmapped). */
	fun unmapAllOnPad(x: Int, y: Int): Int {
		val session = _markingSession.value ?: return 0
		val button = ButtonRef(_currentChain.value ?: 0, x, y)
		var n = 0
		session.segments().withIndex().filter { it.value.button == button }.forEach { (i, _) ->
			session.reassignButton(i, null)
			n++
		}
		if (n > 0) {
			notifySegmentsChanged()
			logDebug("Unmapped $n cut(s) from ($x,$y)")
		}
		return n
	}

	/** Move all cuts from [from] onto [to] (appends to any existing stack). */
	fun movePadStack(from: ButtonRef, to: ButtonRef): Int {
		val session = _markingSession.value ?: return 0
		var n = 0
		session.segments().withIndex().filter { it.value.button == from }.forEach { (i, _) ->
			session.reassignButton(i, to)
			n++
		}
		return n
	}

	/** Re-point a specific cut index (0-based) onto a pad. */
	fun reassignCutToPad(segmentIndex: Int, x: Int, y: Int) {
		val session = _markingSession.value ?: return
		if (segmentIndex !in 0 until session.segmentCount) return
		val button = ButtonRef(_currentChain.value ?: 0, x, y)
		session.reassignButton(segmentIndex, button)
		notifySegmentsChanged()
		logDebug("Cut ${segmentIndex + 1} -> pad ($x,$y)")
	}

	/** Apply a preset to a cut. */
	fun applyPatternShortcut(pattern: com.bobbypfreely.lpbf.lightshow.Pattern, segmentIndex: Int? = null) {
		val session = _markingSession.value ?: return
		val index = segmentIndex ?: _selectedLightshowSegment.value ?: return
		if (index !in 0 until session.segmentCount) {
			logDebug("Preset '${pattern.name}': bad cut index $index")
			return
		}
		try {
			val cutMs = session.segment(index).durationMs.coerceAtLeast(1)
			val fitted = fitPatternToCut(pattern, cutMs, PRESET_DESIGN_MS)
			session.assignPattern(index, fitted)
			// Keep selection on this cut so the editor stays open
			_selectedLightshowSegment.value = index
			notifySegmentsChanged()
			_lightshowEditorEpoch.value = (_lightshowEditorEpoch.value ?: 0) + 1
			val events = com.bobbypfreely.lpbf.lightshow.PatternCompiler.compile(fitted, cutMs)
			val text = com.bobbypfreely.lpbf.lightshow.KeyLedWriter.write(events)
			_keyLedDraft.value = text
			logDebug("Preset '${pattern.name}' -> cut ${index + 1} (${cutMs}ms, ${fitted.keyframes.size} kf)")
		} catch (e: Exception) {
			logDebug("Preset failed: ${e.message}")
		}
	}

	/** Bumped when a preset is applied so the Lights editor reloads without deselecting. */
	private val _lightshowEditorEpoch = MutableLiveData(0)
	val lightshowEditorEpoch: LiveData<Int> = _lightshowEditorEpoch

	/** Full keyLED text for the left panel after preset / save. */
	private val _keyLedDraft = MutableLiveData<String?>(null)
	val keyLedDraft: LiveData<String?> = _keyLedDraft

	fun clearKeyLedDraft() { _keyLedDraft.value = null }

	/** Reference length for built-in presets (fractional 0..1 maps to this many ms). */
	private val PRESET_DESIGN_MS = 1000

	/** Map a 0..1 design pattern onto cutDurationMs: */
	fun fitPatternToCut(
		pattern: com.bobbypfreely.lpbf.lightshow.Pattern,
		cutDurationMs: Int,
		designDurationMs: Int = PRESET_DESIGN_MS,
	): com.bobbypfreely.lpbf.lightshow.Pattern {
		val cut = cutDurationMs.coerceAtLeast(1)
		val design = designDurationMs.coerceAtLeast(1)
		val scaleDown = if (design > cut) cut.toFloat() / design else 1f
		val kf = pattern.keyframes.map { k ->
			val absMs = k.t * design * scaleDown
			val newT = (absMs / cut).coerceIn(0f, 1f)
			k.copy(t = newT)
		}
		return pattern.copy(name = pattern.name, keyframes = kf)
	}


	private fun assignAndPreview(x: Int, y: Int) {
		val session = _markingSession.value ?: return
		if (session.isSpliced) return
		val nextIndex = (0 until session.segmentCount).firstOrNull { session.segment(it).button == null }
		if (nextIndex == null) {
			previewPad(x, y)
			return
		}
		val chain = _currentChain.value ?: 0
		val button = ButtonRef(chain = chain, x = x, y = y)
		session.reassignButton(nextIndex, button)
		notifySegmentsChanged()
		val seg = session.segment(nextIndex)
		val stack = session.segments().count { it.button == button }
		logDebug("Assigned + preview cut ${nextIndex + 1} -> pad ($x,$y) [stack=$stack]")
		_previewRequest.value = PreviewRequest(
			seg.startMs, seg.endMs, seg.lightPattern, x, y,
			stackIndex = stack - 1, stackTotal = stack,
		)
	}

	private fun previewPad(x: Int, y: Int) {
		val session = _markingSession.value ?: return
		val button = ButtonRef(chain = _currentChain.value ?: 0, x = x, y = y)
		val matches = session.segments().withIndex().filter { it.value.button == button }
		if (matches.isEmpty()) {
			logDebug("Pad ($x,$y): nothing mapped here yet")
			return
		}
		val cycle = previewCycleIndex.getOrDefault(button, 0) % matches.size
		previewCycleIndex[button] = cycle + 1
		val (segIndex, seg) = matches[cycle]
		logDebug("PLAY pad ($x,$y): note ${cycle + 1}/${matches.size} = cut ${segIndex + 1} (${seg.startMs}-${seg.endMs}ms)")
		_previewRequest.value = PreviewRequest(
			seg.startMs, seg.endMs, seg.lightPattern, x, y,
			stackIndex = cycle, stackTotal = matches.size,
		)
	}

	var isLightshowTabActive: Boolean = false

	private val _selectedLightshowSegment = MutableLiveData<Int?>(null)
	val selectedLightshowSegment: LiveData<Int?> = _selectedLightshowSegment

	private val lightshowCycleIndex = HashMap<ButtonRef, Int>()

	private fun selectLightshowPad(x: Int, y: Int) {
		var session = _markingSession.value
		val button = ButtonRef(chain = _currentChain.value ?: 0, x = x, y = y)

		// Allow lights on any pad, even when no audio cut exists yet (MIDI-first).
		if (session == null) {
			session = MarkingSession(60_000)
			_markingSession.value = session
		}
		var matches = session.segments().withIndex().filter { it.value.button == button }
		if (matches.isEmpty()) {
			// Create a short placeholder cut so lights can be edited without audio.
			val end = (session.lastMarkMs() + 1000).coerceAtMost(60_000)
			when (session.recordMark(end, button)) {
				is MarkingSession.RecordResult.ExceedsCap -> session.resolveCapPlaceAnyway(end, button)
				else -> {}
			}
			notifySegmentsChanged()
			matches = session.segments().withIndex().filter { it.value.button == button }
			if (matches.isEmpty()) {
				logDebug("Lightshow pad ($x,$y): could not create placeholder")
				return
			}
			logDebug("Lightshow pad ($x,$y): created placeholder cut (no audio yet)")
		}
		val cycle = lightshowCycleIndex.getOrDefault(button, 0) % matches.size
		lightshowCycleIndex[button] = cycle + 1
		val (segIndex, _) = matches[cycle]
		_selectedLightshowSegment.value = segIndex
		logDebug("Lightshow pad ($x,$y): editing cut ${segIndex + 1} (note ${cycle + 1}/${matches.size})")
	}

	fun listPatternShortcuts(context: android.content.Context): List<com.bobbypfreely.lpbf.lightshow.Pattern> =
		com.bobbypfreely.lpbf.lightshow.PatternShortcutStore.allAvailable(context)

	private val _presetLibraryVersion = MutableLiveData(0)
	val presetLibraryVersion: LiveData<Int> = _presetLibraryVersion

	fun notePresetsChanged() {
		_presetLibraryVersion.value = (_presetLibraryVersion.value ?: 0) + 1
	}

	fun saveCurrentPatternAsShortcut(context: android.content.Context, name: String): Boolean {
		val session = _markingSession.value ?: return false
		val index = _selectedLightshowSegment.value ?: return false
		val pattern = session.segment(index).lightPattern ?: return false
		val named = pattern.copy(name = name.trim().ifBlank { pattern.name })
		val ok = com.bobbypfreely.lpbf.lightshow.PatternShortcutStore.save(context, named)
		if (ok) logDebug("Saved shortcut '${named.name}'")
		return ok
	}

	fun deletePatternShortcut(context: android.content.Context, name: String): Boolean =
		com.bobbypfreely.lpbf.lightshow.PatternShortcutStore.delete(context, name)

	fun deselectLightshowSegment() {
		_selectedLightshowSegment.value = null
	}

	private val _lightTricks = MutableLiveData(false)
	val lightTricks: LiveData<Boolean> = _lightTricks

	fun setLightTricks(on: Boolean) {
		_lightTricks.value = on
	}

	data class LightshowPadPress(val x: Int, val y: Int, val velocity: Int)
	private val _lightshowPadPress = MutableLiveData<LightshowPadPress?>(null)
	val lightshowPadPress: LiveData<LightshowPadPress?> = _lightshowPadPress

	fun clearLightshowPadPress() {
		_lightshowPadPress.value = null
	}

	fun assignLightPatternToSelected(pattern: Pattern?) {
		val session = _markingSession.value ?: return
		val index = _selectedLightshowSegment.value ?: return
		session.assignPattern(index, pattern)
		notifySegmentsChanged()
		_lightshowEditorEpoch.value = (_lightshowEditorEpoch.value ?: 0) + 1
		if (pattern != null) {
			val cutMs = session.segment(index).durationMs.coerceAtLeast(1)
			val events = com.bobbypfreely.lpbf.lightshow.PatternCompiler.compile(pattern, cutMs)
			_keyLedDraft.value = com.bobbypfreely.lpbf.lightshow.KeyLedWriter.write(events)
		} else {
			_keyLedDraft.value = ""
		}
	}

	private val _colorHueSlot = MutableLiveData(LightshowColorWheel.SLOT_RED)
	val colorHueSlot: LiveData<Int> = _colorHueSlot

	private val _colorSaturationLevel = MutableLiveData(0)
	val colorSaturationLevel: LiveData<Int> = _colorSaturationLevel

	private val _colorVelocityOverride = MutableLiveData<Int?>(null)
	val colorVelocityOverride: LiveData<Int?> = _colorVelocityOverride

	fun currentColorVelocity(): Int =
		_colorVelocityOverride.value
			?: LightshowColorWheel.velocityFor(_colorHueSlot.value ?: 0, _colorSaturationLevel.value ?: 0)

	fun setColorHueSlot(slot: Int) {
		_colorHueSlot.value = slot.coerceIn(0, LightshowColorWheel.SLOT_NAMES.size - 1)
		_colorSaturationLevel.value = 0
		_colorVelocityOverride.value = null
	}

	fun stepHue(delta: Int) {
		val count = LightshowColorWheel.SLOT_NAMES.size
		val next = (((_colorHueSlot.value ?: 0) + delta) % count + count) % count
		setColorHueSlot(next)
	}

	fun stepSaturation(delta: Int) {
		val slot = _colorHueSlot.value ?: 0
		val steps = LightshowColorWheel.saturationSteps(slot)
		if (steps <= 0) return
		val next = ((_colorSaturationLevel.value ?: 0) + delta).coerceIn(0, steps - 1)
		_colorSaturationLevel.value = next
		_colorVelocityOverride.value = null
	}

	fun nudgeVelocity(delta: Int) {
		val base = currentColorVelocity()
		val next = ((base + delta) % 128 + 128) % 128
		_colorVelocityOverride.value = next
	}

	/** True after the Sounds key is tapped again: the next pad tap places the next unassigned cut. */
	var placingCuts: Boolean = false
		private set

	enum class TopAction {
		WAVE, PLAY, HYBRID, SOUNDS, CUTS, LIGHTS, LIGHT_EDIT, LOAD, AP, GUIDE, EXPORT, USB,
	}

	data class TopKeyEvent(val action: TopAction, val seq: Int)

	private val _topKey = MutableLiveData<TopKeyEvent?>(null)
	val topKey: LiveData<TopKeyEvent?> = _topKey
	private var topKeySeq = 0

	private val keyHandler = android.os.Handler(android.os.Looper.getMainLooper())
	private var apHoldFired = false
	private val apHoldRunnable = Runnable {
		apHoldFired = true
		toggleGuideMode()
		emitTop(TopAction.GUIDE)
	}

	private fun emitTop(action: TopAction) {
		_topKey.value = TopKeyEvent(action, ++topKeySeq)
	}

	override fun onCleared() {
		keyHandler.removeCallbacksAndMessages(null)
		super.onCleared()
	}

	var isMarkAndCutTabActive: Boolean = false
	private var arrowNavIndex: Int? = null

	override fun onFunctionKeyTouch(f: Int, upDown: Boolean) {
		if (f == 5) {
			if (upDown) {
				apHoldFired = false
				keyHandler.removeCallbacks(apHoldRunnable)
				keyHandler.postDelayed(apHoldRunnable, 450)
			} else {
				keyHandler.removeCallbacks(apHoldRunnable)
				if (!apHoldFired) emitTop(TopAction.AP)
				apHoldFired = false
			}
			return
		}
		if (!upDown) return
		when (f) {
			0 -> emitTop(TopAction.WAVE)
			1 -> when (_uiMode.value) {
				UiMode.PLAY -> {
					enterUiMode(UiMode.HYBRID)
					emitTop(TopAction.HYBRID)
				}
				UiMode.HYBRID -> {
					enterUiMode(UiMode.PLAY)
					emitTop(TopAction.PLAY)
				}
				else -> {
					enterUiMode(UiMode.PLAY)
					emitTop(TopAction.PLAY)
				}
			}
			2 -> if (_uiMode.value != UiMode.LIGHTS) {
				setLightTricks(false)
				deselectLightshowSegment()
				enterUiMode(UiMode.LIGHTS)
				emitTop(TopAction.LIGHTS)
			} else if (_lightTricks.value != true) {
				// Tricks need a selected cut to show. Selecting does not start playback.
				if (_selectedLightshowSegment.value == null) selectFirstLightCut()
				setLightTricks(true)
				emitTop(TopAction.LIGHT_EDIT)
			} else {
				setLightTricks(false)
				emitTop(TopAction.LIGHT_EDIT)
			}
			3 -> if (_uiMode.value != UiMode.EDIT) {
				enterUiMode(UiMode.EDIT)
				emitTop(TopAction.SOUNDS)
			} else if (!placingCuts) {
				placingCuts = true
				emitTop(TopAction.CUTS)
			}
			4 -> emitTop(TopAction.LOAD)
			6 -> emitTop(TopAction.EXPORT)
			7 -> emitTop(TopAction.USB)
		}
	}

	private fun selectFirstLightCut() {
		val session = _markingSession.value ?: return
		val chain = _currentChain.value ?: 0
		val onChain = session.segments().indexOfFirst { it.button?.chain == chain }
		val index = if (onChain >= 0) onChain else if (session.segmentCount > 0) 0 else return
		_selectedLightshowSegment.value = index
		logDebug("Lights edit: cut ${index + 1}")
	}

	fun applyMultiClipImport(result: com.bobbypfreely.lpbf.audio.MultiClipImportResult) {
		_decodedAudio.value = null
		cachedFilePath = result.cachedFilePath
		_decodedAudio.value = result.decodedAudio
		_autoPlay.value = emptyList()
		_autoPlayElements.value = emptyList()
		importedAutoPlayRaw = null
		importedKeySoundRaw = null
		importedSoundNames.clear()
		padSoundPaths.clear()
		bumpTrackGeneration()
		_markingSession.value = MarkingSession.restore(
			result.decodedAudio.totalDurationMs,
			result.marks,
			result.buttons,
			result.patterns,
			result.loops,
			result.wormholes,
		)
		currentProjectId = null
		arrowNavIndex = null
		previewCycleIndex.clear()
		lightshowCycleIndex.clear()
		enterUiMode(UiMode.PLAY)
		notifySegmentsChanged()
	}

	private val _jumpToMarkRequest = MutableLiveData<Int?>(null)
	val jumpToMarkRequest: LiveData<Int?> = _jumpToMarkRequest

	fun requestJumpToMark(segmentIndex: Int) {
		_jumpToMarkRequest.value = segmentIndex
	}

	fun clearJumpToMarkRequest() {
		_jumpToMarkRequest.value = null
	}

	fun resolveCapAutoSplit() {
		val session = _markingSession.value ?: return
		val prompt = _capPrompt.value ?: return
		session.resolveCapAutoSplit(prompt.button)
		_capPrompt.value = null
		notifySegmentsChanged()
	}

	fun resolveCapPlaceAnyway() {
		val session = _markingSession.value ?: return
		val prompt = _capPrompt.value ?: return
		session.resolveCapPlaceAnyway(prompt.requestedStopMs, prompt.button)
		_capPrompt.value = null
		notifySegmentsChanged()
	}

	fun resolveCapCancel() {
		_capPrompt.value = null
	}

	data class SavedProjectInfo(val id: String, val name: String, val savedAt: Long = 0L)
	data class LoadedProject(val trackFilePath: String, val session: MarkingSession)

	companion object {
		const val AUTOSAVE_ID = "autosave"
	}

	fun projectsRoot(context: android.content.Context): File =
		File(context.filesDir, "projects").also { it.mkdirs() }

	/** Silent background autosave. Writes marks/map/lights + a copy of the track under */
	fun autosave(context: android.content.Context): Boolean {
		val session = _markingSession.value ?: return false
		val srcPath = cachedFilePath ?: return false
		val src = File(srcPath)
		if (!src.exists()) return false
		return try {
			val dir = File(projectsRoot(context), AUTOSAVE_ID).also { it.mkdirs() }
			val trackDest = File(dir, "track.audio")
			// Copy when missing or source changed (different path or newer mtime / size)
			val needCopy = !trackDest.exists() ||
				trackDest.length() != src.length() ||
				src.lastModified() > trackDest.lastModified()
			if (needCopy) {
				src.copyTo(trackDest, overwrite = true)
			}
			val o = JSONObject()
			o.put("version", 1)
			o.put("savedAt", System.currentTimeMillis())
			o.put("name", "Autosave")
			o.put("durationMs", _decodedAudio.value?.totalDurationMs ?: session.lastMarkMs())
			val marksArr = JSONArray()
			session.marksSnapshot().forEach { marksArr.put(it) }
			o.put("marks", marksArr)
			val buttonsArr = JSONArray()
			session.buttonsSnapshot().forEach { b ->
				if (b == null) buttonsArr.put(JSONObject.NULL)
				else buttonsArr.put(JSONObject().put("c", b.chain).put("x", b.x).put("y", b.y))
			}
			o.put("buttons", buttonsArr)
			val patternsArr = JSONArray()
			session.patternsSnapshot().forEach { patternsArr.put(patternToJson(it)) }
			o.put("patterns", patternsArr)
			val loopsArr = JSONArray()
			session.loopsSnapshot().forEach { loopsArr.put(it) }
			o.put("loops", loopsArr)
			val wormholesArr = JSONArray()
			session.wormholesSnapshot().forEach { wormholesArr.put(it) }
			o.put("wormholes", wormholesArr)
			File(dir, "project.json").writeText(o.toString())
			currentProjectId = AUTOSAVE_ID
			true
		} catch (e: Exception) {
			logDebug("Autosave failed: ${e.message}")
			false
		}
	}

	/** Named save kept for API compatibility; routes to the same folder layout. */
	fun saveCurrentProject(context: android.content.Context, name: String): Boolean {
		// Prefer silent autosave path for beta — named projects can come later
		return autosave(context)
	}

	fun listSavedProjects(context: android.content.Context): List<SavedProjectInfo> {
		val root = projectsRoot(context)
		val out = mutableListOf<SavedProjectInfo>()
		root.listFiles()?.filter { it.isDirectory }?.forEach { dir ->
			val json = File(dir, "project.json")
			if (!json.exists()) return@forEach
			try {
				val o = JSONObject(json.readText())
				val name = o.optString("name", dir.name)
				val at = o.optLong("savedAt", json.lastModified())
				out.add(SavedProjectInfo(dir.name, name, at))
			} catch (_: Exception) {
				out.add(SavedProjectInfo(dir.name, dir.name, json.lastModified()))
			}
		}
		return out.sortedByDescending { it.savedAt }
	}

	fun readProjectForLoad(context: android.content.Context, id: String): LoadedProject? {
		return try {
			val dir = File(projectsRoot(context), id)
			val jsonFile = File(dir, "project.json")
			val track = File(dir, "track.audio")
			if (!jsonFile.exists() || !track.exists()) return null
			val o = JSONObject(jsonFile.readText())
			val durationMs = o.optInt("durationMs", 0)
			val marksArr = o.getJSONArray("marks")
			val marks = (0 until marksArr.length()).map { marksArr.getInt(it) }
			val buttonsArr = o.getJSONArray("buttons")
			val buttons = (0 until buttonsArr.length()).map { i ->
				val v = buttonsArr.opt(i)
				if (v == null || v == JSONObject.NULL) null
				else {
					val bo = v as JSONObject
					ButtonRef(bo.getInt("c"), bo.getInt("x"), bo.getInt("y"))
				}
			}
			val patterns = if (o.has("patterns")) {
				val pa = o.getJSONArray("patterns")
				(0 until pa.length()).map { patternFromJson(pa.opt(it)) }
			} else List(buttons.size) { null }
			val loops = if (o.has("loops")) {
				val la = o.getJSONArray("loops")
				(0 until la.length()).map { la.getInt(it) }
			} else List(buttons.size) { 1 }
			val wormholes = if (o.has("wormholes")) {
				val wa = o.getJSONArray("wormholes")
				(0 until wa.length()).map { wa.getInt(it) }
			} else List(buttons.size) { -1 }
			val trackDuration = if (durationMs > 0) durationMs else (marks.maxOrNull() ?: 0)
			val session = MarkingSession.restore(trackDuration, marks, buttons, patterns, loops, wormholes)
			LoadedProject(track.absolutePath, session)
		} catch (e: Exception) {
			logDebug("readProjectForLoad failed: ${e.message}")
			null
		}
	}

	fun applyLoadedProject(audio: DecodedAudio, loaded: LoadedProject) {
		_decodedAudio.value = null
		cachedFilePath = loaded.trackFilePath
		_decodedAudio.value = audio
		_markingSession.value = loaded.session
		previewCycleIndex.clear()
		lightshowCycleIndex.clear()
		_autoPlay.value = emptyList()
		_autoPlayElements.value = emptyList()
		importedAutoPlayRaw = null
		importedKeySoundRaw = null
		importedSoundNames.clear()
		padSoundPaths.clear()
		bumpTrackGeneration()
		enterUiMode(UiMode.PLAY)
		notifySegmentsChanged()
	}

	sealed class UnipackExportResult {
		data class Success(val displayPath: String, val soundCount: Int, val lightshowCount: Int) : UnipackExportResult()
		data class Blocked(val overCapSegmentIndices: List<Int>) : UnipackExportResult()
		object NothingToExport : UnipackExportResult()
		data class Failed(val message: String) : UnipackExportResult()
	}


	/** Export autoPlay priority: */
	private fun resolveAutoPlayForExport(): String? {
		val raw = importedAutoPlayRaw
		if (!raw.isNullOrBlank()) return raw
		val elements = _autoPlayElements.value.orEmpty()
		if (elements.isNotEmpty()) {
			return com.bobbypfreely.lpbf.unipack.AutoPlayWriter.fromElements(elements)
		}
		return null
	}

	fun createUnipack(context: android.content.Context, title: String, producerName: String): UnipackExportResult {
		val session = _markingSession.value ?: return UnipackExportResult.NothingToExport
		val audio = _decodedAudio.value ?: return UnipackExportResult.NothingToExport
		val clips = when (val result = session.splice()) {
			is MarkingSession.SpliceResult.Blocked -> return UnipackExportResult.Blocked(result.overCapSegmentIndices)
			is MarkingSession.SpliceResult.Success -> result.clips
		}
		if (clips.isEmpty()) return UnipackExportResult.NothingToExport
		val exported = com.bobbypfreely.lpbf.audio.ClipExporter.export(audio, clips)
		val clipsByFileName = clips.associateBy { it.fileName }
		val occurrenceCount = mutableMapOf<Triple<Int, Int, Int>, Int>()
		var lightshowCount = 0
		val entries = exported.mapNotNull { ex ->
			val clip = clipsByFileName[ex.fileName] ?: return@mapNotNull null
			val button = ex.button ?: return@mapNotNull null
			var keyLedFileName: String? = null
			var keyLedText: String? = null
			val pattern = clip.lightPattern
			val key = Triple(button.chain, button.x, button.y)
			val occurrence = occurrenceCount.getOrDefault(key, 0)
			occurrenceCount[key] = occurrence + 1
			if (pattern != null) {
				val ledEvents = com.bobbypfreely.lpbf.lightshow.PatternCompiler.compile(pattern, ex.preciseDurationMs)
				keyLedText = com.bobbypfreely.lpbf.lightshow.KeyLedWriter.write(ledEvents)
				val base = com.bobbypfreely.lpbf.lightshow.KeyLedWriter.fileName(button.chain, button.x, button.y, 1)
				keyLedFileName = if (occurrence == 0) base else "$base ${'a' + occurrence - 1}"
				lightshowCount++
			}
			val segIndex = clip.index - 1
			val discretePath = soundPathFor(button, occurrence)
			val originalName = importedSoundNames.getOrNull(segIndex)
			val soundName = originalName?.takeIf { it.isNotBlank() }
				?.removePrefix("sounds/")
				?.removePrefix("Sounds/")
				?.trim('/')
				?.takeIf { it.isNotBlank() }
				?: ex.fileName
			val wavBytes = try {
				if (discretePath != null) {
					val f = java.io.File(discretePath)
					if (f.exists() && f.length() > 0L) f.readBytes() else ex.wavBytes
				} else ex.wavBytes
			} catch (_: Exception) {
				ex.wavBytes
			}
			com.bobbypfreely.lpbf.unipack.UnipackWriter.SoundEntry(
				button = button,
				soundFileName = soundName,
				wavBytes = wavBytes,
				keyLedFileName = keyLedFileName,
				keyLedText = keyLedText,
				loop = clip.loop,
				wormhole = clip.wormhole,
				durationMs = ex.preciseDurationMs,
				startMs = clip.startMs,
			)
		}
		if (entries.isEmpty()) return UnipackExportResult.NothingToExport
		val chainCount = (entries.maxOf { it.button.chain }) + 1
		val safeTitle = title.trim().ifEmpty { "Untitled" }
		val fileName = safeTitle.replace(Regex("[^A-Za-z0-9 _-]"), "_") + ".zip"
		return try {
			val displayPath = saveToDocumentsLpbf(context, fileName) { out ->
				val apText = resolveAutoPlayForExport()
				logDebug(
					"Export autoPlay: " + when {
						!importedAutoPlayRaw.isNullOrBlank() -> "pass-through raw (${importedAutoPlayRaw!!.length} chars)"
						!_autoPlayElements.value.isNullOrEmpty() -> "from elements (${_autoPlayElements.value!!.size})"
						else -> "generated from cut timeline"
					}
				)
				logDebug(
					"Export keySound: " + if (!importedKeySoundRaw.isNullOrBlank())
						"pass-through raw (${importedKeySoundRaw!!.length} chars)"
					else
						"rebuilt from entries (${entries.size})"
				)
				com.bobbypfreely.lpbf.unipack.UnipackWriter.write(
					output = out,
					title = safeTitle,
					producerName = producerName.trim(),
					buttonX = 8,
					buttonY = 8,
					chainCount = chainCount.coerceAtLeast(1),
					entries = entries,
					autoPlayTextOverride = apText,
					keySoundTextOverride = importedKeySoundRaw,
				)
			} ?: return UnipackExportResult.Failed("Could not create the file in Documents/lpbf")
			logDebug("Created Unipack '$fileName' -> $displayPath (${entries.size} sounds, $lightshowCount lightshows)")
			UnipackExportResult.Success(displayPath, entries.size, lightshowCount)
		} catch (e: Exception) {
			logDebug("Create Unipack failed: ${e.message}")
			UnipackExportResult.Failed(e.message ?: "Unknown error")
		}
	}

	private fun saveToDocumentsLpbf(context: android.content.Context, fileName: String, writer: (java.io.OutputStream) -> Unit): String? {
		if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.Q) {
			val resolver = context.contentResolver
			val values = android.content.ContentValues().apply {
				put(android.provider.MediaStore.MediaColumns.DISPLAY_NAME, fileName)
				put(android.provider.MediaStore.MediaColumns.MIME_TYPE, "application/zip")
				put(android.provider.MediaStore.MediaColumns.RELATIVE_PATH, "Documents/lpbf")
			}
			val collection = android.provider.MediaStore.Files.getContentUri("external")
			val uri = resolver.insert(collection, values) ?: return null
			resolver.openOutputStream(uri)?.use { writer(it) } ?: return null
			return "Documents/lpbf/$fileName"
		}
		val dir = java.io.File(android.os.Environment.getExternalStoragePublicDirectory(android.os.Environment.DIRECTORY_DOCUMENTS), "lpbf")
		dir.mkdirs()
		val file = java.io.File(dir, fileName)
		file.outputStream().use { writer(it) }
		return file.absolutePath
	}

	private fun patternToJson(p: Pattern?): Any {
		if (p == null) return JSONObject.NULL
		val keyframes = JSONArray()
		p.keyframes.forEach { kf ->
			keyframes.put(JSONObject()
				.put("t", kf.t.toDouble())
				.put("x", kf.x)
				.put("y", kf.y)
				.put("on", kf.on)
				.put("velocity", kf.velocity)
				.put("color", kf.color ?: JSONObject.NULL))
		}
		return JSONObject().put("name", p.name).put("keyframes", keyframes)
	}

	private fun patternFromJson(value: Any?): Pattern? {
		if (value == null || value == JSONObject.NULL) return null
		return try {
			val po = value as JSONObject
			val name = po.optString("name", "")
			val keyframesArray = po.getJSONArray("keyframes")
			val keyframes = (0 until keyframesArray.length()).map { i ->
				val ko = keyframesArray.getJSONObject(i)
				com.bobbypfreely.lpbf.lightshow.Keyframe(
					t = ko.getDouble("t").toFloat(),
					x = ko.getInt("x"),
					y = ko.getInt("y"),
					on = ko.getBoolean("on"),
					velocity = ko.getInt("velocity"),
					color = if (ko.isNull("color")) null else ko.getInt("color"),
				)
			}
			Pattern(name, keyframes)
		} catch (e: Exception) {
			logDebug("Failed to parse saved lightshow pattern: ${e.message}")
			null
		}
	}
}