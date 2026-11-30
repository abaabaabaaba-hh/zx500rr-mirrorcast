package com.zx.mirrorcast

import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.IOException
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.max
import kotlin.math.min

/**
 * 张雪 500RR 仪表「手机互联」Erya wire protocol。
 * 协议规格参考 xmz28/CarWithin（AGPL-3.0）ZX-MOTO 分支公开实现及 Issue #89 车主实测。
 */
object EryaProtocol {
    const val MAX_PAYLOAD = 2 * 1024 * 1024

    data class Parameters(val width: Int, val height: Int, val encoding: Int) {
        val isJpeg: Boolean get() = encoding == 420
    }

    sealed class Reply {
        class Ok(val p: Parameters) : Reply()
        class Event(val json: JSONObject) : Reply()
        object Touch : Reply()
    }

    class ProtocolException(msg: String) : IOException(msg)

    /** 手机→仪表通用帧（视频通道）：AA BB CC fn 00000000 lenLE32 payload。 */
    fun packet(fn: Int, payload: ByteArray = ByteArray(0)): ByteArray {
        require(payload.size <= MAX_PAYLOAD) { "payload too large: ${payload.size}" }
        val out = ByteBuffer.allocate(12 + payload.size).order(ByteOrder.LITTLE_ENDIAN)
        out.put(byteArrayOf(0xAA.toByte(), 0xBB.toByte(), 0xCC.toByte(), fn.toByte(), 0, 0, 0, 0))
        out.putInt(payload.size)
        out.put(payload)
        return out.array()
    }

    /** fn=4：发起协商，短边/长边各 u16LE。 */
    fun startPacket(width: Int, height: Int): ByteArray {
        val short = min(width, height)
        val long = max(width, height)
        val p = ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN)
        p.putShort(short.toShort())
        p.putShort(long.toShort())
        return packet(4, p.array())
    }

    fun stopPacket(): ByteArray = packet(5)

    /** fn=7：JPEG 帧，时间戳为会话起始以来毫秒 u32LE。 */
    fun jpegPacket(ms: Int, jpeg: ByteArray): ByteArray {
        val body = ByteBuffer.allocate(4 + jpeg.size).order(ByteOrder.LITTLE_ENDIAN)
        body.putInt(ms)
        body.put(jpeg)
        return packet(7, body.array())
    }

    /** 控制通道时间同步：45 59 jsonLenBE32 extraLenBE32 json。 */
    fun timeSyncPacket(): ByteArray {
        val offsetHours = java.util.TimeZone.getDefault().getOffset(System.currentTimeMillis()) / 3_600_000
        val json = JSONObject()
            .put("data", JSONObject()
                .put("timeZone", offsetHours.toString())
                .put("timestamp", (System.currentTimeMillis() / 1000).toString()))
            .put("fun", "time")
        val body = json.toString().toByteArray(Charsets.UTF_8)
        val out = ByteBuffer.allocate(10 + body.size).order(ByteOrder.BIG_ENDIAN)
        out.put(byteArrayOf(0x45, 0x59))
        out.putInt(body.size)
        out.putInt(0)
        out.put(body)
        return out.array()
    }

    /** 从 read 闭包读一个响应。read 需保证精确返回 n 字节或抛异常。 */
    fun readReply(read: (Int) -> ByteArray): Reply {
        val prefix = read(2)
        if (prefix[0] == 0x4F.toByte() && prefix[1] == 0x4B.toByte()) {            // "OK"
            val b = read(11)
            fun u16(i: Int) = (b[i].toInt() and 0xFF) or ((b[i + 1].toInt() and 0xFF) shl 8)
            val w = (u16(4) + 1) and 1.inv()
            val h = (u16(6) + 1) and 1.inv()
            if (w !in 16..2560 || h !in 16..2560 || w * h > 4_194_304) {
                throw ProtocolException("仪表尺寸异常: ${w}x${h}")
            }
            return Reply.Ok(Parameters(w, h, u16(9)))
        }
        if (prefix[0] == 0x54.toByte() && prefix[1] == 0x50.toByte()) {            // "TP"
            read(13)
            return Reply.Touch
        }
        if (prefix[0] != 0xAA.toByte() || prefix[1] != 0xBB.toByte()) {
            throw ProtocolException(
                "响应帧头不匹配: " + prefix.joinToString(" ") { String.format("%02X", it) }
            )
        }
        val header = read(10)
        if (header[0] != 0xCC.toByte() || header[1] != 0x0F.toByte()) {
            throw ProtocolException("响应功能字不匹配")
        }
        var len = 0
        for (i in 0..3) len = len or ((header[6 + i].toInt() and 0xFF) shl (8 * i))
        if (len <= 0 || len > 4096) throw ProtocolException("响应长度异常: $len")
        val body = read(len)
        return try {
            Reply.Event(JSONObject(String(body, Charsets.UTF_8)))
        } catch (e: Exception) {
            throw ProtocolException("响应 JSON 解析失败: $e")
        }
    }
}
