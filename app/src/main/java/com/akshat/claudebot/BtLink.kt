package com.akshat.claudebot

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothSocket
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.content.ContextCompat
import java.io.OutputStream
import java.util.UUID
import kotlin.concurrent.thread

/**
 * Bluetooth link from the phone to the robot's HC-05 (paired, PIN 1234).
 * Reconnects automatically; every line from the Arduino is passed to [onLine].
 */
class BtLink(
    private val ctx: Context,
    private val deviceName: () -> String,
    private val onLine: (String) -> Unit,
    private val onConnected: (Boolean) -> Unit,
) {
    private val spp: UUID = UUID.fromString("00001101-0000-1000-8000-00805F9B34FB")
    @Volatile var connected = false
        private set
    @Volatile private var running = false
    @Volatile private var socket: BluetoothSocket? = null
    @Volatile private var out: OutputStream? = null

    fun start() {
        if (running) return
        running = true
        thread(isDaemon = true, name = "bt-link") { loop() }
    }

    private fun hasPermission(): Boolean =
        Build.VERSION.SDK_INT < 31 ||
            ContextCompat.checkSelfPermission(ctx, Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED

    @SuppressLint("MissingPermission")
    private fun loop() {
        while (running) {
            try {
                val adapter = ctx.getSystemService(BluetoothManager::class.java)?.adapter
                val device = if (adapter != null && adapter.isEnabled && hasPermission()) {
                    adapter.bondedDevices.firstOrNull { (it.name ?: "").contains(deviceName(), ignoreCase = true) }
                } else null

                if (device != null) {
                    val s = try {
                        device.createInsecureRfcommSocketToServiceRecord(spp).also { it.connect() }
                    } catch (e: Exception) {
                        device.createRfcommSocketToServiceRecord(spp).also { it.connect() }
                    }
                    socket = s
                    out = s.outputStream
                    connected = true
                    onConnected(true)
                    val reader = s.inputStream.bufferedReader(Charsets.US_ASCII)
                    while (running) {
                        val line = reader.readLine() ?: break
                        val t = line.trim()
                        if (t.isNotEmpty()) onLine(t)
                    }
                }
            } catch (e: Exception) {
                // fall through to reconnect
            } finally {
                closeSocket()
                if (connected) {
                    connected = false
                    onConnected(false)
                }
            }
            if (running) Thread.sleep(1000)          // reconnect fast: a power dip drops the link for ~1 s
        }
    }

    fun send(cmd: String): Boolean {
        val o = out ?: return false
        return try {
            synchronized(this) {
                o.write((cmd.trim() + "\n").toByteArray(Charsets.US_ASCII))
                o.flush()
            }
            true
        } catch (e: Exception) {
            false
        }
    }

    private fun closeSocket() {
        try { socket?.close() } catch (_: Exception) {}
        socket = null
        out = null
    }

    fun stop() {
        running = false
        closeSocket()
    }
}
