package com.bobbypfreely.lpbf.unipack

import com.bobbypfreely.lpbf.marking.ButtonRef
import java.io.BufferedReader
import java.io.File
import java.io.InputStreamReader
import java.util.zip.ZipInputStream

data class UnipackInfo(
	val title: String,
	val producerName: String,
	val buttonX: Int,
	val buttonY: Int,
	val chainCount: Int,
	val squareButton: Boolean,
	val website: String?,
)

/** One keySound line as 0-based ButtonRef (loop/wormhole keep UniPad meaning). */
data class UnipackKeySoundEntry(
	val button: ButtonRef,
	val soundRelativePath: String,
	val loop: Int,
	val wormhole: Int,
)

data class UnipackReadResult(
	val info: UnipackInfo,
	val entries: List<UnipackKeySoundEntry>,
	val soundsDir: File,
	val keyLedDir: File?,
	val autoPlay: List<AutoPlayPress>,
	/** Full UniPad-style element program (on/off/chain/delay). */
	val autoPlayProgram: AutoPlayProgram? = null,
	/** Exact autoPlay file text from the pack. Preserve on export. */
	val autoPlayRaw: String? = null,
	val warnings: List<String>,
)

/** Reads a Unipack folder/zip (info, keySound, keyLED, autoPlay). Soft on missing pieces. */
object UnipackReader {

	fun extractZip(zipFile: File, targetDir: File) {
		targetDir.mkdirs()
		ZipInputStream(zipFile.inputStream()).use { zis ->
			var entry = zis.nextEntry
			while (entry != null) {
				val outFile = File(targetDir, entry.name)
				if (entry.isDirectory) {
					outFile.mkdirs()
				} else {
					outFile.parentFile?.mkdirs()
					outFile.outputStream().use { out -> zis.copyTo(out) }
				}
				zis.closeEntry()
				entry = zis.nextEntry
			}
		}
	}

	fun read(rootFolder: File): UnipackReadResult {
		val actualRoot = resolvePackRoot(rootFolder)

		val warnings = mutableListOf<String>()

		val infoFile = actualRoot.listFiles()?.firstOrNull { it.isFile && it.name.equals("info", ignoreCase = true) }
		val keySoundFile = actualRoot.listFiles()?.firstOrNull { it.isFile && it.name.equals("keySound", ignoreCase = true) }
		var soundsDir = actualRoot.listFiles()?.firstOrNull { it.isDirectory && it.name.equals("sounds", ignoreCase = true) }
		val keyLedDir = actualRoot.listFiles()?.firstOrNull { it.isDirectory && it.name.equals("keyLed", ignoreCase = true) }
		val autoPlayFile = actualRoot.listFiles()?.firstOrNull { it.isFile && it.name.equals("autoPlay", ignoreCase = true) }

		// Missing info → synthesize defaults (do not fail)
		var title = actualRoot.name.takeIf { it.isNotBlank() } ?: "Imported"
		var producerName = "LPBF"
		var buttonX = 8
		var buttonY = 8
		var chainCount = 8
		var squareButton = true
		var website: String? = null

		if (infoFile == null) {
			warnings.add("info: missing — using defaults (8x8, 8 chains, title='${title}')")
		} else {
			BufferedReader(InputStreamReader(infoFile.inputStream())).useLines { lines ->
				lines.forEach { raw ->
					val s = raw.trim()
					if (s.isEmpty()) return@forEach
					val split = s.split("=", limit = 2)
					if (split.size < 2) return@forEach
					val key = split[0].trim()
					val value = split[1].trim()
					when (key) {
						"title" -> title = value
						"producerName" -> producerName = value
						"buttonX" -> buttonX = value.toIntOrNull() ?: buttonX
						"buttonY" -> buttonY = value.toIntOrNull() ?: buttonY
						"chain" -> chainCount = value.toIntOrNull() ?: chainCount
						"squareButton" -> squareButton = value == "true"
						"website" -> website = value
					}
				}
			}
			if (title.isEmpty()) {
				title = actualRoot.name.takeIf { it.isNotBlank() } ?: "Imported"
				warnings.add("info: title empty — used folder name")
			}
			if (producerName.isEmpty()) {
				producerName = "LPBF"
				warnings.add("info: producerName empty — used LPBF")
			}
			if (buttonX == 0 || buttonY == 0) {
				buttonX = if (buttonX == 0) 8 else buttonX
				buttonY = if (buttonY == 0) 8 else buttonY
				warnings.add("info: buttonX/buttonY missing — using 8x8")
			}
			if (chainCount !in 1..24) {
				warnings.add("info: chain count ($chainCount) out of expected 1-24 range — clamping")
				chainCount = chainCount.coerceIn(1, 24).let { if (it == 0) 8 else it }
			}
		}

		// Missing keySound → empty map + warning (do not fail)
		val entries = mutableListOf<UnipackKeySoundEntry>()
		if (keySoundFile == null) {
			warnings.add("keySound: missing — no pad map yet (import sounds folder or fix names later)")
		} else {
			BufferedReader(InputStreamReader(keySoundFile.inputStream())).useLines { lines ->
				lines.forEach { raw ->
					val s = raw.trim()
					if (s.isEmpty()) return@forEach
					val split = s.trim().split("\\s+".toRegex())
					if (split.size < 4) return@forEach
					try {
						// Disk is 1-indexed → ButtonRef is 0-indexed
						val c = split[0].toInt() - 1
						val x = split[1].toInt() - 1   // vertical (row)
						val y = split[2].toInt() - 1   // horizontal (column)
						val soundURL = split[3]
						// Keep Unipad loop semantics exactly (do NOT subtract 1)
						val loop = if (split.size >= 5) split[4].toInt() else 1
						// Wormhole on disk is 1-based chain number; store 0-based, -1 = none
						val wormhole = if (split.size >= 6) {
							val rawWh = split[5].toInt()
							if (rawWh <= 0) -1 else rawWh - 1
						} else {
							-1
						}
						entries.add(
							UnipackKeySoundEntry(
								button = ButtonRef(chain = c, x = x, y = y),
								soundRelativePath = soundURL,
								loop = loop,
								wormhole = wormhole,
							)
						)
					} catch (e: Exception) {
						warnings.add("keySound: [$s] couldn't be parsed (${e.message})")
					}
				}
			}
		}

		// Missing sounds/ → still return a dir so repair/resolve can run; warn
		if (soundsDir == null) {
			soundsDir = File(actualRoot, "sounds").also { it.mkdirs() }
			warnings.add("sounds: folder missing — created empty sounds/ (add files or merge)")
		}

		val autoPlayProgram = try {
			autoPlayFile?.let {
				AutoPlayReader.read(
					it,
					buttonX = buttonX.coerceAtLeast(8),
					buttonY = buttonY.coerceAtLeast(8),
					chainCount = chainCount.coerceIn(1, 24),
				)
			}
		} catch (e: Exception) {
			warnings.add("autoPlay: couldn't be parsed (${e.message}) -- falling back to keySound file order")
			null
		}
		val autoPlay = autoPlayProgram?.presses.orEmpty()
		val autoPlayRaw = autoPlayProgram?.rawText

		return UnipackReadResult(
			info = UnipackInfo(title, producerName, buttonX, buttonY, chainCount, squareButton, website),
			entries = entries,
			soundsDir = soundsDir,
			keyLedDir = keyLedDir,
			autoPlay = autoPlay,
			autoPlayProgram = autoPlayProgram,
			autoPlayRaw = autoPlayRaw,
			warnings = warnings,
		)
	}


	/** Zip often wraps the pack: Alone.zip/Alone/keyLed. Use the folder that has the pack. */
	private fun resolvePackRoot(root: File): File {
		if (hasPackFiles(root)) return root
		val kids = root.listFiles()?.filter { it.isDirectory }.orEmpty()
		kids.firstOrNull { hasPackFiles(it) }?.let { return it }
		// One more level: wrapper/wrapper/pack
		for (kid in kids) {
			kid.listFiles()?.firstOrNull { it.isDirectory && hasPackFiles(it) }?.let { return it }
		}
		return root
	}

	private fun hasPackFiles(dir: File): Boolean {
		val names = dir.listFiles()?.map { it.name.lowercase() } ?: return false
		// Accept partial packs so soft import can synthesize the rest
		return names.contains("info") || names.contains("keysound") ||
			names.contains("sounds") || names.contains("autoplay") || names.contains("keyled")
	}
} 