package com.bobbypfreely.lpbf.midi

/**
 * Launchpads echo LED note-ons back as pad presses. Ignore those so a pad
 * does not replay its sequence forever.
 */
object LedEchoGuard {
	private val until = HashMap<Long, Long>()
	private const val WINDOW_MS = 120L

	fun mark(x: Int, y: Int) {
		if (x !in 0..7 || y !in 0..7) return
		until[key(x, y)] = android.os.SystemClock.uptimeMillis() + WINDOW_MS
	}

	fun isEcho(x: Int, y: Int): Boolean {
		val deadline = until[key(x, y)] ?: return false
		return android.os.SystemClock.uptimeMillis() <= deadline
	}

	private fun key(x: Int, y: Int) = (x.toLong() shl 8) or y.toLong()
}
