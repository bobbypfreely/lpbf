package com.bobbypfreely.lpbf.lightshow

import android.content.Context
import android.content.pm.PackageManager
import android.hardware.usb.UsbConstants
import android.hardware.usb.UsbDevice
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.os.Build
import android.util.Log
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
    private const val TAG = "FlightWall"
    const val NEED_PERMISSION = "NEED_PERMISSION"

    private var networkCallback: ConnectivityManager.NetworkCallback? = null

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

    fun requiredPermission(): String =
        if (Build.VERSION.SDK_INT >= 33) android.Manifest.permission.NEARBY_WIFI_DEVICES
        else android.Manifest.permission.ACCESS_FINE_LOCATION

    fun hasNetworkPermission(context: Context): Boolean {
        return context.checkSelfPermission(requiredPermission()) == PackageManager.PERMISSION_GRANTED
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

    /**
     * Ask Android for the FlightWall Wi-Fi even though that network has no internet
     * and loses the default-network vote. The socket is bound to that network only.
     */
    fun connect(context: Context): String {
        register(context)
        if (!hasNetworkPermission(context)) {
            Log.i(TAG, "network permission missing: ${requiredPermission()}")
            return NEED_PERMISSION
        }
        val cm = connectivityManager ?: return "Wi-Fi service unavailable"

        if (isConnected && udpSocket != null) {
            clear()
            return "FlightWall already connected (cleared)"
        }

        findLocalWifi(cm)?.let { return openSocket(it) }

        val request = NetworkRequest.Builder()
            .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
            .removeCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            .build()
        val callback = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                Log.i(TAG, "FlightWall network available")
                openSocket(network)
            }

            override fun onUnavailable() {
                Log.w(TAG, "FlightWall network unavailable")
                disconnect()
            }
        }
        networkCallback?.let { old ->
            try { cm.unregisterNetworkCallback(old) } catch (_: Exception) {}
        }
        networkCallback = callback
        return try {
            cm.requestNetwork(request, callback)
            "Asking Android to use the FlightWall Wi-Fi"
        } catch (e: Exception) {
            Log.e(TAG, "requestNetwork failed", e)
            "Network request failed: ${e.javaClass.simpleName}"
        }
    }

    private fun findLocalWifi(cm: ConnectivityManager): Network? {
        @Suppress("DEPRECATION")
        for (net in cm.allNetworks) {
            val caps = cm.getNetworkCapabilities(net) ?: continue
            if (!caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) continue
            if (!caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)) return net
        }
        return null
    }

    private fun openSocket(network: Network): String {
        return try {
            udpSocket?.close()
            val socket = DatagramSocket()
            network.bindSocket(socket)
            udpSocket = socket
            targetAddress = InetAddress.getByAddress(
                hostIp.split(".").map { it.toInt().toByte() }.toByteArray()
            )
            isConnected = true
            onStatusChanged?.invoke(true)
            clear()
            Log.i(TAG, "UDP bound $hostIp:$udpPort")
            "Connected ($hostIp:$udpPort)"
        } catch (e: Exception) {
            Log.e(TAG, "UDP bind failed", e)
            disconnect()
            "UDP failed: ${e.javaClass.simpleName}"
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
        networkCallback?.let { callback ->
            try { connectivityManager?.unregisterNetworkCallback(callback) } catch (_: Exception) {}
        }
        networkCallback = null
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
            } catch (e: Exception) {
                Log.w(TAG, "UDP send failed", e)
            }
        }
    }
}