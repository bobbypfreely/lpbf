package com.bobbypfreely.lpbf.audio

import android.app.ActivityManager
import android.content.Context

/** Heap class the system will actually give this process. Low phones are 128-192. */
object DeviceMemory {
    fun memoryClassMb(context: Context): Int {
        val am = context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager ?: return 192
        return am.memoryClass.coerceAtLeast(64)
    }

    /** How many pad voices we can afford. 16 ExoPlayers is a lot on a 128MB heap. */
    fun voiceCount(context: Context): Int {
        val mb = memoryClassMb(context)
        return when {
            mb <= 128 -> 6
            mb <= 192 -> 8
            mb <= 256 -> 12
            else -> 16
        }
    }

    /** Max source file we will decode to full PCM. Playback uses the file either way. */
    fun maxDecodeBytes(context: Context): Long {
        val mb = memoryClassMb(context)
        return when {
            mb <= 128 -> 12L * 1024 * 1024
            mb <= 192 -> 20L * 1024 * 1024
            mb <= 256 -> 30L * 1024 * 1024
            else -> 40L * 1024 * 1024
        }
    }
}
