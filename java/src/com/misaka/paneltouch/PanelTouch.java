package com.misaka.paneltouch;

import android.app.ActivityManager;
import android.app.ActivityOptions;
import android.content.Context;
import android.content.Intent;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.PixelFormat;
import android.hardware.display.DisplayManager;
import android.hardware.display.VirtualDisplay;
import android.os.Binder;
import android.os.Bundle;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.Parcel;
import android.util.Log;
import android.view.Display;
import android.view.Gravity;
import android.view.InputDevice;
import android.view.InputEvent;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.Surface;
import android.view.View;
import android.view.WindowManager;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.RandomAccessFile;
import java.lang.reflect.Method;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.FloatBuffer;
import java.nio.MappedByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import de.robv.android.xposed.IXposedHookLoadPackage;
import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;
import de.robv.android.xposed.callbacks.XC_LoadPackage;

/**
 * panel_touch control plane.
 *
 * Runs inside com.picovr.systemext (uid 1000) where AppManagerService lives.
 * A binder service cannot be registered here (system_app is denied
 * service_manager add), so commands arrive through a file queue that root/adb
 * can write and read:
 *
 *   /data/user/0/com.picoxr.xrshell/files/pt_cmd      "seq cmd args..."
 *   /data/user/0/com.picoxr.xrshell/files/pt_result   "seq ok|err payload"
 *
 * The same directory holds pt_state.bin, which the in-process payload
 * (libpanelhook.so in com.picoxr.xrshell) mmaps for pose/size.
 *
 * Commands: create <type> <w> <h> <dpi> <name>
 *           destroy <id>
 *           list
 *           pose <id> <x> <y> <z> <qx> <qy> <qz> <qw>
 *           size <id> <w> <h>
 *           visible <id> <0|1>
 *           launch <id> <pkg>
 *           status
 */
public class PanelTouch implements IXposedHookLoadPackage {
    private static final String TAG = "PTPanelJava";

    @Override
    public void handleLoadPackage(XC_LoadPackage.LoadPackageParam lpparam) {
        if ("com.pvr.appmanager".equals(lpparam.packageName)) {
            AppManagerLaunchHook.install(lpparam);
            return;
        }
        if (!"com.picovr.systemext".equals(lpparam.packageName)) return;
        try {
            XposedHelpers.findAndHookMethod(
                    "com.bytedance.nativeshell.appmanager.AppManagerService",
                    lpparam.classLoader, "serviceOnCreate", Context.class, new XC_MethodHook() {
                        @Override
                        protected void afterHookedMethod(MethodHookParam param) {
                            try {
                                Object svc = param.thisObject;
                                Context ctx = (Context) XposedHelpers.callMethod(svc, "getContext");
                                if (ctx == null) ctx = (Context) param.args[0];
                                PanelService.start(ctx);
                            } catch (Throwable t) {
                                XposedBridge.log(t);
                            }
                        }
                    });
            Log.i(TAG, "hooked AppManagerService.serviceOnCreate");
        } catch (Throwable t) {
            XposedBridge.log(t);
        }
    }

    /** Shared state file layout, mirrored in payload/panelhook.c. */
    static final class StateFile {
        static final int MAGIC = 0x50545054;
        static final int VERSION = 3;
        static final int MAX = 8;
        static final int HEADER = 16;
        static final int SLOT = 52;
        static final int SIZE = HEADER + MAX * SLOT;
        static final String DIR = "/data/user/0/com.picoxr.xrshell/files";
        static final String PATH = DIR + "/pt_state.bin";
        private static MappedByteBuffer sMap;

        static synchronized MappedByteBuffer map() throws Exception {
            if (sMap != null) return sMap;
            RandomAccessFile f = new RandomAccessFile(new File(PATH), "rw");
            if (f.length() < SIZE) f.setLength(SIZE);
            MappedByteBuffer b = f.getChannel().map(
                    FileChannel.MapMode.READ_WRITE, 0, SIZE);
            b.order(ByteOrder.LITTLE_ENDIAN);
            if (b.getInt(0) != MAGIC || b.getInt(4) != VERSION) {
                for (int i = 0; i < SIZE; i++) b.put(i, (byte) 0);
                b.putInt(0, MAGIC);
                b.putInt(4, VERSION);
                for (int i = 0; i < MAX; i++) b.putInt(HEADER + i * SLOT + 4, -1);
            }
            sMap = b;
            return b;
        }

        static int epoch(ByteBuffer b) { return b.getInt(12); }

        /** pos/quat/w/h may be null: only the provided fields are updated.
         *  mode: 0 = head-relative, 1 = absolute world pose, 2 = absolute world
         *  pose with quat as visual world delta, -1 = keep. */
        static synchronized boolean writeSlot(int id, float[] pos, float[] quat,
                                              Float w, Float h, boolean enable, int mode)
                throws Exception {
            return writeSlotInternal(id, pos, quat, w, h, enable, mode, true);
        }

        /** Same as writeSlot without msync; used at ~120 Hz during gestures. */
        static synchronized boolean writeSlotFast(int id, float[] pos, float[] quat,
                                                  Float w, Float h, boolean enable, int mode)
                throws Exception {
            return writeSlotInternal(id, pos, quat, w, h, enable, mode, false);
        }

        private static boolean writeSlotInternal(int id, float[] pos, float[] quat,
                                                 Float w, Float h, boolean enable,
                                                 int mode, boolean force) throws Exception {
            MappedByteBuffer b = map();
            int epoch = epoch(b);
            int free = -1;
            int slot = -1;
            for (int i = 0; i < MAX; i++) {
                int off = HEADER + i * SLOT;
                int sid = b.getInt(off + 4);
                if (sid == id) { slot = i; break; }
                if (free < 0 && (sid <= 0 || b.getInt(off) == 0
                        || b.getInt(off + 8) != epoch)) free = i;
            }
            if (slot < 0) slot = free;
            if (slot < 0) return false;
            int off = HEADER + slot * SLOT;
            b.putInt(off, enable ? 1 : 0);
            b.putInt(off + 4, id);
            b.putInt(off + 8, epoch);
            if (pos != null) {
                for (int i = 0; i < 3; i++) b.putFloat(off + 12 + i * 4, pos[i]);
            }
            if (quat != null) {
                for (int i = 0; i < 4; i++) b.putFloat(off + 24 + i * 4, quat[i]);
            } else if (b.getFloat(off + 24) == 0 && b.getFloat(off + 28) == 0
                    && b.getFloat(off + 32) == 0 && b.getFloat(off + 36) == 0) {
                b.putFloat(off + 36, 1f);   /* identity quaternion */
            }
            if (w != null) b.putFloat(off + 40, w);
            if (h != null) b.putFloat(off + 44, h);
            if (mode >= 0) b.putInt(off + 48, mode);
            b.putInt(8, b.getInt(8) + 1);
            if (force) b.force();
            return true;
        }

        static synchronized boolean disable(int id) throws Exception {
            MappedByteBuffer b = map();
            for (int i = 0; i < MAX; i++) {
                int off = HEADER + i * SLOT;
                if (b.getInt(off + 4) == id) {
                    b.putInt(off, 0);
                    b.putInt(8, b.getInt(8) + 1);
                    b.force();
                    return true;
                }
            }
            return false;
        }

        static synchronized StringBuilder dump(StringBuilder sb) {
            try {
                MappedByteBuffer b = map();
                sb.append("state magic=").append(Integer.toHexString(b.getInt(0)))
                  .append(" ver=").append(b.getInt(4))
                  .append(" epoch=").append(epoch(b)).append('\n');
                for (int i = 0; i < MAX; i++) {
                    int off = HEADER + i * SLOT;
                    int sid = b.getInt(off + 4);
                    if (sid <= 0 && b.getInt(off) == 0) continue;
                    sb.append("  slot").append(i)
                      .append(" en=").append(b.getInt(off))
                      .append(" id=").append(sid)
                      .append(" pos=(").append(b.getFloat(off + 12)).append(',')
                      .append(b.getFloat(off + 16)).append(',')
                      .append(b.getFloat(off + 20)).append(") size=(")
                      .append(b.getFloat(off + 40)).append(',')
                      .append(b.getFloat(off + 44)).append(") mode=")
                      .append(b.getInt(off + 48)).append('\n');
                }
            } catch (Throwable t) {
                sb.append("state error: ").append(t).append('\n');
            }
            return sb;
        }
    }

    /** pt_touch.bin, mirrored from payload/panelhook.c (7548 bytes). */
    static final class TouchFile {
        static final int MAGIC = 0x50545448;
        static final int SIZE = 7548;
        static final int TIPS = 10;
        static final int TIP_OFF = 32;
        static final int TIP_SIZE = 32;
        static final int SLOT_IDS_OFF = 860;
        static final int JOINTS_OFF = 892;
        static final int PANEL_DQ_OFF = 632;
        static final int PANEL_POS_OFF = 760;
        static final int SLOTS = 8;
        static final int HANDS = 2;
        static final int JOINTS = 26;
        static final int JOINT_STRIDE = 4;
        static final int JOINTS_FLOATS = SLOTS * HANDS * JOINTS * JOINT_STRIDE;
        static final String PATH = StateFile.DIR + "/pt_touch.bin";

        static MappedByteBuffer map() throws Exception {
            RandomAccessFile f = new RandomAccessFile(new File(PATH), "rw");
            if (f.length() < SIZE) f.setLength(SIZE);
            MappedByteBuffer b = f.getChannel().map(
                    FileChannel.MapMode.READ_WRITE, 0, SIZE);
            b.order(ByteOrder.LITTLE_ENDIAN);
            return b;
        }
    }

    /** Visual UI state published to the payload for chrome rendering. */
    static final class UiFile {
        static final int MAGIC = 0x50545549; // 'PTUI'
        static final int VERSION = 1;
        static final int MAX = 8;
        static final int SLOT = 32;
        static final int HEADER = 16;
        static final int SIZE = HEADER + MAX * SLOT;
        static final String PATH = StateFile.DIR + "/pt_ui.bin";
        private static MappedByteBuffer sMap;

        static synchronized MappedByteBuffer map() throws Exception {
            if (sMap != null) return sMap;
            RandomAccessFile f = new RandomAccessFile(new File(PATH), "rw");
            if (f.length() < SIZE) f.setLength(SIZE);
            MappedByteBuffer b = f.getChannel().map(
                    FileChannel.MapMode.READ_WRITE, 0, SIZE);
            b.order(ByteOrder.LITTLE_ENDIAN);
            if (b.getInt(0) != MAGIC || b.getInt(4) != VERSION) {
                for (int i = 0; i < SIZE; i++) b.put(i, (byte) 0);
                b.putInt(0, MAGIC);
                b.putInt(4, VERSION);
            }
            sMap = b;
            return b;
        }

        static synchronized void write(java.util.Collection<Panel> ps) {
            try {
                MappedByteBuffer b = map();
                for (int i = 0; i < MAX * SLOT; i++) b.put(HEADER + i, (byte) 0);
                int idx = 0;
                for (Panel p : ps) {
                    if (idx >= MAX) break;
                    int off = HEADER + idx * SLOT;
                    b.putInt(off, p.id);
                    int flags = (p.locked ? 1 : 0) | (p.adjustMode ? 2 : 0)
                            | (p.ui.moving ? 4 : 0) | (p.ui.adjusting ? 8 : 0);
                    b.putInt(off + 4, flags);
                    b.putInt(off + 8, p.ui.hoverBtn);
                    b.putInt(off + 12, p.ui.pressBtn);
                    b.putFloat(off + 16, p.ui.progress);
                    idx++;
                }
                b.putInt(8, b.getInt(8) + 1);
            } catch (Throwable t) {
                XposedBridge.log(t);
            }
        }
    }

    static final class Ui {
        final boolean[] pinch = new boolean[2];
        final float[][] pinchLocal = {{0, 0, 0}, {0, 0, 0}};
        final boolean[] blockHand = new boolean[2];
        final boolean[] blockTip = new boolean[10];

        int hoverBtn;
        int pressBtn;
        int pressHand = -1;
        int pressTipJ = -1;
        long pressStart;
        boolean pressTriggered;
        float progress;

        boolean moving;
        int moveHand = -1;
        final float[] moveRef = new float[3];
        final float[] moveQ = {0, 0, 0, 1};

        boolean adjusting;
        int adjMode;
        final float[] adjV0 = {0, 0, 0};
        final float[] adjP0 = new float[3];
        final float[] adjQ0 = {0, 0, 0, 1};
        final float[] adjA0 = new float[3];
        final float[] adjB0 = new float[3];
        final float[][] adjHandQ0 = {{0, 0, 0, 1}, {0, 0, 0, 1}};
        final boolean[] adjHandValid0 = new boolean[2];
        float adjW0;
        float adjDist0;
    }

    static final class Panel {
        int id;
        int type;
        int width;
        int height;
        int dpi;
        int displayId = -1;
        String name;
        Surface surface;
        VirtualDisplay vd;
        boolean visible;
        PanelCompositor compositor;
        volatile float worldW = 0.32f;
        volatile float worldH = 0.20f;
        volatile boolean anchorPending;
        volatile boolean locked;
        volatile boolean adjustMode;
        volatile String lastPkg;
        final java.util.HashSet<String> launchedPkgs = new java.util.HashSet<>();
        final Ui ui = new Ui();
        boolean imeHost;
        int imeParentId = -1;

        /* Separate transparent raw-panel layer above this panel, used for the
         * 3D hand-model / fingertip overlay (not drawn into the app surface). */
        int overlayId = -1;
        int overlayDisplayId = -1;
        int overlayW;
        int overlayH;
        float overlayWorldW;
        float overlayWorldH;
        Surface overlaySurface;
        VirtualDisplay overlayVd;
    }

    /* Shared geometry constants (mirrored in payload/panelhook.c). */
    static final float CH_GAP = 0.012f;
    static final float CH_BAR_H = 0.030f;
    static final float CH_BTN_W = 0.032f;
    static final float CH_EDGE = 0.004f;
    static final float CH_BTN_GAP = 0.004f;
    static final float CH_BORDER = 0.010f;
    static final float CH_BADGE_W = 0.034f;
    static final int BTN_NONE = 0;
    static final int BTN_BACK = 1;
    static final int BTN_CLOSE = 2;
    static final int BTN_LOCK = 3;
    static final int BTN_ADJUST = 4;
    static final int BTN_DRAG = 5;
    static final int BTN_RESET = 6;
    static final int[] TIP_JOINTS = {5, 10, 15, 20, 25};
    static final float MIN_PANEL_W = 0.18f;
    static final float MAX_PANEL_W = 0.80f;
    static final long LONG_PRESS_MS = 1000L;

    static final class PanelService {
        private static final String DESCRIPTOR = "com.bytedance.IRemoteCallback";
        private static final int CODE_CREATE = 100001;
        private static final int CODE_VISIBLE = 100003;
        private static final int CODE_DESTROY = 100004;
        private static final int CODE_ACQUIRE_SURFACE = 100010;
        private static final int CODE_GET_CORE = 100000;
        private static final int CORE_UPDATE_ATTRS = 1011;
        private static final int UPDATE_TYPE_VIEWPORT = 2;

        /* SECURE(1<<2) | SUPPORTS_TOUCH(1<<6) | PICO 2D_APP(0x8000) =
         * 32836, identical to SystemExt AppContainer.VIRTUAL_DISPLAY_FLAGS.
         * Do NOT set PUBLIC(1): without OWN_CONTENT_ONLY/PRIVATE an empty
         * virtual display falls back to mirroring the main VR eye view. */
        private static final int VD_FLAGS = 0x8044;
        private static final float OVERLAY_SCALE = 1.5f;
        private static final float OVERLAY_Z_LIFT = 0.004f;

        private static final String CMD = StateFile.DIR + "/pt_cmd";
        private static final String RESULT = StateFile.DIR + "/pt_result";

        private static PanelService sInstance;
        private static Context sCtx;
        private static final Map<Integer, Panel> panels = new ConcurrentHashMap<>();
        private static int seq = 1;
        private long lastSeq = -1;

        /* Hand-touch injection state (touch thread only). */
        private MappedByteBuffer touchMap;
        private Method mSetDisplayId;
        private Object mInputManager;
        private Method mInjectEvent;
        private final TipState[] tips = new TipState[TouchFile.TIPS];
        private final Map<Integer, TouchSession> sessions = new HashMap<>();

        /* Live fingertip indicator overlay (drawn inside each panel display,
         * above the app, non-touchable). */
        final HoverPoint[] hoverPoints = new HoverPoint[TouchFile.TIPS];
        final Object jointsLock = new Object();
        final int[] slotPanelIds = new int[TouchFile.SLOTS];
        final float[] jointsSnapshot = new float[TouchFile.JOINTS_FLOATS];
        final float[][] snapPanelDq = new float[TouchFile.SLOTS][4];
        final float[][] snapPanelPos = new float[TouchFile.SLOTS][3];
        private int lastTouchFrame = -1;
        private long lastTouchFrameMs;
        /* Tap vs drag filtering. Hand tracking jitter + tip_ext extrapolation
         * can sweep the projected fingertip by several mm during a click; a
         * press-anchored slop (in physical mm, converted per panel size) keeps
         * sub-slop motion from being injected as ACTION_MOVE so apps do not
         * turn a tap into a scroll/swipe. Hot-tunable via persist.pt.tap_slop_mm. */
        private static final float DEFAULT_TAP_SLOP_MM = 6.0f;
        private float tapSlopMm = DEFAULT_TAP_SLOP_MM;
        private long lastTouchCfgMs;
        private boolean touchCfgLogged;
        private final Map<Integer, OverlayHolder> overlays = new ConcurrentHashMap<>();
        private final Handler mainHandler = new Handler(Looper.getMainLooper());
        private long lastOverlayInvalidate;

        static final class HoverPoint {
            volatile int panelId = -1;
            volatile float u, v;
            volatile boolean down;
        }

        static final class OverlayHolder {
            final WindowManager wm;
            final View view;
            OverlayHolder(WindowManager wm, View view) { this.wm = wm; this.view = view; }
        }

        private static final class TipState {
            boolean active;
            int panelId = -1;
            float u, v;
            float lastPx, lastPy;      /* last position injected to the app */
            float anchorPx, anchorPy;  /* DOWN position, tap/slop anchor */
            float filtPx, filtPy;      /* light adaptive low-pass filtered tip */
            boolean moved;             /* exceeded tap slop -> dragging */
            long seq;
        }

        private static final class Pointer {
            int id;
            float x, y;
        }

        private static final class TouchSession {
            int panelId;
            int displayId;
            long downTime;
            final List<Pointer> pointers = new ArrayList<>();
        }

        static void start(Context ctx) {
            if (sInstance != null) return;
            sCtx = ctx;
            sInstance = new PanelService();
            sInstance.initImeHook();
            Thread t = new Thread(new Runnable() {
                @Override public void run() { sInstance.loop(); }
            }, "PTPanelCmd");
            t.setDaemon(true);
            t.start();
            Thread tt = new Thread(new Runnable() {
                @Override public void run() { sInstance.touchLoop(); }
            }, "PTPanelTouch");
            tt.setDaemon(true);
            tt.start();
            Log.i(TAG, "command loop started");
        }

        /* ------------------------------------------- system IME panel */

        private boolean mImeHooked;
        private Object mInputMethodWindow;
        private int mImeClientId = -1;
        private int mImeParentPanelId = -1;
        private static final int IME_W = 1045;
        private static final int IME_H = 460;

        private void initImeHook() {
            if (mImeHooked) return;
            mImeHooked = true;
            try {
                ClassLoader cl = sCtx.getClassLoader();
                XposedHelpers.findAndHookMethod(
                        "com.bytedance.nativeshell.appmanager.RootAppContainer",
                        cl, "handleInputMethodStatusChangedLocked", int.class,
                        new XC_MethodHook() {
                            @Override protected void afterHookedMethod(MethodHookParam param) {
                                try {
                                    int displayId = (Integer) param.args[0];
                                    onImeStatusChanged(displayId);
                                } catch (Throwable t) {
                                    Log.w(TAG, "ime hook error", t);
                                    XposedBridge.log(t);
                                }
                            }
                        });
                Log.i(TAG, "hooked RootAppContainer IME status");
            } catch (Throwable t) {
                Log.w(TAG, "IME hook failed", t);
                XposedBridge.log(t);
            }
            try {
                refreshSystemImeWindow();
            } catch (Throwable t) {
                Log.w(TAG, "IME init lookup failed", t);
            }
        }

        private void refreshSystemImeWindow() {
            if (mInputMethodWindow != null) return;
            try {
                ClassLoader cl = sCtx.getClassLoader();
                Class<?> svcCls = Class.forName(
                        "com.bytedance.nativeshell.appmanager.AppManagerService", false, cl);
                Object svc = XposedHelpers.callStaticMethod(svcCls, "getInstance");
                if (svc == null) return;
                Object root = XposedHelpers.callMethod(svc, "getRootContainer");
                if (root == null) return;
                Object im = XposedHelpers.getObjectField(root, "mInputMethod");
                if (im != null) mInputMethodWindow = im;
            } catch (Throwable t) {
                Log.w(TAG, "refreshSystemImeWindow failed", t);
            }
        }

        private Panel findPanelByDisplayId(int displayId) {
            for (Panel p : panels.values()) {
                if (!p.imeHost && p.displayId == displayId) return p;
            }
            return null;
        }

        private void onImeStatusChanged(int displayId) {
            if (displayId > 0) {
                Panel p = findPanelByDisplayId(displayId);
                if (p != null) {
                    showSystemImeForPanel(p);
                    return;
                }
            }
            dropImePanel();
        }

        private void showSystemImeForPanel(Panel p) {
            try {
                refreshSystemImeWindow();
                Object im = mInputMethodWindow;
                if (im == null) {
                    Log.w(TAG, "showSystemIme: no InputMethodWindow");
                    return;
                }
                int imeClientId = (Integer) XposedHelpers.callMethod(im, "getClientId");
                int imeDisplayId = (Integer) XposedHelpers.callMethod(im, "getDisplayId");
                XposedHelpers.setObjectField(im, "mInputMethodFocusApp", null);
                XposedHelpers.setIntField(im, "mParentClientId", p.id);
                ClassLoader cl = sCtx.getClassLoader();
                Class<?> svcCls = Class.forName(
                        "com.bytedance.nativeshell.appmanager.AppManagerService", false, cl);
                Object svc = XposedHelpers.callStaticMethod(svcCls, "getInstance");
                Object internal = XposedHelpers.callMethod(svc, "getAppManagerInternal");
                try {
                    XposedHelpers.callMethod(internal, "reparent", imeClientId, p.id);
                } catch (Throwable t) {
                    Log.w(TAG, "IME reparent failed", t);
                }
                XposedHelpers.callMethod(im, "updateVisible", true);
                ensureImeHost(im, imeClientId, imeDisplayId, p);
                Log.i(TAG, "show system IME panel client=" + imeClientId
                        + " display=" + imeDisplayId + " parentPanel=" + p.id);
            } catch (Throwable t) {
                Log.w(TAG, "showSystemImeForPanel failed", t);
                XposedBridge.log(t);
            }
        }

        private void ensureImeHost(Object im, int imeClientId, int imeDisplayId, Panel target) {
            Panel ip = panels.get(imeClientId);
            boolean created = false;
            if (ip == null || !ip.imeHost) {
                ip = new Panel();
                ip.id = imeClientId;
                ip.type = 1001;
                ip.width = IME_W;
                ip.height = IME_H;
                ip.dpi = 200;
                ip.displayId = imeDisplayId;
                ip.name = "ime";
                ip.imeHost = true;
                ip.visible = true;
                ip.anchorPending = false;
                ip.lastPkg = null;
                try {
                    Object vd = XposedHelpers.getObjectField(im, "mVirtualDisplay");
                    PanelCompositor comp = new PanelCompositor(imeClientId, IME_W, IME_H, null, this);
                    Surface input = comp.start();
                    if (input == null) {
                        comp.stop();
                        Log.w(TAG, "IME compositor start failed");
                    } else {
                        ip.compositor = comp;
                        Method setSurface = vd.getClass().getMethod("setSurface", Surface.class);
                        setSurface.setAccessible(true);
                        setSurface.invoke(vd, input);
                        Log.i(TAG, "IME surface attached display=" + imeDisplayId);
                    }
                } catch (Throwable t) {
                    Log.w(TAG, "IME surface attach failed", t);
                    XposedBridge.log(t);
                }
                panels.put(imeClientId, ip);
                mImeClientId = imeClientId;
                created = true;
            }
            ip.displayId = imeDisplayId;
            ip.imeParentId = target.id;
            mImeParentPanelId = target.id;

            if (created) {
                placeImeHostDefault(ip, target);
            }
        }

        private void placeImeHostDefault(Panel ip, Panel target) {
            float kbW = 0.46f;
            float kbH = kbW * (float) IME_H / (float) IME_W;
            float[] P = null, Q = null;
            int slot = target != null ? slotForPanel(target.id) : -1;
            if (slot >= 0) {
                float[] tp = {snapPanelPos[slot][0], snapPanelPos[slot][1], snapPanelPos[slot][2]};
                float[] tq = qnorm(new float[]{snapPanelDq[slot][0], snapPanelDq[slot][1],
                        snapPanelDq[slot][2], snapPanelDq[slot][3]});
                if (!Float.isNaN(tp[0]) && !Float.isNaN(tp[1]) && !Float.isNaN(tp[2])
                        && !Float.isNaN(tq[3])) {
                    P = tp; Q = tq;
                }
            }
            if (P == null) {
                P = new float[]{0f, -0.24f, -0.45f};
                Q = new float[]{0f, 0f, 0f, 1f};
            }
            float th = target != null ? target.worldH : 0.20f;
            /* leave room for target bottom chrome + gap + keyboard top chrome */
            float offY = -(th * 0.5f + kbH * 0.5f + 0.094f);
            float[] loc = {0f, offY, 0.015f};
            float[] rot = new float[3];
            qrot(Q, loc, rot);
            float[] kp = {P[0] + rot[0], P[1] + rot[1], P[2] + rot[2]};
            ip.worldW = kbW;
            ip.worldH = kbH;
            try {
                StateFile.writeSlot(ip.id, kp, Q, kbW, kbH, true, 2);
            } catch (Throwable t) {
                Log.w(TAG, "placeImeHostDefault failed", t);
            }
            Log.i(TAG, "ime panel placed id=" + ip.id + " pos=" + kp[0] + "," + kp[1] + "," + kp[2]
                    + " size=" + kbW + "x" + kbH + " target=" + ip.imeParentId);
        }

        private void stopImeHostPanel(Panel ip) {
            if (ip == null) return;
            if (ip.compositor != null) {
                try { ip.compositor.stop(); } catch (Throwable ignored) { }
                ip.compositor = null;
            }
            try {
                StateFile.writeSlot(ip.id, null, null, null, null, false, -1);
            } catch (Throwable t) {
                Log.w(TAG, "stopImeHostPanel state failed", t);
            }
        }

        private void dropImePanel() {
            if (mImeClientId <= 0) return;
            int id = mImeClientId;
            mImeClientId = -1;
            mImeParentPanelId = -1;
            Panel ip = panels.remove(id);
            if (ip != null && ip.imeHost) stopImeHostPanel(ip);
            Log.i(TAG, "ime panel dropped id=" + id);
        }

        private void hideSystemImePanelDirect() {
            try {
                Object im = mInputMethodWindow;
                if (im == null) return;
                XposedHelpers.setObjectField(im, "mInputMethodFocusApp", null);
                XposedHelpers.setIntField(im, "mParentClientId", -1);
                XposedHelpers.callMethod(im, "updateVisible", false);
            } catch (Throwable t) {
                Log.w(TAG, "hideSystemImePanelDirect failed", t);
            }
        }

        private void hideSystemImeIfOwnedBy(int panelId) {
            try {
                Object im = mInputMethodWindow;
                if (im == null) return;
                int parent = XposedHelpers.getIntField(im, "mParentClientId");
                if (parent != panelId) return;
                XposedHelpers.setObjectField(im, "mInputMethodFocusApp", null);
                XposedHelpers.setIntField(im, "mParentClientId", -1);
                XposedHelpers.callMethod(im, "updateVisible", false);
                Log.i(TAG, "hide system IME panel parentPanel=" + panelId);
            } catch (Throwable t) {
                Log.w(TAG, "hideSystemIme failed", t);
            }
        }

        private void registerDisplayId(Panel p) {
            try {
                ClassLoader cl = sCtx.getClassLoader();
                Class<?> dmCls = Class.forName(
                        "com.bytedance.nativeshell.appmanager.DataModule", false, cl);
                Object dm = dmCls.getMethod("getInstance").invoke(null);
                dmCls.getMethod("updateDisplayIdByClientId", int.class, int.class,
                        int.class, int.class, int.class)
                        .invoke(dm, p.id, p.displayId, p.width, p.height, p.type);
                Log.i(TAG, "DataModule display registered id=" + p.id + " display=" + p.displayId);
            } catch (Throwable t) {
                Log.w(TAG, "registerDisplayId failed", t);
            }
        }

        private void unregisterDisplayId(int id) {
            try {
                ClassLoader cl = sCtx.getClassLoader();
                Class<?> dmCls = Class.forName(
                        "com.bytedance.nativeshell.appmanager.DataModule", false, cl);
                Object dm = dmCls.getMethod("getInstance").invoke(null);
                dmCls.getMethod("removeDisplayIdByClientId", int.class).invoke(dm, id);
                Log.i(TAG, "DataModule display removed id=" + id);
            } catch (Throwable t) {
                Log.w(TAG, "unregisterDisplayId failed", t);
            }
        }

        /* ---------------------------------------------------- hand touch */

        private void touchLoop() {
            for (int i = 0; i < TouchFile.TIPS; i++) {
                tips[i] = new TipState();
                hoverPoints[i] = new HoverPoint();
            }
            for (int s = 0; s < TouchFile.SLOTS; s++) slotPanelIds[s] = -1;
            while (true) {
                try {
                    pollTouch();
                } catch (Throwable t) {
                    XposedBridge.log(t);
                }
                try { Thread.sleep(8); } catch (InterruptedException ignored) { }
            }
        }

        private void initInject() throws Exception {
            if (mInjectEvent != null) return;
            mSetDisplayId = MotionEvent.class.getMethod("setDisplayId", int.class);
            mSetDisplayId.setAccessible(true);
            mInputManager = Class.forName("android.hardware.input.InputManager")
                    .getMethod("getInstance").invoke(null);
            mInjectEvent = mInputManager.getClass().getMethod(
                    "injectInputEvent", android.view.InputEvent.class, int.class);
            mInjectEvent.setAccessible(true);
        }

        private static float readSystemPropFloat(String key, float def) {
            try {
                Class<?> sp = Class.forName("android.os.SystemProperties");
                Method get = sp.getMethod("get", String.class, String.class);
                Object v = get.invoke(null, key, null);
                if (v instanceof String && !((String) v).isEmpty()) {
                    return Float.parseFloat((String) v);
                }
            } catch (Throwable ignored) { }
            return def;
        }

        private void refreshTouchCfg(long nowMs) {
            if (lastTouchCfgMs != 0 && nowMs - lastTouchCfgMs < 1000) return;
            lastTouchCfgMs = nowMs;
            float v = readSystemPropFloat("persist.pt.tap_slop_mm", DEFAULT_TAP_SLOP_MM);
            if (v < 1f) v = 1f;
            if (v > 20f) v = 20f;
            tapSlopMm = v;
            if (!touchCfgLogged) {
                touchCfgLogged = true;
                Log.i(TAG, "tap slop=" + tapSlopMm + "mm");
            }
        }

        private void pollTouch() throws Exception {
            if (touchMap == null) {
                if (!new File(TouchFile.PATH).exists()) return;
                touchMap = TouchFile.map();
            }
            ByteBuffer b = touchMap;
            if (b.getInt(0) != TouchFile.MAGIC) return;
            if (panels.isEmpty()) {
                for (Map.Entry<Integer, TouchSession> e : sessions.entrySet()) {
                    e.getValue().pointers.clear();
                }
                sessions.clear();
                for (TipState t : tips) { t.active = false; t.panelId = -1; }
                for (HoverPoint h : hoverPoints) if (h != null) h.panelId = -1;
                return;
            }
            initInject();

            boolean snapDirty = false;
            int ver = b.getInt(4);
            int frame = b.getInt(12);
            long nowMs = android.os.SystemClock.uptimeMillis();
            refreshTouchCfg(nowMs);
            if (ver >= 2 && frame != lastTouchFrame) {
                lastTouchFrame = frame;
                lastTouchFrameMs = nowMs;
                synchronized (jointsLock) {
                    for (int s = 0; s < TouchFile.SLOTS; s++) {
                        slotPanelIds[s] = b.getInt(TouchFile.SLOT_IDS_OFF + s * 4);
                        for (int i = 0; i < 4; i++)
                            snapPanelDq[s][i] = b.getFloat(TouchFile.PANEL_DQ_OFF + s * 16 + i * 4);
                        for (int i = 0; i < 3; i++)
                            snapPanelPos[s][i] = b.getFloat(TouchFile.PANEL_POS_OFF + s * 12 + i * 4);
                    }
                    for (int k = 0; k < TouchFile.JOINTS_FLOATS; k++) {
                        jointsSnapshot[k] = b.getFloat(TouchFile.JOINTS_OFF + k * 4);
                    }
                }
                snapDirty = true;
            }
            /* Stale-frame watchdog: if xrshell/payload stops updating the
             * shared touch state while pointers are down, cancel them instead
             * of leaving the app stuck in a pressed state. */
            if (!sessions.isEmpty() && lastTouchFrameMs > 0
                    && nowMs - lastTouchFrameMs > 250) {
                cancelAllSessions();
                for (TipState t : tips) {
                    if (t != null) { t.active = false; t.panelId = -1; }
                }
                for (HoverPoint h : hoverPoints) {
                    if (h != null) h.panelId = -1;
                }
                UiFile.write(panels.values());
                return;
            }
            processInteractions();
            UiFile.write(panels.values());

            boolean dirty = false;
            for (int i = 0; i < TouchFile.TIPS; i++) {
                int off = TouchFile.TIP_OFF + i * TouchFile.TIP_SIZE;
                long s1 = ((long) b.getInt(off + 28)) & 0xffffffffL;
                int down = b.getInt(off);
                int pid = b.getInt(off + 4);
                float u = b.getFloat(off + 8);
                float v = b.getFloat(off + 12);
                long s2 = ((long) b.getInt(off + 28)) & 0xffffffffL;
                if (s1 != s2 || (s1 & 1L) != 0) continue;
                TipState ts = tips[i];
                if (s1 == ts.seq) continue;
                ts.seq = s1;
                boolean downFlag = down != 0;
                Panel p = pid > 0 ? panels.get(pid) : null;

                HoverPoint hp = hoverPoints[i];
                if (p != null) {
                    hp.panelId = pid;
                    hp.u = u;
                    hp.v = v;
                    hp.down = downFlag;
                    dirty = true;
                } else if (hp.panelId != -1) {
                    hp.panelId = -1;
                    dirty = true;
                }

                boolean blocked = false;
                if (p != null) {
                    int hand = i / 5;
                    if (p.adjustMode || p.ui.blockHand[hand] || p.ui.blockTip[i]) blocked = true;
                }
                boolean nowDown = downFlag && p != null && !blocked;
                if (ts.active && (!nowDown || ts.panelId != pid)) {
                    ts.active = false;
                    if (blocked && ts.panelId == pid) {
                        TouchSession s = sessions.get(ts.panelId);
                        if (s != null && s.pointers.size() <= 1) {
                            /* Gesture preempted by chrome/move/adjust: cancel
                             * instead of delivering a ghost click. */
                            cancelPanelSession(ts.panelId);
                        } else {
                            sessionUp(ts.panelId, i);
                        }
                    } else {
                        sessionUp(ts.panelId, i);
                    }
                }
                if (nowDown) {
                    float px = u * p.width;
                    float py = v * p.height;
                    float ww = p.worldW, wh = p.worldH;
                    if (!(ww > 0.01f)) ww = 0.32f;
                    if (!(wh > 0.01f)) wh = 0.20f;
                    float pxPerM = (p.width / ww + p.height / wh) * 0.5f;
                    float slopPx = tapSlopMm * 0.001f * pxPerM;
                    if (slopPx < 2f) slopPx = 2f;
                    if (!ts.active) {
                        ts.active = true;
                        ts.panelId = pid;
                        ts.anchorPx = px;
                        ts.anchorPy = py;
                        ts.filtPx = px;
                        ts.filtPy = py;
                        ts.lastPx = px;
                        ts.lastPy = py;
                        ts.moved = false;
                        sessionDown(pid, p, i, px, py);
                    } else {
                        /* Light adaptive low-pass: strong enough to damp
                         * frame-to-frame jitter, opens up immediately on a
                         * real/fast drag so it does not feel laggy. */
                        float fdx = px - ts.filtPx, fdy = py - ts.filtPy;
                        float fdist = (float) Math.sqrt(fdx * fdx + fdy * fdy);
                        float alpha = 0.25f + fdist / Math.max(1f, slopPx * 2f);
                        if (alpha < 0.25f) alpha = 0.25f;
                        if (alpha > 0.9f) alpha = 0.9f;
                        ts.filtPx += fdx * alpha;
                        ts.filtPy += fdy * alpha;
                        float fx = ts.filtPx, fy = ts.filtPy;
                        if (!ts.moved) {
                            float ax = fx - ts.anchorPx, ay = fy - ts.anchorPy;
                            if (ax * ax + ay * ay >= slopPx * slopPx) {
                                ts.moved = true;
                                ts.lastPx = fx;
                                ts.lastPy = fy;
                                sessionMove(pid, i, fx, fy);
                            }
                        } else {
                            float dx = fx - ts.lastPx, dy = fy - ts.lastPy;
                            float eps = Math.max(1.0f, slopPx * 0.06f);
                            if (dx * dx + dy * dy >= eps * eps) {
                                ts.lastPx = fx;
                                ts.lastPy = fy;
                                sessionMove(pid, i, fx, fy);
                            }
                        }
                    }
                }
            }
            if (dirty || snapDirty) invalidateOverlays();
        }

        /* ------------------------------------------- chrome interaction */

        static float[] qmul(float[] a, float[] b) {
            return new float[]{
                a[3] * b[0] + a[0] * b[3] + a[1] * b[2] - a[2] * b[1],
                a[3] * b[1] - a[0] * b[2] + a[1] * b[3] + a[2] * b[0],
                a[3] * b[2] + a[0] * b[1] - a[1] * b[0] + a[2] * b[3],
                a[3] * b[3] - a[0] * b[0] - a[1] * b[1] - a[2] * b[2]
            };
        }

        static float[] qconj(float[] q) {
            return new float[]{-q[0], -q[1], -q[2], q[3]};
        }

        static float[] qnorm(float[] q) {
            double n = Math.sqrt((double) q[0] * q[0] + (double) q[1] * q[1]
                    + (double) q[2] * q[2] + (double) q[3] * q[3]);
            if (!(n > 1e-6)) return new float[]{0, 0, 0, 1};
            float inv = (float) (1.0 / n);
            return new float[]{q[0] * inv, q[1] * inv, q[2] * inv, q[3] * inv};
        }

        static void qrot(float[] q, float[] v, float[] out) {
            float qx = q[0], qy = q[1], qz = q[2], qw = q[3];
            float vx = v[0], vy = v[1], vz = v[2];
            float tx = 2f * (qy * vz - qz * vy);
            float ty = 2f * (qz * vx - qx * vz);
            float tz = 2f * (qx * vy - qy * vx);
            out[0] = vx + qw * tx + (qy * tz - qz * ty);
            out[1] = vy + qw * ty + (qz * tx - qx * tz);
            out[2] = vz + qw * tz + (qx * ty - qy * tx);
        }

        static float[] qFromBasis(float[] bx, float[] by, float[] bz) {
            float m00 = bx[0], m01 = by[0], m02 = bz[0];
            float m10 = bx[1], m11 = by[1], m12 = bz[1];
            float m20 = bx[2], m21 = by[2], m22 = bz[2];
            float tr = m00 + m11 + m22;
            float x, y, z, w;
            if (tr > 0f) {
                float s = (float) Math.sqrt(tr + 1f) * 2f;
                w = 0.25f * s;
                x = (m21 - m12) / s;
                y = (m02 - m20) / s;
                z = (m10 - m01) / s;
            } else if (m00 > m11 && m00 > m22) {
                float s = (float) Math.sqrt(1f + m00 - m11 - m22) * 2f;
                w = (m21 - m12) / s;
                x = 0.25f * s;
                y = (m01 + m10) / s;
                z = (m02 + m20) / s;
            } else if (m11 > m22) {
                float s = (float) Math.sqrt(1f + m11 - m00 - m22) * 2f;
                w = (m02 - m20) / s;
                x = (m01 + m10) / s;
                y = 0.25f * s;
                z = (m12 + m21) / s;
            } else {
                float s = (float) Math.sqrt(1f + m22 - m00 - m11) * 2f;
                w = (m10 - m01) / s;
                x = (m02 + m20) / s;
                y = (m12 + m21) / s;
                z = 0.25f * s;
            }
            return qnorm(new float[]{x, y, z, w});
        }

        private int slotForPanel(int id) {
            for (int s = 0; s < TouchFile.SLOTS; s++) if (slotPanelIds[s] == id) return s;
            return -1;
        }

        private boolean jointLocal(int slot, int hand, int joint, float[] out, float w, float h) {
            int idx = (((slot * TouchFile.HANDS + hand) * TouchFile.JOINTS + joint)
                    * TouchFile.JOINT_STRIDE);
            if (idx < 0 || idx + 3 >= jointsSnapshot.length) return false;
            float u = jointsSnapshot[idx];
            float v = jointsSnapshot[idx + 1];
            float z = jointsSnapshot[idx + 2];
            float ok = jointsSnapshot[idx + 3];
            if (!(ok >= 0.5f) || Float.isNaN(u) || Float.isNaN(v) || Float.isNaN(z)) return false;
            out[0] = (u - 0.5f) * w;
            out[1] = (0.5f - v) * h;
            out[2] = z;
            return true;
        }

        private static void localToWorld(float[] P, float[] Q, float[] l, float[] out) {
            float[] r = new float[3];
            qrot(Q, l, r);
            out[0] = P[0] + r[0];
            out[1] = P[1] + r[1];
            out[2] = P[2] + r[2];
        }

        private static float dist3(float[] a, float[] b) {
            float dx = a[0] - b[0], dy = a[1] - b[1], dz = a[2] - b[2];
            return (float) Math.sqrt(dx * dx + dy * dy + dz * dz);
        }

        private static void mid3(float[] a, float[] b, float[] out) {
            out[0] = (a[0] + b[0]) * 0.5f;
            out[1] = (a[1] + b[1]) * 0.5f;
            out[2] = (a[2] + b[2]) * 0.5f;
        }

        private boolean handWorldQuat(int slot, int hand, float[] P, float[] Q,
                                      float w, float h, float[] out) {
            float[] j1 = new float[3], j6 = new float[3], j21 = new float[3], j11 = new float[3];
            if (!jointLocal(slot, hand, 1, j1, w, h)
                    || !jointLocal(slot, hand, 6, j6, w, h)
                    || !jointLocal(slot, hand, 21, j21, w, h)
                    || !jointLocal(slot, hand, 11, j11, w, h)) return false;
            float[] w1 = new float[3], w6 = new float[3], w21 = new float[3], w11 = new float[3];
            localToWorld(P, Q, j1, w1);
            localToWorld(P, Q, j6, w6);
            localToWorld(P, Q, j21, w21);
            localToWorld(P, Q, j11, w11);
            float[] vx = {w6[0] - w21[0], w6[1] - w21[1], w6[2] - w21[2]};
            float lx = (float) Math.sqrt(vx[0] * vx[0] + vx[1] * vx[1] + vx[2] * vx[2]);
            if (!(lx > 0.02f)) return false;
            vx[0] /= lx; vx[1] /= lx; vx[2] /= lx;
            float[] vy0 = {w11[0] - w1[0], w11[1] - w1[1], w11[2] - w1[2]};
            float ly = (float) Math.sqrt(vy0[0] * vy0[0] + vy0[1] * vy0[1] + vy0[2] * vy0[2]);
            if (!(ly > 0.02f)) return false;
            vy0[0] /= ly; vy0[1] /= ly; vy0[2] /= ly;
            float d = vx[0] * vy0[0] + vx[1] * vy0[1] + vx[2] * vy0[2];
            float[] vy = {vy0[0] - vx[0] * d, vy0[1] - vx[1] * d, vy0[2] - vx[2] * d};
            float ly2 = (float) Math.sqrt(vy[0] * vy[0] + vy[1] * vy[1] + vy[2] * vy[2]);
            if (!(ly2 > 0.05f)) return false;
            vy[0] /= ly2; vy[1] /= ly2; vy[2] /= ly2;
            float[] vz = {
                vx[1] * vy[2] - vx[2] * vy[1],
                vx[2] * vy[0] - vx[0] * vy[2],
                vx[0] * vy[1] - vx[1] * vy[0]
            };
            float[] q = qFromBasis(vx, vy, vz);
            System.arraycopy(q, 0, out, 0, 4);
            return true;
        }

        private static boolean nearPlane(float z) {
            return z > -0.06f && z < 0.08f;
        }

        private static boolean nearBorderPlane(float z) {
            return z > -0.15f && z < 0.20f;
        }

        private static boolean inBox(float x, float y, float cx, float cy,
                                     float w, float h, float expand) {
            return Math.abs(x - cx) <= w * 0.5f + expand
                    && Math.abs(y - cy) <= h * 0.5f + expand;
        }

        private int buttonAt(float x, float y, boolean locked, float hw, float hh, float tol) {
            float btnW = CH_BTN_W, barH = CH_BAR_H;
            float lockCx = hw - CH_EDGE - btnW * 0.5f;
            float closeCx = lockCx - (btnW + CH_BTN_GAP);
            float backCx = closeCx - (btnW + CH_BTN_GAP);
            float resetCx = backCx - (btnW + CH_BTN_GAP);
            float adjCx = resetCx - (btnW + CH_BTN_GAP);
            float topCy = hh + CH_GAP + barH * 0.5f;
            if (locked) {
                return inBox(x, y, lockCx, topCy, CH_BADGE_W, barH, tol) ? BTN_LOCK : 0;
            }
            float[][] rects = {
                {adjCx, topCy, btnW, barH, BTN_ADJUST},
                {resetCx, topCy, btnW, barH, BTN_RESET},
                {backCx, topCy, btnW, barH, BTN_BACK},
                {closeCx, topCy, btnW, barH, BTN_CLOSE},
                {lockCx, topCy, btnW, barH, BTN_LOCK}
            };
            int best = 0;
            float bestD = 1e9f;
            for (float[] r : rects) {
                if (inBox(x, y, r[0], r[1], r[2], r[3], tol)) {
                    float dx = x - r[0], dy = y - r[1];
                    float d = dx * dx + dy * dy;
                    if (d < bestD) { bestD = d; best = (int) r[4]; }
                }
            }
            return best;
        }

        private boolean inDragZone(Panel p, float x, float y, float hw, float hh) {
            float top = -(hh + CH_GAP);
            float bottom = -(hh + CH_GAP + CH_BAR_H);
            return x >= -hw && x <= hw && y <= top && y >= bottom;
        }

        private boolean inCornerZone(float x, float y, float hw, float hh) {
            float dx = Math.abs(Math.abs(x) - hw);
            float dy = Math.abs(Math.abs(y) - hh);
            return dx <= 0.045f && dy <= 0.045f;
        }

        private boolean inBorderRing(Panel p, float x, float y, float hw, float hh) {
            /* Thick grab ring: 35 mm outside the content edge and 10 mm inside
             * it, so the border is easy to pinch while the panel is rotated in
             * 3D and the fingers are not exactly on the visible 10 mm strip. */
            float tol = 0.035f;
            float ax = Math.abs(x), ay = Math.abs(y);
            if (ax > hw + tol || ay > hh + tol) return false;
            if (ax < hw - 0.010f && ay < hh - 0.010f) return false;
            /* bars take priority / are not part of the border */
            if (Math.abs(x) <= hw + 0.002f) {
                float top = hh + CH_GAP;
                float bot = hh + CH_GAP + CH_BAR_H;
                if (y <= -top + 0.003f && y >= -bot - 0.003f) return false;
            }
            float lockCx = hw - CH_EDGE - CH_BTN_W * 0.5f;
            float backCx = lockCx - 2 * (CH_BTN_W + CH_BTN_GAP);
            float resetCx = backCx - (CH_BTN_W + CH_BTN_GAP);
            float adjCx = resetCx - (CH_BTN_W + CH_BTN_GAP);
            float topLeft = adjCx - CH_BTN_W * 0.5f - CH_EDGE;
            float topBottom = hh + CH_GAP;
            float topTop = hh + CH_GAP + CH_BAR_H;
            if (x >= topLeft - 0.003f && x <= hw + 0.003f
                    && y >= topBottom - 0.003f && y <= topTop + 0.003f) return false;
            return true;
        }

        private void updatePinches(Panel p, Ui ui, int slot, float w, float h) {
            for (int hand = 0; hand < 2; hand++) {
                float[] t = new float[3], ix = new float[3];
                boolean ok = jointLocal(slot, hand, 5, t, w, h)
                        && jointLocal(slot, hand, 10, ix, w, h);
                boolean now = false;
                if (ok) {
                    float dx = t[0] - ix[0], dy = t[1] - ix[1], dz = t[2] - ix[2];
                    float dist = (float) Math.sqrt(dx * dx + dy * dy + dz * dz);
                    float zm = (t[2] + ix[2]) * 0.5f;
                    /* generous depth slab so rotating/moving the panel in 3D
                     * keeps both pinches tracked. */
                    if (zm < -0.18f || zm > 0.25f) now = false;
                    else if (ui.pinch[hand]) now = dist < 0.048f;
                    else now = dist < 0.030f;
                    if (now) {
                        ui.pinchLocal[hand][0] = (t[0] + ix[0]) * 0.5f;
                        ui.pinchLocal[hand][1] = (t[1] + ix[1]) * 0.5f;
                        ui.pinchLocal[hand][2] = zm;
                    }
                }
                ui.pinch[hand] = now;
            }
        }

        private void processInteractions() {
            long now = android.os.SystemClock.uptimeMillis();
            /* Anchor newly created panels at their current world pose so they
             * no longer follow the head. */
            for (Panel p : panels.values()) {
                if (!p.anchorPending) continue;
                int slot = slotForPanel(p.id);
                if (slot < 0) continue;
                float[] P = {snapPanelPos[slot][0], snapPanelPos[slot][1], snapPanelPos[slot][2]};
                float[] Q = qnorm(new float[]{snapPanelDq[slot][0], snapPanelDq[slot][1],
                        snapPanelDq[slot][2], snapPanelDq[slot][3]});
                if (Float.isNaN(P[0]) || Float.isNaN(P[1]) || Float.isNaN(P[2])
                        || Float.isNaN(Q[0]) || Float.isNaN(Q[3])) continue;
                try {
                    StateFile.writeSlotFast(p.id, P, Q, null, null, true, 2);
                    p.anchorPending = false;
                    Log.i(TAG, "anchored panel id=" + p.id + " pos=" + P[0] + "," + P[1] + "," + P[2]);
                } catch (Throwable t) {
                    XposedBridge.log(t);
                }
            }
            for (Panel p : panels.values()) {
                processPanel(p, now);
            }
        }

        private void processPanel(Panel p, long now) {
            Ui ui = p.ui;
            Arrays.fill(ui.blockHand, false);
            Arrays.fill(ui.blockTip, false);
            int slot = slotForPanel(p.id);
            if (slot < 0) {
                ui.hoverBtn = 0;
                return;
            }
            float w = p.worldW, h = p.worldH;
            if (!(w > 0.01f) || !(h > 0.01f)) return;
            float hw = w * 0.5f, hh = h * 0.5f;
            float[] P = {snapPanelPos[slot][0], snapPanelPos[slot][1], snapPanelPos[slot][2]};
            float[] Q = qnorm(new float[]{snapPanelDq[slot][0], snapPanelDq[slot][1],
                    snapPanelDq[slot][2], snapPanelDq[slot][3]});
            if (Float.isNaN(P[0]) || Float.isNaN(P[1]) || Float.isNaN(P[2])
                    || Float.isNaN(Q[0]) || Float.isNaN(Q[3])) {
                ui.hoverBtn = 0;
                return;
            }
            updatePinches(p, ui, slot, w, h);

            if (p.locked) {
                if (ui.adjusting) endAdjust(p, ui);
                if (ui.moving) endMove(p, ui);
                processButtons(p, ui, slot, w, h, now);
                return;
            }

            if (p.adjustMode) {
                if (ui.adjusting) {
                    if (!(ui.pinch[0] && ui.pinch[1])) {
                        endAdjust(p, ui);
                    } else {
                        updateAdjust(p, ui, slot, w, h, P, Q);
                    }
                    ui.blockHand[0] = true;
                    ui.blockHand[1] = true;
                } else if (!ui.moving && ui.pinch[0] && ui.pinch[1]
                        && nearBorderPlane(ui.pinchLocal[0][2]) && nearBorderPlane(ui.pinchLocal[1][2])) {
                    boolean c0 = inCornerZone(ui.pinchLocal[0][0], ui.pinchLocal[0][1], hw, hh);
                    boolean c1 = inCornerZone(ui.pinchLocal[1][0], ui.pinchLocal[1][1], hw, hh);
                    boolean b0 = inBorderRing(p, ui.pinchLocal[0][0], ui.pinchLocal[0][1], hw, hh);
                    boolean b1 = inBorderRing(p, ui.pinchLocal[1][0], ui.pinchLocal[1][1], hw, hh);
                    if ((c0 && c1) || (b0 && b1)) {
                        if (startAdjust(p, ui, slot, w, h, P, Q)) {
                            ui.blockHand[0] = true;
                            ui.blockHand[1] = true;
                        }
                    }
                }
            }

            if (!ui.moving && !ui.adjusting && !p.adjustMode) {
                for (int hand = 0; hand < 2; hand++) {
                    if (ui.pinch[hand] && nearPlane(ui.pinchLocal[hand][2])
                            && inDragZone(p, ui.pinchLocal[hand][0], ui.pinchLocal[hand][1], hw, hh)) {
                        startMove(p, ui, hand, P, Q);
                        break;
                    }
                }
            }

            if (ui.moving) {
                int hand = ui.moveHand;
                if (hand < 0 || !ui.pinch[hand]) {
                    endMove(p, ui);
                } else {
                    updateMove(p, ui, slot, w, h, P, Q);
                    ui.blockHand[0] = true;
                    ui.blockHand[1] = true;
                }
            }

            if (!ui.adjusting && !ui.moving) {
                processButtons(p, ui, slot, w, h, now);
            } else {
                ui.hoverBtn = ui.moving ? BTN_DRAG : 0;
                ui.pressBtn = 0;
                ui.pressHand = -1;
                ui.pressTipJ = -1;
                ui.pressTriggered = false;
                ui.progress = 0f;
            }
        }

        private void processButtons(Panel p, Ui ui, int slot, float w, float h, long now) {
            float hw = w * 0.5f, hh = h * 0.5f;
            if (ui.pressBtn != 0) {
                int hand = ui.pressHand, j = ui.pressTipJ;
                float[] pt = new float[3];
                boolean ok = hand >= 0 && j >= 0 && j < 5
                        && jointLocal(slot, hand, TIP_JOINTS[j], pt, w, h);
                int under = ok ? buttonAt(pt[0], pt[1], p.locked, hw, hh, 0.007f) : 0;
                if (p.adjustMode && under != BTN_ADJUST) under = 0;
                boolean holdZ = ok && pt[2] > -0.040f && pt[2] < 0.040f;
                if (!ok || under != ui.pressBtn || !holdZ) {
                    ui.pressBtn = 0;
                    ui.pressHand = -1;
                    ui.pressTipJ = -1;
                    ui.pressTriggered = false;
                    ui.progress = 0f;
                } else {
                    ui.blockTip[hand * 5 + j] = true;
                    if (!ui.pressTriggered) {
                        float prog = (now - ui.pressStart) / (float) LONG_PRESS_MS;
                        if (prog < 0f) prog = 0f;
                        if (prog >= 1f) {
                            ui.progress = 1f;
                            ui.pressTriggered = true;
                            if (!triggerLongPress(p, ui, ui.pressBtn)) return;
                        } else {
                            ui.progress = prog;
                        }
                    } else {
                        ui.progress = 1f;
                    }
                }
            }

            if (ui.pressBtn == 0) {
                int bestBtn = 0, bestHand = -1, bestJ = -1;
                float bestZ = 1e9f;
                for (int hand = 0; hand < 2; hand++) {
                    if (ui.pinch[hand]) continue;
                    for (int j = 0; j < 5; j++) {
                        float[] pt = new float[3];
                        if (!jointLocal(slot, hand, TIP_JOINTS[j], pt, w, h)) continue;
                        if (!(pt[2] > -0.020f && pt[2] < 0.020f)) continue;
                        int b = buttonAt(pt[0], pt[1], p.locked, hw, hh, 0.002f);
                        if (p.adjustMode && b != BTN_ADJUST) b = 0;
                        if (b != 0) {
                            float az = Math.abs(pt[2]);
                            if (az < bestZ) {
                                bestZ = az; bestBtn = b; bestHand = hand; bestJ = j;
                            }
                        }
                    }
                }
                if (bestBtn != 0) {
                    ui.pressBtn = bestBtn;
                    ui.pressHand = bestHand;
                    ui.pressTipJ = bestJ;
                    ui.pressStart = now;
                    ui.pressTriggered = false;
                    ui.progress = 0f;
                    ui.blockTip[bestHand * 5 + bestJ] = true;
                }
            }

            int hover = 0;
            if (ui.pressBtn != 0) {
                hover = ui.pressBtn;
            } else {
                float bestZ = 1e9f;
                for (int hand = 0; hand < 2; hand++) {
                    if (ui.pinch[hand]) continue;
                    for (int j = 0; j < 5; j++) {
                        float[] pt = new float[3];
                        if (!jointLocal(slot, hand, TIP_JOINTS[j], pt, w, h)) continue;
                        if (!(pt[2] > -0.045f && pt[2] < 0.070f)) continue;
                        int b = buttonAt(pt[0], pt[1], p.locked, hw, hh, 0.006f);
                        if (p.adjustMode && b != BTN_ADJUST) b = 0;
                        if (b != 0 && Math.abs(pt[2]) < bestZ) {
                            bestZ = Math.abs(pt[2]); hover = b;
                        }
                    }
                }
            }
            if (hover == 0 && !p.adjustMode) {
                for (int hand = 0; hand < 2; hand++) {
                    if (ui.pinch[hand] && nearPlane(ui.pinchLocal[hand][2])
                            && inDragZone(p, ui.pinchLocal[hand][0],
                                    ui.pinchLocal[hand][1], hw, hh)) {
                        hover = BTN_DRAG;
                        break;
                    }
                }
            }
            ui.hoverBtn = hover;
        }

        private boolean triggerLongPress(Panel p, Ui ui, int btn) {
            if (p.locked) {
                if (btn == BTN_LOCK) {
                    p.locked = false;
                    p.adjustMode = false;
                    Log.i(TAG, "unlock panel id=" + p.id);
                }
                return true;
            }
            if (btn == BTN_BACK) {
                Log.i(TAG, "back panel id=" + p.id);
                injectBack(p);
                return true;
            }
            if (btn == BTN_ADJUST) {
                Log.i(TAG, "adjust long-press panel id=" + p.id);
                toggleAdjust(p, ui);
                return true;
            }
            if (btn == BTN_RESET) {
                Log.i(TAG, "reset panel id=" + p.id);
                resetPanel(p, ui);
                return true;
            }
            if (btn == BTN_CLOSE) {
                Log.i(TAG, "close panel id=" + p.id);
                closeAndRemove(p);
                return false;
            }
            if (btn == BTN_LOCK) {
                p.locked = true;
                p.adjustMode = false;
                cancelPanelAndResetTips(p.id);
                if (ui.moving) endMove(p, ui);
                if (ui.adjusting) endAdjust(p, ui);
                Log.i(TAG, "lock panel id=" + p.id);
                return true;
            }
            return true;
        }

        private void resetPanel(Panel p, Ui ui) {
            if (ui.moving) endMove(p, ui);
            if (ui.adjusting) endAdjust(p, ui);
            p.adjustMode = false;
            if (p.imeHost) {
                placeImeHostDefault(p, panels.get(p.imeParentId));
                return;
            }
            float defW = 0.32f;
            float defH = defW * (float) p.height / (float) Math.max(1, p.width);
            p.worldW = defW;
            p.worldH = defH;
            try {
                StateFile.writeSlot(p.id, new float[]{0f, -0.03f, -0.45f},
                        new float[]{0f, 0f, 0f, 1f}, defW, defH, true, 0);
                p.anchorPending = true;
            } catch (Throwable t) {
                XposedBridge.log(t);
            }
        }

        private void toggleAdjust(Panel p, Ui ui) {
            p.adjustMode = !p.adjustMode;
            if (p.adjustMode) {
                cancelPanelAndResetTips(p.id);
                if (ui.moving) endMove(p, ui);
                if (ui.adjusting) endAdjust(p, ui);
            }
            Log.i(TAG, "adjust panel id=" + p.id + " -> " + p.adjustMode);
        }

        private void startMove(Panel p, Ui ui, int hand, float[] P, float[] Q) {
            cancelPanelAndResetTips(p.id);
            ui.moving = true;
            ui.moveHand = hand;
            System.arraycopy(ui.pinchLocal[hand], 0, ui.moveRef, 0, 3);
            System.arraycopy(Q, 0, ui.moveQ, 0, 4);
            try {
                StateFile.writeSlotFast(p.id, P, Q, null, null, true, 2);
            } catch (Throwable t) {
                XposedBridge.log(t);
            }
            Log.i(TAG, "move start id=" + p.id + " hand=" + hand);
        }

        private void updateMove(Panel p, Ui ui, int slot, float w, float h, float[] P, float[] Q) {
            int hand = ui.moveHand;
            if (hand < 0) return;
            float[] l = ui.pinchLocal[hand];
            float[] rl = new float[3];
            qrot(Q, l, rl);
            float[] W = {P[0] + rl[0], P[1] + rl[1], P[2] + rl[2]};
            float[] ref = new float[3];
            qrot(ui.moveQ, ui.moveRef, ref);
            float[] target = {W[0] - ref[0], W[1] - ref[1], W[2] - ref[2]};
            try {
                StateFile.writeSlotFast(p.id, target, ui.moveQ, null, null, true, 2);
            } catch (Throwable t) {
                XposedBridge.log(t);
            }
        }

        private void endMove(Panel p, Ui ui) {
            if (!ui.moving) return;
            ui.moving = false;
            ui.moveHand = -1;
            try {
                StateFile.writeSlot(p.id, null, null, null, null, true, -1);
            } catch (Throwable t) {
                XposedBridge.log(t);
            }
            Log.i(TAG, "move end id=" + p.id);
        }

        private static float[] quatFromUnitVectors(float[] a, float[] b) {
            float cx = a[1] * b[2] - a[2] * b[1];
            float cy = a[2] * b[0] - a[0] * b[2];
            float cz = a[0] * b[1] - a[1] * b[0];
            float dot = a[0] * b[0] + a[1] * b[1] + a[2] * b[2];
            if (dot > 0.99999f) return new float[]{0, 0, 0, 1};
            if (dot < -0.99999f) {
                /* 180 degrees: pick any perpendicular axis */
                float rx = Math.abs(a[0]) < 0.9f ? 1f : 0f;
                float ry = Math.abs(a[0]) < 0.9f ? 0f : 1f;
                float px = a[1] * 0f - a[2] * ry;
                float py = a[2] * rx - a[0] * 0f;
                float pz = a[0] * ry - a[1] * rx;
                float pl = (float) Math.sqrt(px * px + py * py + pz * pz);
                if (!(pl > 1e-5f)) return new float[]{0, 0, 0, 1};
                return new float[]{px / pl, py / pl, pz / pl, 0f};
            }
            return qnorm(new float[]{cx, cy, cz, 1f + dot});
        }

        private boolean startAdjust(Panel p, Ui ui, int slot, float w, float h,
                                    float[] P, float[] Q) {
            if (ui.adjusting) return false;
            cancelPanelAndResetTips(p.id);
            float hw = w * 0.5f, hh = h * 0.5f;
            boolean c0 = inCornerZone(ui.pinchLocal[0][0], ui.pinchLocal[0][1], hw, hh);
            boolean c1 = inCornerZone(ui.pinchLocal[1][0], ui.pinchLocal[1][1], hw, hh);
            boolean b0 = inBorderRing(p, ui.pinchLocal[0][0], ui.pinchLocal[0][1], hw, hh);
            boolean b1 = inBorderRing(p, ui.pinchLocal[1][0], ui.pinchLocal[1][1], hw, hh);
            int mode;
            if (c0 && c1) mode = 0;          /* corners: scale (+ move) */
            else if (b0 && b1) mode = 1;     /* edges: rotate (+ move) */
            else return false;

            float[] A0 = new float[3], B0 = new float[3];
            localToWorld(P, Q, ui.pinchLocal[0], A0);
            localToWorld(P, Q, ui.pinchLocal[1], B0);
            float d0 = dist3(A0, B0);
            if (!(d0 > 0.045f)) return false;
            ui.adjusting = true;
            ui.adjMode = mode;
            System.arraycopy(P, 0, ui.adjP0, 0, 3);
            System.arraycopy(Q, 0, ui.adjQ0, 0, 4);
            System.arraycopy(A0, 0, ui.adjA0, 0, 3);
            System.arraycopy(B0, 0, ui.adjB0, 0, 3);
            float vx = (B0[0] - A0[0]) / d0, vy = (B0[1] - A0[1]) / d0, vz = (B0[2] - A0[2]) / d0;
            ui.adjV0[0] = vx; ui.adjV0[1] = vy; ui.adjV0[2] = vz;
            ui.adjW0 = p.worldW;
            ui.adjDist0 = d0;
            for (int hand = 0; hand < 2; hand++) {
                ui.adjHandValid0[hand] = handWorldQuat(slot, hand, P, Q, w, h,
                        ui.adjHandQ0[hand]);
            }
            try {
                StateFile.writeSlotFast(p.id, P, Q, null, null, true, 2);
            } catch (Throwable t) {
                XposedBridge.log(t);
            }
            Log.i(TAG, "adjust start id=" + p.id + " mode=" + (mode == 0 ? "scale" : "rotate")
                    + " dist=" + d0 + " handq=" + ui.adjHandValid0[0] + "," + ui.adjHandValid0[1]);
            return true;
        }

        private void updateAdjust(Panel p, Ui ui, int slot, float w, float h,
                                  float[] P, float[] Q) {
            float[] A = new float[3], B = new float[3];
            localToWorld(P, Q, ui.pinchLocal[0], A);
            localToWorld(P, Q, ui.pinchLocal[1], B);
            float dist = dist3(A, B);
            if (ui.adjDist0 < 1e-4f || dist < 1e-4f) return;
            float aspect = p.height / (float) Math.max(1, p.width);
            float sEff = 1f;
            float wTarget = ui.adjW0;
            float hTarget = ui.adjW0 * aspect;
            float[] qd = {0, 0, 0, 1};

            if (ui.adjMode == 0) {
                /* Corner pinch: scale + translate, no rotation. */
                float sRaw = dist / ui.adjDist0;
                wTarget = ui.adjW0 * sRaw;
                if (wTarget < MIN_PANEL_W) wTarget = MIN_PANEL_W;
                if (wTarget > MAX_PANEL_W) wTarget = MAX_PANEL_W;
                sEff = wTarget / ui.adjW0;
                hTarget = wTarget * aspect;
            } else {
                /* Edge pinch: rotate (+ translate), no scaling. */
                float dx = B[0] - A[0], dy = B[1] - A[1], dz = B[2] - A[2];
                float inv = 1f / dist;
                float[] v = {dx * inv, dy * inv, dz * inv};
                float[] qSwing = quatFromUnitVectors(ui.adjV0, v);
                qd = qSwing;
                /* Add hand twist around the current hand-to-hand axis when the
                 * palm frames are available. */
                float[] qsum = {0, 0, 0, 0};
                int cnt = 0;
                for (int hand = 0; hand < 2; hand++) {
                    if (!ui.adjHandValid0[hand]) continue;
                    float[] qc = new float[4];
                    if (!handWorldQuat(slot, hand, P, Q, w, h, qc)) continue;
                    float[] d = qmul(qc, qconj(ui.adjHandQ0[hand]));
                    if (cnt > 0) {
                        float dot = d[0] * qsum[0] + d[1] * qsum[1] + d[2] * qsum[2] + d[3] * qsum[3];
                        if (dot < 0f) { d[0] = -d[0]; d[1] = -d[1]; d[2] = -d[2]; d[3] = -d[3]; }
                    }
                    qsum[0] += d[0]; qsum[1] += d[1]; qsum[2] += d[2]; qsum[3] += d[3];
                    cnt++;
                }
                if (cnt > 0) {
                    float[] qHand = qnorm(qsum);
                    float[] qRes = qmul(qHand, qconj(qSwing));
                    if (qRes[3] < 0f) { qRes[0] = -qRes[0]; qRes[1] = -qRes[1]; qRes[2] = -qRes[2]; qRes[3] = -qRes[3]; }
                    float tdot = qRes[0] * v[0] + qRes[1] * v[1] + qRes[2] * v[2];
                    float tw = qRes[3];
                    float ang = (float) (2.0 * Math.atan2(tdot, tw));
                    /* limit per-frame twist noise a little */
                    float half = ang * 0.5f;
                    float sh = (float) Math.sin(half), ch = (float) Math.cos(half);
                    float[] qTwist = {v[0] * sh, v[1] * sh, v[2] * sh, ch};
                    qd = qnorm(qmul(qTwist, qSwing));
                }
            }

            float[] M0 = new float[3], M = new float[3];
            mid3(ui.adjA0, ui.adjB0, M0);
            mid3(A, B, M);
            float[] rel = {
                (ui.adjP0[0] - M0[0]) * sEff,
                (ui.adjP0[1] - M0[1]) * sEff,
                (ui.adjP0[2] - M0[2]) * sEff
            };
            float[] rot = new float[3];
            qrot(qd, rel, rot);
            float[] Pn = {M[0] + rot[0], M[1] + rot[1], M[2] + rot[2]};
            float[] Qn = qnorm(qmul(qd, ui.adjQ0));
            try {
                StateFile.writeSlotFast(p.id, Pn, Qn, wTarget, hTarget, true, 2);
            } catch (Throwable t) {
                XposedBridge.log(t);
            }
            p.worldW = wTarget;
            p.worldH = hTarget;
        }

        private void endAdjust(Panel p, Ui ui) {
            if (!ui.adjusting) return;
            ui.adjusting = false;
            try {
                StateFile.writeSlot(p.id, null, null, null, null, true, -1);
            } catch (Throwable t) {
                XposedBridge.log(t);
            }
            Log.i(TAG, "adjust end id=" + p.id);
        }

        private void cancelPanelSession(int panelId) {
            TouchSession s = sessions.get(panelId);
            if (s == null) return;
            if (!s.pointers.isEmpty()) {
                inject(s, MotionEvent.ACTION_CANCEL, android.os.SystemClock.uptimeMillis());
                s.pointers.clear();
            }
            sessions.remove(panelId);
        }

        private void cancelPanelAndResetTips(int panelId) {
            cancelPanelSession(panelId);
            for (TipState t : tips) {
                if (t != null && t.active && t.panelId == panelId) {
                    t.active = false;
                    t.panelId = -1;
                }
            }
        }

        private void cancelAllSessions() {
            if (sessions.isEmpty()) return;
            long now = android.os.SystemClock.uptimeMillis();
            for (TouchSession s : new ArrayList<TouchSession>(sessions.values())) {
                if (!s.pointers.isEmpty()) inject(s, MotionEvent.ACTION_CANCEL, now);
            }
            sessions.clear();
        }

        private void injectBack(Panel p) {
            try {
                initInject();
                long now = android.os.SystemClock.uptimeMillis();
                KeyEvent down = makeBackKey(now, KeyEvent.ACTION_DOWN, p.displayId);
                KeyEvent up = makeBackKey(now, KeyEvent.ACTION_UP, p.displayId);
                Object r1 = mInjectEvent.invoke(mInputManager, down, 0);
                Object r2 = mInjectEvent.invoke(mInputManager, up, 0);
                Log.i(TAG, "inject back display=" + p.displayId
                        + " ok=" + r1 + "," + r2);
            } catch (Throwable t) {
                Log.w(TAG, "injectBack failed", t);
                XposedBridge.log(t);
            }
        }

        /** KeyEvent.obtain(..., displayId, characters) is the hidden overload
         * that actually carries a target display.  deviceId must look like a
         * PICO controller (>= 100000): ExtPhoneWindowManagerImpl drops BACK
         * events from devices below 100000. */
        private static KeyEvent makeBackKey(long now, int action, int displayId)
                throws Exception {
            Method m = KeyEvent.class.getDeclaredMethod("obtain",
                    long.class, long.class, int.class, int.class, int.class,
                    int.class, int.class, int.class, int.class, int.class,
                    int.class, String.class);
            m.setAccessible(true);
            return (KeyEvent) m.invoke(null, now, now + 30, action,
                    KeyEvent.KEYCODE_BACK, 0, 0, 100001, 0, 0,
                    InputDevice.SOURCE_KEYBOARD, displayId, null);
        }

        private static void setDisplayIdReflect(InputEvent ev, int displayId) {
            for (Class<?> c = ev.getClass(); c != null; c = c.getSuperclass()) {
                try {
                    Method m = c.getDeclaredMethod("setDisplayId", int.class);
                    m.setAccessible(true);
                    m.invoke(ev, displayId);
                    return;
                } catch (Throwable ignored) { }
            }
        }

        private void closeAndRemove(Panel p) {
            cancelPanelAndResetTips(p.id);
            if (mImeParentPanelId == p.id) {
                hideSystemImePanelDirect();
                dropImePanel();
            }
            java.util.HashSet<String> pkgs = new java.util.HashSet<>(p.launchedPkgs);
            if (p.lastPkg != null && !p.lastPkg.isEmpty()) pkgs.add(p.lastPkg);
            for (String pkg : pkgs) {
                if (!pkg.isEmpty()) forceStopPackage(pkg);
            }
            doDestroy(p.id);
        }

        private void forceStopPackage(String pkg) {
            try {
                ActivityManager am = (ActivityManager)
                        sCtx.getSystemService(Context.ACTIVITY_SERVICE);
                Method m = ActivityManager.class.getMethod("forceStopPackage", String.class);
                m.invoke(am, pkg);
                Log.i(TAG, "forceStopPackage " + pkg);
                return;
            } catch (Throwable t1) {
                try {
                    Class<?> amCls = Class.forName("android.app.ActivityManager");
                    Method getSvc = amCls.getMethod("getService");
                    Object svc = getSvc.invoke(null);
                    Method m = svc.getClass().getMethod("forceStopPackage", String.class, int.class);
                    m.invoke(svc, pkg, 0);
                    Log.i(TAG, "forceStopPackage(service) " + pkg);
                    return;
                } catch (Throwable t2) {
                    try {
                        Process pr = Runtime.getRuntime().exec(new String[]{"am", "force-stop", pkg});
                        pr.waitFor();
                        Log.i(TAG, "forceStopPackage(am) " + pkg);
                    } catch (Throwable t3) {
                        Log.w(TAG, "forceStopPackage failed " + pkg, t3);
                        XposedBridge.log(t3);
                    }
                }
            }
        }

        /* ------------------------------------------- fingertip indicator */

        private void addOverlay(final Panel p) {
            if (p.overlayId <= 0) return;
            mainHandler.post(new Runnable() {
                @Override public void run() {
                    try {
                        DisplayManager dm = (DisplayManager)
                                sCtx.getSystemService(Context.DISPLAY_SERVICE);
                        Display d = dm != null ? dm.getDisplay(p.overlayDisplayId) : null;
                        if (d == null) {
                            Log.w(TAG, "overlay: no display id=" + p.overlayDisplayId);
                            return;
                        }
                        Context dc = sCtx.createDisplayContext(d);
                        WindowManager wm = (WindowManager)
                                dc.getSystemService(Context.WINDOW_SERVICE);
                        if (wm == null) return;
                        OverlayView v = new OverlayView(sCtx, p.id, p.width, p.height,
                                PanelService.this);
                        WindowManager.LayoutParams lp = new WindowManager.LayoutParams(
                                WindowManager.LayoutParams.MATCH_PARENT,
                                WindowManager.LayoutParams.MATCH_PARENT,
                                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                                        | WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
                                        | WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN
                                        | WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS
                                        | WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED,
                                PixelFormat.TRANSLUCENT);
                        lp.gravity = Gravity.TOP | Gravity.START;
                        lp.setTitle("PT_Overlay_" + p.overlayId);
                        wm.addView(v, lp);
                        overlays.put(p.overlayId, new OverlayHolder(wm, v));
                        Log.i(TAG, "overlay added id=" + p.overlayId + " display="
                                + p.overlayDisplayId + " for panel " + p.id);
                    } catch (Throwable t) {
                        Log.e(TAG, "overlay add failed id=" + p.overlayId, t);
                        XposedBridge.log(t);
                    }
                }
            });
        }

        private void removeOverlay(int id) {
            final OverlayHolder h = overlays.remove(id);
            if (h == null) return;
            mainHandler.post(new Runnable() {
                @Override public void run() {
                    try { h.wm.removeViewImmediate(h.view); }
                    catch (Throwable t) { XposedBridge.log(t); }
                }
            });
        }

        private void invalidateOverlays() {
            if (overlays.isEmpty()) return;
            long now = android.os.SystemClock.uptimeMillis();
            if (now - lastOverlayInvalidate < 16) return;
            lastOverlayInvalidate = now;
            for (OverlayHolder h : overlays.values()) h.view.postInvalidate();
        }

        static final class OverlayView extends View {
            static final int[] COLORS = {
                    0xFFFF5252, 0xFFFFB300, 0xFFFFEE58, 0xFF66BB6A, 0xFF26C6DA,
                    0xFF42A5F5, 0xFF7E57C2, 0xFFEC407A, 0xFF26A69A, 0xFFD4E157
            };
            static final int[][] BONES = {
                    {1, 0},
                    {0, 2}, {2, 3}, {3, 4}, {4, 5},
                    {0, 6}, {6, 7}, {7, 8}, {8, 9}, {9, 10},
                    {0, 11}, {11, 12}, {12, 13}, {13, 14}, {14, 15},
                    {0, 16}, {16, 17}, {17, 18}, {18, 19}, {19, 20},
                    {0, 21}, {21, 22}, {22, 23}, {23, 24}, {24, 25},
                    {2, 6}, {6, 11}, {11, 16}, {16, 21},
                    {1, 2}, {1, 6}, {1, 11}, {1, 16}, {1, 21}
            };
            static final int[][] FINGERS = {
                    {2, 3}, {3, 4}, {4, 5},
                    {6, 7}, {7, 8}, {8, 9}, {9, 10},
                    {11, 12}, {12, 13}, {13, 14}, {14, 15},
                    {16, 17}, {17, 18}, {18, 19}, {19, 20},
                    {21, 22}, {22, 23}, {23, 24}, {24, 25}
            };
            final int panelId;
            final int mainW, mainH;
            final PanelService svc;
            final Paint fill = new Paint(Paint.ANTI_ALIAS_FLAG);
            final Paint stroke = new Paint(Paint.ANTI_ALIAS_FLAG);

            OverlayView(Context c, int pid, int mainW, int mainH, PanelService s) {
                super(c);
                panelId = pid;
                this.mainW = mainW;
                this.mainH = mainH;
                svc = s;
                fill.setStyle(Paint.Style.FILL);
                stroke.setStyle(Paint.Style.STROKE);
                stroke.setStrokeCap(Paint.Cap.ROUND);
                stroke.setStrokeJoin(Paint.Join.ROUND);
                setBackgroundColor(Color.TRANSPARENT);
            }

            private void drawHands(Canvas c, int w, int h, float offX, float offY) {
                int slot = -1;
                for (int s = 0; s < TouchFile.SLOTS; s++) {
                    if (svc.slotPanelIds[s] == panelId) { slot = s; break; }
                }
                if (slot < 0) return;
                float[] js = svc.jointsSnapshot;
                int[] palmIdx = {1, 2, 6, 11, 16, 21};
                Path handPath = new Path();
                for (int hand = 0; hand < TouchFile.HANDS; hand++) {
                    int hbase = ((slot * TouchFile.HANDS + hand) * TouchFile.JOINTS)
                            * TouchFile.JOINT_STRIDE;
                    int color = hand == 0 ? 0xFF7FD4E8 : 0xFFFFB74D;

                    // Palm fill (only when completely in front of the panel)
                    boolean palmOk = true;
                    handPath.reset();
                    for (int k = 0; k < palmIdx.length; k++) {
                        int ia = hbase + palmIdx[k] * 4;
                        if (js[ia + 3] < 0.5f || js[ia + 2] < 0f) { palmOk = false; break; }
                        float px = js[ia] * mainW + offX;
                        float py = js[ia + 1] * mainH + offY;
                        if (k == 0) handPath.moveTo(px, py); else handPath.lineTo(px, py);
                    }
                    if (palmOk) {
                        handPath.close();
                        fill.setColor(color);
                        fill.setAlpha(70);
                        c.drawPath(handPath, fill);
                        stroke.setColor(color);
                        stroke.setAlpha(120);
                        stroke.setStrokeWidth(6f);
                        c.drawPath(handPath, stroke);
                    }

                    // Fingers: soft glow, translucent body, bright core.
                    for (int pass = 0; pass < 3; pass++) {
                        stroke.setColor(pass == 2 ? 0xFFFFFFFF : color);
                        stroke.setAlpha(pass == 0 ? 40 : (pass == 1 ? 150 : 65));
                        stroke.setStrokeWidth(pass == 0 ? 64f : (pass == 1 ? 42f : 16f));
                        for (int[] bn : BONES) {
                            // skip thin palm-rim/wrist fan lines, keep finger chains + palm edges
                            if (bn[0] == 1 && bn[1] != 0 && bn[1] != 2 && bn[1] != 6
                                    && bn[1] != 11 && bn[1] != 16 && bn[1] != 21) continue;
                            int ia = hbase + bn[0] * 4;
                            int ib = hbase + bn[1] * 4;
                            if (js[ia + 3] < 0.5f || js[ib + 3] < 0.5f) continue;
                            float ax = js[ia] * mainW + offX, ay = js[ia + 1] * mainH + offY;
                            float az = js[ia + 2];
                            float bx = js[ib] * mainW + offX, by = js[ib + 1] * mainH + offY;
                            float bz = js[ib + 2];
                            if (az < 0f && bz < 0f) continue;
                            if (az < 0f || bz < 0f) {
                                float oax = ax, oay = ay, obx = bx, oby = by;
                                float t = az / (az - bz);
                                if (az < 0f) {
                                    ax = oax + (obx - oax) * t;
                                    ay = oay + (oby - oay) * t;
                                } else {
                                    bx = oax + (obx - oax) * t;
                                    by = oay + (oby - oay) * t;
                                }
                            }
                            c.drawLine(ax, ay, bx, by, stroke);
                        }
                    }

                    // Joint highlights (front side only) + fingertip markers
                    fill.setColor(color);
                    for (int j = 0; j < TouchFile.JOINTS; j++) {
                        int ia = hbase + j * 4;
                        if (js[ia + 3] < 0.5f) continue;
                        if (js[ia + 2] < 0f) continue; // behind the panel plane
                        float x = js[ia] * mainW + offX;
                        float y = js[ia + 1] * mainH + offY;
                        boolean tip = j == 5 || j == 10 || j == 15 || j == 20 || j == 25;
                        fill.setAlpha(tip ? 230 : 150);
                        c.drawCircle(x, y, tip ? 14f : 9f, fill);
                        if (tip) {
                            stroke.setColor(0xFFFFFFFF);
                            stroke.setAlpha(200);
                            stroke.setStrokeWidth(2.5f);
                            c.drawCircle(x, y, 18f, stroke);
                        }
                    }
                }
            }

            @Override protected void onDraw(Canvas c) {
                int w = getWidth(), h = getHeight();
                if (w <= 0 || h <= 0) return;
                float offX = (w - mainW) * 0.5f;
                float offY = (h - mainH) * 0.5f;
                drawHands(c, w, h, offX, offY);
                HoverPoint[] hs = svc.hoverPoints;
                for (int i = 0; i < hs.length; i++) {
                    HoverPoint p = hs[i];
                    if (p == null || p.panelId != panelId) continue;
                    float x = p.u * mainW + offX, y = p.v * mainH + offY;
                    int color = COLORS[i % COLORS.length];
                    if (p.down) {
                        fill.setColor(color);
                        fill.setAlpha(60);
                        c.drawCircle(x, y, 46, fill);
                        stroke.setColor(color);
                        stroke.setAlpha(255);
                        stroke.setStrokeWidth(7);
                        c.drawCircle(x, y, 46, stroke);
                        stroke.setStrokeWidth(3);
                        c.drawLine(x - 72, y, x + 72, y, stroke);
                        c.drawLine(x, y - 72, x, y + 72, stroke);
                        fill.setColor(color);
                        fill.setAlpha(255);
                        c.drawCircle(x, y, 11, fill);
                    } else {
                        fill.setColor(color);
                        fill.setAlpha(75);
                        c.drawCircle(x, y, 30, fill);
                        stroke.setColor(color);
                        stroke.setAlpha(170);
                        stroke.setStrokeWidth(3);
                        c.drawCircle(x, y, 30, stroke);
                        fill.setColor(color);
                        fill.setAlpha(180);
                        c.drawCircle(x, y, 6, fill);
                    }
                }
            }
        }

        private TouchSession sessionFor(int panelId, Panel p) {
            TouchSession s = sessions.get(panelId);
            if (s == null) {
                s = new TouchSession();
                s.panelId = panelId;
                sessions.put(panelId, s);
            }
            s.displayId = p.displayId;
            return s;
        }

        private void sessionDown(int panelId, Panel p, int pointerId, float x, float y) {
            TouchSession s = sessionFor(panelId, p);
            long now = android.os.SystemClock.uptimeMillis();
            if (s.pointers.isEmpty()) s.downTime = now;
            Pointer ptr = new Pointer();
            ptr.id = pointerId;
            ptr.x = x;
            ptr.y = y;
            s.pointers.add(ptr);
            int action = s.pointers.size() == 1
                    ? MotionEvent.ACTION_DOWN
                    : MotionEvent.ACTION_POINTER_DOWN
                      | ((s.pointers.size() - 1) << MotionEvent.ACTION_POINTER_INDEX_SHIFT);
            inject(s, action, now);
        }

        private void sessionMove(int panelId, int pointerId, float x, float y) {
            TouchSession s = sessions.get(panelId);
            if (s == null) return;
            boolean found = false;
            for (Pointer ptr : s.pointers) {
                if (ptr.id == pointerId) {
                    ptr.x = x;
                    ptr.y = y;
                    found = true;
                    break;
                }
            }
            if (!found) return;
            inject(s, MotionEvent.ACTION_MOVE, android.os.SystemClock.uptimeMillis());
        }

        private void sessionUp(int panelId, int pointerId) {
            TouchSession s = sessions.get(panelId);
            if (s == null) return;
            int index = -1;
            for (int i = 0; i < s.pointers.size(); i++) {
                if (s.pointers.get(i).id == pointerId) { index = i; break; }
            }
            if (index < 0) return;
            long now = android.os.SystemClock.uptimeMillis();
            int action = s.pointers.size() == 1
                    ? MotionEvent.ACTION_UP
                    : MotionEvent.ACTION_POINTER_UP
                      | (index << MotionEvent.ACTION_POINTER_INDEX_SHIFT);
            inject(s, action, now);
            s.pointers.remove(index);
            if (s.pointers.isEmpty()) {
                s.downTime = 0;
                sessions.remove(panelId);
            }
        }

        private void inject(TouchSession s, int action, long now) {
            try {
                int n = s.pointers.size();
                MotionEvent.PointerProperties[] props = new MotionEvent.PointerProperties[n];
                MotionEvent.PointerCoords[] coords = new MotionEvent.PointerCoords[n];
                for (int i = 0; i < n; i++) {
                    Pointer ptr = s.pointers.get(i);
                    MotionEvent.PointerProperties pp = new MotionEvent.PointerProperties();
                    pp.id = ptr.id;
                    pp.toolType = MotionEvent.TOOL_TYPE_FINGER;
                    props[i] = pp;
                    MotionEvent.PointerCoords pc = new MotionEvent.PointerCoords();
                    pc.x = ptr.x;
                    pc.y = ptr.y;
                    pc.pressure = 1.0f;
                    pc.size = 1.0f;
                    coords[i] = pc;
                }
                MotionEvent ev = MotionEvent.obtain(s.downTime, now, action, n,
                        props, coords, 0, 0, 1.0f, 1.0f, 0, 0,
                        InputDevice.SOURCE_TOUCHSCREEN, 0);
                mSetDisplayId.invoke(ev, s.displayId);
                Object r = mInjectEvent.invoke(mInputManager, ev, 0);
                int a = action & MotionEvent.ACTION_MASK;
                if (a != MotionEvent.ACTION_MOVE) {
                    Log.i(TAG, "touch action=" + a + " p=" + s.panelId + " d=" + s.displayId
                            + " n=" + n + " id=" + s.pointers.get(0).id
                            + " xy=" + s.pointers.get(0).x + "," + s.pointers.get(0).y
                            + " ok=" + r);
                } else if (Boolean.FALSE.equals(r)) {
                    Log.w(TAG, "touch move rejected p=" + s.panelId);
                }
                ev.recycle();
            } catch (Throwable t) {
                XposedBridge.log(t);
            }
        }

        private void loop() {
            while (true) {
                try {
                    poll();
                } catch (Throwable t) {
                    XposedBridge.log(t);
                }
                try { Thread.sleep(200); } catch (InterruptedException ignored) { }
            }
        }

        private void poll() throws Exception {
            File f = new File(CMD);
            if (!f.exists()) return;
            String text = read(f);
            if (text == null || text.isEmpty()) return;
            String[] parts = text.trim().split("\\s+");
            if (parts.length < 2) return;
            long s;
            try { s = Long.parseLong(parts[0]); } catch (Exception e) { return; }
            if (s == lastSeq) return;
            lastSeq = s;
            String result;
            try {
                result = dispatch(parts);
            } catch (Throwable t) {
                result = "err " + t;
                XposedBridge.log(t);
            }
            write(new File(RESULT), s + " " + result + "\n");
        }

        private String dispatch(String[] p) throws Exception {
            String cmd = p[1];
            if ("create".equals(cmd) && p.length >= 7) {
                int id = doCreate(Integer.parseInt(p[2]), Integer.parseInt(p[3]),
                        Integer.parseInt(p[4]), Integer.parseInt(p[5]), p[6]);
                return id > 0 ? "ok " + id : "err create";
            }
            if ("destroy".equals(cmd) && p.length >= 3) {
                doDestroy(Integer.parseInt(p[2]));
                return "ok";
            }
            if ("list".equals(cmd)) return "ok\n" + doList();
            if ("pose".equals(cmd) && p.length >= 10) {
                int id = Integer.parseInt(p[2]);
                float[] pos = {Float.parseFloat(p[3]), Float.parseFloat(p[4]),
                        Float.parseFloat(p[5])};
                float[] quat = {Float.parseFloat(p[6]), Float.parseFloat(p[7]),
                        Float.parseFloat(p[8]), Float.parseFloat(p[9])};
                boolean ok = StateFile.writeSlot(id, pos, quat, null, null, true, 1);
                if (ok) {
                    writeOverlayPose(id, pos, quat, 1);
                    Panel pn = panels.get(id);
                    if (pn != null) pn.anchorPending = false;
                }
                return ok ? "ok" : "err slot";
            }
            if ("follow".equals(cmd) && p.length >= 3) {
                int id = Integer.parseInt(p[2]);
                float[] pos = {0f, -0.03f, -0.45f};
                float[] quat = {0f, 0f, 0f, 1f};
                boolean ok = StateFile.writeSlot(id, pos, quat, null, null, true, 0);
                if (ok) {
                    writeOverlayPose(id, pos, quat, 0);
                    Panel pn = panels.get(id);
                    if (pn != null) pn.anchorPending = false;
                }
                return ok ? "ok" : "err slot";
            }
            if ("anchor".equals(cmd) && p.length >= 3) {
                int id = Integer.parseInt(p[2]);
                float[] pos = {0f, -0.03f, -0.45f};
                float[] quat = {0f, 0f, 0f, 1f};
                boolean ok = StateFile.writeSlot(id, pos, quat, null, null, true, 0);
                if (ok) {
                    Panel pn = panels.get(id);
                    if (pn != null) pn.anchorPending = true;
                }
                return ok ? "ok" : "err slot";
            }
            if ("size".equals(cmd) && p.length >= 5) {
                int id = Integer.parseInt(p[2]);
                float w = Float.parseFloat(p[3]);
                float h = Float.parseFloat(p[4]);
                boolean ok = StateFile.writeSlot(id, null, null, w, h, true, -1);
                if (ok) {
                    writeOverlaySize(id, w, h);
                    Panel pn = panels.get(id);
                    if (pn != null) {
                        pn.worldW = w;
                        pn.worldH = h;
                        if (pn.compositor != null) pn.compositor.setWorldWidth(w);
                    }
                }
                return ok ? "ok" : "err slot";
            }
            if ("visible".equals(cmd) && p.length >= 4) {
                int id = Integer.parseInt(p[2]);
                doVisible(id, Integer.parseInt(p[3]) != 0);
                return "ok";
            }
            if ("launch".equals(cmd) && p.length >= 4) {
                return doLaunch(Integer.parseInt(p[2]), p[3]);
            }
            if ("openapp".equals(cmd) && p.length >= 3) {
                return doOpenApp(p[2]);
            }
            if ("tap".equals(cmd) && p.length >= 5) {
                return doTap(Integer.parseInt(p[2]), Float.parseFloat(p[3]), Float.parseFloat(p[4]));
            }
            if ("lock".equals(cmd) && p.length >= 4) {
                Panel pn = panels.get(Integer.parseInt(p[2]));
                if (pn == null) return "err no panel";
                pn.locked = Integer.parseInt(p[3]) != 0;
                if (pn.locked) pn.adjustMode = false;
                return "ok";
            }
            if ("adjust".equals(cmd) && p.length >= 4) {
                Panel pn = panels.get(Integer.parseInt(p[2]));
                if (pn == null) return "err no panel";
                pn.adjustMode = Integer.parseInt(p[3]) != 0;
                return "ok";
            }
            if ("back".equals(cmd) && p.length >= 3) {
                Panel pn = panels.get(Integer.parseInt(p[2]));
                if (pn == null) return "err no panel";
                injectBack(pn);
                return "ok";
            }
            if ("close".equals(cmd) && p.length >= 3) {
                Panel pn = panels.get(Integer.parseInt(p[2]));
                if (pn == null) return "err no panel";
                closeAndRemove(pn);
                return "ok";
            }
            if ("status".equals(cmd)) return "ok\n" + doStatus();
            return "err unknown";
        }

        private int doCreate(int type, int w, int h, int dpi, String name) {
            IBinder ns = nativeShell();
            if (ns == null) return -1;

            Bundle b = new Bundle();
            b.putInt("type", type);
            b.putInt("flags", 1);           /* FLAG_NO_TOUCHABLE: never ray-hit */
            b.putInt("sub_type", 10);
            b.putInt("size.w", w);
            b.putInt("size.h", h);
            b.putInt("density", dpi);
            b.putString("name", "PT_" + name + "_" + (seq++));
            b.putBoolean("compose_with_display", false);
            b.putString("package_name", sCtx.getPackageName());
            b.putBinder("callback", new Binder());

            int id = createClient(ns, b);
            if (id <= 0) return -1;
            Surface surface = acquireSurface(ns, id, w, h);
            if (surface == null) {
                destroyClient(ns, id);
                return -1;
            }
            PanelCompositor compositor = null;
            Surface vdSurface = surface;
            try {
                compositor = new PanelCompositor(id, w, h, surface, this);
                Surface input = compositor.start();
                if (input != null) vdSurface = input;
            } catch (Throwable t) {
                Log.e(TAG, "compositor init failed id=" + id, t);
                XposedBridge.log(t);
                compositor = null;
            }
            VirtualDisplay vd = null;
            try {
                DisplayManager dm = (DisplayManager)
                        sCtx.getSystemService(Context.DISPLAY_SERVICE);
                vd = dm.createVirtualDisplay("PT_" + name + "_" + id, w, h, dpi,
                        vdSurface, VD_FLAGS, null, null);
            } catch (Throwable t) {
                XposedBridge.log(t);
            }
            if (vd == null) {
                if (compositor != null) compositor.stop();
                surface.release();
                destroyClient(ns, id);
                return -1;
            }
            Panel p = new Panel();
            p.id = id;
            p.type = type;
            p.width = w;
            p.height = h;
            p.dpi = dpi;
            p.name = name;
            p.surface = surface;
            p.vd = vd;
            p.compositor = compositor;
            p.worldW = 0.32f;
            p.worldH = 0.32f * (float) h / (float) Math.max(1, w);
            p.anchorPending = true;
            p.locked = false;
            p.adjustMode = false;
            p.displayId = vd.getDisplay().getDisplayId();
            panels.put(id, p);
            registerDisplayId(p);
            registerSurfacePanel(id, type);
            /* Start head-relative: 0.55 m in front, 3 cm below eye level,
             * 0.32 m wide with the panel's aspect ratio. The payload places
             * and orients it from the live head pose, so it is always in
             * view no matter where the user is looking. */
            try {
                float dw = 0.32f;
                float dh = dw * (float) h / (float) Math.max(1, w);
                StateFile.writeSlot(id, new float[]{0f, -0.03f, -0.45f},
                        new float[]{0f, 0f, 0f, 1f}, dw, dh, true, 0);
            } catch (Throwable t) {
                XposedBridge.log(t);
            }
            /* 1011 updateWindowAttrs(updateType=2) is what puts a raw panel into
             * the visible scene; without it the layer exists but is never
             * submitted (fillLayerContent never runs, pose never applies). */
            IBinder core = coreBinder(ns);
            if (core != null) nativeViewportPose(core, id, 0f, 0f, 0.8f);
            setRawVisible(ns, id, true);
            p.visible = true;
            Log.i(TAG, "created id=" + id + " display=" + p.displayId
                    + " " + w + "x" + h + " type=" + type);
            return id;
        }

        /** Second raw panel layer, 1.5x the main panel size and 4 mm closer to
         *  the viewer, transparent, used to draw the 3D hand model/fingertips
         *  in front of the panel without touching the app's own surface. */
        private void createOverlayPanel(Panel main, int dpi) {
            IBinder ns = nativeShell();
            if (ns == null) return;
            int ow = Math.round(main.width * OVERLAY_SCALE);
            int oh = Math.round(main.height * OVERLAY_SCALE);
            int odpi = Math.round(dpi * OVERLAY_SCALE);
            Bundle b = new Bundle();
            b.putInt("type", main.type);
            b.putInt("flags", 1);
            b.putInt("sub_type", 10);
            b.putInt("size.w", ow);
            b.putInt("size.h", oh);
            b.putInt("density", odpi);
            b.putString("name", "PT_hand_" + main.id);
            b.putBoolean("compose_with_display", false);
            b.putString("package_name", sCtx.getPackageName());
            b.putBinder("callback", new Binder());
            int oid = createClient(ns, b);
            if (oid <= 0) return;
            Surface osurf = acquireSurface(ns, oid, ow, oh);
            if (osurf == null) { destroyClient(ns, oid); return; }
            VirtualDisplay ovd = null;
            try {
                DisplayManager dm = (DisplayManager)
                        sCtx.getSystemService(Context.DISPLAY_SERVICE);
                ovd = dm.createVirtualDisplay("PT_hand_" + oid, ow, oh, odpi,
                        osurf, VD_FLAGS, null, null);
            } catch (Throwable t) {
                XposedBridge.log(t);
            }
            if (ovd == null) {
                osurf.release();
                destroyClient(ns, oid);
                return;
            }
            main.overlayId = oid;
            main.overlayDisplayId = ovd.getDisplay().getDisplayId();
            main.overlayW = ow;
            main.overlayH = oh;
            main.overlaySurface = osurf;
            main.overlayVd = ovd;
            registerSurfacePanel(oid, main.type);
            float dw = 0.32f;
            float dh = dw * (float) main.height / (float) Math.max(1, main.width);
            main.overlayWorldW = dw * OVERLAY_SCALE;
            main.overlayWorldH = dh * OVERLAY_SCALE;
            try {
                StateFile.writeSlot(oid,
                        new float[]{0f, -0.03f, -0.45f + OVERLAY_Z_LIFT},
                        new float[]{0f, 0f, 0f, 1f},
                        main.overlayWorldW, main.overlayWorldH, true, 0);
            } catch (Throwable t) {
                XposedBridge.log(t);
            }
            IBinder core = coreBinder(ns);
            if (core != null) nativeViewportPose(core, oid, 0f, 0f, 0.8f);
            setRawVisible(ns, oid, true);
            Log.i(TAG, "overlay panel created id=" + oid + " display="
                    + main.overlayDisplayId + " " + ow + "x" + oh);
        }

        private void writeOverlayPose(int mainId, float[] pos, float[] quat, int mode)
                throws Exception {
            Panel p = panels.get(mainId);
            if (p == null || p.overlayId <= 0) return;
            float[] opos = {pos[0], pos[1], pos[2] + OVERLAY_Z_LIFT};
            StateFile.writeSlot(p.overlayId, opos, quat, null, null, true, mode);
        }

        private void writeOverlaySize(int mainId, float w, float h) throws Exception {
            Panel p = panels.get(mainId);
            if (p == null || p.overlayId <= 0) return;
            StateFile.writeSlot(p.overlayId, null, null,
                    w * OVERLAY_SCALE, h * OVERLAY_SCALE, true, -1);
        }

        /**
         * The native client for a raw panel exists after createClient(), but the
         * framework only tracks it in DataModule.mSurfacePanelMap when the
         * displayui path or an app floating window creates a SurfacePanel.
         * 100003 (visible) with displayId < 0 looks that object up and is a
         * no-op when it is missing, and SurfacePanel.updateVisible() is what
         * reaches the native setPanelVisible(). So register it ourselves.
         */
        private void registerSurfacePanel(int id, int type) {
            try {
                ClassLoader cl = sCtx.getClassLoader();
                Class<?> spCls = Class.forName(
                        "com.bytedance.nativeshell.appmanager.widget.SurfacePanel", false, cl);
                Class<?> dmCls = Class.forName(
                        "com.bytedance.nativeshell.appmanager.DataModule", false, cl);

                Bundle b = new Bundle();
                b.putInt("client_id", id);
                b.putBinder("callback", new Binder());
                b.putString("package_name", sCtx.getPackageName());
                b.putString("component_name", "PanelTouch");
                b.putInt("type", type);

                Object sp = spCls.getMethod("obtain", Bundle.class).invoke(null, b);
                if (sp == null) {
                    Log.w(TAG, "SurfacePanel.obtain returned null for id=" + id);
                    return;
                }
                Object dm = dmCls.getMethod("getInstance").invoke(null);
                /* A restarted xrshell reuses small client ids; drop any stale
                 * SurfacePanel (dead callback binder) left from a prior process. */
                try {
                    dmCls.getMethod("removeSurfacePanel", int.class).invoke(dm, id);
                } catch (Throwable ignored) { }
                dmCls.getMethod("addSurfacePanel", spCls).invoke(dm, sp);
                spCls.getMethod("updateVisible", boolean.class).invoke(sp, true);
                Log.i(TAG, "SurfacePanel registered id=" + id);
            } catch (Throwable t) {
                Log.e(TAG, "registerSurfacePanel failed id=" + id, t);
                XposedBridge.log(t);
            }
        }

        private void doDestroy(int id) {
            Panel p = panels.remove(id);
            if (p == null) return;
            if (p.imeHost) {
                stopImeHostPanel(p);
                hideSystemImePanelDirect();
                if (id == mImeClientId) { mImeClientId = -1; mImeParentPanelId = -1; }
                Log.i(TAG, "destroyed ime host id=" + id);
                return;
            }
            if (id == mImeParentPanelId) {
                hideSystemImePanelDirect();
                dropImePanel();
            }
            hideSystemImeIfOwnedBy(id);
            unregisterDisplayId(id);
            removeOverlay(p.overlayId);
            try {
                ClassLoader cl = sCtx.getClassLoader();
                Class<?> dmCls = Class.forName(
                        "com.bytedance.nativeshell.appmanager.DataModule", false, cl);
                Object dm = dmCls.getMethod("getInstance").invoke(null);
                dmCls.getMethod("removeSurfacePanel", int.class).invoke(dm, id);
                if (p.overlayId > 0)
                    dmCls.getMethod("removeSurfacePanel", int.class).invoke(dm, p.overlayId);
            } catch (Throwable t) {
                XposedBridge.log(t);
            }
            try {
                if (p.overlayVd != null) p.overlayVd.release();
                if (p.overlaySurface != null) p.overlaySurface.release();
                if (p.vd != null) p.vd.release();
                if (p.compositor != null) p.compositor.stop();
                if (p.surface != null) p.surface.release();
            } catch (Throwable t) { XposedBridge.log(t); }
            IBinder ns = nativeShell();
            if (ns != null) {
                destroyClient(ns, id);
                if (p.overlayId > 0) destroyClient(ns, p.overlayId);
            }
            try {
                StateFile.disable(id);
                if (p.overlayId > 0) StateFile.disable(p.overlayId);
            } catch (Throwable t) { XposedBridge.log(t); }
            Log.i(TAG, "destroyed id=" + id + " overlay=" + p.overlayId);
        }

        private void doVisible(int id, boolean v) {
            IBinder ns = nativeShell();
            Panel p = panels.get(id);
            if (ns != null) {
                setRawVisible(ns, id, v);
                if (p != null && p.overlayId > 0) setRawVisible(ns, p.overlayId, v);
            }
            if (p != null) p.visible = v;
        }

        private String doTap(int id, float x, float y) {
            Panel p = panels.get(id);
            if (p == null) return "err no panel";
            try {
                long now = android.os.SystemClock.uptimeMillis();
                android.view.MotionEvent down = android.view.MotionEvent.obtain(
                        now, now, android.view.MotionEvent.ACTION_DOWN, x, y, 0);
                android.view.MotionEvent up = android.view.MotionEvent.obtain(
                        now, now + 40, android.view.MotionEvent.ACTION_UP, x, y, 0);
                down.setSource(InputDevice.SOURCE_TOUCHSCREEN);
                up.setSource(InputDevice.SOURCE_TOUCHSCREEN);
                Class<?> me = android.view.MotionEvent.class;
                java.lang.reflect.Method setDisplay = me.getMethod("setDisplayId", int.class);
                setDisplay.setAccessible(true);
                setDisplay.invoke(down, p.displayId);
                setDisplay.invoke(up, p.displayId);

                Object im = Class.forName("android.hardware.input.InputManager")
                        .getMethod("getInstance").invoke(null);
                java.lang.reflect.Method inject = im.getClass().getMethod(
                        "injectInputEvent", android.view.InputEvent.class, int.class);
                inject.setAccessible(true);
                boolean d = (Boolean) inject.invoke(im, down, 0);
                Thread.sleep(40);
                boolean u = (Boolean) inject.invoke(im, up, 0);
                down.recycle();
                up.recycle();
                Log.i(TAG, "tap id=" + id + " display=" + p.displayId + " at "
                        + x + "," + y + " down=" + d + " up=" + u);
                return "ok " + d + " " + u;
            } catch (Throwable t) {
                Log.e(TAG, "tap failed", t);
                XposedBridge.log(t);
                return "err " + t;
            }
        }

        private String doLaunch(int id, String pkg) {
            Panel p = panels.get(id);
            if (p == null) return "err no panel";
            try {
                Intent intent = sCtx.getPackageManager().getLaunchIntentForPackage(pkg);
                if (intent == null) {
                    intent = new Intent(Intent.ACTION_MAIN);
                    intent.setPackage(pkg);
                    intent.addCategory(Intent.CATEGORY_LAUNCHER);
                }
                intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                ActivityOptions opts = ActivityOptions.makeBasic();
                opts.setLaunchDisplayId(p.displayId);
                sCtx.startActivity(intent, opts.toBundle());
                p.lastPkg = pkg;
                p.launchedPkgs.add(pkg);
                Log.i(TAG, "launch " + pkg + " on display " + p.displayId);
                return "ok";
            } catch (Throwable t) {
                XposedBridge.log(t);
                return "err " + t;
            }
        }

        /** Open an installed app in a new panel (or bring back an existing one
         * already bound to that package). Used by the AppManager long-press
         * menu tablet-mode launch entry and by `pt openapp <pkg>`. */
        private String doOpenApp(String pkg) {
            try {
                if (pkg == null || pkg.isEmpty()) return "err pkg";
                for (Panel p : panels.values()) {
                    if (pkg.equals(p.lastPkg)) {
                        if (!p.visible) doVisible(p.id, true);
                        Log.i(TAG, "openapp reuse id=" + p.id + " pkg=" + pkg);
                        return "ok " + p.id + " reused";
                    }
                }
                Intent li = sCtx.getPackageManager().getLaunchIntentForPackage(pkg);
                if (li == null) return "err no launch intent";
                int id = doCreate(4013, 1280, 800, 200, pkg);
                if (id <= 0) return "err create";
                String r = doLaunch(id, pkg);
                if (!r.startsWith("ok")) {
                    doDestroy(id);
                    return r;
                }
                Log.i(TAG, "openapp id=" + id + " pkg=" + pkg);
                return "ok " + id;
            } catch (Throwable t) {
                XposedBridge.log(t);
                return "err " + t;
            }
        }

        private String doList() {
            StringBuilder sb = new StringBuilder();
            for (Panel p : panels.values()) {
                sb.append("panel id=").append(p.id)
                  .append(" type=").append(p.type)
                  .append(" ").append(p.width).append('x').append(p.height)
                  .append(" dpi=").append(p.dpi)
                  .append(" display=").append(p.displayId)
                  .append(" visible=").append(p.visible)
                  .append(" name=").append(p.name).append('\n');
            }
            return StateFile.dump(sb).toString();
        }

        private String doStatus() {
            StringBuilder sb = new StringBuilder();
            sb.append("panel_touch pid=").append(android.os.Process.myPid())
              .append(" uid=").append(android.os.Process.myUid())
              .append(" panels=").append(panels.size()).append('\n');
            return StateFile.dump(sb).toString();
        }

        private static String read(File f) {
            try {
                FileInputStream in = new FileInputStream(f);
                byte[] buf = new byte[(int) Math.min(f.length(), 4096)];
                int n = in.read(buf);
                in.close();
                if (n <= 0) return "";
                return new String(buf, 0, n, StandardCharsets.UTF_8);
            } catch (Throwable t) {
                return null;
            }
        }

        private static void write(File f, String s) {
            try {
                FileOutputStream out = new FileOutputStream(f, false);
                out.write(s.getBytes(StandardCharsets.UTF_8));
                out.close();
            } catch (Throwable t) {
                XposedBridge.log(t);
            }
        }

        private static IBinder nativeShell() {
            try {
                Class<?> sm = Class.forName("android.os.ServiceManager");
                Method get = sm.getDeclaredMethod("getService", String.class);
                get.setAccessible(true);
                return (IBinder) get.invoke(null, "native_shell");
            } catch (Throwable t) {
                XposedBridge.log(t);
                return null;
            }
        }

        private static IBinder coreBinder(IBinder ns) {
            Parcel data = Parcel.obtain();
            Parcel reply = Parcel.obtain();
            try {
                data.writeInterfaceToken(DESCRIPTOR);
                ns.transact(CODE_GET_CORE, data, reply, 0);
                return reply.readStrongBinder();
            } catch (Throwable t) {
                XposedBridge.log(t);
                return null;
            } finally {
                data.recycle();
                reply.recycle();
            }
        }

        private static void nativeViewportPose(IBinder core, int id, float x, float y, float z) {
            Parcel data = Parcel.obtain();
            Parcel reply = Parcel.obtain();
            try {
                data.writeInterfaceToken(DESCRIPTOR);
                data.writeInt(id);
                data.writeInt(UPDATE_TYPE_VIEWPORT);
                data.writeInt(0);
                data.writeInt(3);
                data.writeFloatArray(new float[]{x, y, z});
                core.transact(CORE_UPDATE_ATTRS, data, reply, 0);
            } catch (Throwable t) {
                XposedBridge.log(t);
            } finally {
                data.recycle();
                reply.recycle();
            }
        }

        private static int createClient(IBinder ns, Bundle b) {
            Parcel data = Parcel.obtain();
            Parcel reply = Parcel.obtain();
            try {
                data.writeInterfaceToken(DESCRIPTOR);
                b.writeToParcel(data, 0);
                ns.transact(CODE_CREATE, data, reply, 0);
                return reply.readInt();
            } catch (Throwable t) {
                XposedBridge.log(t);
                return -1;
            } finally {
                data.recycle();
                reply.recycle();
            }
        }

        private static Surface acquireSurface(IBinder ns, int id, int w, int h) {
            Parcel data = Parcel.obtain();
            Parcel reply = Parcel.obtain();
            try {
                data.writeInterfaceToken(DESCRIPTOR);
                data.writeInt(id);
                data.writeInt(w);
                data.writeInt(h);
                ns.transact(CODE_ACQUIRE_SURFACE, data, reply, 0);
                if (reply.readInt() == 1) return Surface.CREATOR.createFromParcel(reply);
            } catch (Throwable t) {
                XposedBridge.log(t);
            } finally {
                data.recycle();
                reply.recycle();
            }
            return null;
        }

        private static void destroyClient(IBinder ns, int id) {
            Parcel data = Parcel.obtain();
            Parcel reply = Parcel.obtain();
            try {
                data.writeInterfaceToken(DESCRIPTOR);
                data.writeInt(-1);
                data.writeInt(id);
                ns.transact(CODE_DESTROY, data, reply, 0);
            } catch (Throwable t) {
                XposedBridge.log(t);
            } finally {
                data.recycle();
                reply.recycle();
            }
        }

        private static void setRawVisible(IBinder ns, int id, boolean visible) {
            Parcel data = Parcel.obtain();
            Parcel reply = Parcel.obtain();
            try {
                data.writeInterfaceToken(DESCRIPTOR);
                data.writeInt(-1);
                data.writeInt(visible ? 1 : 0);
                data.writeInt(id);
                ns.transact(CODE_VISIBLE, data, reply, 0);
            } catch (Throwable t) {
                XposedBridge.log(t);
            } finally {
                data.recycle();
                reply.recycle();
            }
        }
    }
}
