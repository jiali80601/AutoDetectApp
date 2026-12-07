package com.example.autodetectapp

import android.os.Handler
import android.os.Looper
import android.util.Log
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONObject
import java.util.concurrent.TimeUnit

/** rosbridge WebSocket client. Publishes std_msgs/String JSON payloads. */
class RosBridgeClient(
    private val listener: (String) -> Unit,
) {
    private val mainHandler = Handler(Looper.getMainLooper())
    private val client = OkHttpClient.Builder()
        .pingInterval(15, TimeUnit.SECONDS)
        .connectTimeout(5, TimeUnit.SECONDS)
        .build()

    private var socket: WebSocket? = null
    private var host: String = ""
    private var port: Int = 9090
    private var generation = 0

    @Volatile
    var connected: Boolean = false
        private set

    @Volatile
    var wantConnected: Boolean = false
        private set

    fun connect(host: String, port: Int) {
        this.host = host
        this.port = port
        wantConnected = true
        openSocket()
    }

    fun disconnect() {
        wantConnected = false
        generation++
        connected = false
        socket?.close(1000, "client disconnect")
        socket = null
        notifyState("已断开")
    }

    fun publishDetections(json: String) {
        publish(RosTopics.DETECTIONS, json, dropIfBacklogged = false)
    }

    fun publishImage(json: String) {
        publish(RosTopics.IMAGE, json, dropIfBacklogged = true)
    }

    fun publishImu(json: String) {
        publish(RosTopics.IMU, json, dropIfBacklogged = true)
    }

    private fun publish(topic: String, data: String, dropIfBacklogged: Boolean) {
        val ws = socket ?: return
        if (!connected) return
        if (dropIfBacklogged && ws.queueSize() > 512 * 1024) return
        val msg = JSONObject()
            .put("op", "publish")
            .put("topic", topic)
            .put("msg", JSONObject().put("data", data))
        ws.send(msg.toString())
    }

    private fun openSocket() {
        val current = ++generation
        socket?.cancel()
        val url = "ws://$host:$port"
        notifyState("正在连接 $url")
        val request = Request.Builder().url(url).build()
        socket = client.newWebSocket(request, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                if (current != generation) return
                connected = true
                advertise(webSocket, RosTopics.DETECTIONS)
                advertise(webSocket, RosTopics.IMAGE)
                advertise(webSocket, RosTopics.IMU)
                notifyState("已连接 $url")
                Log.i(TAG, "rosbridge connected $url")
            }

            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                connected = false
                webSocket.close(code, reason)
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                if (current != generation) return
                connected = false
                if (wantConnected) scheduleReconnect(current, "连接已关闭")
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                if (current != generation) return
                connected = false
                Log.w(TAG, "rosbridge failure", t)
                if (wantConnected) {
                    scheduleReconnect(current, "连接失败：${t.message ?: "未知错误"}")
                }
            }
        })
    }

    private fun scheduleReconnect(gen: Int, reason: String) {
        notifyState("$reason，3 秒后重试")
        mainHandler.postDelayed({
            if (wantConnected && gen == generation) openSocket()
        }, RECONNECT_DELAY_MS)
    }

    private fun advertise(webSocket: WebSocket, topic: String) {
        val msg = JSONObject()
            .put("op", "advertise")
            .put("topic", topic)
            .put("type", "std_msgs/String")
        webSocket.send(msg.toString())
    }

    private fun notifyState(text: String) {
        mainHandler.post { listener(text) }
    }

    companion object {
        private const val TAG = "RosBridge"
        private const val RECONNECT_DELAY_MS = 3_000L
    }
}
