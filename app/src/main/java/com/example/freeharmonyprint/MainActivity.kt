package com.example.freeharmonyprint

import android.app.Activity
import android.content.Intent
import android.graphics.BitmapFactory
import android.net.Uri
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
            type.startsWith("image/") -> urisFrom(intent)
                .takeIf { it.isNotEmpty() }?.let { SharePayload.Images(it) }
            type == "application/pdf" -> urisFrom(intent)
                .takeIf { it.isNotEmpty() }?.let { SharePayload.Pdfs(it) }
            type.startsWith("application/") -> {
                shareInfoText.text = "不支持的格式：$type（请在 WPS 中另存为 PDF 后分享）"
                toast("暂不支持 $type，请在 WPS 中另存为 PDF 后分享")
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
        val extras = intent.extras
        if (extras != null) {
            if (android.os.Build.VERSION.SDK_INT >= 33) {
                extras.getParcelable(Intent.EXTRA_STREAM, Uri::class.java)?.let { out.add(it) }
                extras.getParcelableArrayList(Intent.EXTRA_STREAM, Uri::class.java)?.let { out.addAll(it) }
            } else {
                @Suppress("DEPRECATION")
                extras.getParcelable<Uri>(Intent.EXTRA_STREAM)?.let { out.add(it) }
                @Suppress("DEPRECATION")
                extras.getParcelableArrayList<Uri>(Intent.EXTRA_STREAM)?.let { out.addAll(it) }
            }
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

    /** 微信/WPS 分享的多为 content:// URI，个别情况会给 file://。 */
    private fun openUri(uri: Uri): InputStream =
        if (uri.scheme == "file") {
            FileInputStream(uri.path ?: error("文件路径为空"))
        } else {
            contentResolver.openInputStream(uri) ?: error("无法读取：$uri")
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
        status("正在渲染页面…")
        Thread {
            try {
                val pages = producer()
                if (pages.isEmpty()) error("没有可打印的页面")
                status("正在编码 ${pages.size} 页…")
                val payload = BrotherGdiEncoder.encodeJob(pages)
                status("正在发送到 $host:$port …")
                RawSocketPrint(host, port).send(payload) { progress ->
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
    }
}
