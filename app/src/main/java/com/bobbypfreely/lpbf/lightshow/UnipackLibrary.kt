package com.bobbypfreely.lpbf.lightshow

import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import java.io.File
import java.io.InputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

/**
 * Packs live as zip files in Documents/lpbf.
 * Documents/lpbf/import is the drop box: zips or unzipped packs.
 * On open, lights that can be read are saved. The rest move to not-imported with a why.txt.
 */
object UnipackLibrary {

	private const val FOLDER = "Documents/lpbf"
	private const val IMPORT = "Documents/lpbf/import"
	private const val NOTE = "drop packs here.txt"

	fun packZips(): List<File> =
		docsRoot().listFiles()
			?.filter { it.isFile && it.name.endsWith(".zip", ignoreCase = true) }
			?.sortedBy { it.name.lowercase() }
			.orEmpty()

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

	/** Reads saved zips, then empties the import drop box. Returns how many new presets were added. */
	fun importAll(context: Context): Int {
		ensureDropFolders(context)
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
		added += sweepImport(context)
		return added
	}

	fun importPack(context: Context, packDir: File, label: String = packDir.name): Int {
		return importTexts(context, label, lightsIn(packDir)).second
	}

	private fun sweepImport(context: Context): Int {
		val importDir = File(docsRoot(), "import")
		importDir.mkdirs()
		var added = 0
		val children = importDir.listFiles()
			?.filter { it.name != NOTE && !it.name.startsWith(".") }
			?.sortedBy { it.name.lowercase() }
			.orEmpty()
		for (child in children) {
			added += takeDrop(context, child)
		}
		return added
	}

	private fun takeDrop(context: Context, file: File): Int {
		return try {
			when {
				file.isDirectory -> takeFolder(context, file, file.name)
				file.name.endsWith(".zip", ignoreCase = true) -> takeZip(context, file)
				else -> takeLooseFile(context, file)
			}
		} catch (e: Exception) {
			reject(file, "Could not read this. ${e.message ?: e.javaClass.simpleName}")
			0
		}
	}

	private fun takeZip(context: Context, file: File): Int {
		val lights = try {
			lightsInZip(file)
		} catch (e: Exception) {
			reject(file, "Could not unzip this file. ${e.message ?: "It is not a zip."}")
			return 0
		}
		if (lights.isEmpty()) {
			val inners = innerZips(file)
			if (inners.isNotEmpty()) {
				var nested = 0
				for (inner in inners) {
					nested += takeZip(context, inner)
					inner.delete()
				}
				file.delete()
				return nested
			}
			reject(file, "No keyLED lights were in this zip.")
			return 0
		}
		val label = file.name.removeSuffix(".zip").removeSuffix(".ZIP")
		val (parsed, added) = importTexts(context, label, lights)
		if (parsed == 0) {
			reject(file, "The keyLED files were there but none of them could be read.")
			return 0
		}
		if (!moveToLibrary(file)) {
			reject(file, "The lights were saved, but the zip could not be moved out of import.")
		}
		return added
	}

	private fun takeFolder(context: Context, dir: File, label: String): Int {
		fixSoundExtensions(dir)
		val lights = lightsIn(dir)
		if (lights.isEmpty()) {
			reject(dir, "No keyLED lights were in this folder.")
			return 0
		}
		val (parsed, added) = importTexts(context, label, lights)
		if (parsed == 0) {
			reject(dir, "The keyLED files were there but none of them could be read.")
			return 0
		}
		val zipped = store(context, dir, label)
		if (zipped != null) dir.deleteRecursively()
		else reject(dir, "The lights were saved, but the folder could not be zipped into Documents/lpbf.")
		return added
	}

	private fun takeLooseFile(context: Context, file: File): Int {
		val text = try {
			file.readText()
		} catch (_: Exception) {
			reject(file, "This is not a zip or a pack folder, and it could not be read as text.")
			return 0
		}
		if (!looksLikeKeyLed(text)) {
			reject(file, "This is not a zip or a pack folder.")
			return 0
		}
		val (parsed, added) = importTexts(context, file.nameWithoutExtension, listOf(file.name to text))
		if (parsed == 0) {
			reject(file, "This looked like a keyLED but it could not be read.")
			return 0
		}
		file.delete()
		return added
	}

	/** @return parsed count, then how many of those were new. */
	private fun importTexts(context: Context, label: String, texts: List<Pair<String, String>>): Pair<Int, Int> {
		val known = PatternShortcutStore.signatures(context).toMutableSet()
		var parsed = 0
		var added = 0
		for ((fileName, text) in texts) {
			val events = KeyLedReader.parseText(text)
			if (events.isEmpty()) continue
			parsed++
			val sig = signature(events)
			if (!known.add(sig)) continue
			val span = events.maxOf { it.atMs }.coerceAtLeast(1)
			val name = uniqueName(context, "$label $fileName")
			val pattern = KeyLedReader.toPattern(name, events, span) ?: continue
			if (PatternShortcutStore.save(context, pattern, sig)) added++
		}
		return parsed to added
	}

	private fun lightsIn(root: File): List<Pair<String, String>> {
		val out = ArrayList<Pair<String, String>>()
		val keyLed = findKeyLed(root)
		val files = if (keyLed != null) {
			keyLed.listFiles()?.filter { it.isFile }.orEmpty()
		} else {
			root.walkTopDown().maxDepth(4).filter { file ->
				file.isFile &&
					file.length() in 1..64_000 &&
					!file.path.contains("${File.separator}sounds${File.separator}", ignoreCase = true) &&
					file.name != NOTE &&
					file.name != "why.txt"
			}.toList()
		}
		for (file in files.sortedBy { it.name.lowercase() }) {
			if (file.length() <= 0L || file.length() > 512_000L) continue
			val text = try {
				file.readText()
			} catch (_: Exception) {
				continue
			}
			if (keyLed == null && !looksLikeKeyLed(text)) continue
			out.add(file.name to text)
		}
		return out
	}

	private fun lightsInZip(zipFile: File): List<Pair<String, String>> {
		val out = ArrayList<Pair<String, String>>()
		ZipInputStream(zipFile.inputStream()).use { zis ->
			var entry = zis.nextEntry
			while (entry != null) {
				val name = entry.name.replace('\\', '/')
				val base = name.substringAfterLast('/')
				val inKeyLed = name.contains("keyled/", ignoreCase = true)
				val inSounds = name.contains("/sounds/", ignoreCase = true)
				if (!entry.isDirectory && base.isNotBlank() && !base.startsWith(".") && !inSounds) {
					val cap = if (inKeyLed) 512_000 else 64_000
					val bytes = readCapped(zis, cap)
					if (bytes != null) {
						val text = bytes.toString(Charsets.UTF_8)
						if (inKeyLed || looksLikeKeyLed(text)) out.add(base to text)
					}
				}
				zis.closeEntry()
				entry = zis.nextEntry
			}
		}
		return out
	}

	private fun readCapped(input: InputStream, limit: Int): ByteArray? {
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

	/** A zip that only holds other zips is opened one level and each inner zip is imported. */
	private fun innerZips(zipFile: File): List<File> {
		val out = ArrayList<File>()
		ZipInputStream(zipFile.inputStream()).use { zis ->
			var entry = zis.nextEntry
			while (entry != null) {
				val name = entry.name.replace('\\', '/').substringAfterLast('/')
				if (!entry.isDirectory && name.endsWith(".zip", ignoreCase = true) && !name.startsWith(".")) {
					val dest = File(zipFile.parentFile, ".inner_${System.nanoTime()}_$name")
					dest.outputStream().use { zis.copyTo(it) }
					out.add(dest)
				}
				zis.closeEntry()
				entry = zis.nextEntry
			}
		}
		return out
	}

	private fun fixSoundExtensions(root: File) {
		val sounds = root.walkTopDown().maxDepth(3).firstOrNull { dir ->
			dir.isDirectory && dir.name.equals("sounds", ignoreCase = true)
		} ?: return
		sounds.walkTopDown().filter { it.isFile }.forEach { file ->
			if (file.extension.isNotEmpty()) return@forEach
			val ext = sniffAudio(file) ?: return@forEach
			val dest = File(file.parentFile, file.name + "." + ext)
			if (!dest.exists()) file.renameTo(dest)
		}
	}

	private fun sniffAudio(file: File): String? {
		val header = ByteArray(12)
		val n = try {
			file.inputStream().use { it.read(header) }
		} catch (_: Exception) {
			return null
		}
		if (n < 4) return null
		if (n >= 12 && header[0] == 'R'.code.toByte() && header[1] == 'I'.code.toByte() &&
			header[8] == 'W'.code.toByte() && header[9] == 'A'.code.toByte()
		) return "wav"
		if (header[0] == 'I'.code.toByte() && header[1] == 'D'.code.toByte() && header[2] == '3'.code.toByte()) return "mp3"
		if (header[0] == 0xFF.toByte() && (header[1].toInt() and 0xE0) == 0xE0) return "mp3"
		return null
	}

	private fun looksLikeKeyLed(text: String): Boolean {
		val first = text.lineSequence().map { it.trim() }.firstOrNull { it.isNotEmpty() } ?: return false
		val word = first.substringBefore(' ').lowercase()
		return word == "o" || word == "on" || word == "f" || word == "off" || word == "d" || word == "delay" || word == "c"
	}

	private fun moveToLibrary(file: File): Boolean {
		val dest = uniqueFile(docsRoot(), file.name)
		dest.parentFile?.mkdirs()
		if (file.renameTo(dest)) return true
		return try {
			file.copyTo(dest, overwrite = false)
			file.delete()
		} catch (_: Exception) {
			false
		}
	}

	private fun reject(file: File, reason: String) {
		val folder = uniqueFile(File(docsRoot(), "not-imported"), sanitize(file.name).ifBlank { "pack" })
		folder.mkdirs()
		try {
			if (file.isDirectory) {
				file.copyRecursively(folder, overwrite = true)
				file.deleteRecursively()
			} else {
				val dest = File(folder, file.name)
				if (!file.renameTo(dest)) {
					file.copyTo(dest, overwrite = true)
					file.delete()
				}
			}
		} catch (_: Exception) {
		}
		try {
			File(folder, "why.txt").writeText(reason.trim() + "\n")
		} catch (_: Exception) {
		}
	}

	private fun ensureDropFolders(context: Context) {
		val importDir = File(docsRoot(), "import")
		val rejected = File(docsRoot(), "not-imported")
		importDir.mkdirs()
		rejected.mkdirs()
		val note = File(importDir, NOTE)
		if (note.exists()) return
		val text = "Drop Unipack zips or unzipped packs in this folder. Open LPBF and the lights are saved. Anything that cannot be read is moved to not-imported with a why.txt.\n"
		try {
			note.writeText(text)
		} catch (_: Exception) {
			writeText(context, IMPORT, NOTE, text)
		}
	}

	private fun docsRoot(): File =
		File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOCUMENTS), "lpbf")

	private fun uniqueFile(dir: File, name: String): File {
		dir.mkdirs()
		var dest = File(dir, name)
		if (!dest.exists()) return dest
		val stem = name.substringBeforeLast('.', name)
		val ext = name.substringAfterLast('.', "")
		val suffix = if (name.contains('.') && ext != name) ".$ext" else ""
		var n = 2
		while (dest.exists()) {
			dest = File(dir, "${stem}_$n$suffix")
			n++
		}
		return dest
	}

	private data class NamedZip(val name: String, val open: () -> InputStream?)

	private fun importZip(context: Context, zip: NamedZip): Int {
		val tmp = File(context.cacheDir, "lpbf_lib_${System.nanoTime()}.zip")
		return try {
			zip.open()?.use { input -> tmp.outputStream().use { input.copyTo(it) } } ?: return 0
			if (!tmp.isFile || tmp.length() <= 0L) return 0
			val label = zip.name.removeSuffix(".zip").removeSuffix(".ZIP")
			importTexts(context, label, lightsInZip(tmp)).second
		} catch (_: Exception) {
			0
		} finally {
			tmp.delete()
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
					val pathCol = cursor.getColumnIndex(MediaStore.MediaColumns.RELATIVE_PATH)
					while (cursor.moveToNext()) {
						val relative = if (pathCol >= 0) cursor.getString(pathCol) else ""
						if (!isLibraryRoot(relative)) continue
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
		docsRoot().listFiles()?.filter { it.isFile && it.name.endsWith(".zip", ignoreCase = true) }?.forEach { file ->
			if (seen.add(file.name.lowercase())) {
				out.add(NamedZip(file.name) { file.inputStream() })
			}
		}
		return out.sortedBy { it.name.lowercase() }
	}

	private fun isLibraryRoot(relative: String?): Boolean {
		val path = relative?.trim()?.trimEnd('/')?.lowercase() ?: return false
		return path == "documents/lpbf"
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
		val dir = docsRoot()
		dir.mkdirs()
		val file = File(dir, fileName)
		file.outputStream().use(write)
		return file.absolutePath
	}

	private fun writeText(context: Context, relative: String, fileName: String, text: String) {
		if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return
		try {
			val values = ContentValues().apply {
				put(MediaStore.MediaColumns.DISPLAY_NAME, fileName)
				put(MediaStore.MediaColumns.MIME_TYPE, "text/plain")
				put(MediaStore.MediaColumns.RELATIVE_PATH, relative)
			}
			val uri = context.contentResolver.insert(MediaStore.Files.getContentUri("external"), values) ?: return
			context.contentResolver.openOutputStream(uri)?.use { it.write(text.toByteArray()) }
		} catch (_: Exception) {
		}
	}

	private fun zipDirectory(root: File, out: java.io.OutputStream) {
		ZipOutputStream(out).use { zip ->
			root.walkTopDown().filter { it.isFile }.forEach { file ->
				val name = file.relativeTo(root).invariantSeparatorsPath
				if (name.isBlank() || name == NOTE) return@forEach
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
			.replace(Regex("[^A-Za-z0-9_\\- .]"), "")
			.replace(' ', '_')
			.take(48)
}
