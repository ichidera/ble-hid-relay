package com.example.remoteinput.relay

import android.util.Log
import com.example.remoteinput.bluetooth.BluetoothHidManager
import org.json.JSONObject
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.atomic.AtomicBoolean

/**
 * AdbRelayServer
 * ==============
 * Listens on TCP port 47600 (same port ADB forwards from the PC).
 * Parses newline-delimited JSON from the PC relay_controller.c app.
 * Translates each message into a BluetoothHidManager call, which
 * fires the BLE HID report to Device B.
 *
 * Protocol (same as relay-hid / relay_controller.c):
 *   {"t":"hello","token":"relay1234"}           // handshake
 *   {"t":"key","code":4,"mods":0}               // key press (HID code)
 *   {"t":"key","code":0,"mods":0}               // key release
 *   {"t":"move","dx":5,"dy":-3}                 // mouse move (relative)
 *   {"t":"button","b":"left","down":true}        // mouse button
 *   {"t":"button","b":"right","down":false}
 *   {"t":"scroll","dy":1}                        // scroll wheel
 *   {"t":"click","b":"left"}                     // press+release
 *
 * Usage:
 *   val server = AdbRelayServer(hidManager)
 *   server.start()          // call from a coroutine or background thread
 *   server.stop()           // call on app destroy
 */
class AdbRelayServer(private val hid: BluetoothHidManager) {

    companion object {
        private const val TAG      = "AdbRelay"
        private const val PORT     = 47600
        private const val TOKEN    = "relay1234"   // must match relay_controller.c

        /* Mouse button bitmasks matching the HID descriptor in BluetoothHidManager */
        private const val BTN_LEFT   = 0x01
        private const val BTN_RIGHT  = 0x02
        private const val BTN_MIDDLE = 0x04
    }

    private val running = AtomicBoolean(false)
    private var serverSocket: ServerSocket? = null
    private var serverThread: Thread? = null

    /* Tracks held modifier state across messages */
    @Volatile private var modifiers: Int = 0

    fun start() {
        if (running.getAndSet(true)) return
        serverThread = Thread({ acceptLoop() }, "AdbRelayServer").apply {
            isDaemon = true
            start()
        }
        Log.i(TAG, "Server starting on port $PORT")
    }

    fun stop() {
        running.set(false)
        serverSocket?.close()
        serverThread?.interrupt()
        Log.i(TAG, "Server stopped")
    }

    val isRunning: Boolean get() = running.get()

    /* ── Accept loop: one client at a time (PC app) ─────────────── */

    private fun acceptLoop() {
        try {
            serverSocket = ServerSocket(PORT).also {
                it.reuseAddress = true
                Log.i(TAG, "Listening on port $PORT")
            }
            while (running.get()) {
                val client = serverSocket!!.accept()
                Log.i(TAG, "PC connected: ${client.inetAddress.hostAddress}")
                handleClient(client)
                Log.i(TAG, "PC disconnected")
            }
        } catch (e: Exception) {
            if (running.get()) Log.e(TAG, "Server error: ${e.message}")
        }
    }

    /* ── Per-client read loop ───────────────────────────────────── */

    private fun handleClient(socket: Socket) {
        var authenticated = false
        try {
            socket.tcpNoDelay = true
            val reader = BufferedReader(InputStreamReader(socket.getInputStream(), Charsets.UTF_8))

            while (running.get() && !socket.isClosed) {
                val line = reader.readLine() ?: break   // null = EOF
                if (line.isBlank()) continue

                val msg = try { JSONObject(line) } catch (e: Exception) {
                    Log.w(TAG, "Bad JSON: $line"); continue
                }

                val type = msg.optString("t")

                /* First message must be hello with correct token */
                if (!authenticated) {
                    if (type == "hello" && msg.optString("token") == TOKEN) {
                        authenticated = true
                        socket.getOutputStream().write("ok\n".toByteArray())
                        socket.getOutputStream().flush()
                        Log.i(TAG, "PC authenticated")
                    } else {
                        Log.w(TAG, "Auth failed — wrong token or not hello")
                        break
                    }
                    continue
                }

                dispatch(type, msg)
            }
        } catch (e: Exception) {
            if (running.get()) Log.d(TAG, "Client error: ${e.message}")
        } finally {
            runCatching { socket.close() }
            /* Release all keys/buttons when PC disconnects */
            releaseAll()
        }
    }

    /* ── Message dispatcher ─────────────────────────────────────── */

    private fun dispatch(type: String, msg: JSONObject) {
        when (type) {

            "key" -> {
                val code = msg.optInt("code", 0)
                val mods = msg.optInt("mods", 0)
                modifiers = mods
                if (code == 0) {
                    /* Key release */
                    hid.sendKeyUp()
                } else {
                    /* Key press — sendKeyDown holds the key, caller sends keyUp */
                    hid.sendKeyDown(mods, code)
                    /* Auto-release after 50ms so Device B registers the keypress */
                    Thread.sleep(50)
                    hid.sendKeyUp()
                }
            }

            "move" -> {
                val dx = msg.optInt("dx", 0)
                val dy = msg.optInt("dy", 0)
                hid.sendMouseMove(dx, dy)
            }

            "button" -> {
                val btn  = msg.optString("b").toButtonBit()
                val down = msg.optBoolean("down", false)
                if (btn != 0) hid.sendMouseButton(btn, down)
            }

            "click" -> {
                val btn = msg.optString("b").toButtonBit()
                if (btn != 0) hid.sendMouseClick(btn)
            }

            "volume" -> {
                when (msg.optString("dir")) {
                    "up"        -> hid.sendVolumeUp()
                    "down"      -> hid.sendVolumeDown()
                    "mute"      -> hid.sendMute()
                    "playpause" -> hid.sendPlayPause()
                }
            }

            "scroll" -> {
                val dy = msg.optInt("dy", 0)
                hid.sendScroll(dy)
            }

            else -> Log.v(TAG, "Unknown message type: $type")
        }
    }

    /* Release everything — called on disconnect */
    private fun releaseAll() {
        hid.sendKeyUp()
        hid.sendMouseButton(BTN_LEFT,   false)
        hid.sendMouseButton(BTN_RIGHT,  false)
        hid.sendMouseButton(BTN_MIDDLE, false)
        modifiers = 0
    }

    private fun String.toButtonBit(): Int = when (this) {
        "left"   -> BTN_LEFT
        "right"  -> BTN_RIGHT
        "middle" -> BTN_MIDDLE
        else     -> 0
    }
}
