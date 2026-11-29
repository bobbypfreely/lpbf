package com.bobbypfreely.lpbf.lightshow

import kotlin.math.hypot

/**
 * Turns a [PhraseParser.PrimitiveStep] into a normalized-time Pattern (t in 0..1).
 * Keyframe x is the row from the top. Keyframe y is the column from the left.
 */
object PrimitiveCodegen {

	fun generate(
		step: PhraseParser.PrimitiveStep,
		gridWidth: Int = 8,
		gridHeight: Int = 8,
	): Pattern {
		val cols = gridWidth.coerceAtLeast(1)
		val rows = gridHeight.coerceAtLeast(1)
		return when (step.name) {
			"bloom" -> bloom(cols, rows, step.params)
			"cascade" -> cascade(cols, rows, step.params)
			"row_wipe" -> rowWipe(cols, rows, step.params)
			"col_wipe" -> colWipe(cols, rows, step.params)
			"fill" -> fill(cols, rows, step.params)
			"flash" -> flash(cols, rows, step.params)
			"whip_off" -> whipOff(cols, rows, step.params)
			"wheel" -> wheel(cols, rows, step.params)
			"sparkle" -> sparkle(cols, rows, step.params)
			else -> flash(cols, rows, step.params)
		}
	}

	private fun vel(params: Map<String, String>, fallback: Int): Int =
		params["color"]?.toIntOrNull()?.takeIf { it in 1..127 } ?: fallback

	private fun rowsOf(n: Int, params: Map<String, String>): IntProgression =
		if (params["dir"] == "btt") (n - 1) downTo 0 else 0 until n

	private fun colsOf(n: Int, params: Map<String, String>): IntProgression =
		if (params["dir"] == "rtl") (n - 1) downTo 0 else 0 until n

	private fun bloom(cols: Int, rows: Int, params: Map<String, String>): Pattern {
		val cx = (cols - 1) / 2f
		val cy = (rows - 1) / 2f
		val maxR = hypot(cx.toDouble(), cy.toDouble()).toFloat().coerceAtLeast(1f)
		val rings = 4
		val kf = ArrayList<Keyframe>()
		val base = vel(params, 120)
		for (ring in 0..rings) {
			val tOn = ring.toFloat() / (rings + 1) * 0.7f
			val tOff = (tOn + 0.22f).coerceAtMost(0.95f)
			val v = if (params["color"] != null) base else (base - ring * 12).coerceIn(40, 127)
			for (col in 0 until cols) for (row in 0 until rows) {
				val d = hypot((col - cx).toDouble(), (row - cy).toDouble()).toFloat()
				val target = ring * maxR / rings
				if (d >= target - 0.7f && d <= target + 0.7f) {
					kf += Keyframe(tOn, row, col, true, v)
					kf += Keyframe(tOff, row, col, false)
				}
			}
		}
		return Pattern("bloom", kf)
	}

	private fun cascade(cols: Int, rows: Int, params: Map<String, String>): Pattern {
		val kf = ArrayList<Keyframe>()
		val order = rowsOf(rows, params).toList()
		order.forEachIndexed { i, row ->
			val tOn = i.toFloat() / rows * 0.75f
			val tOff = (tOn + 0.18f).coerceAtMost(0.95f)
			val v = vel(params, (115 - i * 6).coerceIn(40, 127))
			for (col in 0 until cols) {
				kf += Keyframe(tOn, row, col, true, v)
				kf += Keyframe(tOff, row, col, false)
			}
		}
		return Pattern("cascade", kf)
	}

	private fun rowWipe(cols: Int, rows: Int, params: Map<String, String>): Pattern {
		val kf = ArrayList<Keyframe>()
		val order = colsOf(cols, params).toList()
		val v = vel(params, 110)
		order.forEachIndexed { i, col ->
			val tOn = i.toFloat() / cols * 0.7f
			val tOff = (tOn + 0.2f).coerceAtMost(0.95f)
			for (row in 0 until rows) {
				kf += Keyframe(tOn, row, col, true, v)
				kf += Keyframe(tOff, row, col, false)
			}
		}
		return Pattern("row_wipe", kf)
	}

	private fun colWipe(cols: Int, rows: Int, params: Map<String, String>): Pattern {
		val kf = ArrayList<Keyframe>()
		val order = rowsOf(rows, params).toList()
		val v = vel(params, 110)
		order.forEachIndexed { i, row ->
			val tOn = i.toFloat() / rows * 0.7f
			val tOff = (tOn + 0.2f).coerceAtMost(0.95f)
			for (col in 0 until cols) {
				kf += Keyframe(tOn, row, col, true, v)
				kf += Keyframe(tOff, row, col, false)
			}
		}
		return Pattern("col_wipe", kf)
	}

	private fun fill(cols: Int, rows: Int, params: Map<String, String>): Pattern {
		val kf = ArrayList<Keyframe>()
		val v = vel(params, 100)
		for (row in 0 until rows) for (col in 0 until cols) {
			kf += Keyframe(0.05f, row, col, true, v)
			kf += Keyframe(0.9f, row, col, false)
		}
		return Pattern("fill", kf)
	}

	private fun flash(cols: Int, rows: Int, params: Map<String, String>): Pattern {
		val kf = ArrayList<Keyframe>()
		val v = vel(params, 120)
		for (row in 0 until rows) for (col in 0 until cols) {
			kf += Keyframe(0.02f, row, col, true, v)
			kf += Keyframe(0.45f, row, col, false)
		}
		return Pattern("flash", kf)
	}

	private fun whipOff(cols: Int, rows: Int, params: Map<String, String>): Pattern {
		val kf = ArrayList<Keyframe>()
		val v = vel(params, 127)
		for (row in 0 until rows) for (col in 0 until cols) {
			kf += Keyframe(0.0f, row, col, true, v)
		}
		for (row in 0 until rows) for (col in 0 until cols) {
			kf += Keyframe(0.12f, row, col, false)
		}
		return Pattern("whip_off", kf)
	}

	private fun wheel(cols: Int, rows: Int, params: Map<String, String>): Pattern {
		val cx = (rows - 1) / 2
		val cy = (cols - 1) / 2
		val v = vel(params, 115)
		val kf = ArrayList<Keyframe>()
		val spokes = listOf(
			listOf(0 to cy, 1 to cy),
			listOf(cx to (cols - 1), cx to (cols - 2)),
			listOf((rows - 1) to cy, (rows - 2) to cy),
			listOf(cx to 0, cx to 1),
		)
		val order = if (params["dir"] == "rtl") spokes.asReversed() else spokes
		order.forEachIndexed { i, pts ->
			val tOn = i * 0.2f
			val tOff = (tOn + 0.18f).coerceAtMost(0.95f)
			for ((row, col) in pts) {
				if (row in 0 until rows && col in 0 until cols) {
					kf += Keyframe(tOn, row, col, true, v)
					kf += Keyframe(tOff, row, col, false)
				}
			}
		}
		return Pattern("wheel", kf)
	}

	private fun sparkle(cols: Int, rows: Int, params: Map<String, String>): Pattern {
		val kf = ArrayList<Keyframe>()
		val v = vel(params, 100)
		var seed = 17
		for (i in 0 until 24) {
			seed = (seed * 1103515245 + 12345) and 0x7fffffff
			val col = seed % cols
			seed = (seed * 1103515245 + 12345) and 0x7fffffff
			val row = seed % rows
			val tOn = (i / 24f) * 0.8f
			kf += Keyframe(tOn, row, col, true, v)
			kf += Keyframe((tOn + 0.08f).coerceAtMost(0.95f), row, col, false)
		}
		return Pattern("sparkle", kf)
	}
}
