package com.bobbypfreely.lpbf.lightshow

/** Keyword rules → pattern steps. x on a keyframe is the row from the top, y is the column. */
object PhraseParser {

	data class PrimitiveStep(
		val name: String,
		val params: Map<String, String> = emptyMap(),
	)

	private val COLORS = listOf(
		"red" to 120,
		"orange" to 13,
		"yellow" to 124,
		"green" to 25,
		"cyan" to 37,
		"blue" to 67,
		"purple" to 58,
		"pink" to 53,
		"magenta" to 58,
		"white" to 3,
	)

	fun parse(prompt: String): List<PrimitiveStep> {
		val p = prompt.lowercase()
		val steps = ArrayList<PrimitiveStep>()
		val fallbackDir = directionIn(p)
		val fallbackColor = colorIn(p)

		fun add(name: String, phrase: String) {
			val around = window(p, phrase)
			val dir = directionIn(around) ?: fallbackDir
			val color = colorIn(around) ?: fallbackColor
			val params = LinkedHashMap<String, String>()
			if (dir != null) params["dir"] = dir
			if (color != null) {
				params["color"] = color.second.toString()
				params["colorName"] = color.first
			}
			steps += PrimitiveStep(name, params)
		}

		if (has(p, "explod", "firework", "bloom", "flower", "burst", "radial", "inside out")) {
			add("bloom", firstHit(p, "explod", "firework", "bloom", "flower", "burst", "radial", "inside out"))
		}
		if (has(p, "cascade", "waterfall", "rain", "fall down")) {
			add("cascade", firstHit(p, "cascade", "waterfall", "rain", "fall down"))
		}
		if (has(p, "row wipe", "horizontal", "left to right", "right to left", "streak across")) {
			add("row_wipe", firstHit(p, "row wipe", "horizontal", "left to right", "right to left", "streak across"))
		}
		if (has(p, "column wipe", "col wipe", "vertical", "streak down")) {
			add("col_wipe", firstHit(p, "column wipe", "col wipe", "vertical", "streak down"))
		}
		if (has(p, "fill", "solid", "whole pad", "all pads", "flood")) {
			add("fill", firstHit(p, "fill", "solid", "whole pad", "all pads", "flood"))
		}
		if (has(p, "flash", "blink", "strobe")) {
			add("flash", firstHit(p, "flash", "blink", "strobe"))
		}
		if (has(p, "whip", "snap off", "hard off", "cut off", "blackout")) {
			add("whip_off", firstHit(p, "whip", "snap off", "hard off", "cut off", "blackout"))
		}
		if (has(p, "wheel", "spin", "rotate", "circle")) {
			add("wheel", firstHit(p, "wheel", "spin", "rotate", "circle"))
		}
		if (has(p, "sparkle", "twinkle", "stars")) {
			add("sparkle", firstHit(p, "sparkle", "twinkle", "stars"))
		}

		if (steps.isEmpty()) {
			val params = LinkedHashMap<String, String>()
			if (fallbackColor != null) {
				params["color"] = fallbackColor.second.toString()
				params["colorName"] = fallbackColor.first
			}
			steps += PrimitiveStep("flash", params)
		}
		return steps
	}

	fun colorName(velocity: Int): String? = COLORS.firstOrNull { it.second == velocity }?.first

	private fun has(p: String, vararg phrases: String) = phrases.any { p.contains(it) }

	private fun firstHit(p: String, vararg phrases: String): String =
		phrases.firstOrNull { p.contains(it) } ?: phrases.first()

	private fun window(p: String, phrase: String): String {
		val i = p.indexOf(phrase)
		if (i < 0) return p
		return p.substring((i - 18).coerceAtLeast(0), (i + phrase.length + 18).coerceAtMost(p.length))
	}

	private fun directionIn(p: String): String? = when {
		p.contains("right to left") -> "rtl"
		p.contains("bottom to top") || p.contains("upward") -> "btt"
		p.contains("left to right") -> "ltr"
		p.contains("top to bottom") || p.contains("fall down") -> "ttb"
		else -> null
	}

	private fun colorIn(p: String): Pair<String, Int>? {
		var bestAt = Int.MAX_VALUE
		var best: Pair<String, Int>? = null
		for ((name, velocity) in COLORS) {
			val at = p.indexOf(name)
			if (at >= 0 && at < bestAt) {
				bestAt = at
				best = name to velocity
			}
		}
		return best
	}
}
