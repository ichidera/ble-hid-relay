package com.example.remoteinput.bluetooth

import android.annotation.SuppressLint
import android.bluetooth.*
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.util.Log
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger

@SuppressLint("MissingPermission")
class BluetoothHidManager private constructor(private val context: Context) {

    companion object {
        private const val TAG = "BluetoothHID"
        const val REQUEST_DISCOVERABLE = 200
        private const val MOUSE_REPORT_INTERVAL_MS = 8L // ~125Hz max report rate

        @Volatile
        private var instance: BluetoothHidManager? = null

        fun getInstance(context: Context): BluetoothHidManager {
            return instance ?: synchronized(this) {
                instance ?: BluetoothHidManager(context.applicationContext).also { instance = it }
            }
        }

        private val HID_REPORT_DESCRIPTOR = byteArrayOf(
            // --- Keyboard ---
            0x05.toByte(), 0x01,
            0x09.toByte(), 0x06,
            0xA1.toByte(), 0x01,
            0x85.toByte(), 0x01,
            0x05.toByte(), 0x07,
            0x19.toByte(), 0xE0.toByte(),
            0x29.toByte(), 0xE7.toByte(),
            0x15.toByte(), 0x00,
            0x25.toByte(), 0x01,
            0x75.toByte(), 0x01,
            0x95.toByte(), 0x08,
            0x81.toByte(), 0x02,
            0x75.toByte(), 0x08,
            0x95.toByte(), 0x01,
            0x81.toByte(), 0x01,
            0x75.toByte(), 0x08,
            0x95.toByte(), 0x06,
            0x15.toByte(), 0x00,
            0x25.toByte(), 0x65,
            0x05.toByte(), 0x07,
            0x19.toByte(), 0x00,
            0x29.toByte(), 0x65,
            0x81.toByte(), 0x00,
            0xC0.toByte(),

            // --- Mouse ---
            0x05.toByte(), 0x01,
            0x09.toByte(), 0x02,
            0xA1.toByte(), 0x01,
            0x85.toByte(), 0x02,
            0x09.toByte(), 0x01,
            0xA1.toByte(), 0x00,
            0x05.toByte(), 0x09,
            0x19.toByte(), 0x01,
            0x29.toByte(), 0x03,
            0x15.toByte(), 0x00,
            0x25.toByte(), 0x01,
            0x75.toByte(), 0x01,
            0x95.toByte(), 0x03,
            0x81.toByte(), 0x02,
            0x75.toByte(), 0x05,
            0x95.toByte(), 0x01,
            0x81.toByte(), 0x01,
            0x05.toByte(), 0x01,
            0x09.toByte(), 0x30,
            0x09.toByte(), 0x31,
            0x15.toByte(), 0x81.toByte(),
            0x25.toByte(), 0x7F,
            0x75.toByte(), 0x08,
            0x95.toByte(), 0x02,
            0x81.toByte(), 0x06,
            0x09.toByte(), 0x38,
            0x15.toByte(), 0x81.toByte(),
            0x25.toByte(), 0x7F,
            0x75.toByte(), 0x08,
            0x95.toByte(), 0x01,
            0x81.toByte(), 0x06,
            0xC0.toByte(),
            0xC0.toByte(),

            // --- Consumer Control (Report ID 3) ---
            // Volume up/down, mute, play/pause — work system-wide on Device B
            0x05.toByte(), 0x0C,          // Usage Page (Consumer)
            0x09.toByte(), 0x01,          // Usage (Consumer Control)
            0xA1.toByte(), 0x01,          // Collection (Application)
            0x85.toByte(), 0x03,          //   Report ID (3)
            0x15.toByte(), 0x00,          //   Logical Minimum (0)
            0x25.toByte(), 0x01,          //   Logical Maximum (1)
            0x75.toByte(), 0x01,          //   Report Size (1 bit)
            0x95.toByte(), 0x07,          //   Report Count (7 buttons)
            0x09.toByte(), 0xB5.toByte(), //   Usage (Scan Next Track)
            0x09.toByte(), 0xB6.toByte(), //   Usage (Scan Previous Track)
            0x09.toByte(), 0xB7.toByte(), //   Usage (Stop)
            0x09.toByte(), 0xCD.toByte(), //   Usage (Play/Pause)
            0x09.toByte(), 0xE2.toByte(), //   Usage (Mute)
            0x09.toByte(), 0xEA.toByte(), //   Usage (Volume Down)
            0x09.toByte(), 0xE9.toByte(), //   Usage (Volume Up)
            0x81.toByte(), 0x02,          //   Input (Data, Variable, Absolute)
            0x95.toByte(), 0x01,          //   Report Count (1 pad bit)
            0x81.toByte(), 0x01,          //   Input (Constant)
            0xC0.toByte()                 // End Collection
        )

        // Consumer Control bit positions in Report ID 3, byte 0
        const val CC_NEXT_TRACK  = 0x01
        const val CC_PREV_TRACK  = 0x02
        const val CC_STOP        = 0x04
        const val CC_PLAY_PAUSE  = 0x08
        const val CC_MUTE        = 0x10
        const val CC_VOLUME_DOWN = 0x20
        const val CC_VOLUME_UP   = 0x40
    }

    interface ConnectionListener {
        fun onConnected(device: BluetoothDevice)
        fun onDisconnected()
        fun onAppRegistered()
        fun onError(message: String)
        fun onStatusUpdate(message: String)
    }

    private val bluetoothManager = context.getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager
    private val bluetoothAdapter: BluetoothAdapter? = bluetoothManager.adapter
    private var hidDevice: BluetoothHidDevice? = null
    private var connectedDevice: BluetoothDevice? = null
    private var listener: ConnectionListener? = null
    private val mainHandler = Handler(Looper.getMainLooper())
    private val executor = Executors.newSingleThreadExecutor()
    @Volatile
    var appRegistered = false
        private set

    // Guard: true while registerApp() is in-flight (result is async via hidCallback).
    // Prevents a second proxy connection racing in and calling registerApp again
    // before the first callback fires — which causes "registerApp result: false".
    @Volatile
    private var registrationPending = false

    private var pendingDevice: BluetoothDevice? = null
    private var profileProxyConnected = false
    private var pendingErrorRunnable: Runnable? = null
    private val connectFailedDevices = mutableSetOf<String>()

    // Remember last connected device for auto-reconnect
    private val prefs: SharedPreferences =
        context.getSharedPreferences("remote_input_prefs", Context.MODE_PRIVATE)
    private val PREF_LAST_DEVICE = "last_device_address"

    // Dedicated thread for sending HID reports
    private val sendThread = HandlerThread("HID-Send").also { it.start() }
    private val sendHandler = Handler(sendThread.looper)

    // Tracked button state so mouse moves preserve held buttons
    @Volatile
    var currentButtons: Int = 0
        private set

    // Mouse move accumulator for throttling
    private val accumDx = AtomicInteger(0)
    private val accumDy = AtomicInteger(0)
    @Volatile
    private var mouseSendScheduled = false

    // Idle wake-up: track last send time to detect BT sniff mode
    @Volatile
    private var lastSendTimeMs = 0L
    private val idleThresholdMs = 2000L // BT enters sniff after ~2s

    val isConnected: Boolean get() = connectedDevice != null
    val pairedDevices: Set<BluetoothDevice> get() = bluetoothAdapter?.bondedDevices ?: emptySet()

    fun setListener(listener: ConnectionListener) {
        this.listener = listener
        // Notify current state immediately so UI is correct on resume
        if (appRegistered && connectedDevice != null) {
            listener.onConnected(connectedDevice!!)
        } else if (appRegistered) {
            listener.onAppRegistered()
        }
    }

    private val hidCallback = object : BluetoothHidDevice.Callback() {
        override fun onAppStatusChanged(pluggedDevice: BluetoothDevice?, registered: Boolean) {
            Log.d(TAG, "App status changed: registered=$registered")
            appRegistered = registered
            registrationPending = false  // callback fired — no longer in-flight
            if (registered) {
                mainHandler.post {
                    listener?.onAppRegistered()
                    if (pendingDevice != null) {
                        val device = pendingDevice
                        pendingDevice = null
                        connectToDevice(device!!)
                    } else if (connectedDevice == null) {
                        // Auto-reconnect to last known device
                        autoReconnectLastDevice()
                    }
                }
            }
        }

        override fun onConnectionStateChanged(device: BluetoothDevice, state: Int) {
            Log.d(TAG, "Connection state: $state for ${device.name}")
            when (state) {
                BluetoothProfile.STATE_CONNECTED -> {
                    connectedDevice = device
                    currentButtons = 0
                    lastSendTimeMs = System.currentTimeMillis()
                    connectFailedDevices.clear()
                    pendingErrorRunnable?.let { mainHandler.removeCallbacks(it) }
                    pendingErrorRunnable = null
                    // Remember this device for auto-reconnect
                    prefs.edit().putString(PREF_LAST_DEVICE, device.address).apply()
                    mainHandler.post { listener?.onConnected(device) }
                }
                BluetoothProfile.STATE_CONNECTING -> {
                    mainHandler.post { listener?.onStatusUpdate("Connecting to ${device.name}...") }
                }
                BluetoothProfile.STATE_DISCONNECTED -> {
                    connectedDevice = null
                    currentButtons = 0
                    mainHandler.post { listener?.onDisconnected() }
                }
            }
        }

        override fun onGetReport(device: BluetoothDevice?, type: Byte, id: Byte, bufferSize: Int) {
            if (id.toInt() == 1) {
                hidDevice?.replyReport(device, type, id, byteArrayOf(0, 0, 0, 0, 0, 0, 0, 0))
            } else if (id.toInt() == 2) {
                hidDevice?.replyReport(device, type, id, byteArrayOf(0, 0, 0, 0))
            } else {
                hidDevice?.reportError(device, BluetoothHidDevice.ERROR_RSP_UNSUPPORTED_REQ)
            }
        }

        override fun onSetReport(device: BluetoothDevice?, type: Byte, id: Byte, data: ByteArray?) {
            hidDevice?.reportError(device, BluetoothHidDevice.ERROR_RSP_SUCCESS)
        }

        override fun onInterruptData(device: BluetoothDevice?, reportId: Byte, data: ByteArray?) {}
    }

    private val serviceListener = object : BluetoothProfile.ServiceListener {
        override fun onServiceConnected(profile: Int, proxy: BluetoothProfile) {
            Log.d(TAG, "HID profile proxy connected")
            hidDevice = proxy as BluetoothHidDevice
            profileProxyConnected = true

            if (!appRegistered && !registrationPending) {
                registrationPending = true
                registerHidApp()
            } else if (appRegistered) {
                Log.d(TAG, "HID already registered — skipping duplicate registerApp")
            } else {
                Log.d(TAG, "Registration already in-flight — skipping duplicate registerApp")
            }
        }

        override fun onServiceDisconnected(profile: Int) {
            Log.d(TAG, "HID profile proxy disconnected")
            hidDevice = null
            connectedDevice = null
            appRegistered = false
            profileProxyConnected = false
            mainHandler.post { listener?.onDisconnected() }
        }
    }

    private fun registerHidApp() {
        val hid = hidDevice ?: return

        val sdp = BluetoothHidDeviceAppSdpSettings(
            "GhostBoard",
            "Phone as Mouse & Keyboard",
            "GhostBoard",
            BluetoothHidDevice.SUBCLASS1_COMBO,
            HID_REPORT_DESCRIPTOR
        )

        val qos = BluetoothHidDeviceAppQosSettings(
            BluetoothHidDeviceAppQosSettings.SERVICE_BEST_EFFORT,
            800, 9, 0, 11250,
            BluetoothHidDeviceAppQosSettings.MAX
        )

        val result = hid.registerApp(sdp, null, qos, executor, hidCallback)
        Log.d(TAG, "registerApp result: $result")
        if (result != true) {
            // Synchronous failure — clear flag so a retry is possible
            registrationPending = false
            mainHandler.post { listener?.onError("Failed to register HID app") }
        }
        // If result == true: registration is async, callback will clear registrationPending
    }

    fun init(): Boolean {
        if (bluetoothAdapter == null) return false
        if (!bluetoothAdapter.isEnabled) {
            listener?.onError("Please enable Bluetooth")
            return false
        }

        // Already initialized and registered
        if (profileProxyConnected && appRegistered) {
            if (connectedDevice != null) {
                mainHandler.post { listener?.onConnected(connectedDevice!!) }
            } else {
                mainHandler.post { listener?.onAppRegistered() }
                // Try to reconnect to last device
                autoReconnectLastDevice()
            }
            return true
        }

        // Profile proxy lost — re-acquire
        return bluetoothAdapter.getProfileProxy(context, serviceListener, BluetoothProfile.HID_DEVICE)
    }

    fun connectToDevice(device: BluetoothDevice) {
        val hid = hidDevice
        if (hid == null || !appRegistered) {
            listener?.onStatusUpdate("Waiting for HID service...")
            pendingDevice = device
            if (!profileProxyConnected) {
                init()
            }
            return
        }

        val currentState = hid.getConnectionState(device)
        if (currentState == BluetoothProfile.STATE_CONNECTED) {
            connectedDevice = device
            listener?.onConnected(device)
            return
        }

        // Cancel any previous pending error
        pendingErrorRunnable?.let { mainHandler.removeCallbacks(it) }
        pendingErrorRunnable = null

        val deviceAddr = device.address

        // If connect() previously failed for this device, don't call it again —
        // Android shows a system "Can't connect" toast each time. Just wait
        // for the PC to connect to us.
        if (deviceAddr in connectFailedDevices) {
            listener?.onStatusUpdate("Waiting for ${device.name} to connect...")
            return
        }

        listener?.onStatusUpdate("Connecting to ${device.name}...")
        val result = hid.connect(device)

        if (!result) {
            connectFailedDevices.add(deviceAddr)
            // Don't show an error immediately — the PC often connects on its own.
            // Just show a waiting message.
            listener?.onStatusUpdate("Waiting for ${device.name} to connect...")
            // After 8 seconds, if still not connected, offer help
            val errorRunnable = Runnable {
                if (connectedDevice == null) {
                    listener?.onError(
                        "Still waiting for connection. Try:\n" +
                        "1. On your PC, go to Bluetooth settings\n" +
                        "2. Remove/forget this phone\n" +
                        "3. Make phone discoverable (tap button below)\n" +
                        "4. On PC, add a new Bluetooth device\n" +
                        "5. Pair and connect from the PC side"
                    )
                }
                pendingErrorRunnable = null
            }
            pendingErrorRunnable = errorRunnable
            mainHandler.postDelayed(errorRunnable, 8000)
        }
    }

    fun getDiscoverableIntent(durationSeconds: Int = 300): Intent {
        return Intent(BluetoothAdapter.ACTION_REQUEST_DISCOVERABLE).apply {
            putExtra(BluetoothAdapter.EXTRA_DISCOVERABLE_DURATION, durationSeconds)
        }
    }

    private fun autoReconnectLastDevice() {
        val lastAddr = prefs.getString(PREF_LAST_DEVICE, null) ?: return
        val device = pairedDevices.firstOrNull { it.address == lastAddr } ?: return
        Log.d(TAG, "Auto-reconnecting to ${device.name} ($lastAddr)")
        connectToDevice(device)
    }

    fun disconnect() {
        val device = connectedDevice ?: return
        hidDevice?.disconnect(device)
    }

    // --- Idle wake-up ---

    /**
     * After idle, BT link enters sniff mode causing the first report to be delayed.
     * Send a no-op report to wake the link before real input.
     */
    private fun wakeIfIdle() {
        val now = System.currentTimeMillis()
        if (now - lastSendTimeMs > idleThresholdMs) {
            val device = connectedDevice ?: return
            // Send empty mouse report to wake BT link
            hidDevice?.sendReport(device, 2, byteArrayOf(currentButtons.toByte(), 0, 0, 0))
        }
        lastSendTimeMs = now
    }

    // --- Mouse input ---

    fun sendMouseMove(dx: Int, dy: Int) {
        if (connectedDevice == null) return
        accumDx.addAndGet(dx)
        accumDy.addAndGet(dy)
        scheduleMouseSend()
    }

    private fun scheduleMouseSend() {
        if (mouseSendScheduled) return
        mouseSendScheduled = true
        sendHandler.postDelayed(mouseFlushRunnable, MOUSE_REPORT_INTERVAL_MS)
    }

    private val mouseFlushRunnable = Runnable {
        mouseSendScheduled = false
        val dx = accumDx.getAndSet(0)
        val dy = accumDy.getAndSet(0)
        if (dx != 0 || dy != 0) {
            wakeIfIdle()
            sendMouseReportNow(currentButtons, dx, dy, 0)
        }
    }

    private fun sendMouseReportNow(buttons: Int, dx: Int, dy: Int, wheel: Int) {
        val device = connectedDevice ?: return
        val report = byteArrayOf(
            buttons.toByte(),
            clampByte(dx),
            clampByte(dy),
            clampByte(wheel)
        )
        hidDevice?.sendReport(device, 2, report)
        lastSendTimeMs = System.currentTimeMillis()
    }

    fun sendMouseClick(button: Int) {
        val device = connectedDevice ?: return
        sendHandler.post {
            wakeIfIdle()
            val dx = accumDx.getAndSet(0)
            val dy = accumDy.getAndSet(0)
            if (dx != 0 || dy != 0) {
                sendMouseReportNow(currentButtons, dx, dy, 0)
            }
            val btnMask = currentButtons or button
            hidDevice?.sendReport(device, 2, byteArrayOf(btnMask.toByte(), 0, 0, 0))
            try { Thread.sleep(50) } catch (_: InterruptedException) {}
            hidDevice?.sendReport(device, 2, byteArrayOf(currentButtons.toByte(), 0, 0, 0))
            lastSendTimeMs = System.currentTimeMillis()
        }
    }

    fun sendMouseButton(button: Int, pressed: Boolean) {
        currentButtons = if (pressed) {
            currentButtons or button
        } else {
            currentButtons and button.inv()
        }
        sendHandler.post {
            wakeIfIdle()
            val dx = accumDx.getAndSet(0)
            val dy = accumDy.getAndSet(0)
            sendMouseReportNow(currentButtons, dx, dy, 0)
        }
    }

    fun sendScroll(amount: Int) {
        sendHandler.post {
            wakeIfIdle()
            sendMouseReportNow(currentButtons, 0, 0, amount)
        }
    }

    // --- Keyboard input ---

    fun sendKeyPress(modifier: Int, keyCode: Int) {
        val device = connectedDevice ?: return
        sendHandler.post {
            wakeIfIdle()
            hidDevice?.sendReport(device, 1,
                byteArrayOf(modifier.toByte(), 0, keyCode.toByte(), 0, 0, 0, 0, 0))
            try { Thread.sleep(50) } catch (_: InterruptedException) {}
            hidDevice?.sendReport(device, 1, byteArrayOf(0, 0, 0, 0, 0, 0, 0, 0))
            lastSendTimeMs = System.currentTimeMillis()
        }
    }

    fun sendKeyDown(modifier: Int, keyCode: Int) {
        val device = connectedDevice ?: return
        sendHandler.post {
            wakeIfIdle()
            hidDevice?.sendReport(device, 1,
                byteArrayOf(modifier.toByte(), 0, keyCode.toByte(), 0, 0, 0, 0, 0))
            lastSendTimeMs = System.currentTimeMillis()
        }
    }

    /**
     * Send a Consumer Control event (Report ID 3).
     * Used for volume, media keys — works system-wide without app focus.
     * Call with buttons=0 to release.
     *
     * Usage:
     *   hidManager.sendConsumerControl(CC_VOLUME_UP)    // press
     *   hidManager.sendConsumerControl(0)               // release
     */
    fun sendConsumerControl(buttons: Int) {
        val device = connectedDevice ?: return
        val hid = hidDevice ?: return
        // byte 0: 7 button bits; bit 7 = pad
        hid.sendReport(device, 3, byteArrayOf(buttons.toByte()))
    }

    fun sendVolumeUp() {
        sendConsumerControl(CC_VOLUME_UP)
        Thread.sleep(50)
        sendConsumerControl(0)
    }

    fun sendVolumeDown() {
        sendConsumerControl(CC_VOLUME_DOWN)
        Thread.sleep(50)
        sendConsumerControl(0)
    }

    fun sendMute() {
        sendConsumerControl(CC_MUTE)
        Thread.sleep(50)
        sendConsumerControl(0)
    }

    fun sendPlayPause() {
        sendConsumerControl(CC_PLAY_PAUSE)
        Thread.sleep(50)
        sendConsumerControl(0)
    }

    fun sendKeyUp() {
        val device = connectedDevice ?: return
        sendHandler.post {
            hidDevice?.sendReport(device, 1, byteArrayOf(0, 0, 0, 0, 0, 0, 0, 0))
            lastSendTimeMs = System.currentTimeMillis()
        }
    }

    // Don't destroy on activity lifecycle — only on explicit app kill
    fun destroy() {
        disconnect()
        hidDevice?.unregisterApp()
        appRegistered = false
        bluetoothAdapter?.closeProfileProxy(BluetoothProfile.HID_DEVICE, hidDevice)
        profileProxyConnected = false
        hidDevice = null
        sendThread.quitSafely()
        instance = null
    }

    private fun clampByte(value: Int): Byte {
        return value.coerceIn(-127, 127).toByte()
    }
}
