/*
 * relay_controller.c
 * POSIX feature flags must come before any #include
 */
#define _POSIX_C_SOURCE 200809L
#define _BSD_SOURCE
#define _DEFAULT_SOURCE

/*
 *
 * PC Desktop App — BLE HID Relay Controller
 * ==========================================
 * Mirrors the ghostboard Android app on your PC.
 * Press F1 to toggle input capture on/off.
 * When captured: your keyboard + mouse are forwarded
 * over ADB (TCP socket) to Device A, which relays them
 * as BLE HID events to Device B (the game phone).
 *
 * Architecture:
 *   PC (this app) ──ADB/TCP──► Device A (phone1) ──BLE HID──► Device B (phone2)
 *
 * Protocol: newline-delimited JSON sent over TCP.
 * Same protocol as relay-hid (Abdk4Moura) — compatible.
 *
 * Build:
 *   make
 *
 * Setup:
 *   1. adb forward tcp:47600 tcp:47600   (forward PC port to Device A)
 *   2. Install ghostboard APK on Device A, open it, connect to Device B
 *   3. Run: ./relay_controller
 *   4. Press F1 to start capturing input
 *   5. Press F1 again to release
 *
 * Dependencies: libx11, libxtst (Linux/X11)
 * Platform: Linux (X11). Windows port: swap XGrabKeyboard/Pointer with SetWindowsHookEx.
 */

#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <stdint.h>
#include <stdbool.h>
#include <errno.h>
#include <unistd.h>
#include <fcntl.h>
#include <pthread.h>
#include <signal.h>
#include <time.h>
#include <sys/socket.h>
#include <sys/select.h>
#include <netinet/in.h>
#include <netinet/tcp.h>
#include <arpa/inet.h>

/* X11 for global key/mouse capture */
#include <X11/Xlib.h>
#include <X11/keysym.h>
#include <X11/extensions/XInput2.h>
#include <X11/extensions/XTest.h>

/* ─── Configuration ──────────────────────────────────────────────── */
#define RELAY_HOST      "127.0.0.1"   /* ADB forward binds here     */
#define RELAY_PORT      47600         /* adb forward tcp:47600 tcp:47600 */
#define TOGGLE_KEY      XK_F1         /* F1 toggles capture          */
#define MOUSE_SCALE     1.0f          /* sensitivity multiplier      */
#define RECONNECT_MS    2000          /* retry connection every 2s   */
#define TOKEN           "relay1234"   /* must match Device A app     */

/* ─── HID USB key codes (matches ghostboard/kshoji HID descriptor) ─ */
/* Standard HID Usage Table Page 0x07 — Keyboard/Keypad              */
typedef struct {
    KeySym xsym;
    uint8_t hid_code;
    uint8_t modifier_bit; /* 0 = not a modifier */
} KeyMap;

/* modifier bits (byte 0 of keyboard report) */
#define MOD_LCTRL   0x01
#define MOD_LSHIFT  0x02
#define MOD_LALT    0x04
#define MOD_LGUI    0x08
#define MOD_RCTRL   0x10
#define MOD_RSHIFT  0x20
#define MOD_RALT    0x40
#define MOD_RGUI    0x80

/* mouse button bits (byte 0 of mouse report) */
#define BTN_LEFT    0x01
#define BTN_RIGHT   0x02
#define BTN_MIDDLE  0x04

static const KeyMap KEY_TABLE[] = {
    /* Letters */
    {XK_a, 0x04, 0}, {XK_b, 0x05, 0}, {XK_c, 0x06, 0}, {XK_d, 0x07, 0},
    {XK_e, 0x08, 0}, {XK_f, 0x09, 0}, {XK_g, 0x0A, 0}, {XK_h, 0x0B, 0},
    {XK_i, 0x0C, 0}, {XK_j, 0x0D, 0}, {XK_k, 0x0E, 0}, {XK_l, 0x0F, 0},
    {XK_m, 0x10, 0}, {XK_n, 0x11, 0}, {XK_o, 0x12, 0}, {XK_p, 0x13, 0},
    {XK_q, 0x14, 0}, {XK_r, 0x15, 0}, {XK_s, 0x16, 0}, {XK_t, 0x17, 0},
    {XK_u, 0x18, 0}, {XK_v, 0x19, 0}, {XK_w, 0x1A, 0}, {XK_x, 0x1B, 0},
    {XK_y, 0x1C, 0}, {XK_z, 0x1D, 0},
    /* Numbers */
    {XK_1, 0x1E, 0}, {XK_2, 0x1F, 0}, {XK_3, 0x20, 0}, {XK_4, 0x21, 0},
    {XK_5, 0x22, 0}, {XK_6, 0x23, 0}, {XK_7, 0x24, 0}, {XK_8, 0x25, 0},
    {XK_9, 0x26, 0}, {XK_0, 0x27, 0},
    /* Special */
    {XK_Return,    0x28, 0}, {XK_Escape,    0x29, 0},
    {XK_BackSpace, 0x2A, 0}, {XK_Tab,       0x2B, 0},
    {XK_space,     0x2C, 0}, {XK_minus,     0x2D, 0},
    {XK_equal,     0x2E, 0}, {XK_bracketleft, 0x2F, 0},
    {XK_bracketright, 0x30, 0}, {XK_backslash, 0x31, 0},
    {XK_semicolon, 0x33, 0}, {XK_apostrophe, 0x34, 0},
    {XK_grave,     0x35, 0}, {XK_comma,     0x36, 0},
    {XK_period,    0x37, 0}, {XK_slash,     0x38, 0},
    {XK_Caps_Lock, 0x39, 0},
    /* F-Keys */
    {XK_F1,  0x3A, 0}, {XK_F2,  0x3B, 0}, {XK_F3,  0x3C, 0},
    {XK_F4,  0x3D, 0}, {XK_F5,  0x3E, 0}, {XK_F6,  0x3F, 0},
    {XK_F7,  0x40, 0}, {XK_F8,  0x41, 0}, {XK_F9,  0x42, 0},
    {XK_F10, 0x43, 0}, {XK_F11, 0x44, 0}, {XK_F12, 0x45, 0},
    /* Navigation */
    {XK_Insert,    0x49, 0}, {XK_Home,      0x4A, 0},
    {XK_Page_Up,   0x4B, 0}, {XK_Delete,    0x4C, 0},
    {XK_End,       0x4D, 0}, {XK_Page_Down, 0x4E, 0},
    {XK_Right,     0x4F, 0}, {XK_Left,      0x50, 0},
    {XK_Down,      0x51, 0}, {XK_Up,        0x52, 0},
    /* Modifiers (modifier_bit set) */
    {XK_Control_L, 0xE0, MOD_LCTRL},  {XK_Shift_L,   0xE1, MOD_LSHIFT},
    {XK_Alt_L,     0xE2, MOD_LALT},   {XK_Super_L,   0xE3, MOD_LGUI},
    {XK_Control_R, 0xE4, MOD_RCTRL},  {XK_Shift_R,   0xE5, MOD_RSHIFT},
    {XK_Alt_R,     0xE6, MOD_RALT},   {XK_Super_R,   0xE7, MOD_RGUI},
    {0, 0, 0} /* sentinel */
};

/* ─── Global State ───────────────────────────────────────────────── */
typedef struct {
    int         sock_fd;        /* TCP socket to Device A           */
    bool        connected;      /* socket is live                   */
    bool        capturing;      /* F1 toggle — are we eating input? */
    bool        running;        /* main loop flag                   */
    pthread_mutex_t net_lock;   /* protects sock_fd writes          */

    Display    *dpy;            /* X11 display                      */
    Window      root;           /* root window for grabs            */
    int         xi_opcode;      /* XInput2 opcode                   */

    /* Accumulated mouse deltas (flushed each event) */
    int         last_x;
    int         last_y;
    bool        mouse_warped;   /* did WE warp the pointer?         */

    /* current modifier state */
    uint8_t     modifiers;

    /* stats */
    uint64_t    keys_sent;
    uint64_t    mouse_sent;
} AppState;

static AppState g_app;

/* ─── Utility ────────────────────────────────────────────────────── */
static uint64_t ms_now(void) {
    struct timespec ts;
    clock_gettime(CLOCK_MONOTONIC, &ts);
    return (uint64_t)ts.tv_sec * 1000 + ts.tv_nsec / 1000000;
}

static int clamp8(int v) {
    if (v < -127) return -127;
    if (v >  127) return  127;
    return v;
}

static const KeyMap *keysym_to_hid(KeySym sym) {
    for (int i = 0; KEY_TABLE[i].xsym != 0; i++) {
        if (KEY_TABLE[i].xsym == sym) return &KEY_TABLE[i];
    }
    return NULL;
}

/* ─── Network / Protocol ─────────────────────────────────────────── */

/*
 * Send a raw JSON line to Device A.
 * The ghostboard app / relay-hid protocol:
 *   each message = one JSON object + newline '\n'
 */
static bool net_send(const char *json) {
    if (!g_app.connected || g_app.sock_fd < 0) return false;

    size_t len = strlen(json);
    char   buf[512];
    if (len + 2 > sizeof(buf)) return false;
    memcpy(buf, json, len);
    buf[len]   = '\n';
    buf[len+1] = '\0';

    pthread_mutex_lock(&g_app.net_lock);
    ssize_t sent = write(g_app.sock_fd, buf, len + 1);
    pthread_mutex_unlock(&g_app.net_lock);

    return sent == (ssize_t)(len + 1);
}

static bool net_send_hello(void) {
    char buf[128];
    snprintf(buf, sizeof(buf), "{\"t\":\"hello\",\"token\":\"%s\"}", TOKEN);
    return net_send(buf);
}

/*
 * Keyboard report — matches ghostboard's sendKeyDown / sendKeyUp
 * Report ID 1: [modifier, 0x00, keycode, 0, 0, 0, 0, 0]
 */
static void send_key_event(uint8_t modifier, uint8_t hid_code, bool pressed) {
    char buf[128];
    if (pressed) {
        snprintf(buf, sizeof(buf),
            "{\"t\":\"key\",\"code\":%d,\"mods\":%d}",
            hid_code, modifier);
    } else {
        /* key release = send key with 0 code + 0 mods */
        snprintf(buf, sizeof(buf),
            "{\"t\":\"key\",\"code\":0,\"mods\":0}");
    }
    if (net_send(buf)) g_app.keys_sent++;
}

/*
 * Mouse move report — Report ID 2: [buttons, dx, dy, wheel]
 * We send relative deltas, clamped to [-127, 127]
 */
static void send_mouse_move(int dx, int dy) {
    if (dx == 0 && dy == 0) return;
    char buf[128];
    snprintf(buf, sizeof(buf),
        "{\"t\":\"move\",\"dx\":%d,\"dy\":%d}",
        clamp8((int)(dx * MOUSE_SCALE)),
        clamp8((int)(dy * MOUSE_SCALE)));
    if (net_send(buf)) g_app.mouse_sent++;
}

static void send_mouse_button(uint8_t btn, bool pressed) {
    char buf[128];
    const char *name = (btn == BTN_LEFT)   ? "left"   :
                       (btn == BTN_RIGHT)  ? "right"  : "middle";
    snprintf(buf, sizeof(buf),
        "{\"t\":\"button\",\"b\":\"%s\",\"down\":%s}",
        name, pressed ? "true" : "false");
    net_send(buf);
}

static void send_scroll(int dy) {
    char buf[64];
    snprintf(buf, sizeof(buf), "{\"t\":\"scroll\",\"dy\":%d}", dy);
    net_send(buf);
}

/* ─── X11 Input Capture ──────────────────────────────────────────── */

/*
 * Warp the pointer to screen center so we never hit the edge.
 * This is how game engines handle mouselook — warp to center
 * every frame, accumulate the delta before warp.
 */
static void warp_to_center(void) {
    int sw = DisplayWidth(g_app.dpy, DefaultScreen(g_app.dpy));
    int sh = DisplayHeight(g_app.dpy, DefaultScreen(g_app.dpy));
    g_app.mouse_warped = true;
    XWarpPointer(g_app.dpy, None, g_app.root, 0, 0, 0, 0, sw / 2, sh / 2);
    XFlush(g_app.dpy);
    g_app.last_x = sw / 2;
    g_app.last_y = sh / 2;
}

/*
 * Grab keyboard and pointer — all input comes to us, nothing
 * reaches the window underneath.
 */
static bool grab_input(void) {
    int r1 = XGrabKeyboard(g_app.dpy, g_app.root, True,
                           GrabModeAsync, GrabModeAsync, CurrentTime);
    int r2 = XGrabPointer(g_app.dpy, g_app.root, True,
                          ButtonPressMask | ButtonReleaseMask | PointerMotionMask,
                          GrabModeAsync, GrabModeAsync,
                          None, None, CurrentTime);

    if (r1 != GrabSuccess || r2 != GrabSuccess) {
        XUngrabKeyboard(g_app.dpy, CurrentTime);
        XUngrabPointer(g_app.dpy, CurrentTime);
        return false;
    }
    warp_to_center();
    return true;
}

static void ungrab_input(void) {
    XUngrabKeyboard(g_app.dpy, CurrentTime);
    XUngrabPointer(g_app.dpy, CurrentTime);
    XFlush(g_app.dpy);
    /* release all keys on Device A side when we ungrab */
    net_send("{\"t\":\"key\",\"code\":0,\"mods\":0}");
    net_send("{\"t\":\"button\",\"b\":\"left\",\"down\":false}");
    net_send("{\"t\":\"button\",\"b\":\"right\",\"down\":false}");
    g_app.modifiers = 0;
}

static void toggle_capture(void) {
    g_app.capturing = !g_app.capturing;
    if (g_app.capturing) {
        if (grab_input()) {
            printf("[relay] CAPTURING  — F1 to release\n");
        } else {
            g_app.capturing = false;
            printf("[relay] Grab failed (another app may hold the grab)\n");
        }
    } else {
        ungrab_input();
        printf("[relay] RELEASED   — F1 to capture\n");
    }
}

/* ─── Event Processing ───────────────────────────────────────────── */

static void handle_key_event(XKeyEvent *ev, bool pressed) {
    KeySym sym = XLookupKeysym(ev, 0); /* ignore shift for HID code */

    /* F1 always toggles, even when capturing */
    if (sym == TOGGLE_KEY && pressed) {
        toggle_capture();
        return;
    }

    /* F9/F10 = Volume Down/Up — work even without capture active */
    /* Sends Consumer Control HID report via Device A relay         */
    if (sym == XK_F9  && pressed) { net_send("{\"t\":\"volume\",\"dir\":\"down\"}");      return; }
    if (sym == XK_F10 && pressed) { net_send("{\"t\":\"volume\",\"dir\":\"up\"}");        return; }
    if (sym == XK_F11 && pressed) { net_send("{\"t\":\"volume\",\"dir\":\"mute\"}");      return; }
    if (sym == XK_F12 && pressed) { net_send("{\"t\":\"volume\",\"dir\":\"playpause\"}"); return; }

    if (!g_app.capturing || !g_app.connected) return;

    const KeyMap *km = keysym_to_hid(sym);
    if (!km) return;

    if (km->modifier_bit) {
        /* Update modifier state, send combined modifier+any held key */
        if (pressed)
            g_app.modifiers |= km->modifier_bit;
        else
            g_app.modifiers &= ~km->modifier_bit;
        /* Send modifier-only update */
        send_key_event(g_app.modifiers, 0x00, pressed);
    } else {
        send_key_event(g_app.modifiers, km->hid_code, pressed);
    }
}

static void handle_motion_event(XMotionEvent *ev) {
    if (!g_app.capturing || !g_app.connected) return;
    if (g_app.mouse_warped) {
        /* This motion event IS the warp we sent — ignore it */
        g_app.mouse_warped = false;
        g_app.last_x = ev->x_root;
        g_app.last_y = ev->y_root;
        return;
    }

    int dx = ev->x_root - g_app.last_x;
    int dy = ev->y_root - g_app.last_y;
    send_mouse_move(dx, dy);
    warp_to_center(); /* re-centre so we never hit screen edge */
}

static void handle_button_event(XButtonEvent *ev, bool pressed) {
    if (!g_app.capturing || !g_app.connected) return;

    switch (ev->button) {
    case Button1: send_mouse_button(BTN_LEFT,   pressed); break;
    case Button2: send_mouse_button(BTN_MIDDLE, pressed); break;
    case Button3: send_mouse_button(BTN_RIGHT,  pressed); break;
    case Button4: if (pressed) send_scroll( 1); break; /* scroll up   */
    case Button5: if (pressed) send_scroll(-1); break; /* scroll down */
    }
}

/* ─── Network Thread ─────────────────────────────────────────────── */

static void connect_to_device_a(void) {
    int fd = socket(AF_INET, SOCK_STREAM, 0);
    if (fd < 0) return;

    /* TCP_NODELAY — no Nagle buffering, we want low latency */
    int flag = 1;
    setsockopt(fd, IPPROTO_TCP, TCP_NODELAY, &flag, sizeof(flag));

    struct sockaddr_in addr = {0};
    addr.sin_family      = AF_INET;
    addr.sin_port        = htons(RELAY_PORT);
    addr.sin_addr.s_addr = inet_addr(RELAY_HOST);

    if (connect(fd, (struct sockaddr *)&addr, sizeof(addr)) < 0) {
        close(fd);
        return;
    }

    pthread_mutex_lock(&g_app.net_lock);
    g_app.sock_fd   = fd;
    g_app.connected = true;
    pthread_mutex_unlock(&g_app.net_lock);

    net_send_hello();
    printf("[relay] Connected to Device A on port %d\n", RELAY_PORT);
}

static void *net_thread(void *arg) {
    (void)arg;
    while (g_app.running) {
        if (!g_app.connected) {
            connect_to_device_a();
            if (!g_app.connected) {
                usleep(RECONNECT_MS * 1000);
                continue;
            }
        }

        /* Read from socket to detect disconnect */
        char buf[256];
        fd_set rfds;
        FD_ZERO(&rfds);
        FD_SET(g_app.sock_fd, &rfds);
        struct timeval tv = {1, 0}; /* 1s timeout */
        int r = select(g_app.sock_fd + 1, &rfds, NULL, NULL, &tv);

        if (r > 0) {
            ssize_t n = read(g_app.sock_fd, buf, sizeof(buf));
            if (n <= 0) {
                /* Device A disconnected */
                printf("[relay] Device A disconnected. Retrying...\n");
                pthread_mutex_lock(&g_app.net_lock);
                close(g_app.sock_fd);
                g_app.sock_fd   = -1;
                g_app.connected = false;
                pthread_mutex_unlock(&g_app.net_lock);

                if (g_app.capturing) {
                    ungrab_input();
                    g_app.capturing = false;
                }
            }
            /* (we don't parse responses — it's one-way relay) */
        }
    }
    return NULL;
}

/* ─── Signal Handler ─────────────────────────────────────────────── */
static void on_signal(int sig) {
    (void)sig;
    g_app.running = false;
    if (g_app.capturing) ungrab_input();
}

/* ─── Main ───────────────────────────────────────────────────────── */
int main(void) {
    printf("==============================================\n");
    printf("  BLE HID Relay Controller\n");
    printf("  PC ──ADB──► Device A ──BLE──► Device B\n");
    printf("==============================================\n");
    printf("  [F1]   Toggle input capture (keyboard+mouse → Device B)\n");
    printf("  [F9]   Volume Down on Device B\n");
    printf("  [F10]  Volume Up on Device B\n");
    printf("  [F11]  Mute on Device B\n");
    printf("  [F12]  Play/Pause on Device B\n");
    printf("  [Ctrl+C] Quit\n");
    printf("----------------------------------------------\n");
    printf("  Setup:\n");
    printf("  1. Connect Device A (phone1) via USB\n");
    printf("  2. Run: adb forward tcp:%d tcp:%d\n", RELAY_PORT, RELAY_PORT);
    printf("  3. Open ghostboard app on Device A\n");
    printf("  4. Make sure Device A is connected to Device B via BLE\n");
    printf("  5. Press F1 here to start capturing\n");
    printf("==============================================\n\n");

    /* Init state */
    memset(&g_app, 0, sizeof(g_app));
    g_app.running   = true;
    g_app.sock_fd   = -1;
    pthread_mutex_init(&g_app.net_lock, NULL);

    /* Signals */
    signal(SIGINT,  on_signal);
    signal(SIGTERM, on_signal);
    signal(SIGPIPE, SIG_IGN); /* don't crash on broken pipe */

    /* X11 */
    g_app.dpy = XOpenDisplay(NULL);
    if (!g_app.dpy) {
        fprintf(stderr, "[error] Cannot open X display. Are you running in X11?\n");
        fprintf(stderr, "        If Wayland: run with DISPLAY=:0 or use Xwayland.\n");
        return 1;
    }
    g_app.root = DefaultRootWindow(g_app.dpy);

    /* Verify XInput2 (needed for raw motion events) */
    int xi_event, xi_error;
    if (!XQueryExtension(g_app.dpy, "XInputExtension",
                         &g_app.xi_opcode, &xi_event, &xi_error)) {
        fprintf(stderr, "[warn] XInput2 not available — using core events\n");
    }

    /* Select events on root window for F1 detection even when not grabbing */
    XSelectInput(g_app.dpy, g_app.root, KeyPressMask | KeyReleaseMask);

    /* Register F1 as a global hotkey so we can toggle even without grab */
    KeyCode f1 = XKeysymToKeycode(g_app.dpy, TOGGLE_KEY);
    XGrabKey(g_app.dpy, f1, AnyModifier, g_app.root, True,
             GrabModeAsync, GrabModeAsync);
    XFlush(g_app.dpy);

    /* Start network thread */
    pthread_t net_tid;
    pthread_create(&net_tid, NULL, net_thread, NULL);

    printf("[relay] Waiting for Device A connection on 127.0.0.1:%d...\n", RELAY_PORT);

    /* ── Main Event Loop ────────────────────────────────────────── */
    while (g_app.running) {
        /* Poll X events with timeout so we can check g_app.running */
        int xfd = ConnectionNumber(g_app.dpy);
        fd_set rfds;
        FD_ZERO(&rfds);
        FD_SET(xfd, &rfds);
        struct timeval tv = {0, 100000}; /* 100ms */
        if (select(xfd + 1, &rfds, NULL, NULL, &tv) <= 0) continue;

        while (XPending(g_app.dpy)) {
            XEvent ev;
            XNextEvent(g_app.dpy, &ev);

            switch (ev.type) {
            case KeyPress:
                handle_key_event(&ev.xkey, true);
                break;
            case KeyRelease: {
                /* Filter out X11 auto-repeat: peek at next event */
                if (XPending(g_app.dpy)) {
                    XEvent next;
                    XPeekEvent(g_app.dpy, &next);
                    if (next.type == KeyPress &&
                        next.xkey.keycode == ev.xkey.keycode &&
                        next.xkey.time == ev.xkey.time) {
                        /* It's auto-repeat — swallow both */
                        XNextEvent(g_app.dpy, &next);
                        break;
                    }
                }
                handle_key_event(&ev.xkey, false);
                break;
            }
            case MotionNotify:
                handle_motion_event(&ev.xmotion);
                break;
            case ButtonPress:
                handle_button_event(&ev.xbutton, true);
                break;
            case ButtonRelease:
                handle_button_event(&ev.xbutton, false);
                break;
            }
        }

        /* Status line every 5 seconds */
        static uint64_t last_status = 0;
        uint64_t now = ms_now();
        if (now - last_status > 5000) {
            last_status = now;
            printf("[relay] status | connected=%s | capturing=%s | keys=%llu | mouse=%llu\n",
                g_app.connected  ? "YES" : "no",
                g_app.capturing  ? "YES" : "no",
                (unsigned long long)g_app.keys_sent,
                (unsigned long long)g_app.mouse_sent);
        }
    }

    /* Cleanup */
    printf("\n[relay] Shutting down...\n");
    if (g_app.capturing) ungrab_input();
    XUngrabKey(g_app.dpy, XKeysymToKeycode(g_app.dpy, TOGGLE_KEY),
               AnyModifier, g_app.root);
    XCloseDisplay(g_app.dpy);

    pthread_mutex_lock(&g_app.net_lock);
    if (g_app.sock_fd >= 0) close(g_app.sock_fd);
    pthread_mutex_unlock(&g_app.net_lock);

    pthread_join(net_tid, NULL);
    pthread_mutex_destroy(&g_app.net_lock);

    printf("[relay] Keys sent: %llu | Mouse events: %llu\n",
           (unsigned long long)g_app.keys_sent,
           (unsigned long long)g_app.mouse_sent);
    return 0;
}
