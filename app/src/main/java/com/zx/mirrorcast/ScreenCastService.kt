package com.zx.mirrorcast

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.Image
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.SystemClock
import java.io.ByteArrayOutputStream
import java.net.DatagramPacket
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.roundToInt

/**
 * 录屏投屏前台服务：MediaProjection 投屏幕 → ImageReader(RGBA) → Bitmap → JPEG → Erya TCP 推流。
 * 尺寸自适应：先按默认 800x416 协商，仪表 OK 返回真实宽高后自动重建虚拟屏。
 */
class ScreenCastService : Service() {

    companion object {
        const val EXTRA_RESULT_CODE = "result_code"
        const val EXTRA_PROJECTION_DATA = "projection_data"
        const val EXTRA_HOST = "host"
        const val EXTRA_NETWORK = "network"
        const val EXTRA_QUALITY = "quality"

        const val CHAN_ID = "zxcast"
        const val NOTE_ID = 1001

        @JvmStatic var running = false
            private set
        @JvmStatic var lastLog: String = ""
            private set
        @JvmStatic var lastState: String = ""
            private set
        var onLog: ((String) -> Unit)? = null
        var onState: ((String) -> Unit)? = null
            set(value) {
                field = value
                value?.invoke(lastState)
            }
    }

    private var projection: MediaProjection? = null
    private var display: VirtualDisplay? = null
    private var imageReader: ImageReader? = null
    private var client: EryaClient? = null
    private var imgThread: HandlerThread? = null
    private val stopped = AtomicBoolean(false)

    private var targetW = 800
    private var targetH = 416
    private var jpegQuality = 75
    private var lastFrameAt = 0L
    private val minFrameGapMs = 100L   // 最高 ~10fps，仪表 JPG ACK 自然节流为主

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent == null) { stopSelf(); return START_NOT_STICKY }
        if (intent.getBooleanExtra("stop", false)) { stopCast(); return START_NOT_STICKY }

        startAsForeground()

        val code = intent.getIntExtra(EXTRA_RESULT_CODE, Int.MIN_VALUE)
        @Suppress("DEPRECATION")
        val data = intent.getParcelableExtra<android.content.Intent>(EXTRA_PROJECTION_DATA)
        val host = intent.getStringExtra(EXTRA_HOST) ?: "192.168.21.1"
        @Suppress("DEPRECATION")
        val net = intent.getParcelableExtra<android.net.Network>(EXTRA_NETWORK)
        jpegQuality = intent.getIntExtra(EXTRA_QUALITY, 75)

        if (code == Int.MIN_VALUE || data == null) {
            log("投屏授权数据缺失")
            stopCast()
            return START_NOT_STICKY
        }

        running = true
        Thread({ runCast(code, data, host, net) }, "cast-main").start()
        return START_NOT_STICKY
    }

    private fun startAsForeground() {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (Build.VERSION.SDK_INT >= 26) {
            nm.createNotificationChannel(
                NotificationChannel(CHAN_ID, "投屏到 500RR", NotificationManager.IMPORTANCE_LOW)
            )
        }
        val pi = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val note = if (Build.VERSION.SDK_INT >= 26) {
            Notification.Builder(this, CHAN_ID)
        } else {
            @Suppress("DEPRECATION") Notification.Builder(this)
        }
            .setSmallIcon(android.R.drawable.ic_media_play)
            .setContentTitle("正在投屏到 500RR 仪表")
            .setContentText("点击停止，或回到 App 操作")
            .setOngoing(true)
            .setContentIntent(pi)
            .build()
        if (Build.VERSION.SDK_INT >= 29) {
            startForeground(NOTE_ID, note, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION)
        } else {
            startForeground(NOTE_ID, note)
        }
    }

    // ---------------- 投屏主流程 ----------------

    private fun runCast(code: Int, data: android.content.Intent, host: String, net: android.net.Network?) {
        var p: MediaProjection? = null
        try {
            val mpm = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
            p = mpm.getMediaProjection(code, data)
            projection = p
            p?.registerCallback(object : MediaProjection.Callback() {
                override fun onStop() {
                    log("系统终止了录屏授权")
                    stopCast()
                }
            }, Handler(mainLooper))

            log("连接仪表 $host …")
            val c = EryaClient(host, net = net, log = { log(it) })
            client = c
            val params = c.start(targetW, targetH)
            targetW = params.width
            targetH = params.height
            log("按仪表要求输出 ${targetW}x${targetH}")

            buildCapture(p, targetW, targetH)
            if (net != null) {
                log("已绑定 Wi-Fi 网络：投屏走仪表热点，手机其余流量走移动数据")
            } else {
                log("未检测到 Wi-Fi 网络，投屏走默认网络（如连不上请确认已连 ZXMOTO 热点）")
            }
            log("投屏已启动——现在去开高德/任意 App，画面会同步到仪表")
            broadcastState(getString(R.string.state_running))

            while (!stopped.get()) {
                SystemClock.sleep(500)
                runCatching { c.healthCheck() }.onFailure {
                    throw it
                }
            }
        } catch (e: Exception) {
            log("投屏结束：${e.message}")
        } finally {
            runCatching { client?.close() }
            client = null
            runCatching {
                display?.release()
                imageReader?.close()
                p?.stop()
            }
            running = false
            broadcastState(getString(R.string.state_idle))
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
        }
    }

    /** 建虚拟屏 + 图像回调（仪表协商尺寸变化时重建）。 */
    private fun buildCapture(p: MediaProjection, w: Int, h: Int) {
        imgThread?.quitSafely()
        display?.release()
        imageReader?.close()

        imgThread = HandlerThread("img").also { it.start() }
        val handler = Handler(imgThread!!.looper)

        val reader = ImageReader.newInstance(w, h, PixelFormat.RGBA_8888, 2)
        reader.setOnImageAvailableListener({ r -> onImage(r) }, handler)
        imageReader = reader

        display = p.createVirtualDisplay(
            "zx500rr-mirror", w, h, 160,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
            reader.surface, null, handler
        )
    }

    private fun onImage(reader: ImageReader) {
        if (stopped.get()) {
            reader.acquireLatestImage()?.close()
            return
        }
        val now = SystemClock.elapsedRealtime()
        val gapOk = now - lastFrameAt >= minFrameGapMs
        val image = try { reader.acquireLatestImage() } catch (e: Exception) { null } ?: return
        if (!gapOk) { image.close(); return }
        lastFrameAt = now

        val c = client ?: run { image.close(); return }
        try {
            val jpeg = imageToJpeg(image, targetW, targetH)
            image.close()
            if (jpeg != null) c.sendJpeg(jpeg)
        } catch (e: Exception) {
            image.close()
            if (!stopped.get()) log("帧发送失败：${e.message}")
            stopCast()
        }
    }

    /** RGBA Image →（裁掉 rowStride padding）→ 缩放到目标 → JPEG 字节。 */
    private fun imageToJpeg(image: Image, targetW: Int, targetH: Int): ByteArray? {
        val plane = image.planes[0]
        val buffer = plane.buffer
        val pixelStride = plane.pixelStride
        val rowStride = plane.rowStride
        val rowPadding = rowStride - pixelStride * image.width
        var bmp = Bitmap.createBitmap(
            image.width + rowPadding / pixelStride, image.height, Bitmap.Config.ARGB_8888
        )
        bmp.copyPixelsFromBuffer(buffer)
        if (rowPadding > 0 || bmp.width != image.width) {
            bmp = Bitmap.createBitmap(bmp, 0, 0, image.width, image.height)
        }
        if (bmp.width != targetW || bmp.height != targetH) {
            val scaled = Bitmap.createScaledBitmap(bmp, targetW, targetH, true)
            if (scaled != bmp) bmp.recycle()
            bmp = scaled
        }
        return try {
            val bos = ByteArrayOutputStream(96 * 1024)
            // 竖屏内容在横屏仪表上按等比铺满（CarWithin 对 500RR 视频区 800x416 的适配方式）
            bmp.compress(Bitmap.CompressFormat.JPEG, jpegQuality, bos)
            bos.toByteArray()
        } finally {
            bmp.recycle()
        }
    }

    fun stopCast() {
        if (stopped.getAndSet(true)) return
        log("停止投屏")
        runCatching { client?.close() }
        runCatching { display?.release() }
        runCatching { imageReader?.close() }
        runCatching { projection?.stop() }
        imgThread?.quitSafely()
    }

    override fun onDestroy() {
        stopCast()
        super.onDestroy()
    }

    // ---------------- 日志与状态 ----------------

    private fun log(msg: String) {
        val stamp = java.text.SimpleDateFormat("HH:mm:ss", java.util.Locale.CHINA)
            .format(java.util.Date())
        lastLog = "[$stamp] $msg"
        onLog?.invoke(lastLog)
        android.util.Log.d("ZXCast", msg)
    }

    private fun broadcastState(state: String) {
        lastState = state
        onState?.invoke(state)
    }
}
