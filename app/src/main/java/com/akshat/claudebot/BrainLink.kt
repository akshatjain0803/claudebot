package com.akshat.claudebot

import android.os.Handler
import android.os.Looper
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONObject
import java.util.concurrent.TimeUnit

/** Wi-Fi link to the brain server on the laptop (WebSocket, auto-reconnect). */
class BrainLink(
    private val url: () -> String,
    private val onMessage: (JSONObject) -> Unit,
    private val onConnected: (Boolean) -> Unit,
) {
    val client: OkHttpClient = OkHttpClient.Builder()
        .pingInterval(15, TimeUnit.SECONDS)
        .connectTimeout(5, TimeUnit.SECONDS)
        .build()

    private val handler = Handler(Looper.getMainLooper())
    @Volatile private var ws: WebSocket? = null
    @Volatile private var generation = 0
    @Volatile var connected = false
        private set
    @Volatile private var running = false

    fun start() {
        running = true
        connect()
    }

    fun reconnectNow() {
        generation++
        ws?.cancel()
        ws = null
        setConnected(false)
        connect()
    }

    private fun setConnected(c: Boolean) {
        if (connected != c) {
            connected = c
            onConnected(c)
        }
    }

    private fun scheduleReconnect(gen: Int) {
        handler.postDelayed({ if (running && gen == generation) connect() }, 3000)
    }

    private fun connect() {
        if (!running) return
        val gen = generation
        val request = try {
            Request.Builder().url(url()).build()
        } catch (e: Exception) {
            scheduleReconnect(gen)
            return
        }
        ws = client.newWebSocket(request, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                if (gen == generation) setConnected(true)
            }
            override fun onMessage(webSocket: WebSocket, text: String) {
                try { onMessage(JSONObject(text)) } catch (_: Exception) {}
            }
            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) = lost()
            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) = lost()
            private fun lost() {
                if (gen != generation) return
                setConnected(false)
                scheduleReconnect(gen)
            }
        })
    }

    fun send(obj: JSONObject) {
        ws?.send(obj.toString())
    }

    fun stop() {
        running = false
        generation++
        ws?.close(1000, "bye")
    }
}
