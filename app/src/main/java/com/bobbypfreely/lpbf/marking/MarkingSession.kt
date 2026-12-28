package com.bobbypfreely.lpbf.marking

import com.bobbypfreely.lpbf.lightshow.Pattern

/** Manages the full lifecycle of cutting one source track into ordered Clips: */
class MarkingSession(private val trackDurationMs: Int) {

	companion object {
		/** No hard composer cap. UniPad devices may still choke on very long samples */
		const val MAX_SEGMENT_MS = Int.MAX_VALUE / 4

		/** Rebuilds a session from previously-saved marks/buttons/patterns (project resume */
		fun restore(
			trackDurationMs: Int,
			marks: List<Int>,
			buttons: List<ButtonRef?>,
			patterns: List<Pattern?> = List(buttons.size) { null },
			loops: List<Int> = List(buttons.size) { 1 },
			wormholes: List<Int> = List(buttons.size) { -1 },
		): MarkingSession {
			val session = MarkingSession(trackDurationMs)
			session.marks.clear()
			session.marks.addAll(marks)
			session.segmentButtons.clear()
			session.segmentButtons.addAll(buttons)
			session.segmentPatterns.clear()
			session.segmentPatterns.addAll(
				if (patterns.size == buttons.size) patterns else List(buttons.size) { null }
			)
			session.segmentLoops.clear()
			session.segmentLoops.addAll(
				if (loops.size == buttons.size) loops else List(buttons.size) { 1 }
			)
			session.segmentWormholes.clear()
			session.segmentWormholes.addAll(
				if (wormholes.size == buttons.size) wormholes else List(buttons.size) { -1 }
			)
			return session
		}
	}

	sealed class RecordResult {
		data class Committed(val segmentIndex: Int, val durationMs: Int) : RecordResult()
		data class ExceedsCap(val gapMs: Int, val maxMs: Int) : RecordResult()
	}

	private val marks = mutableListOf(0)
	private val segmentButtons = mutableListOf<ButtonRef?>()
	private val segmentPatterns = mutableListOf<Pattern?>()
	private val segmentLoops = mutableListOf<Int>()
	private val segmentWormholes = mutableListOf<Int>()

	private data class Snapshot(
		val marks: List<Int>,
		val buttons: List<ButtonRef?>,
		val patterns: List<Pattern?>,
		val loops: List<Int>,
		val wormholes: List<Int>,
	)
	private val undoStack = ArrayDeque<Snapshot>()
	private val redoStack = ArrayDeque<Snapshot>()

	var isSpliced = false
		private set

	// ---- Read-only views -------------------------------------------------

	val segmentCount: Int get() = segmentButtons.size

	fun segment(index: Int): Segment {
		return Segment(
			marks[index], marks[index + 1],
			segmentButtons[index], segmentPatterns[index],
			segmentLoops.getOrElse(index) { 1 },
			segmentWormholes.getOrElse(index) { -1 },
		)
	}

	fun segments(): List<Segment> = (0 until segmentCount).map { segment(it) }

	fun lastMarkMs(): Int = marks.last()

	fun marksSnapshot(): List<Int> = marks.toList()
	fun buttonsSnapshot(): List<ButtonRef?> = segmentButtons.toList()
	fun patternsSnapshot(): List<Pattern?> = segmentPatterns.toList()
	fun loopsSnapshot(): List<Int> = segmentLoops.toList()
	fun wormholesSnapshot(): List<Int> = segmentWormholes.toList()

	// ---- Phase 1: live tap-marking ----------------------------------------

	/** Drops a mark at atMs, creating a new segment from the previous mark to this one, */
	fun recordMark(atMs: Int, button: ButtonRef?, loop: Int = 1, wormhole: Int = -1): RecordResult {
		checkNotSpliced()
		val prev = marks.last()
		// Soft-clamp: ExoPlayer often reports position past duration at STATE_ENDED.
		// Never throw — callers (UI mark button) must not crash the app.
		if (prev >= trackDurationMs) {
			// Already marked to the end of the track; nothing left to cut.
			return RecordResult.ExceedsCap(0, MAX_SEGMENT_MS)
		}
		val clamped = atMs.coerceIn(prev + 1, trackDurationMs)
		return commitMark(clamped, button, loop, wormhole)
	}


	/**
	 * Inserts a mark inside an existing segment (before the last mark).
	 * Splits that segment; later marks keep their times.
	 * Returns the new segment index, or null if the position is not between marks.
	 */
	fun insertMark(atMs: Int, button: ButtonRef? = null): Int? {
		checkNotSpliced()
		if (atMs <= 0 || atMs >= trackDurationMs) return null
		// Find the segment that contains atMs (marks[i] < atMs < marks[i+1])
		var splitAt = -1
		for (i in 0 until marks.size - 1) {
			if (atMs > marks[i] && atMs < marks[i + 1]) {
				splitAt = i
				break
			}
		}
		if (splitAt < 0) return null
		pushUndoSnapshot()
		marks.add(splitAt + 1, atMs)
		segmentButtons.add(splitAt + 1, button)
		segmentPatterns.add(splitAt + 1, null)
		segmentLoops.add(splitAt + 1, 1)
		segmentWormholes.add(splitAt + 1, -1)
		return splitAt + 1
	}

	fun resolveCapAutoSplit(button: ButtonRef?, loop: Int = 1, wormhole: Int = -1): RecordResult.Committed {
		checkNotSpliced()
		val autoMs = (marks.last() + MAX_SEGMENT_MS).coerceAtMost(trackDurationMs)
		return commitMark(autoMs, button, loop, wormhole)
	}

	fun resolveCapPlaceAnyway(atMs: Int, button: ButtonRef?, loop: Int = 1, wormhole: Int = -1): RecordResult.Committed {
		checkNotSpliced()
		return commitMark(atMs, button, loop, wormhole)
	}

	private fun commitMark(atMs: Int, button: ButtonRef?, loop: Int, wormhole: Int): RecordResult.Committed {
		pushUndoSnapshot()
		marks.add(atMs)
		segmentButtons.add(button)
		segmentPatterns.add(null)
		segmentLoops.add(loop)
		segmentWormholes.add(wormhole)
		return RecordResult.Committed(segmentCount - 1, atMs - marks[marks.size - 2])
	}

	// ---- Phase 2: ripple editing -------------------------------------------

	sealed class RippleResult {
		object Success : RippleResult()
		data class Rejected(val reason: String) : RippleResult()
		data class PastEnd(val cuts: Int) : RippleResult()
	}

	fun rippleMoveMark(index: Int, newPositionMs: Int, dropPastEnd: Boolean = false): RippleResult {
		checkNotSpliced()
		require(index in 1 until marks.size) { "Mark index $index is out of range" }

		val lowerBound = marks[index - 1]
		if (newPositionMs <= lowerBound) {
			return RippleResult.Rejected("Can't move mark before the previous mark ($lowerBound ms)")
		}

		// The mark being dragged is never deleted. Overshoot clamps to the end.
		val clamped = newPositionMs.coerceAtMost(trackDurationMs)
		val delta = clamped - marks[index]
		val dropped = cutsAfterPastEnd(index, delta)
		if (dropped > 0 && !dropPastEnd) return RippleResult.PastEnd(dropped)

		pushUndoSnapshot()
		marks[index] = clamped
		for (i in index + 1 until marks.size) {
			marks[i] = marks[i] + delta
		}
		repeat(dropped) { dropLastCut() }
		return RippleResult.Success
	}

	/** Cuts after the dragged mark that would land past the track end. */
	private fun cutsAfterPastEnd(index: Int, delta: Int): Int {
		var dropped = 0
		for (i in marks.lastIndex downTo index + 1) {
			if (marks[i] + delta > trackDurationMs) dropped++ else break
		}
		return dropped
	}

	private fun dropLastCut() {
		if (marks.size <= 1) return
		marks.removeAt(marks.lastIndex)
		if (segmentButtons.isNotEmpty()) segmentButtons.removeAt(segmentButtons.lastIndex)
		if (segmentPatterns.isNotEmpty()) segmentPatterns.removeAt(segmentPatterns.lastIndex)
		if (segmentLoops.isNotEmpty()) segmentLoops.removeAt(segmentLoops.lastIndex)
		if (segmentWormholes.isNotEmpty()) segmentWormholes.removeAt(segmentWormholes.lastIndex)
	}

	fun reassignButton(segmentIndex: Int, button: ButtonRef?) {
		// Mapping stays editable after export (splice no longer locks).
		require(segmentIndex in segmentButtons.indices) { "Segment index $segmentIndex is out of range" }
		pushUndoSnapshot()
		segmentButtons[segmentIndex] = button
	}

	fun assignPattern(segmentIndex: Int, pattern: Pattern?) {
		// Lightshow presets must work any time a cut exists.
		require(segmentIndex in segmentPatterns.indices) { "Segment index $segmentIndex is out of range" }
		pushUndoSnapshot()
		segmentPatterns[segmentIndex] = pattern
	}

	fun setLoop(segmentIndex: Int, loop: Int) {
		require(segmentIndex in segmentLoops.indices) { "Segment index $segmentIndex is out of range" }
		pushUndoSnapshot()
		segmentLoops[segmentIndex] = loop
	}

	fun setWormhole(segmentIndex: Int, wormhole: Int) {
		require(segmentIndex in segmentWormholes.indices) { "Segment index $segmentIndex is out of range" }
		pushUndoSnapshot()
		segmentWormholes[segmentIndex] = wormhole
	}

	// ---- Undo / redo -------------------------------------------------------

	private fun pushUndoSnapshot() {
		undoStack.addLast(Snapshot(
			marks.toList(), segmentButtons.toList(), segmentPatterns.toList(),
			segmentLoops.toList(), segmentWormholes.toList(),
		))
		redoStack.clear()
	}

	fun canUndo(): Boolean = undoStack.isNotEmpty()
	fun canRedo(): Boolean = redoStack.isNotEmpty()

	fun undo() {
		checkNotSpliced()
		val snap = undoStack.removeLastOrNull() ?: return
		redoStack.addLast(Snapshot(
			marks.toList(), segmentButtons.toList(), segmentPatterns.toList(),
			segmentLoops.toList(), segmentWormholes.toList(),
		))
		restoreSnapshot(snap)
	}

	fun redo() {
		checkNotSpliced()
		val snap = redoStack.removeLastOrNull() ?: return
		undoStack.addLast(Snapshot(
			marks.toList(), segmentButtons.toList(), segmentPatterns.toList(),
			segmentLoops.toList(), segmentWormholes.toList(),
		))
		restoreSnapshot(snap)
	}

	private fun restoreSnapshot(snap: Snapshot) {
		marks.clear(); marks.addAll(snap.marks)
		segmentButtons.clear(); segmentButtons.addAll(snap.buttons)
		segmentPatterns.clear(); segmentPatterns.addAll(snap.patterns)
		segmentLoops.clear(); segmentLoops.addAll(snap.loops)
		segmentWormholes.clear(); segmentWormholes.addAll(snap.wormholes)
	}

	// ---- Phase 3: splice ----------------------------------------------------

	sealed class SpliceResult {
		data class Success(val clips: List<CommittedClip>) : SpliceResult()
		data class Blocked(val overCapSegmentIndices: List<Int>) : SpliceResult()
	}

	/**
	 * Snapshot cuts for export. Does **not** lock the session — composer stays editable
	 * (presets, remap, marks) after export.
	 */
	fun splice(): SpliceResult = SpliceResult.Success(buildClips())

	/** Same snapshot without the SpliceResult wrapper. */
	fun buildClips(): List<CommittedClip> =
		segments().mapIndexed { i, seg ->
			CommittedClip(
				index = i + 1,
				startMs = seg.startMs,
				endMs = seg.endMs,
				button = seg.button,
				lightPattern = seg.lightPattern,
				loop = seg.loop,
				wormhole = seg.wormhole,
			)
		}

	private fun checkNotSpliced() {
		check(!isSpliced) { "Session already spliced -- marks are locked" }
	}
}