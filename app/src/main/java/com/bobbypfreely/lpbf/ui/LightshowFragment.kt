package com.bobbypfreely.lpbf.ui

import android.app.AlertDialog
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.View
import android.view.inputmethod.EditorInfo
import android.widget.Button
import android.widget.EditText
import android.widget.HorizontalScrollView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.fragment.app.Fragment
import androidx.fragment.app.activityViewModels
import com.bobbypfreely.lpbf.MainActivity
import com.bobbypfreely.lpbf.R
import com.bobbypfreely.lpbf.audio.AudioPlaybackController
import com.bobbypfreely.lpbf.lightshow.FlightWallBridge
import com.bobbypfreely.lpbf.lightshow.KeyLedReader
import com.bobbypfreely.lpbf.lightshow.Keyframe
import com.bobbypfreely.lpbf.lightshow.LightsBot
import com.bobbypfreely.lpbf.lightshow.LightshowColorWheel
import com.bobbypfreely.lpbf.lightshow.Pattern
import com.bobbypfreely.lpbf.manager.LaunchpadColor
import com.bobbypfreely.lpbf.midi.MidiConnection
import com.bobbypfreely.lpbf.viewmodel.ProjectViewModel

/** Lightshow authoring in the LED drawer. */
class LightshowFragment : Fragment(R.layout.fragment_lightshow) {

	private val viewModel: ProjectViewModel by activityViewModels()

	private lateinit var statusText: TextView
	private lateinit var rowLabel: TextView
	private lateinit var buttonRow: LinearLayout
	private lateinit var editControls: LinearLayout
	private lateinit var eventListContainer: LinearLayout
	private lateinit var grid: VirtualLaunchpadGridView
	private lateinit var botPrompt: EditText
	private lateinit var botGo: Button

	private val hardwareButtons = mutableListOf<Button>()
	private lateinit var presetRow: LinearLayout
	private lateinit var timeRow: LinearLayout
	private lateinit var tricksRow: LinearLayout
	private var presetStrip: LinearLayout? = null
	private var selectedPresetIndex = 0

	private val stepChoices = intArrayOf(100, 250, 500)
	private var stepMs = 250
	private var presetSpeed = 1
	private var scriptOpen = false
	private val presetPatterns = ArrayList<Pattern>()
	private val previewHandler = Handler(Looper.getMainLooper())

	private val FIXED_DURATION_MS = 200

	private var audioPreview: AudioPlaybackController? = null

	private data class EditEvent(
		val x: Int,
		val y: Int,
		var velocity: Int,
		var startMs: Int,
		var durationMs: Int,
	)

	private val events = mutableListOf<EditEvent>()
	private val undoStack = ArrayDeque<List<EditEvent>>()
	private val corners = mutableListOf<Pair<Int, Int>>()
	/** Selected simultaneous group = events sharing this startMs. */
	private var selectedStartMs: Int? = null
	private var loadedForSegment: Int? = null

	private fun paintGrid(): VirtualLaunchpadGridView {
		val main = (activity as? MainActivity)?.mainLaunchpadGrid()
		return main ?: grid
	}

	override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
		super.onViewCreated(view, savedInstanceState)

		statusText = view.findViewById(R.id.lightshowStatusText)
		rowLabel = view.findViewById(R.id.lightshowRowLabel)
		buttonRow = view.findViewById(R.id.lightshowButtonRow)
		editControls = view.findViewById(R.id.lightshowEditControls)
		eventListContainer = view.findViewById(R.id.lightshowEventListContainer)
		grid = view.findViewById(R.id.lightshowGrid)
		botPrompt = view.findViewById(R.id.lightshowBotPrompt)
		botGo = view.findViewById(R.id.lightshowBotGo)
		presetRow = view.findViewById(R.id.lightshowPresetRow)
		timeRow = view.findViewById(R.id.lightshowTimeRow)
		tricksRow = view.findViewById(R.id.lightshowTricks)
		buildPresetRow()
		buildTimeRow()
		buildTricksRow()

		buildHardwareButtonRow()

		view.findViewById<Button>(R.id.lightshowPlay).setOnClickListener { playPreview() }
		view.findViewById<Button>(R.id.lightshowStop).setOnClickListener { stopPreview() }
		view.findViewById<Button>(R.id.lightshowSave).setOnClickListener { savePattern(staySelected = true) }
		view.findViewById<Button>(R.id.lightshowBack).setOnClickListener {
			stopPreview()
			viewModel.deselectLightshowSegment()
		}

		botGo.setOnClickListener { runLightsBot() }
		botPrompt.setOnEditorActionListener { _, actionId, _ ->
			if (actionId == EditorInfo.IME_ACTION_GO) {
				runLightsBot()
				true
			} else {
				false
			}
		}

		viewModel.selectedLightshowSegment.observe(viewLifecycleOwner) { onSelectionChanged(it) }
		viewModel.currentChain.observe(viewLifecycleOwner) { refresh() }
		viewModel.colorHueSlot.observe(viewLifecycleOwner) { refreshHardwareButtonHighlight() }
		viewModel.segmentVersion.observe(viewLifecycleOwner) { refresh() }
		viewModel.markingSession.observe(viewLifecycleOwner) { refresh() }
		viewModel.lightshowEditorEpoch.observe(viewLifecycleOwner) {
			val sel = viewModel.selectedLightshowSegment.value
			if (sel != null) {
				val keep = selectedStartMs
				loadedForSegment = null
				onSelectionChanged(sel)
				selectedStartMs = keep
				refresh()
			}
		}

		viewModel.lightshowPadPress.observe(viewLifecycleOwner) { press ->
			if (press != null) {
				if (viewModel.lightTricks.value == true && viewModel.selectedLightshowSegment.value != null) {
					toggleCorner(press.x, press.y)
				} else {
					placeEvent(press.x, press.y, press.velocity)
				}
				viewModel.clearLightshowPadPress()
			}
		}
		viewModel.lightTricks.observe(viewLifecycleOwner) {
			if (it != true) corners.clear()
			updateTricksVisibility()
			refresh()
		}
		viewModel.presetLibraryVersion.observe(viewLifecycleOwner) { reloadPresetNames() }
	}

	override fun onResume() {
		super.onResume()
		if (viewModel.uiMode.value == ProjectViewModel.UiMode.LIGHTS) {
			viewModel.isLightshowTabActive = true
		}
		refresh()
	}

	override fun onPause() {
		stopPreview()
		super.onPause()
	}

	private fun buildPresetRow() {
		presetRow.removeAllViews()
		presetPatterns.clear()
		presetPatterns.addAll(viewModel.listPatternShortcuts(requireContext()))
		val scroll = HorizontalScrollView(requireContext()).apply {
			isHorizontalScrollBarEnabled = false
			layoutParams = LinearLayout.LayoutParams(
				LinearLayout.LayoutParams.MATCH_PARENT,
				LinearLayout.LayoutParams.WRAP_CONTENT,
			)
		}
		val strip = LinearLayout(requireContext()).apply {
			orientation = LinearLayout.HORIZONTAL
			gravity = Gravity.CENTER_VERTICAL
		}
		presetStrip = strip
		scroll.addView(strip)
		presetRow.addView(scroll)
		fillPresetStrip()
		val actions = LinearLayout(requireContext()).apply {
			orientation = LinearLayout.HORIZONTAL
		}
		actions.addView(fitButton("Add") { chainSelectedPreset() })
		for (speed in intArrayOf(1, 2, 5)) {
			actions.addView(fitButton("${speed}x") {
				presetSpeed = speed
				statusText.text = "Preset speed ${speed}x"
			})
		}
		presetRow.addView(actions)
	}

	private fun fillPresetStrip() {
		val strip = presetStrip ?: return
		strip.removeAllViews()
		if (selectedPresetIndex !in presetPatterns.indices) selectedPresetIndex = 0
		val density = resources.displayMetrics.density
		val size = (40 * density).toInt()
		val gap = (4 * density).toInt()
		presetPatterns.forEachIndexed { index, pattern ->
			val icon = ImageView(requireContext()).apply {
				setImageBitmap(patternDots(pattern, (72 * density).toInt().coerceAtMost(128)))
				layoutParams = LinearLayout.LayoutParams(size, size).apply {
					marginEnd = gap
				}
				setPadding(gap, gap, gap, gap)
				scaleType = ImageView.ScaleType.FIT_CENTER
				setBackgroundColor(if (index == selectedPresetIndex) 0xFF2A2418.toInt() else 0xFF101018.toInt())
				setOnClickListener {
					selectedPresetIndex = index
					fillPresetStrip()
				}
			}
			strip.addView(icon)
		}
	}

	/** Lit pads as dots, joined in the order they turn on. No labels. */
	private fun patternDots(pattern: Pattern, px: Int): Bitmap {
		val bmp = Bitmap.createBitmap(px, px, Bitmap.Config.ARGB_8888)
		val canvas = Canvas(bmp)
		canvas.drawColor(0xFF101018.toInt())
		val paint = Paint(Paint.ANTI_ALIAS_FLAG)
		val step = px / 8f
		val dim = step * 0.16f
		paint.color = 0xFF2C2C3A.toInt()
		for (row in 0 until 8) {
			for (col in 0 until 8) {
				canvas.drawCircle(col * step + step / 2f, row * step + step / 2f, dim, paint)
			}
		}
		val ons = pattern.keyframes
			.filter { it.on && it.x in 0..7 && it.y in 0..7 }
			.sortedWith(compareBy({ (it.t * 1000).toInt() }, { it.x }, { it.y }))
		var lastBucket = Int.MIN_VALUE
		var last: Pair<Float, Float>? = null
		paint.style = Paint.Style.STROKE
		paint.strokeWidth = (step * 0.12f).coerceAtLeast(1.5f)
		paint.color = 0xCCE8EAF0.toInt()
		for (kf in ons) {
			val at = centerOf(kf, step)
			val bucket = (kf.t * 1000).toInt()
			val sameMoment = bucket == lastBucket
			val from = last
			if (!sameMoment && from != null && from != at) {
				canvas.drawLine(from.first, from.second, at.first, at.second, paint)
			}
			if (!sameMoment) last = at
			lastBucket = bucket
		}
		paint.style = Paint.Style.FILL
		val dot = step * 0.28f
		for (kf in ons) {
			val at = centerOf(kf, step)
			val argb = kf.color ?: LaunchpadColor.ARGB.getOrElse(kf.velocity.coerceIn(0, 127)) {
				LaunchpadColor.ARGB[3]
			}.toInt()
			paint.color = if (argb ushr 24 == 0) 0xFF000000.toInt() or (argb and 0x00FFFFFF) else argb
			canvas.drawCircle(at.first, at.second, dot, paint)
		}
		return bmp
	}

	private fun centerOf(kf: Keyframe, step: Float): Pair<Float, Float> {
		val col = kf.y
		val row = kf.x
		return (col * step + step / 2f) to (row * step + step / 2f)
	}

	private fun buildTimeRow() {
		timeRow.removeAllViews()
		for (ms in stepChoices) {
			timeRow.addView(fitButton("$ms") {
				stepMs = ms
				statusText.text = "This moment lasts ${ms}ms"
			})
		}
		timeRow.addView(fitButton("Next") { addTime() })
		timeRow.addView(fitButton("Clear") { clearAll() })
		timeRow.addView(fitButton("Script") {
			val host = activity as? MainActivity
			if (scriptOpen) {
				val text = host?.ledScriptText().orEmpty()
				scriptOpen = false
				host?.setLedScriptOpen(false)
				if (text.isNotBlank()) applyScript(text)
			} else {
				scriptOpen = true
				if (events.isNotEmpty()) savePattern(staySelected = true)
				host?.setLedScriptOpen(true)
			}
		})
	}

	private fun fitButton(label: String, textSp: Float = 11f, onClick: () -> Unit): Button {
		return Button(requireContext()).apply {
			text = label
			textSize = textSp
			minWidth = 0
			minimumWidth = 0
			minHeight = 0
			minimumHeight = 0
			setPadding(0, 0, 0, 0)
			layoutParams = LinearLayout.LayoutParams(0, (36 * resources.displayMetrics.density).toInt(), 1f)
			setOnClickListener { onClick() }
		}
	}

	private fun buildTricksRow() {
		tricksRow.removeAllViews()
		val top = trickLine()
		val bottom = trickLine()
		top.addView(fitButton("Undo", 8f) { undoLed() })
		top.addView(fitButton("Fill", 8f) { fillCorners() })
		top.addView(fitButton("Run", 8f) { runLine() })
		bottom.addView(fitButton("Edge", 8f) { runBorder() })
		bottom.addView(fitButton("Save", 8f) { saveAsPreset() })
		bottom.addView(fitButton("Paste", 8f) { pasteKeyLed() })
		tricksRow.addView(top)
		tricksRow.addView(bottom)
	}

	private fun trickLine(): LinearLayout {
		return LinearLayout(requireContext()).apply {
			orientation = LinearLayout.HORIZONTAL
			layoutParams = LinearLayout.LayoutParams(
				LinearLayout.LayoutParams.MATCH_PARENT,
				LinearLayout.LayoutParams.WRAP_CONTENT,
			)
		}
	}

	private fun updateTricksVisibility() {
		if (!::tricksRow.isInitialized) return
		val show = viewModel.lightTricks.value == true && viewModel.selectedLightshowSegment.value != null
		tricksRow.visibility = if (show) View.VISIBLE else View.GONE
	}

	private fun reloadPresetNames() {
		if (presetStrip == null) return
		presetPatterns.clear()
		presetPatterns.addAll(viewModel.listPatternShortcuts(requireContext()))
		fillPresetStrip()
	}

	private fun rememberUndo() {
		undoStack.addLast(events.map { it.copy() })
		while (undoStack.size > 40) undoStack.removeFirst()
	}

	private fun undoLed() {
		val prev = undoStack.removeLastOrNull()
		if (prev == null) {
			statusText.text = "Nothing to undo"
			return
		}
		events.clear()
		events.addAll(prev)
		selectedStartMs = events.maxOfOrNull { it.startMs } ?: 0
		savePattern(staySelected = true)
		refresh()
	}

	private fun clearAll() {
		if (viewModel.selectedLightshowSegment.value == null) return
		if (events.isEmpty()) {
			statusText.text = "Nothing to clear"
			return
		}
		rememberUndo()
		events.clear()
		selectedStartMs = 0
		savePattern(staySelected = true)
		refresh()
	}

	private fun toggleCorner(x: Int, y: Int) {
		val key = x to y
		val index = corners.indexOf(key)
		if (index >= 0) corners.removeAt(index)
		else if (corners.size < 4) corners.add(key)
		else {
			corners.removeAt(0)
			corners.add(key)
		}
		statusText.text = "Tricks: ${corners.size} corner(s). Two corners set the box."
		shapeNote = null
		refresh()
	}

	private fun fillCorners() {
		val box = selectedBox() ?: run {
			statusText.text = "Tap two corners first"
			return
		}
		val pads = cellsIn(box)
		rememberUndo()
		events.clear()
		val color = viewModel.currentColorVelocity()
		selectedStartMs = 0
		for ((x, y) in pads) events.add(EditEvent(x, y, color, 0, stepMs))
		events.sortBy { it.startMs }
		savePattern(staySelected = true, nameOverride = "fill")
		shapeNote = "Fill ${box.width}x${box.height} (${pads.size} pads)"
		refresh()
	}

	/** First tap to last tap. Opposite corners run the diagonal, not the whole box. */
	private fun runLine() {
		if (corners.size < 2) {
			statusText.text = "Tap two corners first"
			return
		}
		val pads = linePads(corners.first(), corners.last())
		if (pads.isEmpty()) return
		rememberUndo()
		events.clear()
		val color = viewModel.currentColorVelocity()
		var at = 0
		for ((x, y) in pads) {
			events.add(EditEvent(x, y, color, at, stepMs))
			at += stepMs
		}
		selectedStartMs = 0
		events.sortBy { it.startMs }
		savePattern(staySelected = true, nameOverride = "run")
		val a = corners.first()
		val b = corners.last()
		val diagonal = kotlin.math.abs(a.first - b.first) == kotlin.math.abs(a.second - b.second)
		shapeNote = "${if (diagonal) "Diagonal" else "Line"} ${pads.size} pads"
		refresh()
	}

	private fun runBorder() {
		val box = selectedBox() ?: run {
			statusText.text = "Tap two corners first"
			return
		}
		val pads = perimeter(box)
		rememberUndo()
		events.clear()
		val color = viewModel.currentColorVelocity()
		var at = 0
		for ((x, y) in pads) {
			events.add(EditEvent(x, y, color, at, stepMs))
			at += stepMs
		}
		selectedStartMs = 0
		events.sortBy { it.startMs }
		savePattern(staySelected = true, nameOverride = "edge")
		shapeNote = "Edge ${box.width}x${box.height} (${pads.size} pads)"
		refresh()
	}

	private data class PadBox(val left: Int, val top: Int, val right: Int, val bottom: Int) {
		val width: Int get() = right - left + 1
		val height: Int get() = bottom - top + 1
	}

	private var shapeNote: String? = null

	private fun selectedBox(): PadBox? {
		if (corners.size < 2) return null
		val xs = corners.map { it.first.coerceIn(0, 7) }
		val ys = corners.map { it.second.coerceIn(0, 7) }
		return PadBox(xs.min(), ys.min(), xs.max(), ys.max())
	}

	private fun cellsIn(box: PadBox): List<Pair<Int, Int>> {
		val pads = ArrayList<Pair<Int, Int>>(box.width * box.height)
		for (y in box.top..box.bottom) {
			for (x in box.left..box.right) pads.add(x to y)
		}
		return pads
	}

	/** Outline only. Does not light the pads inside the box. */
	private fun perimeter(box: PadBox): List<Pair<Int, Int>> {
		val pads = mutableListOf<Pair<Int, Int>>()
		for (x in box.left..box.right) pads.add(x to box.top)
		for (y in box.top + 1..box.bottom) pads.add(box.right to y)
		if (box.bottom != box.top) {
			for (x in box.right - 1 downTo box.left) pads.add(x to box.bottom)
		}
		if (box.right != box.left) {
			for (y in box.bottom - 1 downTo box.top + 1) pads.add(box.left to y)
		}
		return pads
	}

	private fun linePads(a: Pair<Int, Int>, b: Pair<Int, Int>): List<Pair<Int, Int>> {
		val pads = mutableListOf<Pair<Int, Int>>()
		var x = a.first.coerceIn(0, 7)
		var y = a.second.coerceIn(0, 7)
		val x1 = b.first.coerceIn(0, 7)
		val y1 = b.second.coerceIn(0, 7)
		val dx = kotlin.math.abs(x1 - x)
		val dy = kotlin.math.abs(y1 - y)
		val sx = if (x < x1) 1 else -1
		val sy = if (y < y1) 1 else -1
		var err = dx - dy
		while (true) {
			pads.add(x to y)
			if (x == x1 && y == y1) break
			val e2 = 2 * err
			if (e2 > -dy) {
				err -= dy
				x += sx
			}
			if (e2 < dx) {
				err += dx
				y += sy
			}
		}
		return pads
	}

	private fun saveAsPreset() {
		if (events.isEmpty()) {
			statusText.text = "Nothing to save"
			return
		}
		val input = EditText(requireContext())
		input.hint = "preset name"
		AlertDialog.Builder(requireContext())
			.setTitle("Save preset")
			.setView(input)
			.setPositiveButton("Save") { _, _ ->
				val name = input.text.toString().trim()
				if (name.isBlank()) return@setPositiveButton
				savePattern(staySelected = true, nameOverride = name)
				val ok = viewModel.saveCurrentPatternAsShortcut(requireContext(), name)
				reloadPresetNames()
				statusText.text = if (ok) "Saved preset $name" else "Couldn't save preset"
			}
			.setNegativeButton("Cancel", null)
			.show()
	}

	private fun pasteKeyLed() {
		if (viewModel.selectedLightshowSegment.value == null) {
			statusText.text = "Select a button first."
			return
		}
		val input = EditText(requireContext())
		input.hint = "paste keyLED"
		input.minLines = 4
		input.setTextColor(Color.WHITE)
		AlertDialog.Builder(requireContext())
			.setTitle("Paste keyLED")
			.setView(input)
			.setPositiveButton("Paste") { _, _ ->
				val text = input.text.toString()
				val session = viewModel.markingSession.value ?: return@setPositiveButton
				val index = viewModel.selectedLightshowSegment.value ?: return@setPositiveButton
				val duration = session.segment(index).durationMs.coerceAtLeast(1)
				val parsed = eventsFromKeyLed(text, duration)
				if (parsed.isEmpty()) {
					statusText.text = "Couldn't read that keyLED"
					return@setPositiveButton
				}
				rememberUndo()
				events.clear()
				events.addAll(parsed)
				selectedStartMs = events.firstOrNull()?.startMs ?: 0
				savePattern(staySelected = true, nameOverride = "pasted")
				refresh()
			}
			.setNegativeButton("Cancel", null)
			.show()
	}

	private fun applyScript(text: String) {
		val segmentIndex = viewModel.selectedLightshowSegment.value
		val session = viewModel.markingSession.value
		if (segmentIndex == null || session == null) {
			statusText.text = "Select a pad first"
			return
		}
		val duration = session.segment(segmentIndex).durationMs.coerceAtLeast(1)
		val parsed = eventsFromKeyLed(text, duration)
		if (parsed.isEmpty()) {
			statusText.text = "Couldn't read that script"
			return
		}
		rememberUndo()
		events.clear()
		events.addAll(parsed)
		selectedStartMs = events.firstOrNull()?.startMs ?: 0
		savePattern(staySelected = true, nameOverride = "script")
		shapeNote = "Script ${events.size} lights"
		refresh()
	}

	private fun eventsFromKeyLed(text: String, durationMs: Int): List<EditEvent> {
		val raw = KeyLedReader.parseText(text)
		if (raw.isEmpty()) return emptyList()
		val span = maxOf(durationMs, raw.maxOf { it.atMs }).coerceAtLeast(1)
		val pattern = KeyLedReader.toPattern("script", raw, span) ?: return emptyList()
		return reconstructEvents(pattern, durationMs)
	}

	private fun chainSelectedPreset() {
		val index = selectedPresetIndex
		val pattern = presetPatterns.getOrNull(index) ?: return
		val segmentIndex = viewModel.selectedLightshowSegment.value
		if (segmentIndex == null) {
			statusText.text = "Select a button first."
			return
		}
		val session = viewModel.markingSession.value ?: return
		val duration = (stepMs * 8 / presetSpeed).coerceAtLeast(40)
		val start = events.maxOfOrNull { it.startMs + it.durationMs } ?: 0
		rememberUndo()
		val ons = pattern.keyframes.filter { it.on }
		for (on in ons) {
			val offT = pattern.keyframes.firstOrNull { !it.on && it.x == on.x && it.y == on.y && it.t >= on.t }?.t
				?: (on.t + 0.1f).coerceAtMost(1f)
			val at = start + (on.t * duration).toInt()
			val hold = ((offT - on.t) * duration).toInt().coerceAtLeast(20)
			events.add(EditEvent(on.x, on.y, on.velocity.coerceIn(1, 127), at, hold))
		}
		events.sortBy { it.startMs }
		selectedStartMs = start
		val previous = session.segment(segmentIndex).lightPattern?.name?.takeIf { it.isNotBlank() }.orEmpty()
		val name = if (previous.isBlank() || previous.startsWith("cut")) pattern.name
		else "$previous+${pattern.name}"
		savePattern(staySelected = true, nameOverride = name)
		statusText.text = "Added ${pattern.name} at ${presetSpeed}x"
		refresh()
	}

	private fun addTime() {
		if (viewModel.selectedLightshowSegment.value == null) {
			statusText.text = "Select a button first."
			return
		}
		val at = selectedStartMs ?: 0
		rememberUndo()
		events.filter { it.startMs == at }.forEach { it.durationMs = stepMs }
		selectedStartMs = at + stepMs
		savePattern(staySelected = true)
		statusText.text = "Next moment at ${selectedStartMs}ms"
		refresh()
	}

	private fun buildHardwareButtonRow() {
		buttonRow.removeAllViews()
		hardwareButtons.clear()
		for (slot in 0 until 8) {
			val button = Button(requireContext()).apply {
				textSize = 10f
				layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, 1f).apply {
					marginEnd = if (slot < 7) 2 else 0
					height = (36 * resources.displayMetrics.density).toInt()
				}
				setPadding(0, 4, 0, 4)
				setOnClickListener {
					if (viewModel.selectedLightshowSegment.value != null) {
						viewModel.setColorHueSlot(slot)
						recolorCurrentMoment(viewModel.currentColorVelocity())
					} else {
						viewModel.setCurrentChain(slot)
					}
				}
			}
			buttonRow.addView(button)
			hardwareButtons.add(button)
		}
	}

	private fun recolorCurrentMoment(velocity: Int) {
		val groupMs = selectedStartMs
		if (groupMs == null) {
			statusText.text = "Color ${velocity}. Tap pads, then Add time."
			return
		}
		val group = events.filter { it.startMs == groupMs }
		if (group.isEmpty()) {
			statusText.text = "Color ${velocity}. Tap pads for this moment."
			return
		}
		group.forEach { it.velocity = velocity.coerceIn(1, 127) }
		savePattern(staySelected = true)
		refresh()
	}

	private fun refreshHardwareButtonHighlight() {
		val editing = viewModel.selectedLightshowSegment.value != null
		val activeChain = viewModel.currentChain.value ?: 0
		val activeHue = viewModel.colorHueSlot.value ?: 0

		hardwareButtons.forEachIndexed { i, button ->
			button.text = if (editing) LightshowColorWheel.SLOT_NAMES[i].take(3) else (i + 1).toString()
			val isActive = if (editing) i == activeHue else i == activeChain
			if (isActive) {
				button.setBackgroundColor(Color.parseColor("#00ADB5"))
				button.setTextColor(Color.parseColor("#0F0F1A"))
			} else {
				button.setBackgroundColor(Color.parseColor("#1A1A2E"))
				button.setTextColor(Color.parseColor("#DDDDDD"))
			}
		}
	}

	private fun onSelectionChanged(segmentIndex: Int?) {
		editControls.visibility = if (segmentIndex != null) View.VISIBLE else View.GONE
		timeRow.visibility = if (segmentIndex != null) View.VISIBLE else View.GONE
		updateTricksVisibility()
		rowLabel.text = if (segmentIndex != null) "Color for this moment:" else "Chain:"

		if (segmentIndex == null) {
			loadedForSegment = null
			events.clear()
			selectedStartMs = null
			stopPreview()
			refresh()
			return
		}

		if (loadedForSegment != null && loadedForSegment != segmentIndex) {
			undoStack.clear()
			corners.clear()
		}
		if (loadedForSegment != segmentIndex) {
			loadedForSegment = segmentIndex
			events.clear()
			selectedStartMs = null
			val session = viewModel.markingSession.value
			val segment = session?.segment(segmentIndex)
			val pattern = segment?.lightPattern
			if (pattern != null && segment.durationMs > 0) {
				events.addAll(reconstructEvents(pattern, segment.durationMs))
				selectedStartMs = events.firstOrNull()?.startMs
			}
		}
		refresh()
	}

	private fun reconstructEvents(pattern: Pattern, durationMs: Int): List<EditEvent> {
		val sorted = pattern.keyframes.sortedBy { it.t }
		val result = mutableListOf<EditEvent>()
		val used = BooleanArray(sorted.size)
		sorted.forEachIndexed { i, kf ->
			if (!kf.on || used[i]) return@forEachIndexed
			val offIndex = sorted.indexOfFirst { o -> !o.on && o.x == kf.x && o.y == kf.y && o.t >= kf.t }
			val offT = if (offIndex >= 0) {
				used[offIndex] = true
				sorted[offIndex].t
			} else kf.t
			val startMs = (kf.t * durationMs).toInt()
			val endMs = (offT * durationMs).toInt()
			result.add(
				EditEvent(
					kf.x, kf.y, kf.velocity, startMs,
					(endMs - startMs).coerceAtLeast(10),
				),
			)
		}
		return result.sortedBy { it.startMs }
	}

	private fun placeEvent(x: Int, y: Int, velocity: Int) {
		if (viewModel.selectedLightshowSegment.value == null) return
		rememberUndo()
		val at = selectedStartMs ?: 0
		selectedStartMs = at
		val existing = events.indexOfFirst { it.x == x && it.y == y && it.startMs == at }
		if (existing >= 0) {
			events.removeAt(existing)
		} else {
			events.add(EditEvent(x, y, velocity.coerceIn(1, 127), at, stepMs))
		}
		events.sortBy { it.startMs }
		savePattern(staySelected = true)
		refresh()
	}

	private fun removeEvent(event: EditEvent) {
		events.remove(event)
		if (selectedStartMs != null && events.none { it.startMs == selectedStartMs }) {
			selectedStartMs = events.firstOrNull()?.startMs
		}
		savePattern(staySelected = true)
		refresh()
	}

	private fun showEventEditor(event: EditEvent) {
		val ctx = requireContext()
		val density = resources.displayMetrics.density
		val pad = (8 * density).toInt()
		val col = LinearLayout(ctx).apply {
			orientation = LinearLayout.VERTICAL
			setPadding(pad, pad, pad, pad)
		}

		fun field(label: String, value: String): EditText {
			col.addView(TextView(ctx).apply {
				text = label
				setTextColor(Color.parseColor("#AAAAAA"))
				textSize = 11f
			})
			val et = EditText(ctx).apply {
				setText(value)
				setTextColor(Color.parseColor("#EEEEEE"))
				setHintTextColor(Color.parseColor("#666666"))
				inputType = android.text.InputType.TYPE_CLASS_NUMBER
			}
			col.addView(et)
			return et
		}

		val startEt = field("Start (ms)", event.startMs.toString())
		val durEt = field("Duration (ms)", event.durationMs.toString())
		val velEt = field("Velocity (1-127)", event.velocity.toString())
		val xEt = field("Pad X (1-8)", (event.x + 1).toString())
		val yEt = field("Pad Y (1-8)", (event.y + 1).toString())

		AlertDialog.Builder(ctx)
			.setTitle("Edit event")
			.setView(col)
			.setPositiveButton("OK") { _, _ ->
				val newStart = startEt.text.toString().toIntOrNull()?.coerceAtLeast(0) ?: event.startMs
				val newDur = durEt.text.toString().toIntOrNull()?.coerceAtLeast(10) ?: event.durationMs
				val newVel = velEt.text.toString().toIntOrNull()?.coerceIn(1, 127) ?: event.velocity
				val nx = (xEt.text.toString().toIntOrNull() ?: (event.x + 1)).coerceIn(1, 8) - 1
				val ny = (yEt.text.toString().toIntOrNull() ?: (event.y + 1)).coerceIn(1, 8) - 1
				val idx = events.indexOf(event)
				if (idx >= 0) {
					events[idx] = EditEvent(nx, ny, newVel, newStart, newDur)
					selectedStartMs = newStart
				}
				events.sortBy { it.startMs }
				savePattern(staySelected = true)
				refresh()
			}
			.setNeutralButton("Delete") { _, _ -> removeEvent(event) }
			.setNegativeButton("Cancel", null)
			.show()
	}

	private fun playPreview() {
		stopPreview()
		val g = paintGrid()
		g.clearAllPads()
		val driver = MidiConnection.driver
		events.forEach { ev ->
			val argb = LaunchpadColor.ARGB.getOrElse(ev.velocity) { LaunchpadColor.ARGB[0] }.toInt()
			previewHandler.postDelayed({
				g.setPadLit(ev.x, ev.y, argb)
				driver.sendPadLed(ev.x, ev.y, ev.velocity)
				FlightWallBridge.sendPadVelocity(ev.x, ev.y, ev.velocity)
			}, ev.startMs.toLong())
			previewHandler.postDelayed({
				g.clearPad(ev.x, ev.y)
				driver.sendPadLed(ev.x, ev.y, 0)
				FlightWallBridge.sendPadVelocity(ev.x, ev.y, 0)
			}, (ev.startMs + ev.durationMs).toLong())
		}

		val audio = viewModel.decodedAudio.value
		val segmentIndex = viewModel.selectedLightshowSegment.value
		val session = viewModel.markingSession.value
		if (audio != null && segmentIndex != null && session != null) {
			val segment = session.segment(segmentIndex)
			val controller = AudioPlaybackController(audio)
			audioPreview = controller
			controller.playFrom(segment.startMs)
			previewHandler.postDelayed({ controller.stop() }, segment.durationMs.toLong())
		}
	}

	private fun stopPreview() {
		previewHandler.removeCallbacksAndMessages(null)
		val driver = MidiConnection.driver
		events.forEach { ev -> driver.sendPadLed(ev.x, ev.y, 0)
				FlightWallBridge.sendPadVelocity(ev.x, ev.y, 0) }
		audioPreview?.stop()
		audioPreview = null
	}

	/** Run the pattern generator on the current prompt and apply to selected cut. */
	private fun runLightsBot() {
		val prompt = botPrompt.text?.toString()?.trim().orEmpty()
		if (prompt.isEmpty()) {
			statusText.text = "Type a lights description first."
			return
		}
		val segmentIndex = viewModel.selectedLightshowSegment.value
		if (segmentIndex == null) {
			statusText.text = "Select a cut first."
			return
		}

		statusText.text = "Building pattern…"
		rememberUndo()

		val result = LightsBot.run(
			prompt = prompt,
			gridWidth = 8,
			gridHeight = 8,
			context = requireContext().applicationContext,
		)
		if (result == null) {
			statusText.text = "Nothing to apply."
			return
		}

		// Same path as presets — editable + exportable
		viewModel.applyPatternShortcut(result.pattern, segmentIndex)
		statusText.text = result.status
	}

	private fun savePattern(staySelected: Boolean, nameOverride: String? = null) {
		stopPreview()
		val segmentIndex = viewModel.selectedLightshowSegment.value ?: return
		val session = viewModel.markingSession.value ?: return
		val segment = session.segment(segmentIndex)
		val durationMs = segment.durationMs.coerceAtLeast(1)

		if (events.isEmpty()) {
			viewModel.assignLightPatternToSelected(null)
			if (!staySelected) viewModel.deselectLightshowSegment()
			return
		}

		val keyframes = mutableListOf<Keyframe>()
		events.forEach { ev ->
			if (ev.startMs >= durationMs) return@forEach
			val onT = (ev.startMs.toFloat() / durationMs).coerceIn(0f, 1f)
			val offT = ((ev.startMs + ev.durationMs).toFloat() / durationMs).coerceIn(onT, 1f)
			if (offT <= onT) return@forEach
			keyframes.add(
				Keyframe(
					t = onT, x = ev.x, y = ev.y, on = true,
					velocity = ev.velocity.coerceIn(1, 127),
				),
			)
			keyframes.add(
				Keyframe(t = offT, x = ev.x, y = ev.y, on = false, velocity = 1),
			)
		}
		val name = nameOverride?.takeIf { it.isNotBlank() }
			?: segment.lightPattern?.name?.takeIf { it.isNotBlank() }
			?: "cut${segmentIndex + 1}"
		viewModel.assignLightPatternToSelected(Pattern(name = name, keyframes = keyframes))
		if (!staySelected) {
			viewModel.deselectLightshowSegment()
		} else {
			loadedForSegment = segmentIndex
		}
	}

	private fun refresh() {
		try {
			refreshInner()
		} catch (e: Exception) {
			android.util.Log.e("LightshowFragment", "refresh failed", e)
			if (::statusText.isInitialized) statusText.text = "LED error: ${e.javaClass.simpleName}"
		}
	}

	private fun refreshInner() {
		val session = viewModel.markingSession.value
		val activeChain = viewModel.currentChain.value ?: 0
		val selected = viewModel.selectedLightshowSegment.value
		refreshHardwareButtonHighlight()

		val g = paintGrid()
		if (session == null || session.segmentCount == 0) {
			statusText.text = "Import and mark a track first."
			eventListContainer.removeAllViews()
			g.clearAllPads()
			g.clearAllHighlights()
			return
		}

		if (selected != null) {
			renderEditMode(session, selected, g)
		} else {
			renderOverview(session, activeChain, g)
		}
	}

	private fun renderOverview(
		session: com.bobbypfreely.lpbf.marking.MarkingSession,
		activeChain: Int,
		g: VirtualLaunchpadGridView,
	) {
		val segments = session.segments()
		val mappedOnChain = segments.filter { it.button?.chain == activeChain }
		val stackHint = mappedOnChain.groupBy { it.button!!.x to it.button!!.y }.count { it.value.size > 1 }
		statusText.text = when {
			mappedOnChain.isEmpty() ->
				"Chain ${activeChain + 1} -- no cuts mapped. Map on SOUND first."
			stackHint > 0 ->
				"Chain ${activeChain + 1} -- tap pad to edit. Re-tap cycles stacked cuts ($stackHint pads)."
			else ->
				"Chain ${activeChain + 1} -- tap a highlighted pad to edit its lightshow."
		}

		eventListContainer.removeAllViews()
		g.clearAllPads()
		g.clearAllHighlights()

		val highlightColor = Color.parseColor("#00ADB5")
		val seenPads = HashSet<Pair<Int, Int>>()
		segments.forEach { seg ->
			val button = seg.button
			if (button != null && button.chain == activeChain) {
				val key = button.x to button.y
				if (seenPads.add(key)) {
					g.setPadHighlighted(button.x, button.y, highlightColor)
				}
				if (seg.lightPattern != null) {
					g.setPadLit(button.x, button.y, Color.parseColor("#33334A"))
				}
			}
		}
	}

	private fun renderEditMode(
		session: com.bobbypfreely.lpbf.marking.MarkingSession,
		segmentIndex: Int,
		g: VirtualLaunchpadGridView,
	) {
		val segment = session.segment(segmentIndex)
		val button = segment.button
		val patternName = segment.lightPattern?.name?.takeIf { it.isNotBlank() }
		val groupHint = selectedStartMs?.let { "  | focus ${it}ms" } ?: ""
		statusText.text = buildString {
			append("Cut ${segmentIndex + 1} (${segment.durationMs}ms)")
			if (button != null) append(" pad (${button.x + 1},${button.y + 1})")
			if (patternName != null) append(" [$patternName]")
			if (viewModel.lightTricks.value == true) append("  | tricks ${corners.size}")
			val box = if (viewModel.lightTricks.value == true) selectedBox() else null
			if (box != null) append("  | box ${box.width}x${box.height}")
			if (shapeNote != null) append("  | $shapeNote")
			append(groupHint)
		}

		g.clearAllPads()
		g.clearAllHighlights()
		if (button != null) {
			g.setPadHighlighted(button.x, button.y, Color.parseColor("#FFFFFF"))
		}
		val focus = selectedStartMs
		events.forEach { ev ->
			if (ev.startMs == focus) return@forEach
			val argb = LaunchpadColor.ARGB.getOrElse(ev.velocity) { LaunchpadColor.ARGB[0] }.toInt()
			g.setPadLit(ev.x, ev.y, argb)
		}
		events.filter { it.startMs == focus }.forEach { ev ->
			val argb = LaunchpadColor.ARGB.getOrElse(ev.velocity) { LaunchpadColor.ARGB[0] }.toInt()
			g.setPadLit(ev.x, ev.y, argb)
			g.setPadHighlighted(ev.x, ev.y, Color.parseColor("#FFFFFF"))
		}
		if (viewModel.lightTricks.value == true) {
			corners.forEach { (x, y) ->
				g.setPadHighlighted(x, y, Color.parseColor("#FFD54F"))
			}
		}

		eventListContainer.removeAllViews()
		if (events.isEmpty()) {
			eventListContainer.addView(
				TextView(requireContext()).apply {
					textSize = 11f
					setPadding(6, 6, 6, 6)
					setTextColor(Color.parseColor("#888888"))
					text = "Tap pads. A lit pad turns off. Add time for the next moment. Presets chain on."
				},
			)
			return
		}

		val groups = events.groupBy { it.startMs }.toSortedMap()
		groups.forEach { (startMs, group) ->
			val isFocus = selectedStartMs == startMs
			val header = TextView(requireContext()).apply {
				textSize = 11f
				setPadding(6, 10, 6, 4)
				setTextColor(if (isFocus) Color.parseColor("#00ADB5") else Color.parseColor("#8888AA"))
				text = if (isFocus) "▼ ${startMs}ms  (${group.size} pad(s)) — selected"
				else "▶ ${startMs}ms  (${group.size} pad(s))"
				setOnClickListener {
					selectedStartMs = startMs
					refresh()
				}
			}
			eventListContainer.addView(header)

			group.forEach { ev ->
				val row = TextView(requireContext()).apply {
					textSize = 12f
					setPadding(16, 8, 6, 8)
					val bg = if (isFocus) Color.parseColor("#252540") else Color.parseColor("#1A1A2E")
					setBackgroundColor(bg)
					setTextColor(Color.parseColor("#DDDDDD"))
					text = "(${ev.x + 1},${ev.y + 1})  v=${ev.velocity}  ${ev.startMs}+${ev.durationMs}ms"
					setOnClickListener {
						selectedStartMs = ev.startMs
						refresh()
					}
					setOnLongClickListener {
						removeEvent(ev)
						true
					}
				}
				eventListContainer.addView(row)
			}
		}
	}

	override fun onDestroyView() {
		stopPreview()
		super.onDestroyView()
	}
} 