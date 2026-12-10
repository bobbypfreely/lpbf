package com.bobbypfreely.lpbf.lightshow

import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import com.bobbypfreely.lpbf.unipack.UnipackReader
import java.io.File
import java.io.InputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * Packs live as zip files in Documents/lpbf, where the file manager can see them.
 * On open, each zip is unpacked, read, and the zip is left as the saved copy.
 */
object UnipackLibrary {

	private const val FOLDER = "Documents/lpbf"

	/** Zips a pack into Documents/lpbf. Returns the path shown to the user. */
	fun store(context: Context, extractDir: File, title: String): String? {
		val base = sanitize(title).ifBlank { "pack" }
		val taken = zipNames(context)
		var fileName = "$base.zip"
		var n = 2
		while (fileName.lowercase() in taken) {
			fileName = "${base}_$n.zip"
			n++
		}
		return writeZip(context, fileName, extractDir)
	}

	/** Reads every zip in Documents/lpbf. Returns how many new presets were added. */
	fun importAll(context: Context): Int {
		var added = 0
		val legacy = File(context.applicationContext.getExternalFilesDir(null) ?: context.filesDir, "unipacks")
		val names = zipNames(context).toMutableSet()
		legacy.listFiles()?.filter { it.isDirectory }?.sortedBy { it.name }?.forEach { pack ->
			added += importPack(context, pack, pack.name)
			val base = sanitize(pack.name).ifBlank { "pack" }
			if ("$base.zip".lowercase() !in names) {
				val path = store(context, pack, pack.name)
				if (path != null) names.add("$base.zip".lowercase())
			}
		}
		for (zip in listZips(context)) {
			added += importZip(context, zip)
		}
		return added
	}

	fun importPack(context: Context, packDir: File, label: String = packDir.name): Int {
		val keyLed = findKeyLed(packDir) ?: return 0
		val known = PatternShortcutStore.signatures(context).toMutableSet()
		var added = 0
		val files = keyLed.listFiles()?.filter { it.isFile }?.sortedBy { it.name }.orEmpty()
		for (file in files) {
			if (file.length() <= 0L || file.length() > 512_000L) continue
			val text = try {
				file.readText()
			} catch (_: Exception) {
				continue
			}
			val events = KeyLedReader.parseText(text)
			if (events.isEmpty()) continue
			val sig = signature(events)
			if (!known.add(sig)) continue
			val span = events.maxOf { it.atMs }.coerceAtLeast(1)
			val name = uniqueName(context, "$label ${file.name}")
			val pattern = KeyLedReader.toPattern(name, events, span) ?: continue
			if (PatternShortcutStore.save(context, pattern, sig)) added++
		}
		return added
	}

	private data class NamedZip(val name: String, val open: () -> InputStream?)

	private fun importZip(context: Context, zip: NamedZip): Int {
		val tmp = File(context.cacheDir, "lpbf_lib_${System.nanoTime()}.zip")
		val extract = File(context.cacheDir, "lpbf_lib_${System.nanoTime()}")
		return try {
			zip.open()?.use { input -> tmp.outputStream().use { input.copyTo(it) } } ?: return 0
			if (!tmp.isFile || tmp.length() <= 0L) return 0
			UnipackReader.extractZip(tmp, extract)
			val label = zip.name.removeSuffix(".zip").removeSuffix(".ZIP")
			importPack(context, extract, label)
		} catch (_: Exception) {
			0
		} finally {
			tmp.delete()
			extract.deleteRecursively()
		}
	}

	private fun listZips(context: Context): List<NamedZip> {
		val out = ArrayList<NamedZip>()
		val seen = HashSet<String>()
		if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
			try {
				val resolver = context.contentResolver
				val collection = MediaStore.Files.getContentUri("external")
				val projection = arrayOf(
					MediaStore.MediaColumns._ID,
					MediaStore.MediaColumns.DISPLAY_NAME,
					MediaStore.MediaColumns.RELATIVE_PATH,
				)
				val selection = "${MediaStore.MediaColumns.RELATIVE_PATH} LIKE ? AND ${MediaStore.MediaColumns.DISPLAY_NAME} LIKE ?"
				resolver.query(collection, projection, selection, arrayOf("$FOLDER%", "%.zip"), null)?.use { cursor ->
					val idCol = cursor.getColumnIndexOrThrow(MediaStore.MediaColumns._ID)
					val nameCol = cursor.getColumnIndexOrThrow(MediaStore.MediaColumns.DISPLAY_NAME)
					while (cursor.moveToNext()) {
						val name = cursor.getString(nameCol) ?: continue
						if (!name.endsWith(".zip", ignoreCase = true)) continue
						if (!seen.add(name.lowercase())) continue
						val item = ContentUris.withAppendedId(collection, cursor.getLong(idCol))
						out.add(NamedZip(name) { resolver.openInputStream(item) })
					}
				}
			} catch (_: Exception) {
			}
		}
		val dir = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOCUMENTS), "lpbf")
		dir.listFiles()?.filter { it.isFile && it.name.endsWith(".zip", ignoreCase = true) }?.forEach { file ->
			if (seen.add(file.name.lowercase())) {
				out.add(NamedZip(file.name) { file.inputStream() })
			}
		}
		return out.sortedBy { it.name.lowercase() }
	}

	private fun zipNames(context: Context): Set<String> =
		listZips(context).map { it.name.lowercase() }.toSet()

	private fun writeZip(context: Context, fileName: String, root: File): String? {
		val write: (java.io.OutputStream) -> Unit = { out -> zipDirectory(root, out) }
		if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
			val resolver = context.contentResolver
			val values = ContentValues().apply {
				put(MediaStore.MediaColumns.DISPLAY_NAME, fileName)
				put(MediaStore.MediaColumns.MIME_TYPE, "application/zip")
				put(MediaStore.MediaColumns.RELATIVE_PATH, FOLDER)
			}
			val uri = resolver.insert(MediaStore.Files.getContentUri("external"), values) ?: return null
			resolver.openOutputStream(uri)?.use(write) ?: return null
			return "$FOLDER/$fileName"
		}
		val dir = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOCUMENTS), "lpbf")
		dir.mkdirs()
		val file = File(dir, fileName)
		file.outputStream().use(write)
		return file.absolutePath
	}

	private fun zipDirectory(root: File, out: java.io.OutputStream) {
		ZipOutputStream(out).use { zip ->
			root.walkTopDown().filter { it.isFile }.forEach { file ->
				val name = file.relativeTo(root).invariantSeparatorsPath
				if (name.isBlank()) return@forEach
				zip.putNextEntry(ZipEntry(name))
				file.inputStream().use { it.copyTo(zip) }
				zip.closeEntry()
			}
		}
	}

	private fun findKeyLed(root: File): File? {
		return root.walkTopDown().maxDepth(4).firstOrNull { dir ->
			dir.isDirectory && dir.name.equals("keyLed", ignoreCase = true)
		}
	}

	fun signature(events: List<KeyLedReader.TimedEvent>): String =
		events.joinToString(";") { e ->
			"${e.atMs},${e.x},${e.y},${if (e.on) 1 else 0},${e.velocity}"
		}

	private fun uniqueName(context: Context, raw: String): String {
		var name = sanitize(raw).ifBlank { "light" }.take(40)
		val folder = PatternShortcutStore.dir(context)
		if (!File(folder, "$name.json").exists()) return name
		var n = 2
		while (File(folder, "${name}_$n.json").exists()) n++
		return "${name}_$n".take(48)
	}

	private fun sanitize(name: String): String =
		name.trim()
			.replace(Regex("[^A-Za-z0-9_\\- ]"), "")
			.replace(' ', '_')
			.take(48)
}
