package com.bobbypfreely.lpbf.waveform

import android.app.AlertDialog
import android.net.Uri
import android.os.Bundle
import android.view.View
import android.widget.Button
import android.widget.FrameLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.fragment.app.Fragment
import androidx.fragment.app.activityViewModels
import com.bobbypfreely.lpbf.BuildConfig
import com.bobbypfreely.lpbf.R
import com.bobbypfreely.lpbf.audio.AudioDecoder
import com.bobbypfreely.lpbf.marking.MarkingSession
import com.bobbypfreely.lpbf.viewmodel.ProjectViewModel
import kotlin.concurrent.thread
import kotlin.math.roundToInt

class MarkAndCutFragment : Fragment(R.layout.fragment_mark_and_cut), WaveformView.WaveformListener {

	private val viewModel: ProjectViewModel by activityViewModels()

	private lateinit var waveformView: WaveformView
	private lateinit var markOverlay: MarkOverlayView
	private lateinit var waveformContainer: FrameLayout
	private lateinit var statusText: TextView
	private lateinit var waveformTimeText: TextView
	private lateinit var connectionText: TextView
	private lateinit var playPauseButton: Button
	private lateinit var restartButton: Button
	private lateinit var playbackSeekBar: android.widget.SeekBar
	private lateinit var debugLog: TextView
	private lateinit var debugScroll: ScrollView

	private var exoController: ExoPlaybackController? = null
	private val markerViews = mutableListOf<MarkerView>()

	private var touchStartX = 0f
	private var touchInitialOffset = 0

	private data class DragState(val markIndex: Int, val originalMs: Int, val startRawX: Float)
	private var dragState: DragState? = null
	private var pastEndDialogShowing = false

	private var highlightedMarkMs: Int? = null
	private val highlightClearHandler = android.os.Handler(android.os.Looper.getMainLooper())

	private var isUserSeeking = false
	private val positionPollHandler = android.os.Handler(android.os.Looper.getMainLooper())

	private var pendingOpenAction: (() -> Unit)? = null

	private fun setStatus(message: String) {
		val act = activity ?: return
		if (act.isFinishing || act.isDestroyed) return
		act.runOnUiThread {
			if (isAdded && view != null && ::statusText.isInitialized) {
				statusText.text = message
			}
		}
	}

	private fun runOrDeferOpen(action: () -> Unit) {
		if (view == null || !::statusText.isInitialized) {
			pendingOpenAction = action
			return
		}
		pendingOpenAction = null
		action()
	}

	private fun formatWaveformTime(ms: Int): String {
		val totalSec = (ms.coerceAtLeast(0)) / 1000
		val m = totalSec / 60
		val s = totalSec % 60
		val frac = ((ms.coerceAtLeast(0)) % 1000) / 100  // tenths
		return "%d:%02d.%d".format(m, s, frac)
	}

	private fun updateWaveformTimeLabel(positionMs: Int? = null) {
		if (!::waveformTimeText.isInitialized) return
		val pos = positionMs
			?: (exoController?.currentPositionMs() ?: 0)
		val totalMs = viewModel.decodedAudio.value?.totalDurationMs ?: 0
		waveformTimeText.text = "${formatWaveformTime(pos)} / ${formatWaveformTime(totalMs)}"
	}

	private val positionPollTick = object : Runnable {
		override fun run() {
			val controller = exoController
			if (controller != null && !isUserSeeking) {
				playbackSeekBar.progress = controller.currentPositionMs()
			}
			updateWaveformTimeLabel()
			positionPollHandler.postDelayed(this, 200L)
		}
	}

	private val pickAudio = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri: Uri? ->
		if (uri != null) decodeAndLoad(uri)
	}

	private val pickPreCutTracks = registerForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris: List<Uri> ->
		if (uris.isNotEmpty()) importPreCutTracks(uris)
	}

	private val pickUnipack = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri: Uri? ->
		if (uri != null) importUnipack(uri)
	}

	private val pickUnipackFolder = registerForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri: Uri? ->
		if (uri != null) importUnipackFolder(uri)
	}

	/** Ableton Live project folder (contains .als + Samples/). */
	private val pickAbletonProject = registerForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri: Uri? ->
		if (uri != null) importAbletonProject(uri)
	}

	// Gemini quick-activity: holds the parse, then a folder pick copies samples.
	private var pendingAlsResult: com.bobbypfreely.lpbf.import.AlsImportResult? = null
	private var targetUniPackDir: java.io.File? = null

	private val pickAbletonFolderLauncher = registerForActivityResult(
		ActivityResultContracts.OpenDocumentTree()
	) { treeUri ->
		val result = pendingAlsResult ?: return@registerForActivityResult
		val packDir = targetUniPackDir ?: return@registerForActivityResult
		if (treeUri == null) return@registerForActivityResult
		val appContext = requireContext().applicationContext
		thread(name = "lpbf-als-relink") {
			val relinkResult = kotlinx.coroutines.runBlocking {
				com.bobbypfreely.lpbf.import.AbletonSampleRelinker.relinkAndCopySamples(
					context = appContext,
					abletonFolderTreeUri = treeUri,
					importResult = result,
					uniPackDir = packDir,
				) { current, total, fileName ->
					activity?.runOnUiThread { setStatus("Copying $current/$total $fileName") }
				}
			}
			java.io.File(packDir, "keySound").writeText(result.keySoundText)
			activity?.runOnUiThread {
				setStatus("Relinked ${relinkResult.copiedCount} sample(s), ${relinkResult.missingSamples.size} missing")
			}
		}
	}

	override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
		super.onViewCreated(view, savedInstanceState)

		waveformView = view.findViewById(R.id.waveformView)
		markOverlay = view.findViewById(R.id.markOverlay)
		waveformContainer = view.findViewById(R.id.waveformContainer)
		statusText = view.findViewById(R.id.statusText)
		waveformTimeText = view.findViewById(R.id.waveformTimeText)
		connectionText = view.findViewById(R.id.connectionText)
		playPauseButton = view.findViewById(R.id.playPauseButton)
		restartButton = view.findViewById(R.id.restartButton)
		playbackSeekBar = view.findViewById(R.id.playbackSeekBar)
		debugLog = view.findViewById(R.id.debugLog)
		debugScroll = view.findViewById(R.id.debugScroll)
		if (!BuildConfig.DEBUG) debugScroll.visibility = View.GONE

		markOverlay.waveformView = waveformView
		waveformView.setListener(this)

		view.findViewById<Button>(R.id.zoomInButton).setOnClickListener {
			waveformView.zoomIn(); waveformView.invalidate(); refreshMarkers()
		}
		view.findViewById<Button>(R.id.zoomOutButton).setOnClickListener {
			waveformView.zoomOut(); waveformView.invalidate(); refreshMarkers()
		}
		playPauseButton.setOnClickListener { togglePlayPause() }
		restartButton.setOnClickListener { exoController?.playFrom(0) }
		playbackSeekBar.setOnSeekBarChangeListener(object : android.widget.SeekBar.OnSeekBarChangeListener {
			override fun onProgressChanged(seekBar: android.widget.SeekBar, progress: Int, fromUser: Boolean) {}
			override fun onStartTrackingTouch(seekBar: android.widget.SeekBar) {
				isUserSeeking = true
			}
			override fun onStopTrackingTouch(seekBar: android.widget.SeekBar) {
				isUserSeeking = false
				exoController?.seekTo(seekBar.progress)
				updateWaveformTimeLabel(seekBar.progress)
			}
		})
		view.findViewById<Button>(R.id.dropMarkButton).setOnClickListener { dropMark() }

		viewModel.connectedDeviceName.observe(viewLifecycleOwner) { name ->
			connectionText.text = if (name != null) "Connected: $name" else "No Launchpad connected"
		}

		viewModel.decodedAudio.observe(viewLifecycleOwner) { audio ->
			if (audio != null) {
				val gainData = WaveformDataBuilder.build(audio)
				waveformView.setAudioData(
					gainData.numFrames, gainData.frameGains, gainData.sampleRate, gainData.samplesPerFrame
				)
				// Force paint after import — setAudioData alone does not always trigger onDraw
				waveformView.invalidate()
				statusText.text = "Decoded: ${audio.totalDurationMs}ms. Play, then tap 'Mark Cut Here' to cut."
				updateWaveformTimeLabel(0)
				playbackSeekBar.max = audio.totalDurationMs
				setupPlayer()
				waveformView.post {
					waveformView.invalidate()
					refreshMarkers()
				}
			}
		}

		viewModel.segmentVersion.observe(viewLifecycleOwner) {
			refreshMarkers()
			val session = viewModel.markingSession.value
			val count = session?.segmentCount ?: 0
			if (viewModel.decodedAudio.value != null) {
				statusText.text = "$count cut(s) so far."
			}
		}

		viewModel.capPrompt.observe(viewLifecycleOwner) { prompt ->
			if (prompt != null) showCapDialog(prompt.gapMs, prompt.maxMs)
		}

		if (BuildConfig.DEBUG) {
			viewModel.debugLog.observe(viewLifecycleOwner) { fullText ->
				debugLog.text = fullText
				debugScroll.post { debugScroll.fullScroll(View.FOCUS_DOWN) }
			}
		}

		viewModel.jumpToMarkRequest.observe(viewLifecycleOwner) { segIndex ->
			if (segIndex != null) {
				jumpAndHighlight(segIndex)
				viewModel.clearJumpToMarkRequest()
			}
		}

		val deferred = pendingOpenAction
		pendingOpenAction = null
		deferred?.invoke()
	}

	private fun setupPlayer() {
		val path = viewModel.cachedFilePath ?: return
		val f = java.io.File(path)
		if (!f.exists() || f.length() <= 0L) {
			viewModel.logDebug("setupPlayer: track file missing: $path")
			if (::statusText.isInitialized) {
				statusText.text = "Track file missing — re-import the audio."
			}
			return
		}
		exoController?.release()
		val controller = ExoPlaybackController(requireContext().applicationContext)
		controller.onDebugEvent = { msg -> viewModel.logDebug(msg) }
		controller.load(path)
		controller.onPlaybackStateChanged = { playing ->
			activity?.runOnUiThread {
				if (!isAdded || view == null) return@runOnUiThread
				playPauseButton.text = if (playing) "Pause" else "Play"
				if (playing) {
					positionPollHandler.removeCallbacks(positionPollTick)
					positionPollHandler.post(positionPollTick)
				} else {
					positionPollHandler.removeCallbacks(positionPollTick)
				}
			}
		}
		exoController = controller
	}

	private fun togglePlayPause() {
		val controller = exoController ?: return
		if (controller.isPlaying) {
			controller.pause()
		} else {
			controller.playFrom(controller.currentPositionMs())
		}
	}

	private fun dropMark() {
		val controller = exoController ?: return
		val posMs = controller.currentPositionMs()
		viewModel.dropMark(posMs)
	}

	private fun showCapDialog(gapMs: Int, maxMs: Int) {
		AlertDialog.Builder(requireContext())
			.setTitle("Segment too long")
			.setMessage("This segment would be ${gapMs}ms, over the ${maxMs}ms cap.")
			.setPositiveButton("Auto-split at 8s") { _, _ -> viewModel.resolveCapAutoSplit() }
			.setNeutralButton("Place anyway") { _, _ -> viewModel.resolveCapPlaceAnyway() }
			.setNegativeButton("Cancel") { _, _ -> viewModel.resolveCapCancel() }
			.setCancelable(false)
			.show()
	}

	private fun refreshMarkers() {
		val session = viewModel.markingSession.value ?: return
		if (!waveformView.hasSoundFile()) return

		val markPositions = mutableListOf(0)
		session.segments().forEach { markPositions.add(it.endMs) }
		markOverlay.markPositionsMs = markPositions

		markerViews.forEach { waveformContainer.removeView(it) }
		markerViews.clear()

		val offset = waveformView.offset
		val handleSizePx = (24 * resources.displayMetrics.density).roundToInt()

		for (index in 1 until markPositions.size) {
			val ms = markPositions[index]
			val px = waveformView.millisecsToPixels(ms) - offset
			val marker = MarkerView(requireContext(), null)
			marker.setBackgroundResource(
				if (ms == highlightedMarkMs) R.drawable.marker_handle_highlighted else R.drawable.marker_handle
			)
			val lp = FrameLayout.LayoutParams(handleSizePx, handleSizePx)
			lp.leftMargin = px - handleSizePx / 2
			lp.topMargin = 0
			marker.layoutParams = lp
			marker.setListener(makeMarkerListener(index, ms))
			waveformContainer.addView(marker)
			markerViews.add(marker)
		}
	}

	private fun jumpAndHighlight(segmentIndex: Int) {
		val session = viewModel.markingSession.value ?: return
		if (segmentIndex !in session.segments().indices) return
		if (!waveformView.hasSoundFile()) return

		val ms = session.segment(segmentIndex).endMs
		highlightedMarkMs = ms
		highlightClearHandler.removeCallbacksAndMessages(null)

		val px = waveformView.millisecsToPixels(ms)
		val visibleWidth = waveformContainer.width.takeIf { it > 0 } ?: waveformView.width
		var newOffset = px - visibleWidth / 2
		if (newOffset < 0) newOffset = 0
		val maxPos = waveformView.maxPos()
		if (newOffset > maxPos) newOffset = maxPos
		waveformView.setParameters(waveformView.start, waveformView.end, newOffset)
		waveformView.invalidate()
		refreshMarkers()
		statusText.text = "Jumped to cut ${segmentIndex + 1}'s end mark for editing."

		highlightClearHandler.postDelayed({
			if (highlightedMarkMs == ms) {
				highlightedMarkMs = null
				refreshMarkers()
			}
		}, 3000L)
	}

	private fun makeMarkerListener(markIndex: Int, originalMs: Int) = object : MarkerView.MarkerListener {
		override fun markerTouchStart(marker: MarkerView, pos: Float) {
			dragState = DragState(markIndex, originalMs, pos)
		}

		override fun markerTouchMove(marker: MarkerView, pos: Float) {
			val state = dragState ?: return
			val delta = pos - state.startRawX
			marker.translationX = delta
		}

		override fun markerTouchEnd(marker: MarkerView) {
			val state = dragState ?: return
			dragState = null
			val session = viewModel.markingSession.value ?: return

			val offset = waveformView.offset
			val originalPx = waveformView.millisecsToPixels(state.originalMs) - offset
			val finalPx = originalPx + marker.translationX.roundToInt()
			val newMs = waveformView.pixelsToMillisecs(finalPx + offset)

			when (val result = session.rippleMoveMark(state.markIndex, newMs)) {
				is MarkingSession.RippleResult.Success -> viewModel.notifySegmentsChanged()
				is MarkingSession.RippleResult.PastEnd -> {
					marker.translationX = 0f
					if (pastEndDialogShowing) return
					pastEndDialogShowing = true
					val count = result.cuts
					val message = if (count == 1) {
						"That shift pushes the next cut past the end. Delete that later cut? The one you moved stays."
					} else {
						"That shift pushes $count later cuts past the end. Delete them? The one you moved stays."
					}
					AlertDialog.Builder(requireContext())
						.setTitle("Past the end")
						.setMessage(message)
						.setPositiveButton("Delete") { _, _ ->
							session.rippleMoveMark(state.markIndex, newMs, dropPastEnd = true)
							viewModel.notifySegmentsChanged()
						}
						.setNegativeButton("Cancel", null)
						.setOnDismissListener { pastEndDialogShowing = false }
						.show()
				}
				is MarkingSession.RippleResult.Rejected -> {
					marker.translationX = 0f
					statusText.text = "Can't move mark: ${result.reason}"
				}
			}
		}

		override fun markerFocus(marker: MarkerView) {}
		override fun markerLeft(marker: MarkerView, velocity: Int) {}
		override fun markerRight(marker: MarkerView, velocity: Int) {}
		override fun markerEnter(marker: MarkerView) {}
		override fun markerKeyUp() {}
		override fun markerDraw() {}
	}

	override fun waveformTouchStart(x: Float) {
		touchStartX = x
		touchInitialOffset = waveformView.offset
	}

	override fun waveformTouchMove(x: Float) {
		val maxPos = waveformView.maxPos()
		var newOffset = (touchInitialOffset + (touchStartX - x)).roundToInt()
		if (newOffset < 0) newOffset = 0
		if (newOffset > maxPos) newOffset = maxPos
		waveformView.setParameters(waveformView.start, waveformView.end, newOffset)
		waveformView.invalidate()
		refreshMarkers()
	}

	fun openZip(uri: Uri) = runOrDeferOpen { importUnipack(uri) }

	fun openFolder(uri: Uri) = runOrDeferOpen { importUnipackFolder(uri) }

	fun openAudio(uri: Uri) = runOrDeferOpen { decodeAndLoad(uri) }

	fun openClips(uris: List<Uri>) = runOrDeferOpen { importPreCutTracks(uris) }

	fun openSavedProject(id: String) = runOrDeferOpen { loadProject(id) }

	fun openAbleton(uri: Uri) = runOrDeferOpen { importAbletonProject(uri) }

	fun openPackFile(path: String) = runOrDeferOpen {
		viewModel.releaseTrackMemory()
		val context = requireContext().applicationContext
		statusText.text = "Importing Unipack\u2026"
		thread(name = "lpbf-import-unipack") {
			try {
				val src = java.io.File(path)
				val extractDir = if (src.isDirectory) {
					src
				} else {
					val dir = java.io.File(importDir(context), "lpbf_unipack_extract_${System.currentTimeMillis()}")
					com.bobbypfreely.lpbf.unipack.UnipackReader.extractZip(src, dir)
					dir
				}
				importFromExtractedDir(context, extractDir)
			} catch (e: Exception) {
				android.util.Log.e("MarkAndCutFragment", "Unipack import failed", e)
				setStatus("Unipack import FAILED: ${e.javaClass.simpleName}: ${e.message}")
			}
		}
	}

	override fun waveformTouchEnd() {}
	override fun waveformFling(x: Float) {}
	override fun waveformDraw() {}
	override fun waveformZoomIn() {
		waveformView.zoomIn(); waveformView.invalidate(); refreshMarkers()
	}
	override fun waveformZoomOut() {
		waveformView.zoomOut(); waveformView.invalidate(); refreshMarkers()
	}

	private fun loadProject(id: String) {
		viewModel.releaseTrackMemory()
		val context = requireContext().applicationContext
		statusText.text = "Loading project\u2026"
		thread(name = "lpbf-load-project") {
			try {
				val loaded = viewModel.readProjectForLoad(context, id)
				if (loaded == null) {
					setStatus("Load FAILED: project data missing or corrupt.")
					return@thread
				}
				val audio = AudioDecoder.decode(loaded.trackFilePath)
				activity?.runOnUiThread {
					if (!isAdded || view == null) return@runOnUiThread
					viewModel.applyLoadedProject(audio, loaded)
					pruneOldImports(loaded.trackFilePath)
					statusText.text = "Loaded project (${loaded.session.segmentCount} cut(s))."
				}
			} catch (e: Exception) {
				android.util.Log.e("MarkAndCutFragment", "Load project failed", e)
				setStatus("Load FAILED: ${e.javaClass.simpleName}: ${e.message}")
			}
		}
	}

	private fun decodeAndLoad(uri: Uri) {
		viewModel.releaseTrackMemory()
		val context = requireContext().applicationContext
		setStatus("Copying file\u2026")
		thread(name = "lpbf-decode") {
			try {
				val tempFile = copyUriToCacheFile(context, uri)
				setStatus("Copied ${tempFile.length()} bytes, decoding\u2026")
				val audio = AudioDecoder.decode(tempFile.absolutePath)
				activity?.runOnUiThread {
					if (!isAdded || view == null) return@runOnUiThread
					viewModel.setDecodedAudio(audio, tempFile.absolutePath)
					pruneOldImports(tempFile.absolutePath)
				}
			} catch (e: Exception) {
				android.util.Log.e("MarkAndCutFragment", "Decode failed", e)
				setStatus("Decode FAILED: ${e.javaClass.simpleName}: ${e.message}")
			}
		}
	}

	/** Persistent import dir under filesDir — cacheDir gets wiped and causes FILE_NOT_FOUND after rotate/headphones. */
		/** Duration from file metadata. No PCM. */
	private fun durationMsOf(path: String?): Int {
		if (path.isNullOrBlank()) return 60_000
		val retriever = android.media.MediaMetadataRetriever()
		return try {
			retriever.setDataSource(path)
			retriever.extractMetadata(android.media.MediaMetadataRetriever.METADATA_KEY_DURATION)
				?.toIntOrNull()?.takeIf { it > 0 } ?: 60_000
		} catch (_: Exception) {
			60_000
		} finally {
			try { retriever.release() } catch (_: Exception) {}
		}
	}

private fun importDir(context: android.content.Context): java.io.File =
		java.io.File(context.filesDir, "imports").also { it.mkdirs() }

	private fun pruneOldImports(keepPath: String?) {
		val context = context ?: return
		importDir(context).listFiles()?.forEach { file ->
			if (file.isFile && file.absolutePath != keepPath) file.delete()
		}
	}

	private fun copyUriToCacheFile(context: android.content.Context, uri: Uri): java.io.File {
		val tempFile = java.io.File(importDir(context), "lpbf_import_temp.audio")
		val input = context.contentResolver.openInputStream(uri)
			?: error("Could not open input stream for $uri")
		input.use { inStream ->
			tempFile.outputStream().use { outStream ->
				inStream.copyTo(outStream)
			}
		}
		return tempFile
	}

	private fun copyUriToUniqueCacheFile(context: android.content.Context, uri: Uri, index: Int): java.io.File {
		val displayName = queryDisplayName(context, uri) ?: "import_$index"
		val safeName = displayName.replace(Regex("[^A-Za-z0-9._-]"), "_")
		val tempFile = java.io.File(importDir(context), "lpbf_multi_${System.currentTimeMillis()}_${index}_$safeName")
		val input = context.contentResolver.openInputStream(uri) ?: error("Could not open input stream for $uri")
		input.use { inStream ->
			tempFile.outputStream().use { outStream -> inStream.copyTo(outStream) }
		}
		return tempFile
	}

	private fun queryDisplayName(context: android.content.Context, uri: Uri): String? {
		return try {
			context.contentResolver.query(uri, arrayOf(android.provider.OpenableColumns.DISPLAY_NAME), null, null, null)?.use { cursor ->
				if (cursor.moveToFirst()) {
					val idx = cursor.getColumnIndex(android.provider.OpenableColumns.DISPLAY_NAME)
					if (idx >= 0) cursor.getString(idx) else null
				} else null
			}
		} catch (e: Exception) {
			null
		}
	}

	private fun importPreCutTracks(uris: List<Uri>) {
		viewModel.releaseTrackMemory()
		val context = requireContext().applicationContext
		statusText.text = "Importing ${uris.size} track(s)\u2026"
		thread(name = "lpbf-import-precut") {
			try {
				val sources = uris.mapIndexed { index, uri ->
					val file = copyUriToUniqueCacheFile(context, uri, index)
					com.bobbypfreely.lpbf.audio.ImportClipSource(filePath = file.absolutePath, button = null)
				}
				val result = com.bobbypfreely.lpbf.audio.MultiClipImporter.buildConcatenatedImport(sources, importDir(context))
				activity?.runOnUiThread {
					if (!isAdded || view == null) return@runOnUiThread
					viewModel.applyMultiClipImport(result)
					pruneOldImports(result.cachedFilePath)
					statusText.text = if (result.skipped.isEmpty()) {
						"Imported ${result.buttons.size} pre-cut track(s)."
					} else {
						"Imported ${result.buttons.size} track(s), skipped ${result.skipped.size}: ${result.skipped.joinToString("; ")}"
					}
				}
			} catch (e: Exception) {
				android.util.Log.e("MarkAndCutFragment", "Pre-cut import failed", e)
				setStatus("Import FAILED: ${e.javaClass.simpleName}: ${e.message}")
			}
		}
	}

	/**
	 * Ableton Live project folder -> main audio on the waveform + cut marks.
	 * AlsReader streams the .als (no full-XML String). Beats become ms via
	 * beats * 60000 / BPM. Marks are dropMark'd; 0 and anything past the
	 * decoded duration are skipped.
	 */
	private fun importAbletonProject(treeUri: Uri) {
		viewModel.releaseTrackMemory()
		val context = requireContext().applicationContext
		statusText.text = "Importing Ableton drum rack..."
		thread(name = "lpbf-import-ableton") {
			try {
				val projectDir = copyDocumentTreeToCache(context, treeUri)
				val alsFile = AlsReader.findProjectAls(projectDir)
				if (alsFile == null) {
					setStatus("No .als file in that folder. Pick the Ableton project folder (the one with the .als).")
					return@thread
				}
				setStatus("Reading drum rack from ${alsFile.name}...")

				val parsed = com.bobbypfreely.lpbf.import.AbletonAlsImporter.parseDrumRack(alsFile)

				// Main track for the waveform. AlsReader resolves the largest matching audio in the project.
				// Waveform is rarely used. Keep the file path for playback, do not decode PCM.
				val alsRead = AlsReader.read(alsFile, projectDir)
				val mainFile = alsRead.audioFile?.takeIf { it.isFile }
				val mainAudioPath = mainFile?.absolutePath
				val trackDurationMs = durationMsOf(mainAudioPath)

				// Copy referenced samples into a pack sounds/ via SAF (Gemini relinker).
				val packDir = java.io.File(importDir(context), "als_pack_${System.currentTimeMillis()}")
				packDir.mkdirs()
				java.io.File(packDir, "keySound").writeText(parsed.keySoundText)
				pendingAlsResult = parsed
				targetUniPackDir = packDir
				setStatus("Copying ${parsed.mappings.size} sample(s)...")
				val relink = kotlinx.coroutines.runBlocking {
					com.bobbypfreely.lpbf.import.AbletonSampleRelinker.relinkAndCopySamples(
						context, treeUri, parsed, packDir
					) { current, total, name ->
						setStatus("Copying $current/$total $name")
					}
				}
				val soundsDir = java.io.File(packDir, "sounds")
				val pads = parsed.mappings.map { m ->
					// Gemini row is 1=top..8=bottom. Our grid x=0 is bottom. C1 -> (0,0).
					val x = (8 - m.row).coerceIn(0, 7)
					val y = (m.col - 1).coerceIn(0, 7)
					val button = com.bobbypfreely.lpbf.marking.ButtonRef(0, x, y)
					val copied = java.io.File(soundsDir, m.sampleFileName)
					button to if (copied.isFile) copied.absolutePath else null
				}
				val foundCount = relink.copiedCount
				activity?.runOnUiThread {
					if (!isAdded || view == null) return@runOnUiThread
				if (mainAudioPath != null) {
					viewModel.cachedFilePath = mainAudioPath
					pruneOldImports(mainAudioPath)
				}
					val midFiles = com.bobbypfreely.lpbf.import.StandardMidiFileParser.findMidiFilesNearAls(alsFile)
					val midNotes = midFiles.flatMap { com.bobbypfreely.lpbf.import.StandardMidiFileParser.parseMidiFile(it) }
					val midiMapped = if (midNotes.isNotEmpty()) {
						viewModel.applyMidiCuts(midNotes, alsRead.bpm, trackDurationMs)
					} else if (parsed.timeline.isNotEmpty()) {
						viewModel.applyMidiTimeline(
							parsed.timeline, pads, parsed.keySoundText, alsRead.bpm, trackDurationMs,
						)
					} else {
						viewModel.applyDrumRack(pads, parsed.keySoundText)
						0
					}
					viewModel.enterUiMode(com.bobbypfreely.lpbf.viewmodel.ProjectViewModel.UiMode.EDIT)
					// Paint the pads directly so a missed refresh can't hide them.
					val grid = (activity as? com.bobbypfreely.lpbf.MainActivity)?.mainLaunchpadGrid()
					grid?.clearAllPads()
					pads.forEachIndexed { i, (button, _) ->
						grid?.setPadLit(button.x, button.y, 0xFF00ADB5.toInt(), "${i + 1}")
					}
					val missing = parsed.mappings.size - foundCount
					val sample = parsed.mappings.take(4).joinToString(", ") { "n${it.midiNote}->${it.row},${it.col}" }
					val audioNote = if (mainAudioPath != null) " track ${alsRead.audioFile?.name}" else " no track"
					val midiNote = if (midNotes.isNotEmpty()) " | ${midFiles.size} mid, ${midNotes.size} notes, $midiMapped cuts" else if (parsed.timeline.isNotEmpty()) " | MIDI ${parsed.timeline.size} notes, $midiMapped mapped" else ""
					statusText.text = "Drum rack: ${parsed.mappings.size} pad(s), $foundCount copied" +
						(if (missing > 0) ", $missing missing" else "") +
						audioNote +
						midiNote +
						" | ${parsed.scannedMidiFileCount} .mid, ${parsed.lightshowEvents.size} LED ev" +
						(if (sample.isNotEmpty()) ". $sample" else ". none parsed")
					viewModel.logDebug("Drum rack keySound:\n${parsed.keySoundText}")
				}
			} catch (e: Exception) {
				android.util.Log.e("MarkAndCutFragment", "Ableton import failed", e)
				setStatus("Ableton import FAILED: ${e.javaClass.simpleName}: ${e.message}")
			}
		}
	}

	private fun importUnipack(uri: Uri) {
		viewModel.releaseTrackMemory()
		val context = requireContext().applicationContext
		statusText.text = "Importing Unipack\u2026"
		thread(name = "lpbf-import-unipack") {
			try {
				val zipCopy = copyUriToUniqueCacheFile(context, uri, 0)
				val extractDir = java.io.File(importDir(context), "lpbf_unipack_extract_${System.currentTimeMillis()}")
				com.bobbypfreely.lpbf.unipack.UnipackReader.extractZip(zipCopy, extractDir)
				importFromExtractedDir(context, extractDir)
			} catch (e: Exception) {
				android.util.Log.e("MarkAndCutFragment", "Unipack import failed", e)
				setStatus("Unipack import FAILED: ${e.javaClass.simpleName}: ${e.message}")
			}
		}
	}

	private fun importUnipackFolder(treeUri: Uri) {
		viewModel.releaseTrackMemory()
		val context = requireContext().applicationContext
		statusText.text = "Importing Unipack folder\u2026"
		thread(name = "lpbf-import-unipack-folder") {
			try {
				val extractDir = copyDocumentTreeToCache(context, treeUri)
				checkAudioThenKeyLedThenFinish(extractDir)
			} catch (e: Exception) {
				android.util.Log.e("MarkAndCutFragment", "Unipack folder import failed", e)
				setStatus("Unipack folder import FAILED: ${e.javaClass.simpleName}: ${e.message}")
			}
		}
	}

	private enum class MergeKind { AUDIO, KEYLED }
	private var pendingUnipackExtractDir: java.io.File? = null
	private var pendingMergeKind: MergeKind? = null

	private val pickMergeFolder = registerForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri: Uri? ->
		val extractDir = pendingUnipackExtractDir
		val kind = pendingMergeKind
		pendingUnipackExtractDir = null
		pendingMergeKind = null
		if (uri == null || extractDir == null || kind == null) {
			if (extractDir != null) finishUnipackImport(extractDir)
			return@registerForActivityResult
		}
		when (kind) {
			MergeKind.AUDIO -> mergeAudioFolderAndContinue(uri, extractDir)
			MergeKind.KEYLED -> mergeKeyLedFolderAndContinue(uri, extractDir)
		}
	}

	private fun checkAudioThenKeyLedThenFinish(extractDir: java.io.File) {
		val hasKeySound = extractDir.listFiles()?.any { it.isFile && it.name.equals("keySound", ignoreCase = true) } == true
		val hasSounds = extractDir.listFiles()?.any { it.isDirectory && it.name.equals("sounds", ignoreCase = true) } == true
		if (!hasKeySound || !hasSounds) {
			activity?.runOnUiThread {
				if (isAdded && view != null) promptForMissingAudio(extractDir)
			}
		} else {
			checkKeyLedThenFinish(extractDir)
		}
	}

	private fun checkKeyLedThenFinish(extractDir: java.io.File) {
		val hasKeyLed = extractDir.listFiles()?.any { it.isDirectory && it.name.equals("keyLed", ignoreCase = true) } == true
		if (!hasKeyLed) {
			activity?.runOnUiThread {
				if (isAdded && view != null) promptForMissingKeyLed(extractDir)
			}
		} else {
			finishUnipackImport(extractDir)
		}
	}

	private fun promptForMissingAudio(extractDir: java.io.File) {
		AlertDialog.Builder(requireContext())
			.setTitle("No keySound/sounds found")
			.setMessage("This folder is missing the keySound file and/or the sounds folder. Import them from a different location?")
			.setPositiveButton("Yes") { _, _ ->
				pendingUnipackExtractDir = extractDir
				pendingMergeKind = MergeKind.AUDIO
				pickMergeFolder.launch(null)
			}
			.setNegativeButton("Cancel") { _, _ -> setStatus("Import cancelled -- nothing playable without audio.") }
			.setCancelable(false)
			.show()
	}

	private fun promptForMissingKeyLed(extractDir: java.io.File) {
		AlertDialog.Builder(requireContext())
			.setTitle("No keyLED files found")
			.setMessage("This folder has no keyLed folder. Import keyLED files from a different location too?")
			.setPositiveButton("Yes") { _, _ ->
				pendingUnipackExtractDir = extractDir
				pendingMergeKind = MergeKind.KEYLED
				pickMergeFolder.launch(null)
			}
			.setNegativeButton("No, audio only") { _, _ -> finishUnipackImport(extractDir) }
			.setCancelable(false)
			.show()
	}

	private fun mergeAudioFolderAndContinue(pickedUri: Uri, extractDir: java.io.File) {
		val context = requireContext().applicationContext
		setStatus("Adding keySound/sounds\u2026")
		thread(name = "lpbf-merge-audio") {
			try {
				val root = androidx.documentfile.provider.DocumentFile.fromTreeUri(context, pickedUri)
					?: error("Could not open the selected folder")
				val keySoundDoc = findChild(root, "keySound", wantDir = false)
				val soundsDoc = findChild(root, "sounds", wantDir = true)
				if (keySoundDoc == null || soundsDoc == null) {
					setStatus("That folder doesn't have both a keySound file and a sounds folder.")
					return@thread
				}
				context.contentResolver.openInputStream(keySoundDoc.uri)?.use { input ->
					java.io.File(extractDir, "keySound").outputStream().use { output -> input.copyTo(output) }
				}
				val soundsDir = java.io.File(extractDir, "sounds").apply { mkdirs() }
				copyDocumentFileTree(context, soundsDoc, soundsDir)
				checkKeyLedThenFinish(extractDir)
			} catch (e: Exception) {
				android.util.Log.e("MarkAndCutFragment", "Audio merge failed", e)
				setStatus("Couldn't add keySound/sounds: ${e.message}")
			}
		}
	}

	private fun mergeKeyLedFolderAndContinue(pickedUri: Uri, extractDir: java.io.File) {
		val context = requireContext().applicationContext
		setStatus("Adding keyLED files\u2026")
		thread(name = "lpbf-merge-keyled") {
			try {
				val root = androidx.documentfile.provider.DocumentFile.fromTreeUri(context, pickedUri)
					?: error("Could not open the selected folder")
				val keyLedSource = findChild(root, "keyLed", wantDir = true) ?: root
				val keyLedDir = java.io.File(extractDir, "keyLed").apply { mkdirs() }
				copyDocumentFileTree(context, keyLedSource, keyLedDir)
				finishUnipackImport(extractDir)
			} catch (e: Exception) {
				android.util.Log.e("MarkAndCutFragment", "keyLed merge failed", e)
				setStatus("Couldn't add keyLED files: ${e.message}. Importing audio only.")
				finishUnipackImport(extractDir)
			}
		}
	}

	private fun findChild(root: androidx.documentfile.provider.DocumentFile, name: String, wantDir: Boolean): androidx.documentfile.provider.DocumentFile? {
		return root.listFiles().firstOrNull { it.name?.equals(name, ignoreCase = true) == true && it.isDirectory == wantDir }
	}

	private fun finishUnipackImport(extractDir: java.io.File) {
		val context = requireContext().applicationContext
		thread(name = "lpbf-finish-unipack-import") {
			try {
				importFromExtractedDir(context, extractDir)
			} catch (e: Exception) {
				android.util.Log.e("MarkAndCutFragment", "Unipack import failed", e)
				setStatus("Unipack import FAILED: ${e.javaClass.simpleName}: ${e.message}")
			}
		}
	}

	/** Match keySound path to a real file under sounds/ (missing/wrong extension common in old packs). */
	private fun resolveSoundFile(soundsDir: java.io.File, relativePath: String): java.io.File? {
		val direct = java.io.File(soundsDir, relativePath)
		if (direct.isFile) return direct
		val baseName = java.io.File(relativePath).name
		val parentRel = java.io.File(relativePath).parent
		val searchDir = if (parentRel != null) java.io.File(soundsDir, parentRel) else soundsDir
		if (!searchDir.isDirectory) return null
		val stem = baseName.substringBeforeLast('.', baseName).lowercase()
		val candidates = searchDir.listFiles()?.filter { it.isFile } ?: return null
		// exact name ignore case
		candidates.firstOrNull { it.name.equals(baseName, ignoreCase = true) }?.let { return it }
		// same stem, any extension
		candidates.firstOrNull {
			it.nameWithoutExtension.equals(stem, ignoreCase = true)
		}?.let { return it }
		// file has no extension but keySound has one (or opposite)
		candidates.firstOrNull {
			it.name.lowercase() == stem || it.nameWithoutExtension.lowercase() == stem
		}?.let { return it }
		return null
	}

	/**
	 * If keySound names files with .wav/.mp3 but disk has bare names (or wrong ext),
	 * return list of (foundFile -> desired relative path under sounds/).
	 */
	private fun planSoundNameFixes(
		soundsDir: java.io.File,
		entries: List<com.bobbypfreely.lpbf.unipack.UnipackKeySoundEntry>,
	): List<Pair<java.io.File, String>> {
		val fixes = mutableListOf<Pair<java.io.File, String>>()
		val seen = mutableSetOf<String>()
		for (entry in entries) {
			val desired = entry.soundRelativePath.replace('\\', '/')
			val desiredFile = java.io.File(soundsDir, desired)
			if (desiredFile.isFile) continue
			val found = resolveSoundFile(soundsDir, desired) ?: continue
			if (found.absolutePath == desiredFile.absolutePath) continue
			val key = found.absolutePath
			if (!seen.add(key)) continue
			// Only auto-fix when it's clearly an extension / case issue
			val sameStem = found.nameWithoutExtension.equals(
				java.io.File(desired).nameWithoutExtension,
				ignoreCase = true,
			)
			if (sameStem) fixes.add(found to desired)
		}
		return fixes
	}

	private fun applySoundNameFixes(soundsDir: java.io.File, fixes: List<Pair<java.io.File, String>>): Int {
		var n = 0
		for ((from, desiredRel) in fixes) {
			val dest = java.io.File(soundsDir, desiredRel)
			dest.parentFile?.mkdirs()
			if (dest.exists()) continue
			try {
				if (from.renameTo(dest)) {
					n++
				} else {
					from.copyTo(dest, overwrite = false)
					if (dest.isFile) {
						from.delete()
						n++
					}
				}
			} catch (e: Exception) {
				android.util.Log.w("MarkAndCutFragment", "Could not fix ${from.name} -> $desiredRel", e)
			}
		}
		return n
	}

	private fun importFromExtractedDir(context: android.content.Context, extractDir: java.io.File) {
		val read = com.bobbypfreely.lpbf.unipack.UnipackReader.read(extractDir)
		val fixes = planSoundNameFixes(read.soundsDir, read.entries)
		if (fixes.isNotEmpty()) {
			val sample = fixes.take(6).joinToString("\n") { (from, to) ->
				"${from.name}  →  ${java.io.File(to).name}"
			}
			val more = if (fixes.size > 6) "\n…and ${fixes.size - 6} more" else ""
			val latch = java.util.concurrent.CountDownLatch(1)
			var applyFixes = false
			activity?.runOnUiThread {
				if (!isAdded || view == null) {
					latch.countDown()
					return@runOnUiThread
				}
				android.app.AlertDialog.Builder(requireContext())
					.setTitle("Fix sound file names?")
					.setMessage(
						"${fixes.size} file(s) don't match keySound (often missing .wav / .mp3).\n" +
							"Rename them to match keySound?\n\n$sample$more"
					)
					.setPositiveButton("Fix") { _, _ -> applyFixes = true; latch.countDown() }
					.setNegativeButton("Skip") { _, _ -> latch.countDown() }
					.setOnCancelListener { latch.countDown() }
					.show()
			} ?: latch.countDown()
			try { latch.await(120, java.util.concurrent.TimeUnit.SECONDS) } catch (_: Exception) {}
			if (applyFixes) {
				val n = applySoundNameFixes(read.soundsDir, fixes)
				setStatus("Renamed $n sound file(s) to match keySound.")
			}
		}

		val occurrenceCount = mutableMapOf<com.bobbypfreely.lpbf.marking.ButtonRef, Int>()
		var unparseableKeyLedCount = 0
		val sources = read.entries.mapNotNull { entry ->
			val soundFile = resolveSoundFile(read.soundsDir, entry.soundRelativePath)
				?: java.io.File(read.soundsDir, entry.soundRelativePath)
			if (!soundFile.isFile) {
				android.util.Log.w("MarkAndCutFragment", "Missing sound: ${entry.soundRelativePath}")
				return@mapNotNull null
			}
			val occurrence = occurrenceCount.getOrDefault(entry.button, 0)
			occurrenceCount[entry.button] = occurrence + 1

			val rawLedEvents = read.keyLedDir?.let { dir ->
				com.bobbypfreely.lpbf.lightshow.KeyLedReader.findFile(
					dir, entry.button.chain, entry.button.x, entry.button.y, occurrence
				)?.let { file ->
					try {
						val parsed = com.bobbypfreely.lpbf.lightshow.KeyLedReader.parse(file)
						if (parsed.isEmpty() && file.length() > 0) unparseableKeyLedCount++
						parsed
					} catch (e: Exception) {
						android.util.Log.w("MarkAndCutFragment", "Couldn't parse keyLED file ${file.name}", e)
						null
					}
				}
			}

			com.bobbypfreely.lpbf.audio.ImportClipSource(
				filePath = soundFile.absolutePath,
				button = entry.button,
				rawLedEvents = rawLedEvents,
				loop = entry.loop,
				wormhole = entry.wormhole,
			)
		}.toMutableList()
		val used = sources.map { java.io.File(it.filePath).absolutePath }.toMutableSet()
		fun addLoose(dir: java.io.File) {
			dir.listFiles()?.forEach { f ->
				if (f.isDirectory) addLoose(f)
				else if (f.isFile && f.absolutePath !in used) {
					val ext = f.extension.lowercase()
					if (ext.isEmpty() || ext in setOf("wav", "wave", "mp3", "ogg", "flac", "aif", "aiff", "m4a", "aac")) {
						used.add(f.absolutePath)
						sources.add(
							com.bobbypfreely.lpbf.audio.ImportClipSource(
								filePath = f.absolutePath,
								button = null,
							)
						)
					}
				}
			}
		}
		addLoose(read.soundsDir)
		if (sources.isEmpty()) {
			setStatus("No sounds in this pack.")
			return
		}

		val pathMap = linkedMapOf<com.bobbypfreely.lpbf.marking.ButtonRef, MutableList<String>>()
		val soundNames = ArrayList<String>()
		for ((idx, src) in sources.withIndex()) {
			val b = src.button
			if (b != null) pathMap.getOrPut(b) { mutableListOf() }.add(src.filePath)
			val rel = read.entries.getOrNull(idx)?.soundRelativePath
				?: java.io.File(src.filePath).name
			soundNames.add(rel)
		}
		val keySoundRaw = try {
			extractDir.listFiles()?.firstOrNull { it.isFile && it.name.equals("keySound", ignoreCase = true) }?.readText()
		} catch (_: Exception) { null }
		val result = com.bobbypfreely.lpbf.audio.MultiClipImporter.buildConcatenatedImport(sources, importDir(context))
		activity?.runOnUiThread {
			if (!isAdded || view == null) return@runOnUiThread
			viewModel.applyMultiClipImport(result)
			pruneOldImports(result.cachedFilePath)
			viewModel.setPadSoundPaths(pathMap)
			viewModel.setImportedSoundNames(soundNames)
			viewModel.storeImportedKeySoundRaw(keySoundRaw)
			// Drive pad labels + future playback from real performance order when present
			viewModel.setAutoPlay(
				read.autoPlay,
				read.autoPlayRaw,
				read.autoPlayProgram?.elements.orEmpty(),
			)
			val apNote = if (read.autoPlay.isEmpty()) " (no autoPlay — labels use map order)" else " autoPlay=${read.autoPlay.size} presses"
			val summary = StringBuilder("Imported Unipack '${read.info.title}' -- ${result.buttons.size} cut(s).$apNote")
			val lightshowCount = result.patterns.count { it != null }
			if (lightshowCount > 0) {
				summary.append(" $lightshowCount with an existing lightshow.")
			} else if (read.keyLedDir == null) {
				summary.append(" No keyLed folder in this pack -- nothing to import there.")
			}
			if (unparseableKeyLedCount > 0) {
				summary.append(" $unparseableKeyLedCount keyLED file(s) had content LPBF couldn't parse -- not imported.")
			}
			if (read.info.chainCount > 8) {
				summary.append(" Note: this pack uses ${read.info.chainCount} chains; Place only exposes chains 1-8 for editing right now.")
			}
			if (result.skipped.isNotEmpty()) {
				summary.append(" Skipped ${result.skipped.size}: ${result.skipped.joinToString("; ")}")
			}
			if (read.warnings.isNotEmpty()) {
				summary.append(" Warnings: ${read.warnings.joinToString("; ")}")
			}
			statusText.text = summary.toString()
			askToKeepInLibrary(extractDir, read.info.title)
		}
	}

	private fun askToKeepInLibrary(extractDir: java.io.File, title: String) {
		if (!isAdded || view == null) return
		AlertDialog.Builder(requireContext())
			.setTitle("Save this pack as a zip?")
			.setMessage("'$title' goes in Documents/lpbf. For a pile of packs, drop the zips or folders into Documents/lpbf/import and open the app. Lights that can be read are saved. The rest move to not-imported with a why.txt.")
			.setPositiveButton("Save") { _, _ ->
				val context = requireContext().applicationContext
				statusText.text = "Zipping '$title' into Documents/lpbf..."
				thread(name = "lpbf-library-store") {
					try {
						val path = com.bobbypfreely.lpbf.lightshow.UnipackLibrary.store(context, extractDir, title)
						val added = com.bobbypfreely.lpbf.lightshow.UnipackLibrary.importPack(context, extractDir, title)
						activity?.runOnUiThread {
							if (!isAdded || view == null) return@runOnUiThread
							viewModel.notePresetsChanged()
							statusText.text = if (path != null) {
								"Saved $path. $added new light(s)."
							} else {
								"Could not write the zip. $added light(s) kept in the app."
							}
						}
					} catch (e: Exception) {
						setStatus("Library save failed: ${e.message}")
					}
				}
			}
			.setNegativeButton("Not now", null)
			.show()
	}

	private fun copyDocumentTreeToCache(context: android.content.Context, treeUri: Uri): java.io.File {
		val root = androidx.documentfile.provider.DocumentFile.fromTreeUri(context, treeUri)
			?: androidx.documentfile.provider.DocumentFile.fromSingleUri(context, treeUri)
			?: error("Could not open the selected folder")
		val targetDir = java.io.File(importDir(context), "lpbf_unipack_folder_${System.currentTimeMillis()}")
		targetDir.mkdirs()
		copyDocumentFileTree(context, root, targetDir)
		return targetDir
	}

	private fun copyDocumentFileTree(context: android.content.Context, doc: androidx.documentfile.provider.DocumentFile, targetDir: java.io.File) {
		doc.listFiles().forEach { child ->
			val name = child.name ?: return@forEach
			if (child.isDirectory) {
				val childDir = java.io.File(targetDir, name)
				childDir.mkdirs()
				copyDocumentFileTree(context, child, childDir)
			} else {
				val outFile = java.io.File(targetDir, name)
				context.contentResolver.openInputStream(child.uri)?.use { input ->
					outFile.outputStream().use { output -> input.copyTo(output) }
				}
			}
		}
	}

	override fun onResume() {
		super.onResume()
		viewModel.isMarkAndCutTabActive = true
	}

	override fun onPause() {
		super.onPause()
		viewModel.isMarkAndCutTabActive = false
	}

	override fun onDestroyView() {
		exoController?.release()
		exoController = null
		highlightClearHandler.removeCallbacksAndMessages(null)
		positionPollHandler.removeCallbacksAndMessages(null)
		super.onDestroyView()
	}
}
