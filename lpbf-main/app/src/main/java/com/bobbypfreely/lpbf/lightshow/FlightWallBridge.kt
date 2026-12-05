package com.bobbypfreely.lpbf.lightshow

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.hardware.usb.UsbConstants
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import android.os.Build
import com.bobbypfreely.lpbf.manager.LaunchpadColor
import com.hoho.android.usbserial.driver.UsbSerialPort
import com.hoho.android.usbserial.driver.UsbSerialProber
import java.util.concurrent.Executors

/**
 * Singleton USB-CDC serial bridge to the ESP32-S3 FlightWall Mini 8x8 matrix.
 * Mirrors every Launchpad pad update without claiming the Launchpad MIDI device.
 */
object FlightWallBridge {

	const val ACTION_USB_PERMISSION = "com.bobbypfreely.lpbf.FLIGHTWALL_USB_PERMISSION"
	private const val ESP32_VID = 0x303A

	private var appContext: Context? = null
	private var usbManager: UsbManager? = null
	private val writerExecutor = Executors.newSingleThreadExecutor()

	@Volatile
	private var serialPort: UsbSerialPort? = null

	@Volatile
	var isConnected: Boolean = false
		private set

	var onStatusChanged: ((Boolean) -> Unit)? = null

	private val usbReceiver = object : BroadcastReceiver() {
		override fun onReceive(ctx: Context, intent: Intent) {
			when (intent.action) {
				ACTION_USB_PERMISSION -> {
					val device: UsbDevice? = if (Build.VERSION.SDK_INT >= 33) {
						intent.getParcelableExtra(UsbManager.EXTRA_DEVICE, UsbDevice::class.java)
					} else {
						@Suppress("DEPRECATION")
						intent.getParcelableExtra(UsbManager.EXTRA_DEVICE)
					}
					if (intent.getBooleanExtra(UsbManager.EXTRA_PERMISSION_GRANTED, false) && device != null) {
						openDevice(device)
					}
				}
				UsbManager.ACTION_USB_DEVICE_DETACHED -> {
					val device: UsbDevice? = if (Build.VERSION.SDK_INT >= 33) {
						intent.getParcelableExtra(UsbManager.EXTRA_DEVICE, UsbDevice::class.java)
					} else {
						@Suppress("DEPRECATION")
						intent.getParcelableExtra(UsbManager.EXTRA_DEVICE)
					}
					if (device == null || isFlightWallDevice(device)) {
						disconnect()
					}
				}
			}
		}
	}

	private var registered = false

	fun register(context: Context) {
		val appCtx = context.applicationContext
		appContext = appCtx
		usbManager = appCtx.getSystemService(Context.USB_SERVICE) as? UsbManager
		if (registered) return
		val filter = IntentFilter().apply {
			addAction(ACTION_USB_PERMISSION)
			addAction(UsbManager.ACTION_USB_DEVICE_DETACHED)
		}
		if (Build.VERSION.SDK_INT >= 33) {
			appCtx.registerReceiver(usbReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
		} else {
			@Suppress("UnspecifiedRegisterReceiverFlag")
			appCtx.registerReceiver(usbReceiver, filter)
		}
		registered = true
	}

	fun unregister() {
		disconnect()
		val ctx = appContext ?: return
		if (registered) {
			try { ctx.unregisterReceiver(usbReceiver) } catch (_: Exception) {}
			registered = false
		}
	}

	fun isFlightWallDevice(device: UsbDevice): Boolean {
		if (device.vendorId == ESP32_VID) return true
		for (i in 0 until device.interfaceCount) {
			val iface = device.getInterface(i)
			if (iface.interfaceClass == UsbConstants.USB_CLASS_CDC_DATA ||
				iface.interfaceClass == UsbConstants.USB_CLASS_COMM
			) {
				return true
			}
		}
		return false
	}

	/**
	 * Scans attached USB devices for the ESP32-S3 FlightWall Mini and opens its CDC serial port.
	 * Returns a short status string suitable for Toast feedback.
	 */
	fun connect(context: Context): String {
		register(context)
		val manager = usbManager ?: return "USB unavailable"
		if (isConnected && serialPort != null) {
			clear()
			return "FlightWall already connected (cleared)"
		}

		val drivers = UsbSerialProber.getDefaultProber().findAllDrivers(manager)
		val targetDriver = drivers.firstOrNull { isFlightWallDevice(it.device) }
			?: return "FlightWall Mini not found on USB"

		val device = targetDriver.device
		if (!manager.hasPermission(device)) {
			val flags = if (Build.VERSION.SDK_INT >= 31) {
				PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE
			} else {
				PendingIntent.FLAG_UPDATE_CURRENT
			}
			val pi = PendingIntent.getBroadcast(
				context,
				1,
				Intent(ACTION_USB_PERMISSION).setPackage(context.packageName),
				flags,
			)
			manager.requestPermission(device, pi)
			return "Allow FlightWall Mini USB access"
		}

		return if (openDevice(device)) "FlightWall Mini connected" else "Failed to open FlightWall Mini"
	}

	private fun openDevice(device: UsbDevice): Boolean {
		val manager = usbManager ?: return false
		val driver = UsbSerialProber.getDefaultProber().probeDevice(device) ?: return false
		val connection = manager.openDevice(device) ?: return false
		return try {
			disconnect()
			val port = driver.ports[0]
			port.open(connection)
			port.setParameters(115200, 8, UsbSerialPort.STOPBITS_1, UsbSerialPort.PARITY_NONE)
			port.dtr = true
			port.rts = true
			serialPort = port
			isConnected = true
			clear()
			onStatusChanged?.invoke(true)
			true
		} catch (_: Exception) {
			disconnect()
			false
		}
	}

	/** Mirror a 0-7 pad update using LPBF's LaunchpadColor velocity table (0 = off / idle white). */
	fun sendPadVelocity(row: Int, col: Int, velocity: Int) {
		if (row !in 0..7 || col !in 0..7) return
		val v = velocity.coerceIn(0, 127)
		if (v == 0) {
			sendPadRgb(row, col, 0x000000)
		} else {
			val argb = LaunchpadColor.ARGB.getOrElse(v) { LaunchpadColor.ARGB[0] }.toInt()
			sendPadRgb(row, col, argb and 0x00FFFFFF)
		}
	}

	/** Mirror a 0-7 pad update using a 24-bit 0xRRGGBB color (0x000000 = off / idle white). */
	fun sendPadRgb(row: Int, col: Int, rgb24: Int) {
		if (row !in 0..7 || col !in 0..7) return
		val hex = String.format("#%06X", rgb24 and 0xFFFFFF)
		writeLine("PAD $row $col $hex\n")
	}

	/** Directly mirror any LedAnimation.LedEvent from LPBF onto the 8x8 FlightWall grid. */
	fun sendEvent(event: LedAnimation.LedEvent) {
		when (event) {
			is LedAnimation.LedEvent.On -> {
				if (event.x !in 0..7 || event.y !in 0..7) return
				if (event.color >= 0) {
					sendPadRgb(event.x, event.y, event.color)
				} else {
					sendPadVelocity(event.x, event.y, event.velocity)
				}
			}
			is LedAnimation.LedEvent.Off -> {
				if (event.x !in 0..7 || event.y !in 0..7) return
				sendPadRgb(event.x, event.y, 0x000000)
			}
			else -> Unit
		}
	}

	/** Reset all 64 pads back to low-level idle white. */
	fun clear() {
		writeLine("CLEAR\n")
	}

	fun disconnect() {
		val wasConnected = isConnected || serialPort != null
		try { serialPort?.close() } catch (_: Exception) {}
		serialPort = null
		isConnected = false
		if (wasConnected) {
			onStatusChanged?.invoke(false)
		}
	}

	private fun writeLine(line: String) {
		val port = serialPort ?: return
		val bytes = line.toByteArray(Charsets.UTF_8)
		writerExecutor.execute {
			try {
				port.write(bytes, 15)
			} catch (_: Exception) {
				disconnect()
			}
		}
	}
}
