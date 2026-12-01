package com.example.freeharmonyprint

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.graphics.BitmapFactory
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.Uri
import android.net.VpnService
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.Html
import android.view.Gravity
import android.view.ViewGroup
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import java.io.FileInputStream
import java.io.InputStream

class MainActivity : Activity() {

    private lateinit var hostEdit: EditText
    private lateinit var portEdit: EditText
    private lateinit var textEdit: EditText
    private lateinit var statusText: TextView
    private lateinit var shareInfoText: TextView
    private lateinit var netStatusText: TextView
    private lateinit var vpnTargetEdit: EditText
    private val mainHandler = Handler(Looper.getMainLooper())
    private var busy = false
    private var pendingShare: SharePayload? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        title = "FreeHarmonyPrint - M7400 Pro"

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(32, 32, 32, 32)
        }
        val scroll = ScrollView(this).apply {
            addView(root, ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        }
        setContentView(scroll)

        hostEdit = EditText(this).apply {
            hint = "打印服务器 IP，例如 192.168.1.222"
            setText("192.168.1.222")
        }
        portEdit = EditText(this).apply { hint = "端口"; setText("9100") }
        textEdit = EditText(this).apply {
            hint = "要打印的文字"
            minLines = 3
            setText("FreeHarmonyPrint 测试\n你好，M7400 Pro！")
        }
        statusText = TextView(this).apply {
            text = "准备就绪"
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, 24, 0, 24)
        }
        shareInfoText = TextView(this).apply {
            text = "尚未收到分享内容"
            textSize = 13f
            setPadding(0, 8, 0, 8)
        }

        root.addView(label("打印服务器（RAW 9100）"))
        root.addView(hostEdit)
        root.addView(portEdit)
        root.addView(label("分享打印（WPS / 微信 → 分享 → FreeHarmonyPrint）"))
        root.addView(shareInfoText)
        root.addView(Button(this).apply {
            text = "重新打印分享内容"
            setOnClickListener {
                val share = pendingShare
                if (share == null) toast("当前没有分享内容") else printShare(share)
            }
        })
        root.addView(label("手动打印"))
        root.addView(textEdit)
        root.addView(Button(this).apply {
            text = "打印测试页"
            setOnClickListener { runPrint { listOf(Rasterizer.testPage()) } }
        })
        root.addView(Button(this).apply {
            text = "打印文字"
            setOnClickListener {
                val text = textEdit.text.toString()
                if (text.isBlank()) {
                    toast("请输入文字")
                    return@setOnClickListener
                }
                runPrint { listOf(Rasterizer.fromText(text)) }
            }
        })
        root.addView(Button(this).apply {
            text = "打印图片"
            setOnClickListener { pickDocument("image/*", REQUEST_IMAGE) }
        })
        root.addView(Button(this).apply {
            text = "打印 PDF"
            setOnClickListener { pickDocument("application/pdf", REQUEST_PDF) }
        })
        root.addView(statusText)

        // 双网协同：VPN 只把政务服务器网段引流到移动数据，打印仍走 WiFi
        root.addView(label("── 双网协同（政务走流量 + 打印走 WiFi）──"))
        netStatusText = TextView(this).apply {
            textSize = 13f
            setPadding(0, 8, 0, 8)
            text = "VPN：未启动"
        }
        root.addView(netStatusText)
        root.addView(TextView(this).apply {
            text = "政务服务器网段（进 VPN 走流量）：10.100.253.0/24\n打印服务器 192.168.1.x 不受影响，仍走 WiFi"
            textSize = 12f
            setPadding(0, 4, 0, 8)
        })
        vpnTargetEdit = EditText(this).apply { setText("10.100.253.0") }
        root.addView(vpnTargetEdit)
        root.addView(Button(this).apply {
            text = "启动网络分流（弹出 VPN 授权时点确定）"
            setOnClickListener { startVpn() }
        })
        root.addView(Button(this).apply {
            text = "停止网络分流"
            setOnClickListener { stopVpn() }
        })
        root.addView(Button(this).apply {
            text = "刷新网络状态"
            setOnClickListener { refreshNetStatus() }
        })
        refreshNetStatus()

        root.addView(TextView(this).apply {
            text = "驱动：Brother DCP-7080 / Lenovo M7400 Pro\n分辨率：300 dpi A4\n协议：PJL + PCL + Brother raster，RAW 9100"
            setPadding(0, 32, 0, 0)
            textSize = 13f
        })

        handleIncomingIntent(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleIncomingIntent(intent)
    }

    /** 解析从 WPS / 微信等应用分享进来的内容，并自动开始打印。 */
    private fun handleIncomingIntent(intent: Intent) {
        val action = intent.action
        if (action != Intent.ACTION_SEND &&
            action != Intent.ACTION_SEND_MULTIPLE &&
            action != Intent.ACTION_VIEW
        ) return

        val type = intent.type ?: intent.resolveType(contentResolver) ?: ""
        val uris = urisFrom(intent)
        val schemeInfo = uris.firstOrNull()?.scheme ?: "无URI"
        shareInfoText.text = "收到分享：$action | $type | $schemeInfo | ${uris.size}个"
        val payload: SharePayload? = when {
            type == "text/plain" || type == "text/html" -> {
                val raw = intent.getStringExtra(Intent.EXTRA_TEXT).orEmpty()
                val text = if (type == "text/html") {
                    if (android.os.Build.VERSION.SDK_INT >= 24) {
                        Html.fromHtml(raw, Html.FROM_HTML_MODE_COMPACT).toString()
                    } else {
                        @Suppress("DEPRECATION")
                        Html.fromHtml(raw).toString()
                    }
                } else {
                    raw
                }
                text.takeIf { it.isNotBlank() }?.let { SharePayload.Text(it) }
            }
            type.startsWith("image/") -> uris
                .takeIf { it.isNotEmpty() }?.let { SharePayload.Images(it) }
            type == "application/pdf" -> uris
                .takeIf { it.isNotEmpty() }?.let { SharePayload.Pdfs(it) }
            type.startsWith("application/") && uris.isNotEmpty() -> {
                // 政务 App 常把 doc/xls 等也标成 application/*，先试着按 PDF 解码
                shareInfoText.text = "收到分享：$type | $schemeInfo | 尝试按文档解码…"
                SharePayload.Pdfs(uris)
            }
            type.startsWith("application/") -> {
                shareInfoText.text = "不支持的格式：$type（请先另存为 PDF）"
                toast("暂不支持 $type，请先另存为 PDF")
                null
            }
            else -> null
        }

        if (payload == null) {
            if (shareInfoText.text == "尚未收到分享内容") toast("无法识别分享内容（$type）")
            return
        }

        pendingShare = payload
        shareInfoText.text = "收到分享：${payload.description} —— 正在打印"
        // 等界面完成首帧绘制后再触发打印，避免用户看不到状态
        mainHandler.postDelayed({ printShare(payload) }, 300)
    }

    /** 兼容单文件、多文件以及 ACTION_VIEW 的 data URI。 */
    private fun urisFrom(intent: Intent): List<Uri> {
        val out = ArrayList<Uri>()
        // 直接取原始对象再判断类型，避免低版本上 getParcelableArrayList
        // 遇到单个 Uri 时抛 ClassCastException（Android 6.0 实测会触发）
        when (val stream = intent.extras?.get(Intent.EXTRA_STREAM)) {
            is Uri -> out.add(stream)
            is Iterable<*> -> stream.forEach { if (it is Uri) out.add(it) }
        }
        if (out.isEmpty()) intent.data?.let { out.add(it) }
        return out
    }

    private fun printShare(payload: SharePayload) {
        runPrint {
            when (payload) {
                is SharePayload.Text -> listOf(Rasterizer.fromText(payload.text))
                is SharePayload.Images -> payload.uris.map { uri ->
                    openUri(uri).use { input ->
                        val bitmap = BitmapFactory.decodeStream(input)
                            ?: error("无法解码图片：$uri")
                        val page = Rasterizer.fromBitmap(bitmap)
                        bitmap.recycle()
                        page
                    }
                }
                is SharePayload.Pdfs -> payload.uris.flatMap { uri -> Rasterizer.fromPdf(this, uri) }
            }
        }
    }

    /**
     * 微信/WPS 分享的多为 content:// URI（带临时读权限），个别老应用给 file://。
     * content:// 必须用 ContentResolver 打开才能拿到系统授予的临时权限；
     * file:// 指向应用私有目录时直接读会被拒绝，给出明确提示。
     */
    private fun openUri(uri: Uri): InputStream {
        if (uri.scheme == "file") {
            val path = uri.path
            if (path != null) {
                try {
                    return FileInputStream(path)
                } catch (e: java.io.FileNotFoundException) {
                    val reason = e.message.orEmpty()
                    if (reason.contains("EACCES") || reason.contains("Permission")) {
                        error("无法读取该文件（无访问权限）：$path。 file:// 指向了应用私有目录，请改用「保存到本地」后再从本 App 打印")
                    }
                    error("找不到文件：$path")
                }
            }
        }
        return try {
            contentResolver.openInputStream(uri)
                ?: error("无法打开分享的文件（ContentResolver 返回空）：$uri")
        } catch (e: SecurityException) {
            error("无权限读取分享的文件：${e.message}。请重新分享，或在分享时选择「保存到文件」")
        }
    }

    private fun label(text: String) = TextView(this).apply {
        this.text = text
        textSize = 15f
        setPadding(0, 16, 0, 8)
    }

    private fun pickDocument(type: String, requestCode: Int) {
        val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            this.type = type
        }
        startActivityForResult(intent, requestCode)
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == REQUEST_VPN) {
            if (resultCode == RESULT_OK) {
                launchVpn(vpnTargetEdit.text.toString().trim())
            } else {
                netStatusText.text = "VPN 授权被拒绝，无法启动分流"
                toast("未授予 VPN 权限")
            }
            return
        }
        if (resultCode != RESULT_OK || data?.data == null) return
        val uri = data.data!!
        when (requestCode) {
            REQUEST_IMAGE -> runPrint {
                openUri(uri).use { input ->
                    val bitmap = BitmapFactory.decodeStream(input)
                        ?: error("无法解码图片")
                    val page = Rasterizer.fromBitmap(bitmap)
                    bitmap.recycle()
                    listOf(page)
                }
            }
            REQUEST_PDF -> runPrint { Rasterizer.fromPdf(this, uri) }
        }
    }

    private fun runPrint(producer: () -> List<BrotherGdiEncoder.RasterPage>) {
        if (busy) {
            toast("正在打印中，请稍候")
            return
        }
        val host = hostEdit.text.toString().trim()
        val port = portEdit.text.toString().trim().toIntOrNull() ?: 9100
        if (host.isEmpty()) {
            toast("请填写打印服务器 IP")
            return
        }
        busy = true
        // 找到 Wi-Fi 网络并锁定打印流量到它，避免默认网络切到流量后打印失效。
        val wifiNetwork = findWifiNetwork()
        status("正在渲染页面…" + if (wifiNetwork != null) "（已锁定WiFi）" else "（未找到WiFi，走默认网络）")
        Thread {
            try {
                val pages = producer()
                if (pages.isEmpty()) error("没有可打印的页面")
                status("正在编码 ${pages.size} 页…")
                val payload = BrotherGdiEncoder.encodeJob(pages)
                status("正在发送到 $host:$port …")
                RawSocketPrint(host, port, wifiNetwork).send(payload) { progress ->
                    status("发送中 $progress%")
                }
                status("完成：已发送 ${payload.size / 1024} KB")
                mainHandler.post { toast("打印任务已发送") }
            } catch (e: Throwable) {
                status("失败：${e.message ?: e.javaClass.simpleName}")
                mainHandler.post { toast("打印失败：${e.message}") }
            } finally {
                busy = false
            }
        }.start()
    }

    /**
     * 返回当前可用的 Wi-Fi Network，用于把打印 socket 绑定到 wlan0。
     * 需要 ACCESS_NETWORK_STATE 权限（清单已声明）；失败时返回 null 并回退到默认网络。
     */
    private fun findWifiNetwork(): Network? {
        try {
            val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
                for (n in cm.allNetworks) {
                    val caps = cm.getNetworkCapabilities(n) ?: continue
                    if (caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) return n
                }
            }
        } catch (t: Throwable) {
            // 权限或系统差异导致失败就回退，不影响基本打印。
        }
        return null
    }

    private fun refreshNetStatus() {
        val s = NetworkAssistant.status(this)
        val vpn = if (NetSplitVpnService.running) "运行中（政务网段走流量）" else "未启动"
        netStatusText.text = "WiFi：${s.wifiSsid} ${s.wifiIp}\n默认网络：${s.defaultNetwork}\nVPN 分流：$vpn"
    }

    /** 请求 VPN 授权并启动分流服务。 */
    private fun startVpn() {
        val target = vpnTargetEdit.text.toString().trim()
        if (target.isEmpty()) { toast("请填写政务服务器网段"); return }
        val prepare = VpnService.prepare(this)
        if (prepare != null) {
            startActivityForResult(prepare, REQUEST_VPN)
        } else {
            launchVpn(target)
        }
    }

    private fun launchVpn(target: String) {
        val intent = Intent(this, NetSplitVpnService::class.java).apply {
            action = NetSplitVpnService.ACTION_START
            putExtra(NetSplitVpnService.EXTRA_TARGET, target)
            putExtra(NetSplitVpnService.EXTRA_PREFIX, 24)
            putExtra(NetSplitVpnService.EXTRA_GOV_PKG, "gov.microcental.cmp")
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) startForegroundService(intent)
        else startService(intent)
        netStatusText.text = "VPN 分流启动中…"
        mainHandler.postDelayed({ refreshNetStatus() }, 2500)
    }

    private fun stopVpn() {
        val intent = Intent(this, NetSplitVpnService::class.java).apply {
            action = NetSplitVpnService.ACTION_STOP
        }
        startService(intent)
        netStatusText.text = "VPN 分流已停止"
        mainHandler.postDelayed({ refreshNetStatus() }, 1500)
    }

    private fun status(message: String) {
        mainHandler.post { statusText.text = message }
    }

    private fun toast(message: String) {
        Toast.makeText(this, message, Toast.LENGTH_LONG).show()
    }

    sealed class SharePayload {
        data class Text(val text: String) : SharePayload()
        data class Images(val uris: List<Uri>) : SharePayload()
        data class Pdfs(val uris: List<Uri>) : SharePayload()

        val description: String
            get() = when (this) {
                is Text -> "文字 ${text.length} 字"
                is Images -> "图片 ${uris.size} 张"
                is Pdfs -> "PDF ${uris.size} 个"
            }
    }

    companion object {
        private const val REQUEST_IMAGE = 1001
        private const val REQUEST_PDF = 1002
        private const val REQUEST_VPN = 1003
    }
}
