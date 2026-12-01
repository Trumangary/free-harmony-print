package com.example.freeharmonyprint

import android.net.Network
import android.os.Build
import java.net.InetSocketAddress
import java.net.Socket
import kotlin.math.min

/**
 * Sends a ready-to-print byte stream to a RAW 9100 print server.
 *
 * When [network] is supplied (the Wi-Fi Network), the socket is created through
 * that Network's socket factory so the connection is bound to Wi-Fi even when
 * the system default network is cellular. This is what allows printing to the
 * local 192.168.1.x print server while apps that use the default network reach
 * the carrier's private APN.
 */
class RawSocketPrint(
    private val host: String,
    private val port: Int,
    private val network: Network? = null
) {
    fun send(data: ByteArray, onProgress: (Int) -> Unit) {
        val socket: Socket = if (network != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
            // Bound to the specific (Wi-Fi) network.
            network.socketFactory.createSocket()
        } else {
            Socket()
        }
        socket.use { s ->
            s.connect(InetSocketAddress(host, port), 10_000)
            s.tcpNoDelay = true
            val output = s.getOutputStream()
            var offset = 0
            val chunkSize = 16 * 1024
            while (offset < data.size) {
                val length = min(chunkSize, data.size - offset)
                output.write(data, offset, length)
                offset += length
                onProgress(offset * 100 / data.size)
            }
            output.flush()
        }
    }
}
