package com.bobbypfreely.lpbf.lightshow

import android.app.AlertDialog
import android.content.Context
import android.hardware.usb.UsbConstants
import android.hardware.usb.UsbDevice
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import com.bobbypfreely.lpbf.manager.LaunchpadColor
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.util.concurrent.Executors

/**
 * Singleton Wi-Fi UDP bridge to the ESP32-S3 FlightWall Mini 8x8 matrix.
 * Mirrors every Launchpad pad update over Wi-Fi without requiring a USB OTG cable.
 */
object FlightWallBridge {

    private const val DEFAULT_HOST_IP = "192.168.4.1"
    private const val DEFAULT_UDP_PORT = 4048
    private const val ESP32_VID = 0x303A

    private var appContext: Context? = null
    private var connectivityManager: ConnectivityManager? = null
    private val writerExecutor = Executors.newSingleThreadExecutor()

    @Volatile
    private var udpSocket: DatagramSocket? = null

    @Volatile
    private var targetAddress: InetAddress? = null

    @Volatile
    var hostIp: String = DEFAULT_HOST_IP

    @Volatile
    var udpPort: Int = DEFAULT_UDP_PORT

    @Volatile
    var isConnected: Boolean = false
        private set

    var onStatusChanged: ((Boolean) -> Unit)? = null

    private var registered = false

    fun register(context: Context) {
        val appCtx = context.applicationContext
        appContext = appCtx
        if (connectivityManager == null) {
            connectivityManager =
                appCtx.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
        }
        registered = true
    }

    fun unregister() {
        disconnect()
        registered = false
    }

    /** Kept so MidiConnection ignores the ESP32-S3 CDC device if ever plugged into USB. */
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

    private fun findWifiNetwork(cm: ConnectivityManager): Network? {
        @Suppress("DEPRECATION")
        for (net in cm.allNetworks) {
            val caps = cm.getNetworkCapabilities(net) ?: continue
            if (caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) {
                return net
            }
        }
        return null
    }

    /**
     * Binds a UDP socket to the active Wi-Fi network and targets the ESP32-S3 FlightWall Mini.
     * Uses read-only ConnectivityManager lookup so CHANGE_NETWORK_STATE / WRITE_SETTINGS are not needed.
     */
    fun connect(context: Context): String {
        register(context)
        val cm = connectivityManager ?: return "Wi-Fi service unavailable"

        if (isConnected && udpSocket != null) {
            clear()
            return "FlightWall already connected (cleared)"
        }

        val wifiNetwork = findWifiNetwork(cm)
            ?: return "Connect phone to FlightWall Wi-Fi first"

        return try {
            udpSocket?.close()
            val socket = DatagramSocket()
            var bindNote = "wifi-bound"
            try {
                wifiNetwork.bindSocket(socket)
            } catch (bindErr: Exception) {
                bindNote = "unbound (${bindErr.javaClass.simpleName})"
            }

            udpSocket = socket
            targetAddress = InetAddress.getByAddress(
                hostIp.split(".").map { it.toInt().toByte() }.toByteArray()
            )
            isConnected = true
            onStatusChanged?.invoke(true)
            clear()
            "Connected ($hostIp:$udpPort, $bindNote)"
        } catch (e: Exception) {
            disconnect()
            val fullError = "${e.javaClass.name}: ${e.message}"
            try {
                AlertDialog.Builder(context)
                    .setTitle("FlightWall Wi-Fi Error")
                    .setMessage(fullError)
                    .setPositiveButton("OK", null)
                    .show()
            } catch (_: Exception) {}
            "Err: ${e.javaClass.simpleName}"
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
        val wasConnected = isConnected || udpSocket != null
        try { udpSocket?.close() } catch (_: Exception) {}
        udpSocket = null
        targetAddress = null
        isConnected = false
        if (wasConnected) {
            onStatusChanged?.invoke(false)
        }
    }

    private fun writeLine(line: String) {
        val socket = udpSocket ?: return
        val address = targetAddress ?: return
        val bytes = line.toByteArray(Charsets.UTF_8)
        writerExecutor.execute {
            try {
                val packet = DatagramPacket(bytes, bytes.size, address, udpPort)
                socket.send(packet)
            } catch (_: Exception) {
            }
        }
    }
}