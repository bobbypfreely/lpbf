package com.bobbypfreely.lpbf.lightshow

import android.content.Context
import java.io.File

/**
 * Packs the app keeps for itself.
 * On open, every keyLED under this folder becomes a preset unless that
 * exact light is already stored.
 */
object UnipackLibrary {

	fun dir(context: Context): File =
		File(context.applicationContext.getExternalFilesDir(null) ?: context.filesDir, "unipacks")
			.also { it.mkdirs() }

	/** Copies an imported pack into the library. Does not delete the user's original file. */
	fun store(context: Context, extractDir: File, title: String): File {
		val root = dir(context)
		val base = sanitize(title).ifBlank { "pack" }
		var dest = File(root, base)
		var n = 2
		while (dest.exists()) {
			dest = File(root, "${base}_$n")
			n++
		}
		extractDir.copyRecursively(dest, overwrite = false)
		return dest
	}

	/** Reads every stored pack. Returns how many new presets were added. */
	fun importAll(context: Context): Int {
		val root = dir(context)
		val packs = root.listFiles()?.filter { it.isDirectory }.orEmpty()
		var added = 0
		for (pack in packs) added += importPack(context, pack)
		return added
	}

	fun importPack(context: Context, packDir: File): Int {
		val keyLed = findKeyLed(packDir) ?: return 0
		val known = PatternShortcutStore.signatures(context).toMutableSet()
		var added = 0
		val files = keyLed.listFiles()?.filter { it.isFile }.orEmpty()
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
			val name = uniqueName(context, "${packDir.name} ${file.name}")
			val pattern = KeyLedReader.toPattern(name, events, span) ?: continue
			if (PatternShortcutStore.save(context, pattern, sig)) added++
		}
		return added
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
