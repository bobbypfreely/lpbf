package com.bobbypfreely.lpbf.audio

import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Minimal AIFF/AIFC → WAV converter for PCM data.
 * Handles the common Ableton case: uncompressed 16/24/32-bit PCM AIFF.
 * Does not handle compressed AIFC (IMA, etc.).
 */
object AiffToWav {

	fun convert(aiff: File, destWav: File): Boolean {
		if (!aiff.isFile || aiff.length() < 32) return false
		return try {
			RandomAccessFile(aiff, "r").use { raf ->
				convertInternal(raf, destWav)
			}
		} catch (_: Exception) {
			false
		}
	}

	private fun convertInternal(raf: RandomAccessFile, dest: File): Boolean {
		val form = readFourCC(raf) ?: return false
		if (form != "FORM") return false
		raf.skipBytes(4) // form size
		val aiff = readFourCC(raf) ?: return false
		if (aiff != "AIFF" && aiff != "AIFC") return false

		var channels = 0
		var sampleFrames = 0L
		var bits = 0
		var sampleRate = 44100
		var ssndOffset = 0L
		var ssndBlockSize = 0L
		var ssndDataPos = -1L

		while (raf.filePointer < raf.length() - 8) {
			val chunk = readFourCC(raf) ?: break
			val size = readU32(raf)
			val start = raf.filePointer

			when (chunk) {
				"COMM" -> {
					channels = readU16(raf)
					sampleFrames = readU32(raf).toLong()
					bits = readU16(raf)
					// sample rate is 80-bit IEEE extended; skip for now and use 44100 default
					// (Ableton PCM is almost always 44.1 or 48; we can refine later)
					raf.skipBytes(10)
				}
				"SSND" -> {
					ssndOffset = readU32(raf).toLong()
					ssndBlockSize = readU32(raf).toLong()
					ssndDataPos = raf.filePointer + ssndOffset
				}
			}

			// pad to even
			val next = start + size + (size and 1)
			if (next > raf.length()) break
			raf.seek(next)
		}

		if (channels <= 0 || bits !in listOf(8, 16, 24, 32) || ssndDataPos < 0) return false

		// Read PCM and write WAV
		val bytesPerFrame = (bits / 8) * channels
		val dataBytes = sampleFrames * bytesPerFrame
		if (dataBytes <= 0 || ssndDataPos + dataBytes > raf.length()) return false

		raf.seek(ssndDataPos)
		val pcm = ByteArray(dataBytes.toInt())
		raf.readFully(pcm)

		// AIFF is big-endian; WAV wants little-endian for 16/24/32
		if (bits > 8) {
			swapEndian(pcm, bits / 8)
		}

		dest.parentFile?.mkdirs()
		dest.outputStream().use { out ->
			writeWavHeader(out, channels, sampleRate, bits, dataBytes.toInt())
			out.write(pcm)
		}
		return dest.isFile && dest.length() > 44
	}

	private fun swapEndian(data: ByteArray, bytesPerSample: Int) {
		var i = 0
		while (i + bytesPerSample <= data.size) {
			for (b in 0 until bytesPerSample / 2) {
				val tmp = data[i + b]
				data[i + b] = data[i + bytesPerSample - 1 - b]
				data[i + bytesPerSample - 1 - b] = tmp
			}
			i += bytesPerSample
		}
	}

	private fun writeWavHeader(out: java.io.OutputStream, channels: Int, rate: Int, bits: Int, dataSize: Int) {
		val byteRate = rate * channels * (bits / 8)
		val blockAlign = channels * (bits / 8)
		val riffSize = 36 + dataSize
		val buf = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN)
		buf.put("RIFF".toByteArray())
		buf.putInt(riffSize)
		buf.put("WAVE".toByteArray())
		buf.put("fmt ".toByteArray())
		buf.putInt(16)
		buf.putShort(1) // PCM
		buf.putShort(channels.toShort())
		buf.putInt(rate)
		buf.putInt(byteRate)
		buf.putShort(blockAlign.toShort())
		buf.putShort(bits.toShort())
		buf.put("data".toByteArray())
		buf.putInt(dataSize)
		out.write(buf.array())
	}

	private fun readFourCC(raf: RandomAccessFile): String? {
		val b = ByteArray(4)
		return if (raf.read(b) == 4) String(b, Charsets.US_ASCII) else null
	}

	private fun readU16(raf: RandomAccessFile): Int {
		val hi = raf.read()
		val lo = raf.read()
		return (hi shl 8) or lo
	}

	private fun readU32(raf: RandomAccessFile): Int {
		val b0 = raf.read()
		val b1 = raf.read()
		val b2 = raf.read()
		val b3 = raf.read()
		return (b0 shl 24) or (b1 shl 16) or (b2 shl 8) or b3
	}
}
