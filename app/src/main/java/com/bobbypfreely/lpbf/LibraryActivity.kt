package com.bobbypfreely.lpbf

import android.app.ActivityOptions
import android.content.ClipData
import android.content.Intent
import android.os.Build
import android.os.Environment
import android.provider.Settings
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.net.Uri
import android.os.Bundle
import android.view.Gravity
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import com.bobbypfreely.lpbf.lightshow.KeyLedReader
import com.bobbypfreely.lpbf.lightshow.UnipackLibrary
import com.bobbypfreely.lpbf.manager.LaunchpadColor
import com.bobbypfreely.lpbf.viewmodel.ProjectViewModel
import java.io.File
import java.util.zip.ZipInputStream
import kotlin.concurrent.thread

/** Home. The pad stays unloaded until a pack is opened. */
class LibraryActivity : AppCompatActivity() {

	private lateinit var list: LinearLayout
	private lateinit var empty: TextView
	private lateinit var count: TextView
	private var currentTab = "packs"

	private val pickAudio = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
		if (uri != null) openPad("audio", uri = uri)
	}
	private val pickZip = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
		if (uri != null) openPad("zip", uri = uri)
	}
	private val pickFolder = registerForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
		if (uri != null) openPad("folder", uri = uri)
	}
	private val pickClips = registerForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
		if (uris.isNotEmpty()) openPad("clips", uris = uris)
	}
	private val pickAbleton = registerForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
		if (uri != null) openPad("ableton", uri = uri)
	}

	private val grantLibrary = registerForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
		if (uri != null) {
			val flags = Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
			try { contentResolver.takePersistableUriPermission(uri, flags) } catch (_: Exception) {}
			UnipackLibrary.grantTree(this, uri)
			showCurrent()
		}
	}


	private fun ensureDocumentsAccess() {
		if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return
		if (Environment.isExternalStorageManager()) return
		try {
			startActivity(
				Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION)
					.setData(android.net.Uri.parse("package:$packageName")),
			)
		} catch (_: Exception) {
			startActivity(Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION))
		}
	}

	override fun onCreate(savedInstanceState: Bundle?) {
		super.onCreate(savedInstanceState)
		setContentView(R.layout.activity_library)
		list = findViewById(R.id.libraryList)
		empty = findViewById(R.id.libraryEmpty)
		count = findViewById(R.id.libraryCount)
		setupTabs()
		ensureDocumentsAccess()
		thread(name = "lpbf-unipack-library") {
			UnipackLibrary.importAll(applicationContext)
			runOnUiThread { showCurrent() }
		}
		showCurrent()
	}

	override fun onResume() {
		super.onResume()
		if (::list.isInitialized) showCurrent()
	}

	private fun setupTabs() {
		val actions = findViewById<LinearLayout>(R.id.libraryActions)
		actions.removeAllViews()
		actions.addView(tab("Packs", "packs"))
		actions.addView(tab("Zips", "zips"))
		actions.addView(tab("Unzipped", "unzipped"))
		actions.addView(tab("Precut", "precuts"))
		actions.addView(action("New") { pickAudio.launch(arrayOf("audio/*")) })
		actions.addView(action("Clips") { pickClips.launch(arrayOf("audio/*")) })
		actions.addView(action("Ableton") { pickAbleton.launch(null) })
		// Public release: comment the line above to hide Ableton until pad mapping is solid.
		actions.addView(action("Recover") { recover() })
		actions.addView(action("Grant") { grantLibrary.launch(null) })
	}

	private fun tab(label: String, key: String): TextView = action(label) {
		if (currentTab == key) {
			// Second press on the same tab opens the picker for that type.
			when (key) {
				"zips" -> pickZip.launch(arrayOf("application/zip", "*/*"))
				"unzipped" -> pickFolder.launch(null)
				"precuts" -> pickClips.launch(arrayOf("audio/*", "application/zip", "*/*"))
				else -> pickZip.launch(arrayOf("application/zip", "*/*"))
			}
		} else {
			currentTab = key
			showCurrent()
		}
	}

	private fun showCurrent() {
		val relative = when (currentTab) {
			"zips" -> "Documents/lpbf/import/zips"
			"unzipped" -> "Documents/lpbf/import/unzipped"
			"precuts" -> "Documents/lpbf/import/precuts"
			else -> "Documents/lpbf/packs"
		}
		val items = UnipackLibrary.listVisible(this, relative)
		count.text = if (items.isEmpty()) "Nothing in $currentTab" else "${items.size} in $currentTab"
		empty.visibility = if (items.isEmpty()) android.view.View.VISIBLE else android.view.View.GONE
		empty.text = if (!UnipackLibrary.hasGrant(this)) {
			"Grant access to Documents/lpbf to see dropped packs."
		} else when (currentTab) {
			"zips" -> "Drop finished .zip packs here."
			"unzipped" -> "Drop full project folders here."
			"precuts" -> "Drop incomplete packs or cut tracks here."
			else -> "No packs yet. Drop into the import tabs or create new."
		}
		list.removeAllViews()
		val density = resources.displayMetrics.density
		val icon = (44 * density).toInt()
		for (item in items) {
			val row = LinearLayout(this).apply {
				orientation = LinearLayout.HORIZONTAL
				gravity = Gravity.CENTER_VERTICAL
				setPadding(0, (8 * density).toInt(), 0, (8 * density).toInt())
				isClickable = true
			}
			val thumb = ImageView(this).apply {
				layoutParams = LinearLayout.LayoutParams(icon, icon)
				scaleType = ImageView.ScaleType.FIT_CENTER
				setBackgroundColor(0xFF101018.toInt())
			}
			val name = TextView(this).apply {
				text = item.name.removePrefix("saf_").removeSuffix(".zip").removeSuffix(".ZIP")
				textSize = 16f
				setTextColor(0xFFE8EAF0.toInt())
				layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
					marginStart = (12 * density).toInt()
				}
			}
			row.addView(thumb)
			row.addView(name)
			row.setOnClickListener {
				thumb.transitionName = "pack_pad"
				openPack(item, thumb)
			}
			list.addView(row)
			if (item.isFile && item.name.endsWith(".zip", ignoreCase = true)) {
				val packFile = item
				thread(name = "lpbf-thumb") {
					val bmp = thumbFor(packFile, (72 * density).toInt().coerceAtMost(128))
					runOnUiThread { if (thumb.isAttachedToWindow) thumb.setImageBitmap(bmp) }
				}
			}
		}
	}

	private fun openPack(file: File, icon: ImageView) {
		val name = file.name.removePrefix("saf_")
		val relative = when (currentTab) {
			"zips" -> "import/zips"
			"unzipped" -> "import/unzipped"
			"precuts" -> "import/precuts"
			else -> "packs"
		}
		val docs = java.io.File(
			android.os.Environment.getExternalStoragePublicDirectory(android.os.Environment.DIRECTORY_DOCUMENTS),
			"lpbf/$relative/$name",
		)
		// Prefer the real Documents path when the OS lets us see it.
		if (docs.exists()) {
			val intent = Intent(this, MainActivity::class.java)
				.putExtra(EXTRA_KIND, "pack")
				.putExtra(EXTRA_PATH, docs.absolutePath)
			val opts = ActivityOptions.makeSceneTransitionAnimation(this, icon, "pack_pad")
			startActivity(intent, opts.toBundle())
			return
		}
		// List saw it through the grant. Open that same URI instead of emulated/0.
		val sidecar = File(file.parentFile, file.name + ".uri")
		val dirFlag = File(file.parentFile, file.name + ".dir")
		if (sidecar.isFile) {
			val uri = android.net.Uri.parse(sidecar.readText().trim())
			val isDir = dirFlag.isFile && dirFlag.readText().trim() == "1"
			openPad(if (isDir) "folder" else "zip", uri = uri)
			return
		}
		openPad("pack")
		val opts = ActivityOptions.makeSceneTransitionAnimation(this, icon, "pack_pad")
		startActivity(intent, opts.toBundle())
	}


	private fun openPad(kind: String, uri: Uri? = null, uris: List<Uri> = emptyList()) {
		val intent = Intent(this, MainActivity::class.java).putExtra(EXTRA_KIND, kind)
		if (uri != null) {
			intent.putExtra(EXTRA_URI, uri.toString())
			intent.data = uri
			intent.clipData = ClipData.newRawUri("open", uri)
			intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
		}
		if (uris.isNotEmpty()) {
			val clip = ClipData.newRawUri("open", uris.first())
			uris.drop(1).forEach { clip.addItem(ClipData.Item(it)) }
			intent.clipData = clip
			intent.putStringArrayListExtra(EXTRA_URIS, ArrayList(uris.map { it.toString() }))
			intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
		}
		startActivity(intent)
		overridePendingTransition(android.R.anim.fade_in, android.R.anim.fade_out)
	}

	private fun recover() {
		val projects = ProjectViewModel().listSavedProjects(this)
		if (projects.isEmpty()) {
			count.text = "Nothing to recover yet"
			return
		}
		AlertDialog.Builder(this)
			.setTitle("Recover")
			.setItems(projects.map { it.name }.toTypedArray()) { _, which ->
				startActivity(
					Intent(this, MainActivity::class.java)
						.putExtra(EXTRA_KIND, "recover")
						.putExtra(EXTRA_PATH, projects[which].id),
				)
				overridePendingTransition(android.R.anim.fade_in, android.R.anim.fade_out)
			}
			.setNegativeButton("Cancel", null)
			.show()
	}

	private fun action(label: String, onClick: () -> Unit): TextView {
		val gap = (14 * resources.displayMetrics.density).toInt()
		return TextView(this).apply {
			text = label
			textSize = 15f
			setTextColor(0xFF8EB4D4.toInt())
			setPadding(0, gap / 2, gap, gap / 2)
			setOnClickListener { onClick() }
		}
	}

	private fun thumbFor(zip: File, px: Int): Bitmap {
		val bmp = Bitmap.createBitmap(px, px, Bitmap.Config.ARGB_8888)
		val canvas = Canvas(bmp)
		canvas.drawColor(0xFF101018.toInt())
		val paint = Paint(Paint.ANTI_ALIAS_FLAG)
		val step = px / 8f
		paint.color = 0xFF2C2C3A.toInt()
		for (row in 0 until 8) {
			for (col in 0 until 8) {
				canvas.drawCircle(col * step + step / 2f, row * step + step / 2f, step * 0.16f, paint)
			}
		}
		val text = firstKeyLed(zip) ?: return bmp
		val events = KeyLedReader.parseText(text).filter { it.on && it.x in 0..7 && it.y in 0..7 }
		var last: Pair<Float, Float>? = null
		var lastBucket = Int.MIN_VALUE
		paint.style = Paint.Style.STROKE
		paint.strokeWidth = (step * 0.12f).coerceAtLeast(1.5f)
		paint.color = 0xCCE8EAF0.toInt()
		for (event in events.sortedWith(compareBy({ it.atMs }, { it.x }, { it.y }))) {
			val at = (event.y * step + step / 2f) to (event.x * step + step / 2f)
			val from = last
			if (event.atMs != lastBucket && from != null && from != at) {
				canvas.drawLine(from.first, from.second, at.first, at.second, paint)
			}
			if (event.atMs != lastBucket) last = at
			lastBucket = event.atMs
		}
		paint.style = Paint.Style.FILL
		for (event in events) {
			val argb = event.color ?: LaunchpadColor.ARGB.getOrElse(event.velocity.coerceIn(0, 127)) {
				LaunchpadColor.ARGB[3]
			}.toInt()
			paint.color = if (argb ushr 24 == 0) 0xFF000000.toInt() or (argb and 0x00FFFFFF) else argb
			canvas.drawCircle(event.y * step + step / 2f, event.x * step + step / 2f, step * 0.28f, paint)
		}
		return bmp
	}

	private fun firstKeyLed(zip: File): String? {
		return try {
			ZipInputStream(zip.inputStream()).use { zis ->
				var entry = zis.nextEntry
				while (entry != null) {
					val name = entry.name.replace('\\', '/')
					if (!entry.isDirectory && name.contains("keyled/", ignoreCase = true)) {
						val bytes = readCapped(zis, 64_000)
						if (bytes != null && bytes.isNotEmpty()) return bytes.toString(Charsets.UTF_8)
					}
					zis.closeEntry()
					entry = zis.nextEntry
				}
				null
			}
		} catch (_: Exception) {
			null
		}
	}

	private fun readCapped(input: java.io.InputStream, limit: Int): ByteArray? {
		val buf = ByteArray(8 * 1024)
		val out = java.io.ByteArrayOutputStream()
		var total = 0
		while (total <= limit) {
			val n = input.read(buf)
			if (n < 0) break
			total += n
			if (total > limit) return null
			out.write(buf, 0, n)
		}
		return out.toByteArray()
	}

	companion object {
		const val EXTRA_KIND = "open_kind"
		const val EXTRA_PATH = "open_path"
		const val EXTRA_URI = "open_uri"
		const val EXTRA_URIS = "open_uris"
	}
}
