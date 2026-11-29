package com.bobbypfreely.lpbf.lightshow

import android.content.Context

/** Pattern generator from a short description. */
object LightsBot {

	data class Result(
		val pattern: Pattern,
		val status: String,
		val primitivesUsed: List<String>,
	)

	/** Main entry. Returns null only if the prompt is empty. */
	fun run(
		prompt: String,
		gridWidth: Int = 8,
		gridHeight: Int = 8,
		context: Context? = null,
	): Result? {
		val clean = prompt.trim()
		if (clean.isEmpty()) return null

		if (context != null) {
			val note = BotNoteStore.match(context, clean)
			if (note != null) {
				return Result(
					pattern = note.pattern,
					status = "Note: ${note.name}",
					primitivesUsed = listOf("note:${note.name}"),
				)
			}
		}

		val plan = PhraseParser.parse(clean)
		val pieces = plan.map { step ->
			step to PrimitiveCodegen.generate(step, gridWidth, gridHeight)
		}.filter { it.second.keyframes.isNotEmpty() }

		if (pieces.isEmpty()) {
			val fallback = BuiltInPatterns.flash(gridWidth, gridHeight)
			return Result(fallback, "No match, used flash", listOf("flash"))
		}

		val keyframes = ArrayList<Keyframe>()
		val slice = 1f / pieces.size
		pieces.forEachIndexed { index, (_, piece) ->
			val start = index * slice
			for (k in piece.keyframes) {
				keyframes += k.copy(t = (start + k.t * slice).coerceIn(0f, 1f))
			}
		}
		keyframes.sortBy { it.t }

		val used = pieces.map { it.first.name }
		val color = pieces.firstNotNullOfOrNull { it.first.params["colorName"] }
		val names = used.joinToString(" + ")
		val status = if (color != null) "$color $names" else names
		val guessed = plan.size == 1 && plan[0].name == "flash" &&
			!clean.lowercase().let { it.contains("flash") || it.contains("blink") || it.contains("strobe") }
		return Result(
			pattern = Pattern(used.joinToString("_"), keyframes),
			status = if (guessed) "No match, used flash" else "Pattern: $status",
			primitivesUsed = used,
		)
	}
}
