package com.example.freeharmonyprint

import java.net.InetSocketAddress
import java.net.Socket
import kotlin.math.min

/** Sends a ready-to-print byte stream to a RAW 9100 print server. */
class RawSocketPrint(private val host: String, private val port: Int) {
    fun send(data: ByteArray, onProgress: (Int) -> Unit) {
        Socket().use { socket ->
            socket.connect(InetSocketAddress(host, port), 10_000)
            socket.tcpNoDelay = true
            val output = socket.getOutputStream()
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
