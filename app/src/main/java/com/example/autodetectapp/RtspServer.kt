package com.example.autodetectapp

import android.graphics.Bitmap
import android.graphics.Color
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.util.Base64
import android.util.Log
import java.io.BufferedInputStream
import java.io.InputStream
import java.io.OutputStream
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.thread
import kotlin.concurrent.withLock

/**
 * RtspServer —— App 内置 H.264 RTSP 服务端，chroot / PC 作为拉流端。
 * 链路：分析帧 Bitmap -> MediaCodec(avc) -> NAL -> RTP(UDP 或 RTSP interleaved/TCP)
 * 地址：rtsp://<phone-ip>:8554/live
 */
class RtspServer(
    private val port: Int = 8554,
    private val path: String = "/live",
    private val width: Int,
    private val height: Int,
    private val fps: Int = 15,
) {
    private val tag = "RtspServer"
    private val running = AtomicBoolean(false)
    private var serverSocket: ServerSocket? = null
    private val clients = CopyOnWriteArrayList<Client>()

    private var codec: MediaCodec? = null
    private var sps: ByteArray? = null
    private var pps: ByteArray? = null
    private val encodeLock = ReentrantLock()
    private var frameIndex = 0L

    private class Client(val socket: Socket, val output: OutputStream, val input: InputStream) {
        var tcp: Boolean = false
        var channel: Int = 0
        var host: String = ""
        var rtpPort: Int = 0
        var rtcpPort: Int = 0
        var sessionId: String = ""
        var seq: Int = 1
        var ssrc: Int = 0
        var udp: DatagramSocket? = null
        var playing: Boolean = false
        val writeLock = ReentrantLock()
    }

    fun start() {
        if (!running.compareAndSet(false, true)) return
        try {
            initCodec()
            primeEncoder()
        } catch (e: Exception) {
            Log.w(tag, "编码器初始化失败: " + e.message)
            running.set(false)
            return
        }
        thread(name = "rtsp-accept", isDaemon = true) {
            try {
                serverSocket = ServerSocket(port)
                Log.i(tag, "RTSP 监听 " + port + " 路径 " + path + " " + width + "x" + height + "@" + fps)
                while (running.get()) {
                    val s = serverSocket!!
                        .accept()
                    thread(name = "rtsp-client", isDaemon = true) { handleClient(s) }
                }
            } catch (e: Exception) {
                Log.w(tag, "accept 停止: " + e.message)
            }
        }
    }

    fun stop() {
        running.set(false)
        try { serverSocket?.close() } catch (_: Exception) {}
        for (c in clients) {
            try { c.socket.close() } catch (_: Exception) {}
            try { c.udp?.close() } catch (_: Exception) {}
        }
        clients.clear()
        try {
            codec?.stop()
            codec?.release()
        } catch (_: Exception) {}
        codec = null
    }

    fun hasClient(): Boolean = clients.any { it.playing }

    fun pushFrame(bitmap: Bitmap) {
        if (!running.get() || !hasClient()) return
        if (!encodeLock.tryLock()) return
        try {
            encode(bitmap)
        } catch (e: Exception) {
            Log.w(tag, "编码失败: " + e.message)
        } finally {
            encodeLock.unlock()
        }
    }

    private fun initCodec() {
        val fmt = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, width, height)
        fmt.setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Flexible)
        fmt.setInteger(MediaFormat.KEY_BIT_RATE, 1_500_000)
        fmt.setInteger(MediaFormat.KEY_FRAME_RATE, fps)
        fmt.setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
        val c = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
        c.configure(fmt, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
        c.start()
        codec = c
    }

    private fun primeEncoder() {
        val bmp = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        bmp.eraseColor(Color.BLACK)
        for (i in 0 until 4) {
            encode(bmp)
            Thread.sleep(30)
        }
        bmp.recycle()
        Log.i(tag, "预热完成 sps=" + (sps?.size ?: 0) + " pps=" + (pps?.size ?: 0))
    }

    private fun encode(bitmap: Bitmap) {
        val c = codec ?: return
        val inIdx = c.dequeueInputBuffer(0)
        if (inIdx < 0) return
        val buf = c.getInputBuffer(inIdx)!!
        buf.clear()
        val yuv = rgbaToI420(bitmap)
        if (yuv.size > buf.capacity()) {
            c.queueInputBuffer(inIdx, 0, 0, 0, 0)
            return
        }
        buf.put(yuv)
        c.queueInputBuffer(inIdx, 0, yuv.size, frameIndex * 1_000_000L / fps, 0)
        frameIndex++
        val info = MediaCodec.BufferInfo()
        while (true) {
            val outIdx = c.dequeueOutputBuffer(info, 0)
            if (outIdx == MediaCodec.INFO_TRY_AGAIN_LATER) break
            if (outIdx < 0) continue
            val out = c.getOutputBuffer(outIdx)!!
            val data = ByteArray(info.size)
            out.get(data)
            c.releaseOutputBuffer(outIdx, false)
            if (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0) {
                parseSpsPps(data)
            } else if (data.isNotEmpty()) {
                for (nal in extractNals(data)) {
                    if (nal.isEmpty()) continue
                    val nalType = nal[0].toInt() and 0x1F
                    if (nalType == 5) {
                        // IDR：先补 SPS/PPS，保证解码器能立刻解
                        sps?.let { sendNal(it, info.presentationTimeUs) }
                        pps?.let { sendNal(it, info.presentationTimeUs) }
                    }
                    sendNal(nal, info.presentationTimeUs)
                }
            }
        }
    }

    /** 从编码输出里提取裸 NAL（去掉 start code / 4 字节长度前缀） */
    private fun extractNals(buf: ByteArray): List<ByteArray> {
        val out = ArrayList<ByteArray>()
        if (buf.size < 5) return out
        val annexB = (buf[0].toInt() and 0xFF) == 0 && (buf[1].toInt() and 0xFF) == 0 &&
            ((buf[2].toInt() and 0xFF) == 1 ||
                ((buf[2].toInt() and 0xFF) == 0 && (buf[3].toInt() and 0xFF) == 1))
        if (annexB) {
            return splitNals(buf)
        }
        var i = 0
        while (i + 4 <= buf.size) {
            val len = ((buf[i].toInt() and 0xFF) shl 24) or ((buf[i + 1].toInt() and 0xFF) shl 16) or
                ((buf[i + 2].toInt() and 0xFF) shl 8) or (buf[i + 3].toInt() and 0xFF)
            if (len <= 0 || i + 4 + len > buf.size) break
            out.add(buf.copyOfRange(i + 4, i + 4 + len))
            i += 4 + len
        }
        return out
    }

    private fun splitNals(buf: ByteArray): List<ByteArray> {
        val nals = ArrayList<ByteArray>()
        var i = 0
        var nalStart = -1
        while (i < buf.size - 2) {
            val b0 = buf[i].toInt() and 0xFF
            val b1 = buf[i + 1].toInt() and 0xFF
            val b2 = buf[i + 2].toInt() and 0xFF
            val b3 = if (i + 3 < buf.size) buf[i + 3].toInt() and 0xFF else -1
            if (b0 == 0 && b1 == 0 && b2 == 0 && b3 == 1) {
                if (nalStart >= 0 && i > nalStart) nals.add(buf.copyOfRange(nalStart, i))
                i += 4
                nalStart = i
            } else if (b0 == 0 && b1 == 0 && b2 == 1) {
                if (nalStart >= 0 && i > nalStart) nals.add(buf.copyOfRange(nalStart, i))
                i += 3
                nalStart = i
            } else {
                i++
            }
        }
        if (nalStart in 0 until buf.size) nals.add(buf.copyOfRange(nalStart, buf.size))
        return nals
    }

    private fun parseSpsPps(cfg: ByteArray) {
        var hasStartCode = false
        for (i in 0 until cfg.size - 2) {
            if ((cfg[i].toInt() and 0xFF) == 0 && (cfg[i + 1].toInt() and 0xFF) == 0 &&
                (cfg[i + 2].toInt() and 0xFF) == 1
            ) {
                hasStartCode = true
                break
            }
        }
        if (hasStartCode) {
            for (nal in splitNals(cfg)) {
                if (nal.isEmpty()) continue
                when (nal[0].toInt() and 0x1F) {
                    7 -> sps = nal
                    8 -> pps = nal
                }
            }
        } else {
            var i = 0
            while (i + 4 < cfg.size) {
                val len = ((cfg[i].toInt() and 0xFF) shl 24) or ((cfg[i + 1].toInt() and 0xFF) shl 16) or
                    ((cfg[i + 2].toInt() and 0xFF) shl 8) or (cfg[i + 3].toInt() and 0xFF)
                if (len <= 0 || i + 4 + len > cfg.size) break
                val nal = cfg.copyOfRange(i + 4, i + 4 + len)
                if (nal.isNotEmpty()) {
                    when (nal[0].toInt() and 0x1F) {
                        7 -> sps = nal
                        8 -> pps = nal
                    }
                }
                i += 4 + len
            }
        }
        Log.i(tag, "csd 解析: sps=" + (sps?.size ?: 0) + " pps=" + (pps?.size ?: 0))
    }

    private fun sendNal(nal: ByteArray, ptsUs: Long) {
        val ts = ((ptsUs * 90) / 1000).toInt()
        val maxPayload = 1200
        val packets = ArrayList<ByteArray>()
        if (nal.size <= maxPayload) {
            packets.add(nal)
        } else {
            val header = nal[0]
            val nri = header.toInt() and 0x60
            var off = 1
            while (off < nal.size) {
                val chunk = minOf(maxPayload - 2, nal.size - off)
                val fu = ByteArray(2 + chunk)
                fu[0] = (nri or 28).toByte()
                var indicator = header.toInt() and 0x1F
                if (off == 1) indicator = indicator or 0x80
                if (off + chunk >= nal.size) indicator = indicator or 0x40
                fu[1] = indicator.toByte()
                System.arraycopy(nal, off, fu, 2, chunk)
                packets.add(fu)
                off += chunk
            }
        }
        for (cl in clients) {
            if (!cl.playing) continue
            var addr: InetAddress? = null
            if (!cl.tcp) {
                addr = try { InetAddress.getByName(cl.host) } catch (_: Exception) { continue }
                if (cl.udp == null) continue
            }
            for (payload in packets) {
                val pkt = ByteArray(12 + payload.size)
                pkt[0] = 0x80.toByte()
                pkt[1] = 96.toByte()
                pkt[2] = ((cl.seq shr 8) and 0xFF).toByte()
                pkt[3] = (cl.seq and 0xFF).toByte()
                pkt[4] = ((ts shr 24) and 0xFF).toByte()
                pkt[5] = ((ts shr 16) and 0xFF).toByte()
                pkt[6] = ((ts shr 8) and 0xFF).toByte()
                pkt[7] = (ts and 0xFF).toByte()
                pkt[8] = ((cl.ssrc shr 24) and 0xFF).toByte()
                pkt[9] = ((cl.ssrc shr 16) and 0xFF).toByte()
                pkt[10] = ((cl.ssrc shr 8) and 0xFF).toByte()
                pkt[11] = (cl.ssrc and 0xFF).toByte()
                System.arraycopy(payload, 0, pkt, 12, payload.size)
                try {
                    if (cl.tcp) {
                        val hdr = ByteArray(4)
                        hdr[0] = 0x24
                        hdr[1] = cl.channel.toByte()
                        hdr[2] = ((pkt.size shr 8) and 0xFF).toByte()
                        hdr[3] = (pkt.size and 0xFF).toByte()
                        cl.writeLock.withLock {
                            cl.output.write(hdr)
                            cl.output.write(pkt)
                            cl.output.flush()
                        }
                    } else {
                        val udp = cl.udp
                        if (udp != null && addr != null) {
                            udp.send(DatagramPacket(pkt, pkt.size, addr, cl.rtpPort))
                        }
                    }
                    cl.seq = (cl.seq + 1) and 0xFFFF
                } catch (_: Exception) {}
            }
        }
    }

    private fun handleClient(s: Socket) {
        val cl = Client(s, s.getOutputStream(), BufferedInputStream(s.getInputStream()))
        clients.add(cl)
        try {
            while (running.get()) {
                val req = readRequest(cl.input) ?: break
                if (req.isEmpty()) continue
                val firstLine = req[0]
                val headers = HashMap<String, String>()
                for (line in req.drop(1)) {
                    val idx = line.indexOf(':')
                    if (idx > 0) headers[line.substring(0, idx).trim().lowercase()] = line.substring(idx + 1).trim()
                }
                val method = firstLine.substringBefore(" ")
                val cseq = headers["cseq"] ?: "1"
                when (method) {
                    "OPTIONS" -> respond(cl.output, cseq, "Public: OPTIONS, DESCRIBE, SETUP, PLAY, TEARDOWN, GET_PARAMETER")
                    "DESCRIBE" -> describe(cl.output, cseq)
                    "SETUP" -> setup(cl, headers, cseq)
                    "PLAY" -> {
                        cl.playing = true
                        if (cl.sessionId.isEmpty()) cl.sessionId = "%08X".format(System.nanoTime() and 0xFFFFFFFFL)
                        respond(
                            cl.output, cseq,
                            "Session: " + cl.sessionId + ";timeout=60",
                            "RTP-Info: url=rtsp://" + cl.host + ":" + port + path + "/track1;seq=" + cl.seq + ";rtptime=0",
                        )
                        Log.i(tag, "PLAY " + cl.host + ":" + cl.rtpPort + " tcp=" + cl.tcp)
                    }
                    "PAUSE" -> {
                        cl.playing = false
                        respond(cl.output, cseq, "Session: " + cl.sessionId)
                    }
                    "TEARDOWN" -> {
                        cl.playing = false
                        respond(cl.output, cseq, "Session: " + cl.sessionId)
                        break
                    }
                    "GET_PARAMETER" -> respond(cl.output, cseq, "Session: " + cl.sessionId)
                    else -> respond(cl.output, cseq, "")
                }
            }
        } catch (e: Exception) {
            Log.d(tag, "客户端结束: " + e.message)
        } finally {
            cl.playing = false
            clients.remove(cl)
            try { cl.socket.close() } catch (_: Exception) {}
            try { cl.udp?.close() } catch (_: Exception) {}
        }
    }

    private fun readRequest(input: InputStream): List<String>? {
        val all = StringBuilder()
        val line = StringBuilder()
        while (true) {
            val b = input.read()
            if (b < 0) return null
            if (b == 10) {
                val l = line.toString().trimEnd('\r')
                if (l.isEmpty()) return all.toString().split("\n").filter { it.isNotEmpty() }
                all.append(l).append("\n")
                line.setLength(0)
            } else {
                line.append(b.toChar())
            }
            if (all.length > 8192) return null
        }
    }

    private fun respond(out: OutputStream, cseq: String, vararg extra: String) {
        val sb = StringBuilder()
        sb.append("RTSP/1.0 200 OK\r\n")
        sb.append("CSeq: ").append(cseq).append("\r\n")
        sb.append("Server: PixelRtsp/1.0\r\n")
        for (e in extra) sb.append(e).append("\r\n")
        sb.append("\r\n")
        out.write(sb.toString().toByteArray())
        out.flush()
    }

    private fun describe(out: OutputStream, cseq: String) {
        val spsB64 = sps?.let { Base64.encodeToString(it, Base64.NO_WRAP) } ?: ""
        val ppsB64 = pps?.let { Base64.encodeToString(it, Base64.NO_WRAP) } ?: ""
        val sdp = StringBuilder()
        sdp.append("v=0\r\n")
        sdp.append("o=- 0 0 IN IP4 127.0.0.1\r\n")
        sdp.append("s=Pixel Camera\r\n")
        sdp.append("c=IN IP4 0.0.0.0\r\n")
        sdp.append("t=0 0\r\n")
        sdp.append("m=video 0 RTP/AVP 96\r\n")
        sdp.append("a=rtpmap:96 H264/90000\r\n")
        sdp.append("a=fmtp:96 packetization-mode=1;profile-level-id=42c01f;sprop-parameter-sets=" + spsB64 + "," + ppsB64 + "\r\n")
        sdp.append("a=framesize:96 " + width + "-" + height + "\r\n")
        sdp.append("a=x-dimensions:" + width + "," + height + "\r\n")
        sdp.append("a=control:track1\r\n")
        val body = sdp.toString().toByteArray()
        val head = StringBuilder()
        head.append("RTSP/1.0 200 OK\r\n")
        head.append("CSeq: ").append(cseq).append("\r\n")
        head.append("Content-Type: application/sdp\r\n")
        head.append("Content-Length: ").append(body.size).append("\r\n")
        head.append("\r\n")
        out.write(head.toString().toByteArray())
        out.write(body)
        out.flush()
    }

    private fun setup(cl: Client, headers: Map<String, String>, cseq: String) {
        val transport = headers["transport"] ?: ""
        cl.host = cl.socket.inetAddress.hostAddress ?: "127.0.0.1"
        cl.sessionId = "%08X".format(System.nanoTime() and 0xFFFFFFFFL)
        cl.ssrc = (System.nanoTime() and 0xFFFFFFFFL).toInt()
        if (transport.contains("RTP/AVP/TCP", ignoreCase = true)) {
            val im = Regex("interleaved=(\\d+)-(\\d+)").find(transport)
            cl.tcp = true
            cl.channel = im?.groupValues?.get(1)?.toIntOrNull() ?: 0
            respond(
                cl.output, cseq,
                "Transport: RTP/AVP/TCP;unicast;interleaved=" + cl.channel + "-" + (cl.channel + 1),
                "Session: " + cl.sessionId + ";timeout=60",
            )
            Log.i(tag, "SETUP TCP interleaved=" + cl.channel)
            return
        }
        val m = Regex("client_port=(\\d+)-(\\d+)").find(transport)
        val cport = m?.groupValues?.get(1)?.toIntOrNull() ?: 0
        val rport = m?.groupValues?.get(2)?.toIntOrNull() ?: (cport + 1)
        cl.rtpPort = cport
        cl.rtcpPort = rport
        cl.udp = DatagramSocket()
        val local = cl.udp!!.localPort
        respond(
            cl.output, cseq,
            "Transport: RTP/AVP/UDP;unicast;client_port=" + cport + "-" + rport + ";server_port=" + local + "-" + (local + 1),
            "Session: " + cl.sessionId + ";timeout=60",
        )
        Log.i(tag, "SETUP UDP client_port=" + cport + " server_port=" + local)
    }

    private fun rgbaToI420(bmp: Bitmap): ByteArray {
        val w = bmp.width
        val h = bmp.height
        val argb = IntArray(w * h)
        bmp.getPixels(argb, 0, w, 0, 0, w, h)
        val ySize = w * h
        val uvSize = (w / 2) * (h / 2)
        val out = ByteArray(ySize + uvSize * 2)
        var uIdx = ySize
        var vIdx = ySize + uvSize
        for (j in 0 until h) {
            for (i in 0 until w) {
                val c = argb[j * w + i]
                val r = (c shr 16) and 0xFF
                val g = (c shr 8) and 0xFF
                val b = c and 0xFF
                val y = ((66 * r + 129 * g + 25 * b + 128) shr 8) + 16
                out[j * w + i] = y.coerceIn(0, 255).toByte()
                if (j % 2 == 0 && i % 2 == 0) {
                    val u = ((-38 * r - 74 * g + 112 * b + 128) shr 8) + 128
                    val v = ((112 * r - 94 * g - 18 * b + 128) shr 8) + 128
                    out[uIdx++] = u.coerceIn(0, 255).toByte()
                    out[vIdx++] = v.coerceIn(0, 255).toByte()
                }
            }
        }
        return out
    }
}
