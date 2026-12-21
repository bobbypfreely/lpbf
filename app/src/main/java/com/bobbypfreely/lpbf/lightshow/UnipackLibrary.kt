package com.bobbypfreely.lpbf.lightshow

import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.documentfile.provider.DocumentFile
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import java.io.File
import java.io.InputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

/**
 * Library lives in Documents/lpbf/packs (full Unipack zips).
 * Drop boxes under Documents/lpbf/import/{zips,unzipped,precuts}.
 * Lights extraction is optional — packs are always stored even if keyLED is missing.
 * Listing uses MediaStore on Android 10+ so user-dropped files are visible.
 */
object UnipackLibrary {

	private const val NOTE = "drop packs here.txt"

	
	private const val PREF = "lpbf_library"
	private const val KEY_TREE = "tree_uri"

	fun treeUri(context: Context): Uri? {
		val s = context.getSharedPreferences(PREF, Context.MODE_PRIVATE).getString(KEY_TREE, null) ?: return null
		return try { Uri.parse(s) } catch (_: Exception) { null }
	}

	fun grantTree(context: Context, uri: Uri) {
		val flags = Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
		try {
			context.contentResolver.takePersistableUriPermission(uri, flags)
		} catch (_: Exception) {}
		context.getSharedPreferences(PREF, Context.MODE_PRIVATE).edit().putString(KEY_TREE, uri.toString()).apply()
	}

	fun hasGrant(context: Context): Boolean = treeUri(context) != null

	fun docsRoot(): File =
		File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOCUMENTS), "lpbf")

	fun packsDir(): File = File(docsRoot(), "packs")

	/** Visible items in a folder. Prefers MediaStore on Q+ so user-placed files appear. */
	fun listVisible(context: Context, relative: String): List<File> {
		// One folder the user can see: Documents/lpbf. Use it when the OS lets us.
		val dir = File(docsRoot(), relative.removePrefix("Documents/lpbf/").removePrefix("/"))
		dir.mkdirs()
		val direct = dir.listFiles()?.filter { it.name != NOTE && !it.name.startsWith(".") }.orEmpty()
		if (direct.isNotEmpty()) return direct.sortedBy { it.name.lowercase() }

		// Fall back to the grant only if the direct folder is empty (scoped storage hid it).
		val saf = listFromSaf(context, relative)
		if (saf.isNotEmpty()) return saf

		val dir = File(docsRoot(), relative.removePrefix("Documents/lpbf/").removePrefix("/"))
		dir.mkdirs()
		val seen = LinkedHashSet<String>()
		val out = ArrayList<File>()

		// MediaStore first on Q+
		if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
			try {
				val resolver = context.contentResolver
				val collection = MediaStore.Files.getContentUri("external")
				val projection = arrayOf(
					MediaStore.MediaColumns._ID,
					MediaStore.MediaColumns.DISPLAY_NAME,
					MediaStore.MediaColumns.RELATIVE_PATH
				)
				val selection = "${MediaStore.MediaColumns.RELATIVE_PATH} LIKE ?"
				val args = arrayOf("${relative.trimEnd('/')}%")
				resolver.query(collection, projection, selection, args, null)?.use { cursor ->
					val nameCol = cursor.getColumnIndexOrThrow(MediaStore.MediaColumns.DISPLAY_NAME)
					val pathCol = cursor.getColumnIndex(MediaStore.MediaColumns.RELATIVE_PATH)
					while (cursor.moveToNext()) {
						val name = cursor.getString(nameCol) ?: continue
						if (name == NOTE || name.startsWith(".")) continue
						val rel = if (pathCol >= 0) cursor.getString(pathCol) ?: "" else ""
						if (!rel.lowercase().startsWith(relative.lowercase())) continue
						if (seen.add(name.lowercase())) {
							// Represent as a File under the expected directory so callers stay simple
							out.add(File(dir, name))
						}
					}
				}
			} catch (_: Exception) {
			}
		}

		// Always merge direct File listing (for files the app created itself)
		dir.listFiles()?.forEach { f ->
			if (f.name == NOTE || f.name.startsWith(".")) return@forEach
			if (seen.add(f.name.lowercase())) out.add(f)
		}

		return out.sortedBy { it.name.lowercase() }
	}

	
	
	private fun findChild(dir: DocumentFile, name: String): DocumentFile? {
		return dir.listFiles().firstOrNull { it.name.equals(name, ignoreCase = true) }
	}

	private fun listFromSaf(context: Context, relative: String): List<File> {
		val uri = treeUri(context) ?: return emptyList()
		val root = DocumentFile.fromTreeUri(context, uri) ?: return emptyList()
		// relative is like "Documents/lpbf/packs" or "Documents/lpbf/import/zips"
		val want = relative.removePrefix("Documents/lpbf/").removePrefix("/").trim('/')
		val parts = if (want.isEmpty()) emptyList() else want.split('/')
		// Walk down, case-insensitive. If the user granted the exact subfolder, parts may be empty relative to root.
		var dir = root
		var i = 0
		while (i < parts.size) {
			val part = parts[i]
			val next = findChild(dir, part)
			if (next == null || !next.isDirectory) {
				// User may have granted the exact target folder already.
				if (parts.lastOrNull()?.equals(dir.name, ignoreCase = true) == true) break
				return emptyList()
			}
			dir = next
			i++
		}
		val out = ArrayList<File>()
		dir.listFiles().forEach { doc ->
			if (doc.name == null || doc.name == NOTE || doc.name!!.startsWith(".")) return@forEach
			// Represent as a File under cache so callers that only need name still work;
			// real open path is resolved via the URI when needed.
			val name = doc.name!!
			val fake = File(context.cacheDir, "saf_$name")
			// stash the uri and whether it is a folder so open can copy the real tree
			try {
				File(fake.parentFile, fake.name + ".uri").writeText(doc.uri.toString())
				File(fake.parentFile, fake.name + ".dir").writeText(if (doc.isDirectory) "1" else "0")
			} catch (_: Exception) {}
			out.add(fake)
		}
		return out.sortedBy { it.name.lowercase() }
	}

	fun packZips(context: Context): List<File> = listVisible(context, "Documents/lpbf/packs")

	/** Zips a pack into Documents/lpbf/packs. */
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

	fun importAll(context: Context): Int {
		ensureAllFolders(context)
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
		var added = 0
		added += sweepFolder(context, "Documents/lpbf/import/zips") { takeZip(context, it) }
		added += sweepFolder(context, "Documents/lpbf/import/unzipped") {
			if (it.isDirectory) takeFolder(context, it, it.name) else 0
		}
		added += sweepFolder(context, "Documents/lpbf/import/precuts") { takePrecut(context, it) }
		return added
	}

	private fun sweepFolder(context: Context, relative: String, handler: (File) -> Int): Int {
		var added = 0
		listVisible(context, relative).forEach { child ->
			added += handler(child)
		}
		return added
	}

	private fun takeZip(context: Context, file: File): Int {
		val lights = try { lightsInZip(file) } catch (_: Exception) { emptyList() }
		val label = file.name.removeSuffix(".zip").removeSuffix(".ZIP")
		val added = if (lights.isNotEmpty()) importTexts(context, label, lights).second else 0
		if (moveToPacks(file)) return added
		reject(file, "Could not move zip into packs/")
		return 0
	}

	private fun takeFolder(context: Context, dir: File, label: String): Int {
		fixSoundExtensions(dir)
		val lights = lightsIn(dir)
		val added = if (lights.isNotEmpty()) importTexts(context, label, lights).second else 0
		val zipped = store(context, dir, label)
		if (zipped != null) {
			dir.deleteRecursively()
			return added
		}
		reject(dir, "Could not zip folder into packs/")
		return 0
	}

	private fun takePrecut(context: Context, file: File): Int {
		return if (file.isDirectory) takeFolder(context, file, file.name) else takeZip(context, file)
	}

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

	private fun moveToPacks(file: File): Boolean {
		val dest = uniqueFile(packsDir(), file.name)
		dest.parentFile?.mkdirs()
		if (file.renameTo(dest)) return true
		return try {
			file.copyTo(dest, overwrite = false)
			file.delete()
			true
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
		} catch (_: Exception) {}
		try { File(folder, "why.txt").writeText(reason.trim() + "\n") } catch (_: Exception) {}
	}

	private fun ensureAllFolders(context: Context) {
		listOf("packs", "import/zips", "import/unzipped", "import/precuts", "not-imported").forEach {
			File(docsRoot(), it).mkdirs()
		}
	}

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
		} catch (_: Exception) { 0 } finally { tmp.delete() }
	}

	private fun listZips(context: Context): List<NamedZip> {
		return listVisible(context, "Documents/lpbf/packs")
			.filter { it.isFile && it.name.endsWith(".zip", ignoreCase = true) }
			.map { NamedZip(it.name) { it.inputStream() } }
	}

	private fun zipNames(context: Context): Set<String> =
		listZips(context).map { it.name.lowercase() }.toSet()

	private fun writeZip(context: Context, fileName: String, root: File): String? {
		val packs = packsDir()
		packs.mkdirs()
		val file = File(packs, fileName)
		file.outputStream().use { zipDirectory(root, it) }
		return file.absolutePath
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

	private fun lightsIn(root: File): List<Pair<String, String>> {
		val out = ArrayList<Pair<String, String>>()
		val keyLed = findKeyLed(root)
		val files = if (keyLed != null) {
			keyLed.listFiles()?.filter { it.isFile }.orEmpty()
		} else {
			root.walkTopDown().maxDepth(4).filter { file ->
				file.isFile && file.length() in 1..64_000 &&
					!file.path.contains("${File.separator}sounds${File.separator}", ignoreCase = true) &&
					file.name != NOTE && file.name != "why.txt"
			}.toList()
		}
		for (file in files.sortedBy { it.name.lowercase() }) {
			if (file.length() <= 0L || file.length() > 512_000L) continue
			val text = try { file.readText() } catch (_: Exception) { continue }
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

	private fun findKeyLed(root: File): File? =
		root.walkTopDown().maxDepth(4).firstOrNull { it.isDirectory && it.name.equals("keyLed", ignoreCase = true) }

	private fun looksLikeKeyLed(text: String): Boolean {
		val first = text.lineSequence().map { it.trim() }.firstOrNull { it.isNotEmpty() } ?: return false
		val word = first.substringBefore(' ').lowercase()
		return word == "o" || word == "on" || word == "f" || word == "off" || word == "d" || word == "delay" || word == "c"
	}

	private fun fixSoundExtensions(root: File) {
		val sounds = root.walkTopDown().maxDepth(3).firstOrNull { it.isDirectory && it.name.equals("sounds", ignoreCase = true) } ?: return
		sounds.walkTopDown().filter { it.isFile }.forEach { file ->
			if (file.extension.isNotEmpty()) return@forEach
			val ext = sniffAudio(file) ?: return@forEach
			val dest = File(file.parentFile, file.name + "." + ext)
			if (!dest.exists()) file.renameTo(dest)
		}
	}

	private fun sniffAudio(file: File): String? {
		val header = ByteArray(12)
		val n = try { file.inputStream().use { it.read(header) } } catch (_: Exception) { return null }
		if (n < 4) return null
		if (n >= 12 && header[0] == 'R'.code.toByte() && header[1] == 'I'.code.toByte() && header[8] == 'W'.code.toByte() && header[9] == 'A'.code.toByte()) return "wav"
		if (header[0] == 'I'.code.toByte() && header[1] == 'D'.code.toByte() && header[2] == '3'.code.toByte()) return "mp3"
		if (header[0] == 0xFF.toByte() && (header[1].toInt() and 0xE0) == 0xE0) return "mp3"
		return null
	}

	fun signature(events: List<KeyLedReader.TimedEvent>): String =
		events.joinToString(";") { e -> "${e.atMs},${e.x},${e.y},${if (e.on) 1 else 0},${e.velocity}" }

	private fun uniqueName(context: Context, raw: String): String {
		var name = sanitize(raw).ifBlank { "light" }.take(40)
		val folder = PatternShortcutStore.dir(context)
		if (!File(folder, "$name.json").exists()) return name
		var n = 2
		while (File(folder, "${name}_$n.json").exists()) n++
		return "${name}_$n".take(48)
	}

	private fun sanitize(name: String): String =
		name.trim().replace(Regex("[^A-Za-z0-9_\\- .]"), "").replace(' ', '_').take(48)
}
