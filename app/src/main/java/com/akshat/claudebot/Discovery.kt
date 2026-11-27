package com.akshat.claudebot

import android.content.Context
import android.net.wifi.WifiManager
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetSocketAddress

/**
 * Finds the laptop brain automatically: brain_server.py broadcasts
 * "CLAUDEBOT ws://<ip>:<port>" on UDP port 8767 every 2 seconds.
 * So when Wi-Fi / hotspot changes, nobody has to type the address again.
 */
class Discovery(private val ctx: Context, private val onFound: (String) -> Unit) {
    @Volatile private var running = false
    private var socket: DatagramSocket? = null
    private var lock: WifiManager.MulticastLock? = null

    fun start() {
        if (running) return
        running = true
        try {
            val wm = ctx.applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
            lock = wm.createMulticastLock("claudebot-discovery").apply { setReferenceCounted(false); acquire() }
        } catch (_: Exception) {}
        Thread {
            while (running) {
                try {
                    val s = DatagramSocket(null).apply {
                        reuseAddress = true
                        broadcast = true
                        soTimeout = 5000
                        bind(InetSocketAddress(8767))
                    }
                    socket = s
                    val buf = ByteArray(256)
                    while (running) {
                        val p = DatagramPacket(buf, buf.size)
                        try { s.receive(p) } catch (_: java.net.SocketTimeoutException) { continue }
                        val msg = String(p.data, 0, p.length).trim()
                        if (msg.startsWith("CLAUDEBOT ws://")) onFound(msg.removePrefix("CLAUDEBOT ").trim())
                    }
                    s.close()
                } catch (_: Exception) {
                    try { Thread.sleep(3000) } catch (_: InterruptedException) {}
                }
            }
        }.apply { isDaemon = true; name = "discovery" }.start()
    }

    fun stop() {
        running = false
        try { socket?.close() } catch (_: Exception) {}
        try { lock?.release() } catch (_: Exception) {}
    }
}
