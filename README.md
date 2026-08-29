# BLE HID Relay Controller

```
PC (you, real keyboard+mouse)
    │
    │  USB cable + ADB forward tcp:47600
    ▼
Device A — Phone 1 (ghostboard app + AdbRelayServer)
    │
    │  Bluetooth LE HID (looks like a real keyboard+mouse)
    ▼
Device B — Phone 2 (plays Free Fire / any game)
```

Press **F1** to toggle whether your keyboard+mouse goes to Device B.
Press **F1** again to release and use your PC normally.
Both work simultaneously — F1 is the switch.

---

## Files

```
relay-controller/
├── relay_controller.c      ← C desktop app (this runs on your PC)
├── Makefile

ghostboard-android-bluetooth-mouse-keyboard/
├── app/src/main/java/.../
│   ├── bluetooth/BluetoothHidManager.kt   ← BLE HID (existing, unchanged)
│   ├── relay/AdbRelayServer.kt            ← NEW: TCP socket server
│   └── MainActivity.kt                    ← patched to start relay server
```

---

## Setup (do this once)

### 1. Build the Android APK

```bash
cd ghostboard-android-bluetooth-mouse-keyboard
./gradlew assembleDebug
# APK → app/build/outputs/apk/debug/app-debug.apk
```

### 2. Install on Device A

```bash
adb install app/build/outputs/apk/debug/app-debug.apk
```

### 3. Pair Device A → Device B via BLE

- Open the ghostboard app on Device A
- Tap "Connect" → select Device B from the list
- Wait for "Connected" status (green dot)
- Device B now thinks a Bluetooth keyboard+mouse is connected

### 4. Forward the ADB port

```bash
adb forward tcp:47600 tcp:47600
```

This punches a tunnel: `PC:47600 → Device A:47600`

### 5. Build and run the PC app

```bash
cd relay-controller
make
./relay_controller
```

### 6. Press F1 → you're controlling Device B

---

## How It Works (internals)

### Protocol (newline-delimited JSON)

```json
{"t":"hello","token":"relay1234"}        ← handshake
{"t":"key","code":4,"mods":0}            ← press 'A' (HID code 0x04)
{"t":"key","code":0,"mods":0}            ← release all keys
{"t":"move","dx":5,"dy":-3}              ← mouse delta
{"t":"button","b":"left","down":true}    ← hold left button
{"t":"button","b":"left","down":false}   ← release left button
{"t":"scroll","dy":1}                    ← scroll up one tick
```

### HID Report Format (from BluetoothHidManager.kt)

**Keyboard (Report ID 0x01):**
```
byte[0] = modifiers  (bit0=LCtrl, bit1=LShift, bit2=LAlt, bit3=LGui...)
byte[1] = 0x00       (reserved)
byte[2] = keycode    (HID Usage ID, e.g. 0x04 = 'a')
byte[3..7] = 0x00    (extra simultaneous keys — not used here)
```

**Mouse (Report ID 0x02):**
```
byte[0] = buttons  (bit0=Left, bit1=Right, bit2=Middle)
byte[1] = dx       (signed, -127 to +127)
byte[2] = dy       (signed, -127 to +127)
byte[3] = wheel    (signed, scroll)
```

### Mouse Capture (warp-to-center technique)

The PC app warps the cursor to screen center after every motion event.
This way the cursor never hits the screen edge, giving unlimited mouse travel —
exactly how every FPS game's mouselook works internally.

---

## Troubleshooting

**"Grab failed"**
→ Another app holds the X11 grab (e.g. a game, screen locker).
  Alt+Tab away from it, then press F1.

**Device A not showing in `adb devices`**
→ Check USB debugging is enabled.
  Try: `adb kill-server && adb start-server`

**Connected but no input on Device B**
→ Make sure the ghostboard app on Device A shows "Connected" (green dot).
  The relay server only fires BLE if BluetoothHidDevice has an active connection.

**Mouse too fast/slow**
→ Edit `MOUSE_SCALE` in relay_controller.c and `make` again.

**Wayland instead of X11**
→ Run with: `DISPLAY=:0 ./relay_controller`
  Or use XWayland (most distros have it).

---

## Latency Budget

| Segment                    | Typical  |
|----------------------------|----------|
| Physical key → X11 event   | ~1 ms    |
| X11 → relay_controller.c   | ~0.1 ms  |
| ADB TCP (USB)              | ~5-10 ms |
| AdbRelayServer parse       | ~0.5 ms  |
| BluetoothHidManager send   | ~1 ms    |
| BLE air time               | ~10-30 ms|
| **Total**                  | **~17-42 ms** |

60fps = 16.7ms per frame. You're within 2-3 frames. Completely playable.
