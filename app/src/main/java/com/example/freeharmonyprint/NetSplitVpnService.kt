package com.example.freeharmonyprint

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.VpnService
import android.os.Build
import android.os.ParcelFileDescriptor
import android.util.Log
import java.io.FileInputStream
import java.io.FileOutputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

/**
 * 按目标网段分流的 VPN：只接管政务内网网段（默认 10.100.253.0/24）的 TCP 流量，
 * 用绑定到「移动数据」的 socket 转发到真实服务器；其余流量（打印 192.168.1.x）
 * 不匹配路由，仍走系统默认网络（WiFi）。实现政务走流量、打印走 WiFi 同时进行。
 *
 * 这是用户态 TCP 代理： tun IPv4 包 -> 解析 TCP -> 每连接一个经移动数据的 socket
 * -> 双向转发，并伪造服务端方向的 SYN-ACK / ACK / DATA / FIN 包写回 tun。
 */
class NetSplitVpnService : VpnService() {

    companion object {
        const val TAG = "NetSplitVpn"
        const val ACTION_START = "com.example.freeharmonyprint.vpn.START"
        const val ACTION_STOP = "com.example.freeharmonyprint.vpn.STOP"
        const val EXTRA_TARGET = "target"
        const val EXTRA_PREFIX = "prefix"
        const val EXTRA_GOV_PKG = "gov_pkg"

        @Volatile var running = false
            private set
    }

    private var tun: ParcelFileDescriptor? = null
    private var readThread: Thread? = null
    private var mobileNetwork: Network? = null
    private var target = byteArrayOf(10.toByte(), 100.toByte(), 253.toByte(), 0.toByte())
    private var prefix = 24
    private var govPkg: String? = null
    private val tunnels = ConcurrentHashMap<ConnKey, Tunnel>()
    private val ipId = AtomicInteger(1)
    private val tunWriteLock = Any()

    data class ConnKey(val src: String, val sp: Int, val dst: String, val dp: Int)

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            stopVpn()
            return START_NOT_STICKY
        }
        startVpn(intent)
        return START_STICKY
    }

    private fun startVpn(intent: Intent?) {
        if (running) return
        intent?.getStringExtra(EXTRA_TARGET)?.let { parseIp(it)?.let { a -> target = a } }
        prefix = intent?.getIntExtra(EXTRA_PREFIX, 24) ?: 24
        govPkg = intent?.getStringExtra(EXTRA_GOV_PKG)?.takeIf { it.isNotBlank() }
        mobileNetwork = findMobileNetwork()
        Log.i(TAG, "start target=${ipStr(target)}/$prefix mobile=$mobileNetwork govPkg=$govPkg")

        val b = Builder()
            .addAddress("10.9.0.2", 30)
            .setMtu(1500)
            .addRoute(ipStr(target), prefix)
        govPkg?.let {
            try { b.addAllowedApplication(it) } catch (t: Throwable) { Log.w(TAG, "allow app failed", t) }
        }

        try {
            tun = b.establish()
        } catch (e: Exception) {
            Log.e(TAG, "establish failed", e); stopSelf(); return
        }
        if (tun == null) { Log.e(TAG, "tun null"); stopSelf(); return }

        startForeground(1, notification())
        running = true
        readThread = Thread(this::readLoop, "vpn-read").apply { start() }
    }

    private fun notification(): Notification {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val ch = NotificationChannel("vpn", "网络分流", NotificationManager.IMPORTANCE_LOW)
            getSystemService(NotificationManager::class.java).createNotificationChannel(ch)
        }
        val builder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Notification.Builder(this, "vpn")
        } else {
            @Suppress("DEPRECATION")
            Notification.Builder(this)
        }
        return builder.setContentTitle("网络分流运行中")
            .setContentText("政务走流量 · 打印走 WiFi")
            .setSmallIcon(android.R.drawable.stat_sys_upload_done)
            .build()
    }

    private fun findMobileNetwork(): Network? {
        try {
            val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
            for (n in cm.allNetworks) {
                val c = cm.getNetworkCapabilities(n) ?: continue
                if (c.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR)) return n
            }
        } catch (t: Throwable) {}
        return null
    }

    private fun inTarget(ip: ByteArray): Boolean {
        if (ip.size != 4) return false
        val full = prefix / 8
        val rem = prefix % 8
        for (i in 0 until full) if (ip[i] != target[i]) return false
        if (rem > 0) {
            val mask = (0xFF shl (8 - rem)) and 0xFF
            if ((ip[full].toInt() and mask) != (target[full].toInt() and mask)) return false
        }
        return true
    }

    private fun readLoop() {
        val pfd = tun ?: return
        try {
            val input = FileInputStream(pfd.fileDescriptor)
            val buf = ByteArray(20000)
            while (running) {
                val n = input.read(buf)
                if (n > 0) handlePacket(buf, n)
            }
        } catch (t: Throwable) {
            Log.e(TAG, "read loop", t)
        }
    }

    private fun handlePacket(p: ByteArray, len: Int) {
        if (len < 20 || ((p[0].toInt() shr 4) and 0xF) != 4) return
        val ihl = (p[0].toInt() and 0xF) * 4
        if (len < ihl + 20) return
        if ((p[9].toInt() and 0xFF) != 6) return // TCP only

        val srcIp = byteArrayOf(p[12], p[13], p[14], p[15])
        val dstIp = byteArrayOf(p[16], p[17], p[18], p[19])
        if (!inTarget(dstIp)) return

        val o = ihl
        val sp = u16(p, o); val dp = u16(p, o + 2)
        val seq = u32(p, o + 4); val ack = u32(p, o + 8)
        val doff = ((p[o + 12].toInt() shr 4) and 0xF) * 4
        val flags = p[o + 13].toInt() and 0xFF
        val isSyn = flags and 0x02 != 0
        val isRst = flags and 0x04 != 0
        val isFin = flags and 0x01 != 0
        val isAck = flags and 0x10 != 0
        val payloadLen = len - o - doff

        val key = ConnKey(ipStr(srcIp), sp, ipStr(dstIp), dp)
        var t = tunnels[key]
        if (t == null) {
            if (!isSyn) return
            t = Tunnel(key, seq)
            tunnels[key] = t
            t.start()
        } else {
            if (isSyn) t.resendSynAck() // 客户端重传 SYN，补发 SYN-ACK
        }
        if (isAck && !isSyn) t.noteClientAck(ack)
        if (payloadLen > 0) {
            t.noteClientAck(ack)
            t.sendPayload(p.copyOfRange(o + doff, o + doff + payloadLen))
        }
        if (isRst) { t.close(); tunnels.remove(key) }
        else if (isFin) { t.clientFin(); tunnels.remove(key) }
    }

    /** 一条连接：本地 tun 四元组 <-> 经移动数据的真实 socket。 */
    private inner class Tunnel(val key: ConnKey, clientIss: Int) {
        @Volatile private var socket: Socket? = null
        private var serverSeq = 0L          // 服务端方向当前 seq
        @Volatile private var clientSeqNext = clientIss + 1L  // 客户端期望我们回的 ack
        @Volatile private var closed = false
        @Volatile private var synAckSeq = 0L
        private val connectLatch = java.util.concurrent.CountDownLatch(1)
        @Volatile private var connected = false

        fun resendSynAck() {
            if (!closed) writeTcp(0x12, synAckSeq, clientSeqNext, ByteArray(0))
        }

        fun start() {
            Thread({
                try {
                    val s = if (mobileNetwork != null && Build.VERSION.SDK_INT >= 21)
                        mobileNetwork!!.socketFactory.createSocket() else Socket()
                    try { protect(s) } catch (t: Throwable) {}
                    s.tcpNoDelay = true
                    s.soTimeout = 30000
                    socket = s

                    serverSeq = (Math.random() * Int.MAX_VALUE).toInt().toLong()
                    synAckSeq = serverSeq

                    // 先连接真实服务器（经移动数据），成功后才回 SYN-ACK
                    s.connect(InetSocketAddress(InetAddress.getByName(key.dst), key.dp), 10000)
                    connected = true
                    connectLatch.countDown()

                    writeTcp(0x12, synAckSeq, clientSeqNext, ByteArray(0))
                    serverSeq += 1

                    val input = s.getInputStream()
                    val buf = ByteArray(16384)
                    while (running && !closed) {
                        val n = input.read(buf)
                        if (n < 0) break
                        if (n > 0) {
                            val data = buf.copyOfRange(0, n)
                            // 服务端数据：PSH+ACK
                            writeTcp(0x18, serverSeq, clientSeqNext, data)
                            serverSeq += n
                        }
                    }
                    // 服务端关闭：FIN
                    if (!closed) writeTcp(0x11, serverSeq, clientSeqNext, ByteArray(0))
                } catch (t: Throwable) {
                    Log.w(TAG, "tunnel ${key.dst}:${key.dp}: ${t.message}")
                } finally {
                    connected = false
                    connectLatch.countDown()
                    close(); tunnels.remove(key)
                }
            }, "tunnel-${key.dp}-${Math.random().toInt()}").start()
        }

        fun noteClientAck(ack: Int) {
            val u = ack and 0x7FFFFFFF
            val base = clientSeqNext and 0x7FFFFFFF
            if (u >= base) clientSeqNext = (clientSeqNext and (0xFFFFFFFFL shl 32)) or (u.toLong() and 0xFFFFFFFFL)
        }

        fun sendPayload(data: ByteArray) {
            // 等真实服务器连接就绪（最多 12 秒），避免写到未连接的 socket
            try { connectLatch.await(12, java.util.concurrent.TimeUnit.SECONDS) } catch (t: Throwable) {}
            if (!connected || closed) return
            try {
                val os = socket?.getOutputStream() ?: return
                os.write(data); os.flush()
            } catch (t: Throwable) { Log.w(TAG, "sendPayload ${t.message}"); close() }
        }

        fun clientFin() { close() }

        fun close() {
            closed = true
            try { socket?.close() } catch (t: Throwable) {}
        }

        /**
         * 构造服务端 -> 客户端的 IPv4+TCP 包，计算正确的 IP 头校验和与 TCP 校验和。
         */
        private fun writeTcp(flags: Int, seq: Long, ack: Long, payload: ByteArray) {
            val src = parseIp(key.dst) ?: return
            val dst = parseIp(key.src) ?: return
            val tcpLen = 20 + payload.size
            val totalLen = 20 + tcpLen
            val packet = ByteBuffer.allocate(totalLen).order(ByteOrder.BIG_ENDIAN)

            // --- IPv4 header ---
            packet.put(0x45.toByte())                       // version 4, IHL 5
            packet.put(0.toByte())                          // TOS
            packet.putShort(totalLen.toShort())
            packet.putShort(ipId.getAndIncrement().toShort())
            packet.putShort(0x4000.toShort())               // DF
            packet.put(64.toByte())                         // TTL
            packet.put(6.toByte())                          // TCP
            packet.putShort(0.toByte().toShort())           // checksum placeholder (2 bytes)
            packet.put(src)
            packet.put(dst)
            // 计算 IP 头校验和并写回 offset 10
            val ipBytes = packet.array()
            val ipCsum = checksum(ipBytes, 0, 20)
            ByteBuffer.wrap(ipBytes, 10, 2).order(ByteOrder.BIG_ENDIAN).putShort(ipCsum.toShort())

            // --- TCP header (offset 20) ---
            packet.putShort(key.dp.toShort())               // src port = server
            packet.putShort(key.sp.toShort())               // dst port = client
            packet.putInt(seq.toInt())
            packet.putInt(ack.toInt())
            packet.put(0x50.toByte())                       // data offset 5
            packet.put(flags.toByte())
            packet.putShort(8192.toShort())                 // window
            packet.putShort(0)                              // tcp checksum placeholder
            packet.putShort(0)                              // urgent
            packet.put(payload)

            // --- TCP checksum with pseudo-header ---
            val bytes = packet.array()
            // 伪首部必须按 16 位字累加：src/dst 各 4 字节组成 2 个字，再 + protocol + tcpLen
            val pseudo = ByteArray(12)
            System.arraycopy(src, 0, pseudo, 0, 4)
            System.arraycopy(dst, 0, pseudo, 4, 4)
            pseudo[8] = 0
            pseudo[9] = 6
            pseudo[10] = (tcpLen shr 8).toByte()
            pseudo[11] = tcpLen.toByte()
            var sum = foldSum(pseudo, 0, 12).toLong() + foldSum(bytes, 20, tcpLen).toLong()
            while (sum shr 16 > 0) sum = (sum and 0xFFFF) + (sum shr 16)
            val tcpCsum = ((sum.inv()) and 0xFFFF).toShort()
            ByteBuffer.wrap(bytes, 20 + 16, 2).order(ByteOrder.BIG_ENDIAN).putShort(tcpCsum)

            try {
                val pfd = tun ?: return
                synchronized(tunWriteLock) {
                    FileOutputStream(pfd.fileDescriptor).use { it.write(bytes) }
                }
            } catch (t: Throwable) {
                Log.w(TAG, "write tun ${t.message}")
            }
        }
    }

    /** 折叠后的 16 位累加和（不取反）。 */
    private fun foldSum(buf: ByteArray, offset: Int, length: Int): Int {
        var sum = 0L
        var i = offset
        val end = offset + length
        while (i + 1 < end) {
            sum += ((buf[i].toInt() and 0xFF) shl 8) or (buf[i + 1].toInt() and 0xFF)
            i += 2
        }
        if (i < end) sum += (buf[i].toInt() and 0xFF) shl 8
        while (sum shr 16 > 0) sum = (sum and 0xFFFF) + (sum shr 16)
        return (sum and 0xFFFF).toInt()
    }

    /** 16 位反码校验和（取反）。 */
    private fun checksum(buf: ByteArray, offset: Int, length: Int): Int = foldSum(buf, offset, length).inv() and 0xFFFF

    private fun stopVpn() {
        running = false
        tunnels.values.forEach { it.close() }
        tunnels.clear()
        try { tun?.close() } catch (t: Throwable) {}
        tun = null
        stopForeground(true)
        stopSelf()
    }

    override fun onDestroy() { stopVpn(); super.onDestroy() }

    private fun u16(b: ByteArray, o: Int): Int = ((b[o].toInt() and 0xFF) shl 8) or (b[o + 1].toInt() and 0xFF)
    private fun u32(b: ByteArray, o: Int): Int =
        ((b[o].toInt() and 0xFF) shl 24) or ((b[o + 1].toInt() and 0xFF) shl 16) or
            ((b[o + 2].toInt() and 0xFF) shl 8) or (b[o + 3].toInt() and 0xFF)
    private fun ipStr(b: ByteArray) = "${b[0].toInt() and 0xFF}.${b[1].toInt() and 0xFF}.${b[2].toInt() and 0xFF}.${b[3].toInt() and 0xFF}"
    private fun parseIp(s: String): ByteArray? {
        val p = s.split(".")
        if (p.size != 4) return null
        return try {
            byteArrayOf(p[0].toInt().toByte(), p[1].toInt().toByte(), p[2].toInt().toByte(), p[3].toInt().toByte())
        } catch (t: Throwable) { null }
    }
}
