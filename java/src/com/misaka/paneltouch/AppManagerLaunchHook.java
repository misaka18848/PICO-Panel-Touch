package com.misaka.paneltouch;

import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.graphics.Color;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;
import android.view.View;
import android.view.ViewGroup;
import android.widget.TextView;
import android.widget.Toast;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.util.List;

import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;
import de.robv.android.xposed.callbacks.XC_LoadPackage;

/**
 * Adds a "tablet-mode launch" entry to the app long-press menu in the PICO app
 * library (com.pvr.appmanager). Clicking it asks panel_touch (running in
 * com.picovr.systemext) to open the app inside one of our 6DoF panels.
 *
 * The two processes share uid 1000, so the request goes through the same
 * pt_cmd/pt_result file queue used by the adb `pt` CLI.
 */
final class AppManagerLaunchHook {
    private static final String TAG = "PTPanelMenu";
    private static final String KEY = "pt_panel_launch";
    private static final String LABEL = "\u5e73\u677f\u6a21\u5f0f\u542f\u52a8";
    private static final String TAG_APP_ITEM = "itemClick";
    private static final String DIR = "/data/user/0/com.picoxr.xrshell/files";
    private static final Object LOCK = new Object();

    private AppManagerLaunchHook() { }

    private static void injectIntoList(Object result, Object data, ClassLoader cl, int posArg) {
        try {
            if (!(result instanceof List) || data == null) return;
            if (!"com.pvr.appmanager.entity.AppData".equals(
                    data.getClass().getName())) return;
            @SuppressWarnings("unchecked")
            List<Object> list = (List<Object>) result;
            for (Object o : list) {
                Object k = XposedHelpers.callMethod(o, "getKey");
                if (KEY.equals(k)) return;
            }
            String pkg = packageOf(data);
            if (pkg == null || pkg.isEmpty()) return;
            int color = Color.WHITE;
            int pos = posArg >= 0 ? posArg : 0;
            if (!list.isEmpty()) {
                try {
                    Object c = XposedHelpers.callMethod(list.get(0), "getColor");
                    if (c instanceof Integer) color = ((Integer) c).intValue();
                } catch (Throwable ignored) { }
                if (posArg < 0) {
                    try {
                        Object p = XposedHelpers.callMethod(list.get(0), "getPos");
                        if (p instanceof Integer) pos = ((Integer) p).intValue();
                    } catch (Throwable ignored) { }
                }
            }
            Class<?> beanCls = XposedHelpers.findClass(
                    "com.pvr.appmanager.utils.menu.MenuBean", cl);
            Object bean = XposedHelpers.newInstance(beanCls,
                    KEY, Integer.valueOf(android.R.string.ok),
                    Integer.valueOf(color), data, Integer.valueOf(pos));
            list.add(bean);
            Log.i(TAG, "added menu item for " + pkg);
        } catch (Throwable t) {
            XposedBridge.log(t);
        }
    }

    static void install(final XC_LoadPackage.LoadPackageParam lpparam) {
        try {
            final ClassLoader cl = lpparam.classLoader;
            final Class<?> helper = XposedHelpers.findClass(
                    "com.pvr.appmanager.utils.menu.MoreMenusHelper", cl);

            XposedBridge.hookAllMethods(helper, "getAllMenus", new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam param) throws Throwable {
                    try {
                        Object data = (param.args != null && param.args.length > 0)
                                ? param.args[0] : null;
                        int pos = -1;
                        if (param.args != null && param.args.length > 1
                                && param.args[1] instanceof Integer) {
                            pos = ((Integer) param.args[1]).intValue();
                        }
                        injectIntoList(param.getResult(), data,
                                helper.getClassLoader(), pos);
                    } catch (Throwable t) {
                        XposedBridge.log(t);
                    }
                }
            });

            XposedBridge.hookAllMethods(helper, "showMoreMenu", new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam param) throws Throwable {
                    try {
                        List<?> menus = null;
                        for (Object a : param.args) {
                            if (a instanceof List) { menus = (List<?>) a; break; }
                        }
                        if (menus == null || menus.isEmpty()) return;
                        Object data = null;
                        for (Object o : menus) {
                            try {
                                Object d = XposedHelpers.callMethod(o, "getAppData");
                                if (d != null && "com.pvr.appmanager.entity.AppData"
                                        .equals(d.getClass().getName())) {
                                    data = d;
                                    break;
                                }
                            } catch (Throwable ignored) { }
                        }
                        if (data != null) injectIntoList(menus, data,
                                helper.getClassLoader(), -1);
                    } catch (Throwable t) {
                        XposedBridge.log(t);
                    }
                }

                @Override
                protected void afterHookedMethod(MethodHookParam param) throws Throwable {
                    try {
                        Object popup = param.getResult();
                        if (popup == null) return;
                        Object content = XposedHelpers.callMethod(popup, "getContentView");
                        if (!(content instanceof View)) return;
                        View target = findMenuView((View) content);
                        if (target == null) return;
                        if (target instanceof TextView) {
                            ((TextView) target).setText(LABEL);
                        }
                        final Object bean = target.getTag();
                        final Object popupRef = popup;
                        target.setOnClickListener(new View.OnClickListener() {
                            @Override
                            public void onClick(final View v) {
                                try {
                                    try {
                                        XposedHelpers.callMethod(popupRef, "dismiss");
                                    } catch (Throwable ignored) { }
                                    final Object data = XposedHelpers.callMethod(
                                            bean, "getAppData");
                                    final String pkg = packageOf(data);
                                    final Context ctx = v.getContext();
                                    Log.i(TAG, "menu click pkg=" + pkg);
                                    if (pkg == null || pkg.isEmpty()) return;
                                    final Handler main = new Handler(
                                            Looper.getMainLooper());
                                    Thread t = new Thread(new Runnable() {
                                        @Override
                                        public void run() {
                                            final String reply = sendCommand(
                                                    "openapp " + pkg);
                                            Log.i(TAG, "openapp " + pkg
                                                    + " reply=" + reply);
                                            main.post(new Runnable() {
                                                @Override
                                                public void run() {
                                                    if (reply != null
                                                            && reply.startsWith("ok")) {
                                                        try {
                                                            if (ctx instanceof Activity) {
                                                                ((Activity) ctx)
                                                                        .moveTaskToBack(true);
                                                            } else {
                                                                Intent home = new Intent(
                                                                        Intent.ACTION_MAIN);
                                                                home.addCategory(
                                                                        Intent.CATEGORY_HOME);
                                                                home.addFlags(
                                                                        Intent.FLAG_ACTIVITY_NEW_TASK);
                                                                ctx.startActivity(home);
                                                            }
                                                        } catch (Throwable t) {
                                                            Log.w(TAG,
                                                                    "leave appmanager failed",
                                                                    t);
                                                        }
                                                    } else {
                                                        try {
                                                            Toast.makeText(ctx,
                                                                    "\u9762\u677f\u542f\u52a8\u5931\u8d25: " + reply,
                                                                    Toast.LENGTH_SHORT)
                                                                    .show();
                                                        } catch (Throwable ignored) { }
                                                    }
                                                }
                                            });
                                        }
                                    }, "PTOpenApp");
                                    t.setDaemon(true);
                                    t.start();
                                } catch (Throwable t) {
                                    XposedBridge.log(t);
                                    Log.e(TAG, "menu click failed", t);
                                }
                            }
                        });
                        Log.i(TAG, "showMoreMenu: patched item");
                    } catch (Throwable t) {
                        XposedBridge.log(t);
                    }
                }
            });
            Log.i(TAG, "AppManager hook installed");
        } catch (Throwable t) {
            XposedBridge.log(t);
            Log.e(TAG, "AppManager hook install failed", t);
        }
    }

    private static String packageOf(Object appData) {
        try {
            if (appData == null) return null;
            Object app = XposedHelpers.callMethod(appData, "getApp");
            if (app == null) return null;
            Object pkg = XposedHelpers.callMethod(app, "v");
            return pkg instanceof String ? (String) pkg : null;
        } catch (Throwable t) {
            return null;
        }
    }

    private static View findMenuView(View root) {
        Object tag = root.getTag();
        if (tag != null && isOurBean(tag)) return root;
        if (root instanceof ViewGroup) {
            ViewGroup g = (ViewGroup) root;
            for (int i = 0; i < g.getChildCount(); i++) {
                View v = findMenuView(g.getChildAt(i));
                if (v != null) return v;
            }
        }
        return null;
    }

    private static boolean isOurBean(Object tag) {
        try {
            Object k = XposedHelpers.callMethod(tag, "getKey");
            return KEY.equals(k);
        } catch (Throwable t) {
            return false;
        }
    }

    private static String sendCommand(String command) {
        synchronized (LOCK) {
            try {
                File dir = new File(DIR);
                File seqf = new File(dir, "pt_seq");
                File cmdf = new File(dir, "pt_cmd");
                File resf = new File(dir, "pt_result");
                long seq = 1000;
                String st = readSmall(seqf);
                if (st != null) {
                    try {
                        seq = Long.parseLong(st.trim()) + 1;
                    } catch (Throwable ignored) { }
                }
                /* The files may have been created by the root-run adb CLI
                 * (root:root 0644), so never open them for writing directly:
                 * write a temp file and rename it over the old inode (the
                 * directory is owned by uid 1000, which we share). */
                replaceSmall(dir, seqf, "pt_seq_menu.tmp", seq + "\n");
                resf.delete();
                replaceSmall(dir, cmdf, "pt_cmd_menu.tmp",
                        seq + " " + command + "\n");
                long deadline = System.currentTimeMillis() + 8000;
                while (System.currentTimeMillis() < deadline) {
                    if (resf.exists()) {
                        String r = readSmall(resf);
                        if (r != null) {
                            r = r.trim();
                            int sp = r.indexOf(' ');
                            if (sp > 0 && r.substring(0, sp).equals(
                                    Long.toString(seq))) {
                                return r.substring(sp + 1).trim();
                            }
                        }
                    }
                    try {
                        Thread.sleep(40);
                    } catch (InterruptedException ignored) { }
                }
                return "err timeout";
            } catch (Throwable t) {
                XposedBridge.log(t);
                return "err " + t;
            }
        }
    }

    private static String readSmall(File f) {
        try {
            FileInputStream in = new FileInputStream(f);
            byte[] buf = new byte[(int) Math.min(f.length(), 1024)];
            int n = in.read(buf);
            in.close();
            if (n <= 0) return "";
            return new String(buf, 0, n, StandardCharsets.UTF_8);
        } catch (Throwable t) {
            return null;
        }
    }

    private static void replaceSmall(File dir, File target, String tmpName,
                                     String s) throws Exception {
        File tmp = new File(dir, tmpName);
        tmp.delete();
        FileOutputStream out = new FileOutputStream(tmp);
        out.write(s.getBytes(StandardCharsets.UTF_8));
        out.close();
        if (!tmp.renameTo(target)) {
            target.delete();
            if (!tmp.renameTo(target)) {
                throw new java.io.IOException("rename " + tmp + " -> " + target
                        + " failed");
            }
        }
    }
}
