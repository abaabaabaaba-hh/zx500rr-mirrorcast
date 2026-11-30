package com.zx.mirrorcast

import org.json.JSONObject
import java.io.DataInputStream
import java.io.IOException
import java.io.InputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketTimeoutException
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/**
 * Erya 仪表会话（JPEG 模式，ack 节流）。
 * 时序对齐 CarWithin EryaConnection：
 *   连控制 11113 → 连视频 11111 → 循环发 start(fn=4) 等 OK → timeSync → ack 节流发 fn=7 → 关闭发 fn=5
 *
 * @param net 指定 Wi-Fi Network（仪表热点无外网时，把投屏 socket 绑到 Wi-Fi 网络上；
 *            系统默认网络保持蜂窝，手机其余 App 正常上网。null = 用默认网络）
 */
class EryaClient(
    private val host: String,
    private val videoPort: Int = 11111,
    private val controlPort: Int = 11113,
    private val net: android.net.Network? = null,
    private val log: (String) -> Unit
) {
    companion object {
        private const val START_ATTEMPTS = 16
        private const val START_RETRY_MS = 500L
        private const val ACK_FALLBACK_MS = 2_000L      // 无 ack 自动放行，防仪表不回 ack 卡死
        private const val SILENCE_LIMIT_MS = 15_000L    // 全通道静默判死
        private const val READ_TIMEOUT_MS = 15_000
    }

    private var control: Socket? = null
    private var video: Socket? = null
    private val closed = AtomicBoolean(false)

    private val lock = ReentrantLock()
    private val ackReady = lock.newCondition()
    private val startReady = lock.newCondition()

    @Volatile private var failure: IOException? = null
    @Volatile private var permit = false
    @Volatile private var negotiated: EryaProtocol.Parameters? = null
    private val lastReplyAt = AtomicLong(0)
    private var startedAt = 0L
    private val frames = AtomicLong(0)

    /** 阻塞连接 + 协商。返回仪表要求的宽高。 */
    fun start(requestWidth: Int = 800, requestHeight: Int = 416): EryaProtocol.Parameters {
        try {
            startedAt = System.currentTimeMillis()
            lastReplyAt.set(startedAt)
            val c = connectChannel(controlPort, isControl = true)
            val v = connectChannel(videoPort, isControl = false)
            control = c
            video = v
            Thread({ runCatching { channelLoop(c, control = true) } }, "erya-control-recv").start()
            Thread({ runCatching { channelLoop(v, control = false) } }, "erya-video-recv").start()

            // 时间同步（失败可忽略）
            runCatching {
                writeChannel(c, EryaProtocol.timeSyncPacket())
                log("已发送时间同步")
            }

            for (attempt in 1..START_ATTEMPTS) {
                if (closed.get()) throw IOException("会话已关闭")
                failure?.let { throw it }
                writeChannel(v, EryaProtocol.startPacket(requestWidth, requestHeight))
                log("start 请求 #$attempt，等待 OK…")
                lock.withLock {
                    val deadline = System.currentTimeMillis() + START_RETRY_MS
                    var remain = deadline - System.currentTimeMillis()
                    while (negotiated == null && failure == null && !closed.get() && remain > 0) {
                        startReady.await(remain, TimeUnit.MILLISECONDS)
                        remain = deadline - System.currentTimeMillis()
                    }
                    failure?.let { throw it }
                    negotiated?.let {
                        if (!it.isJpeg) log("注意：仪表模式字=${it.encoding}（非 420 标准值），继续按 JPEG 推流")
                        log("协商成功 ${it.width}x${it.height}")
                        return it
                    }
                }
            }
            throw IOException(
                "仪表未返回 OK 参数。请检查：①仪表停在「手机互联/投屏」页面 ②手机连的是 ZXMOTO 热点 " +
                    "③官方 App 已退出未占用连接"
            )
        } catch (e: Exception) {
            close()
            throw e
        }
    }

    /** 等待发送许可（ack 或超时兜底），发一帧 JPEG。 */
    fun sendJpeg(jpeg: ByteArray) {
        lock.withLock {
            val deadline = System.currentTimeMillis() + ACK_FALLBACK_MS
            while (!permit && failure == null && !closed.get()) {
                val remain = deadline - System.currentTimeMillis()
                if (remain <= 0 || !ackReady.await(remain, TimeUnit.MILLISECONDS)) break
            }
            failure?.let { throw it }
            if (closed.get()) throw IOException("会话已关闭")
            permit = false
        }
        val ms = (System.currentTimeMillis() - startedAt).toInt()
        writeChannel(video!!, EryaProtocol.jpegPacket(ms, jpeg))
        val n = frames.incrementAndGet()
        if (n == 1L || n % 100L == 0L) log("已发 $n 帧（最近一帧 ${jpeg.size / 1024}KB）")
    }

    fun healthCheck() {
        failure?.let { throw it }
        if (closed.get()) throw IOException("会话已关闭")
        if (System.currentTimeMillis() - lastReplyAt.get() > SILENCE_LIMIT_MS) {
            throw IOException("仪表超过 ${SILENCE_LIMIT_MS / 1000} 秒无响应")
        }
    }

    fun close() {
        if (closed.getAndSet(true)) return
        lock.withLock { ackReady.signalAll(); startReady.signalAll() }
        try { video?.let { runCatching { it.getOutputStream().apply { write(EryaProtocol.stopPacket()); flush() } } } } catch (_: Exception) {}
        runCatching { video?.close() }
        runCatching { control?.close() }
    }

    // ---------------- 内部 ----------------

    private fun connectChannel(port: Int, isControl: Boolean): Socket {
        val name = if (isControl) "控制" else "画面"
        for (attempt in 1..3) {
            if (closed.get()) throw IOException("会话已关闭")
            // 绑定到指定 Wi-Fi 网络：仪表热点无外网时系统默认网络是蜂窝，
            // 普通 Socket() 会走蜂窝路由连不上 192.168.21.x，必须用 Wi-Fi 网络的 socketFactory
            val s = if (net != null) {
                try { net.socketFactory.createSocket() } catch (e: Exception) { Socket() }
            } else Socket()
            log("连接${name}通道 $host:$port（第 $attempt 次）")
            try {
                s.connect(InetSocketAddress(host, port), 4000)
                s.soTimeout = READ_TIMEOUT_MS
                s.tcpNoDelay = false
                log("${name}通道已连接")
                return s
            } catch (e: Exception) {
                runCatching { s.close() }
                val refused = e is java.net.ConnectException || e.message?.contains("ECONNREFUSED") == true
                if (!refused) {
                    throw IOException("${name}通道 $port 连接失败：${e.message}。请确认手机已连上仪表 Wi-Fi（ZXMOTO 开头的热点）")
                }
                log("${name}端口被拒绝（未监听），重试…")
                Thread.sleep(START_RETRY_MS)
            }
        }
        throw IOException(
            "${name}端口 $port 拒绝连接。请确认：仪表已开机并进入「手机互联」页（双摇臂版在仪表设置菜单打开互联开关后再进互联页）"
        )
    }

    @Synchronized
    private fun writeChannel(socket: Socket, bytes: ByteArray) {
        val os = socket.getOutputStream()
        os.write(bytes)
        os.flush()
    }

    private fun channelLoop(socket: Socket, control: Boolean) {
        val name = if (control) "控制" else "画面"
        try {
            val dis = DataInputStream(socket.getInputStream())
            if (control) controlLoop(dis) else videoLoop(dis)
        } catch (e: Exception) {
            if (!closed.get()) {
                log("${name}通道断开：${e.message}")
                fail(e as? IOException ?: IOException(e))
            }
        }
    }

    /** 控制通道：'E','Y' 大端长度头 JSON 帧。 */
    private fun controlLoop(dis: DataInputStream) {
        while (!closed.get()) {
            val head = readWithTimeout(dis, ByteArray(2), timeoutMs = 2000) ?: continue
            if (!(head[0] == 0x45.toByte() && head[1] == 0x59.toByte())) continue  // 粘包容错
            val lens = ByteArray(8)
            if (readWithTimeout(dis, lens, timeoutMs = 5000) == null) continue
            var jsonLen = 0; var extraLen = 0
            for (i in 0..3) jsonLen = (jsonLen shl 8) or (lens[i].toInt() and 0xFF)
            for (i in 4..7) extraLen = (extraLen shl 8) or (lens[i].toInt() and 0xFF)
            if (jsonLen <= 0 || jsonLen > 65536 || extraLen > EryaProtocol.MAX_PAYLOAD) continue
            val body = ByteArray(jsonLen)
            if (readWithTimeout(dis, body, timeoutMs = 5000) == null) continue
            if (extraLen > 0) {
                val extra = ByteArray(extraLen)
                readWithTimeout(dis, extra, timeoutMs = 5000)
            }
            val json = runCatching { JSONObject(String(body, Charsets.UTF_8)) }.getOrNull() ?: continue
            val funName = json.optString("fun", "")
            if (funName in setOf("mirrorControl", "closeHeart", "funSwitch", "active")) {
                log("控制事件 fun=$funName")
            }
            lastReplyAt.set(System.currentTimeMillis())
            if (funName == "mirrorControl" && json.optString("type") == "0") {
                fail(IOException("仪表请求停止投屏"))
                return
            }
        }
    }

    /** 视频通道：OK 参数 / 事件（ack 解锁发送）。 */
    private fun videoLoop(dis: DataInputStream) {
        while (!closed.get()) {
            val reply = try {
                EryaProtocol.readReply { n ->
                    val buf = ByteArray(n)
                    dis.readFully(buf)
                    buf
                }
            } catch (e: SocketTimeoutException) {
                continue    // 无响应的读超时不算致命，继续
            } catch (e: Exception) {
                if (!closed.get()) fail(IOException("画面读取失败:${e.message}"))
                return
            }
            lastReplyAt.set(System.currentTimeMillis())
            lock.withLock {
                when (reply) {
                    is EryaProtocol.Reply.Ok -> {
                        if (negotiated != null && negotiated != reply.p) {
                            fail(IOException("仪表参数改变，请重新投屏"))
                        } else {
                            negotiated = reply.p
                        }
                        startReady.signalAll()
                    }
                    is EryaProtocol.Reply.Event -> {
                        if (reply.json.has("ack") || reply.json.has("ver")) {
                            permit = true
                            ackReady.signalAll()
                        }
                    }
                    EryaProtocol.Reply.Touch -> Unit
                }
            }
        }
    }

    /** 逐 available 轮询的带超时读取（不用 soTimeout，避免破坏其他线程）。 */
    private fun readWithTimeout(dis: DataInputStream, buf: ByteArray, timeoutMs: Int): ByteArray? {
        var got = 0
        val deadline = System.currentTimeMillis() + timeoutMs
        while (got < buf.size) {
            val avail = try { dis.available() } catch (e: Exception) { return null }
            if (avail > 0) {
                val take = minOf(avail, buf.size - got)
                var done = 0
                while (done < take) {
                    val r = dis.read(buf, got + done, take - done)
                    if (r < 0) return null
                    done += r
                }
                got += take
            } else {
                if (System.currentTimeMillis() > deadline) return null
                Thread.sleep(5)
            }
        }
        return buf
    }

    private fun fail(e: IOException) {
        lock.withLock {
            if (failure == null) failure = e
            ackReady.signalAll(); startReady.signalAll()
        }
    }
}
